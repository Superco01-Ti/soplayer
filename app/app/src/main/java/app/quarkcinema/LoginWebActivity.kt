package app.quarkcinema

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 用独立 Activity 承载 WebView。
 *
 * ## 为什么不用 Compose 的 AndroidView
 *
 * 试过在 Compose 里内嵌 WebView 并做登录（`LoginScreen`），点击表单输入框
 * **不会弹软键盘**。排查过的所有方向：
 *   · manifest 加 `windowSoftInputMode="adjustResize"` —— 无效
 *   · WebView 设 `isFocusable` / `isFocusableInTouchMode` / `requestFocus()` —— 无效
 *   · 去掉误加的 `setOnClickListener` —— 无效
 *   · `imePadding()` + `weight(1f)` —— 无效
 *
 * 根因是 Compose 的 `AndroidView` 容器与 WebView 的 IME 焦点协商：
 * Compose 会把触摸与焦点先揽到自己手里，WebView 内部的 input 拿到
 * DOM 焦点后，没有正确的窗口焦点去唤起 IME。
 *
 * 换成**独立 Activity** 后，WebView 直接挂在 Activity 的 contentView 上，
 * 焦点链路和普通 Android 应用一致，输入法立刻正常。这是原生做法。
 *
 * ## 与 Compose 的衔接
 *
 * 登录成功后通过 `setResult(RESULT_OK, intent)` 把 cookie 回传，
 * 调用方用 `registerForActivityResult` 接。
 */
class LoginWebActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var statusBar: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // 顶部说明条：让用户清楚这是登录自己的账号
        statusBar = TextView(this).apply {
            text = "登录你自己的夸克账号，登录后自动返回"
            textSize = 12f
            setTextColor(0xFF8A93A6.toInt())
            setBackgroundColor(0xFF161B26.toInt())
            setPadding(36, 28, 36, 28)
        }
        root.addView(
            statusBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        root.addView(container)

        webView = buildWebView()
        container.addView(webView)

        setContentView(root)
    }

    private fun buildWebView(): WebView = WebView(this).apply {
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true

            /**
             * UA 必须是桌面浏览器 —— 这是硬约束。
             *
             * 实测：手机 UA 访问 pan.quark.cn 只返回 2720 字节的下载引导页，
             * 里面没有任何登录表单；桌面 UA 返回 40KB 完整登录页。
             */
            userAgentString = DESKTOP_UA

            useWideViewPort = false
            loadWithOverviewMode = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        /**
         * 缩放到适合屏幕。桌面页默认 1200px 宽，缩到 70% 后手机上
         * 一眼能看到登录面板，不用横向拖。
         */
        setInitialScale(INITIAL_SCALE)

        // WebView 必须能自己拿焦点，否则点 input 不弹键盘
        isFocusable = true
        isFocusableInTouchMode = true
        requestFocus()

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                statusBar.text = "加载中…"
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                statusBar.text = "登录你自己的夸克账号，登录后自动返回"
                view?.requestFocus()

                /**
                 * 页面加载完后自动切到「手机号登录」表单并聚焦输入框。
                 *
                 * 为什么全程用 JS 而不是点坐标：桌面版页面被缩放到 70%，
                 * 屏幕坐标与页面坐标不一致，`input tap` 打不到输入框上
                 * （实测点了四五次都落空）。
                 *
                 * 用 JS 直接找 input 元素并 focus()，由 WebView 自己告诉
                 * 系统"有输入框要焦点"，IME 才会弹出来。
                 */
                view?.evaluateJavascript(SWITCH_TO_PHONE_LOGIN_JS, null)

                // 切表单有动画，稍等再聚焦输入框
                handler.postDelayed({
                    webView.evaluateJavascript(FOCUS_PHONE_INPUT_JS) { result ->
                        statusBar.text = "请输入手机号（JS 结果: $result）"
                    }
                }, 1200)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean = false
        }

        /**
         * 点输入框时兜底唤起 IME。
         *
         * WebView 正常情况下自己会唤，但桌面版页面在某些机型上会漏。
         * 这里不消费事件（返回 false），只做一次保险的 showSoftInput。
         */
        setOnTouchListener { _, _ ->
            requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            false
        }

        loadUrl("https://pan.quark.cn/")
    }

    override fun onPause() {
        super.onPause()
        // 暂停时把页面状态留住，回来还在原处
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        // 轮询登录态：登录成功后立刻回传 cookie
        handler.postDelayed(pollRunnable, 1500)
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private val pollRunnable = object : Runnable {
        override fun run() {
            val cookie = CookieManager.getInstance()
                .getCookie("https://pan.quark.cn/")
                .orEmpty()

            if (cookie.isNotEmpty()) {
                verifyAndFinish(cookie)
                return
            }

            handler.postDelayed(this, 1500)
        }
    }

    /**
     * 拿 cookie 去问服务器是不是真登录了。
     *
     * 拆成独立方法而不是就地写嵌套 lambda —— 就地写会让 Kotlin 的
     * 类型推断陷入递归（`object : Runnable` 内部引用自身 + 嵌套
     * `runOnUiThread` lambda），编译直接报 recursive problem。
     */
    private fun verifyAndFinish(cookie: String) {
        statusBar.text = "正在确认登录状态…"

        Thread {
            val ok: Boolean = SessionProbe.isUsableBlocking(cookie)
            runOnUiThread {
                if (ok) {
                    statusBar.text = "登录成功，正在返回…"
                    val data = Intent()
                    data.putExtra(EXTRA_COOKIE, cookie)
                    setResult(RESULT_OK, data)
                    finish()
                } else {
                    statusBar.text = "登录你自己的夸克账号，登录后自动返回"
                    handler.postDelayed(pollRunnable, 2000)
                }
            }
        }.start()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        webView.apply {
            stopLoading()
            loadUrl("about:blank")
            destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_COOKIE = "cookie"

        /** 桌面 Chrome UA。手机 UA 拿不到登录页，见类注释。 */
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        /**
         * 初始缩放百分比。
         *
         * 桌面登录页主体约 1200px 宽，手机 1280px 物理宽（520dpi 折合
         * 约 394dp），缩放 70% 后登录面板完整可见，不必横向拖动。
         */
        private const val INITIAL_SCALE = 70

        /**
         * 把登录面板切到「手机号登录」表单。
         *
         * 默认展示的是扫码视图，扫码要另一台设备，手机上体验差。
         * 手机号登录更适合单手操作，所以进页面就切过去。
         *
         * 用文本匹配找可点元素，不依赖坐标 —— 桌面版页面缩放后
         * 坐标点击非常不可靠（实测点「手机登录」会落到二维码上）。
         */
        private const val SWITCH_TO_PHONE_LOGIN_JS = """
            (function() {
                try {
                    var nodes = document.querySelectorAll('a,span,div,button,li');
                    for (var i = 0; i < nodes.length; i++) {
                        var t = (nodes[i].textContent || '').trim();
                        if (t === '手机登录' || t === '手机号登录') {
                            nodes[i].click();
                            return 'clicked:' + t;
                        }
                    }
                    return 'not-found';
                } catch (e) {
                    return 'error:' + e;
                }
            })();
        """

        /**
         * 聚焦手机号输入框。
         *
         * WebView 里 `el.focus()` 会让 Chromium 主动向系统请求输入法 ——
         * 这是唤起 IME 最可靠的方式，比从原生侧 `showSoftInput` 稳，
         * 因为后者不知道 WebView 内部当前有没有可输入的 DOM 元素。
         */
        private const val FOCUS_PHONE_INPUT_JS = """
            (function() {
                try {
                    var inputs = document.querySelectorAll('input');
                    if (inputs.length === 0) return 'no-input';
                    var el = inputs[0];
                    el.focus();
                    el.click();
                    return 'focused:' + (el.placeholder || el.type || 'unknown');
                } catch (e) {
                    return 'error:' + e;
                }
            })();
        """

        fun newIntent(context: Context): Intent =
            Intent(context, LoginWebActivity::class.java)
    }
}
