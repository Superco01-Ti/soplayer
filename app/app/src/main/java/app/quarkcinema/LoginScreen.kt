package app.quarkcinema

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

private val LgbBg = Color(0xFF0B0E14)
private val LgbAccent = Color(0xFF5B6EF5)
private val LgbTextMain = Color(0xFFE8EDF7)
private val LgbTextDim = Color(0xFF8A93A6)

/**
 * 夸克登录窗口。
 *
 * ## 为什么要在 App 里嵌 WebView
 *
 * 手动粘贴 cookie 是开发者调试手段，不是产品。真实用户不可能知道
 * 什么是 cookie、怎么从开发者工具里复制。
 *
 * 所以这里给用户一个**正常的登录窗口**：他打开 App、看到夸克登录页、
 * 正常扫码或输密码，登录完成后 App 自动拿到 cookie 并写入本地。
 *
 * ## 怎么拿到 cookie
 *
 * `CookieManager` 里存的是 WebView 的 cookie 罐。登录成功后，
 * 夸克会在 `pan.quark.cn` 域下写入会话 cookie。
 *
 * 但不能只看"有没有 cookie"就判定登录成功 —— 未登录时也有一堆
 * 游客 cookie。判据必须与追剧插件一致：**问服务器**。
 * 所以这里读到 cookie 后交给 `SessionProbe` 去验证，
 * 验证通过才算登录，然后回调上层。
 *
 * ## 轮询而不是监听
 *
 * WebView 没有"cookie 变了"的回调。登录流程会跨多个页面跳转，
 * 所以用固定间隔轮询 —— 1.5 秒一次，登录成功后立刻停。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LoginScreen(
    onBack: () -> Unit,
    onLoggedIn: (String) -> Unit,
) {
    var loading by remember { mutableStateOf(true) }
    var progress by remember { mutableStateOf(0) }
    var probing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("请登录你的夸克账号") }
    var failed by remember { mutableStateOf(false) }

    val handler = remember { Handler(Looper.getMainLooper()) }
    var webView by remember { mutableStateOf<WebView?>(null) }

    /** 轮询 cookie 并验证。 */
    suspend fun pollUntilLoggedIn() {
        repeat(200) {  // 最长约 5 分钟
            delay(1500)
            val cookie = readQuarkCookie()

            if (cookie.isNullOrEmpty()) {
                // 还没有任何 cookie，继续等
            } else {
                probing = true
                message = "正在确认登录状态…"
                val usable = SessionProbe.isUsable(cookie)
                probing = false

                if (usable) {
                    message = "登录成功"
                    onLoggedIn(cookie)
                    return
                }
                message = "请登录你的夸克账号"
            }
        }
        failed = true
        message = "登录超时，请重试"
    }

    LaunchedEffect(Unit) {
        pollUntilLoggedIn()
    }

    DisposableEffect(Unit) {
        onDispose {
            handler.removeCallbacksAndMessages(null)
            webView?.let {
                it.stopLoading()
                it.destroy()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(LgbBg)) {
        // 顶栏
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = LgbTextMain)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "登录夸克网盘",
                    color = LgbTextMain,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    message,
                    color = if (failed) Color(0xFFFF6B6B) else LgbTextDim,
                    fontSize = 11.sp,
                )
            }
            if (probing) {
                CircularProgressIndicator(
                    color = LgbAccent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.padding(end = 8.dp).height(18.dp),
                )
            }
        }

        if (loading) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = LgbAccent,
            )
        }

        // 说明条：让用户清楚这是登录自己的账号
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF161B26))
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(
                "登录的是你自己的夸克账号。本 App 不保存你的密码，" +
                    "只在本机保存登录凭证，用来把你选的影片转存到你的网盘。",
                color = LgbTextDim,
                fontSize = 11.sp,
            )
        }

        Spacer(Modifier.height(1.dp))

        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        loadWithOverviewMode = true
                        useWideViewPort = true
                        builtInZoomControls = false
                        displayZoomControls = false
                        /**
                         * UA 必须伪装成**桌面**浏览器。
                         *
                         * 实测两轮（见 docs/shot-07、shot-08）：
                         *   · 默认 WebView UA      → 跳下载推广页，无登录框
                         *   · 手机 Chrome UA       → 仍然跳下载推广页
                         *
                         * 夸克对移动端网页直接给下载引导，只有桌面 UA 才给
                         * 真正的登录界面。手机上排版会偏挤，但能登录 ——
                         * 这是当前唯一可行的路径。
                         */
                        userAgentString = DESKTOP_UA
                        cacheMode = WebSettings.LOAD_DEFAULT
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    }

                    // 让 WebView 的 cookie 能被读到，也让登录态落到同一个罐里
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            loading = true
                            progress = 10
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            loading = false
                            progress = 100
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean = false
                    }

                    loadUrl("https://pan.quark.cn/")
                    webView = this
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * 读 `pan.quark.cn` 域下的 cookie 串。
 *
 * `CookieManager.getCookie` 返回的是 `a=1; b=2` 这种形式，
 * 正好就是请求头里要的那一串，不需要额外拼装。
 */
fun readQuarkCookie(): String? {
    val manager = CookieManager.getInstance()
    val all = manager.getCookie("https://pan.quark.cn/").orEmpty()
    return all.ifEmpty { null }
}

/**
 * 桌面 Chrome 的 UA。
 *
 * 为什么不用手机 UA：实测夸克对移动端网页一律导向「下载 App」推广页，
 * 只有桌面 UA 才给真正的登录界面。
 */
private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
