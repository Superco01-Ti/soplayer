package app.quarkcinema

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * 用 WebView 承载 `assets/ui` 里的设计稿。
 *
 * ## 为什么这么干（2026-11-25 定）
 *
 * UI 的唯一源码是 `design/ui-templates/` 那些 HTML（右侧设计工作台里能实时预览、
 * 能量对比度、能改一行看效果）。之前是照着设计稿在 Compose 里手抄一遍 ——
 * 抄一次就走样一次，改一次设计要重编一次 App。
 *
 * 现在反过来：**HTML 就是 UI 源码**，打进 assets，WebView 直接跑。
 * 改样式 = 改 HTML，重新打包即可，Compose 一行都不用动。
 *
 * ## 后端怎么接
 *
 * 页面里的数据从 [WebBridge] 来（`window.AndroidBridge`），
 * 原生侧负责网盘/刮削/播放，Web 侧只管画。
 * 这样后端（QuarkApi / ScrapeRunner / LibVLC）保持原样不动。
 *
 * ## 安全
 *
 * - 只允许 `file:///android_asset/ui/` 下的东西，外部 URL 一律拦掉
 *   （设计稿不需要联网，图片都在本地 assets）。
 * - 不开 `allowFileAccessFromFileURLs` / `allowUniversalAccessFromFileURLs`
 *   —— 开了等于把任意本地文件暴露给页面脚本。
 * - JS 要开（设计稿用 CSS 为主，但桥接和 mock 数据要用），
 *   但因为内容全部来自本 App 的 assets、且不出网，风险可控。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebUiHost(
    startPage: String = "home.html",
    startState: String? = null,
    bridge: WebBridge? = null,
    /** 数据供给。传 null 时页面拿到空 JSON（纯设计稿预览模式）。 */
    data: WebData? = null,
    /** 点播放时回调（fid, 显示名）。原生侧接 LibVLC 播放页。 */
    onPlay: (String, String) -> Unit = { _, _ -> },
    onPageChanged: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    /*
     * 持有当前 WebView 的引用，供返回键回调使用。
     *
     * 用 `remember` 而不是每次从 AndroidView 里取：返回键的处理发生在
     * Compose 层，拿不到 AndroidView 的 factory 作用域。
     */
    val webRef = androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<WebView?>(null)
    }

    /*
     * 历史深度的可观察副本。
     *
     * `WebView.canGoBack()` 不是 Compose State，页面跳转后不会触发重组；
     * 而且设计稿是多文件静态页，WebView 的 history 语义和「用户觉得
     * 退了几层」对不上。所以深度由页面自己报（[WebBridge.setDepth]），
     * 原生只负责按它决定「退一步」还是「交给系统」。
     */
    val historyState = androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableIntStateOf(0)
    }
    /*
     * Master 的规则（2026-11-25）：**底部导航的根页，返回就退出系统**。
     *
     * 也就是：在搜索 / 媒体库 / 网盘 / 设置这四个 Tab 上按返回，
     * 直接回桌面（系统行为）；只有进了子页（目录、详情、播放、
     * 设置里的二级页）才回上一级。
     *
     * 页面通过 [WebBridge.setDepth] 报当前深度，0 表示在根页。
     */
    androidx.activity.compose.BackHandler(enabled = historyState.intValue > 0) {
        webRef.value?.let { wv ->
            if (wv.canGoBack()) {
                wv.goBack()
            } else {
                /*
                 * WebView 没有可回退的历史时，按页面的深度说明退回去。
                 *
                 * 为什么会出现这种情况：设计稿是多文件静态页，
                 * 用 `location.href` 跳转后 WebView 的 history 不一定记下
                 * 可回退项（尤其首次 loadUrl 之后）。兜底：回根页。
                 */
                wv.loadUrl(ASSET_BASE + "home.html")
            }
        }
    }

    /*
     * 页面深度 → Compose state（切主线程）。
     *
     * 桥接方法在 WebView 的 JS 线程被调用，直接改 Compose state 会崩，
     * 必须 post 回主线程。
     */
    val mainHandler = androidx.compose.runtime.remember {
        android.os.Handler(android.os.Looper.getMainLooper())
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val effectiveBridge = androidx.compose.runtime.remember(bridge) {
        val ctx = context
        WebBridge(
            onDepthChanged = { d -> mainHandler.post { historyState.intValue = d } },
            onNavigate = { href ->
                mainHandler.post {
                    val target = if (href.startsWith("http") || href.startsWith("file:")) {
                        href
                    } else {
                        ASSET_BASE + href
                    }
                    webRef.value?.loadUrl(target)
                }
            },
            /*
             * 主题读写落到 [AppTheme]（SharedPreferences）。
             *
             * 设计稿用的是 `data-theme`（teal/indigo/warm/violet/dark/system），
             * 原生枚举是 ThemeMode。两边做一层名字映射，
             * 这样「设置里挑的配色」重启 App 还在，而且全站每页都吃同一个值。
             */
            onGetTheme = { AppTheme.mode.webThemeName() },
            onSetTheme = { value ->
                mainHandler.post {
                    ThemeMode.byWebName(value)?.let { AppTheme.set(ctx, it) }
                }
            },
            onCatalog = { data?.catalog() ?: "{}" },
            onWork = { id -> data?.work(id) ?: "{}" },
            onAccount = { data?.account() ?: "{}" },
            onOthers = { data?.others() ?: "{}" },
            onPlay = { fid, name ->
                mainHandler.post { if (fid.isNotBlank()) onPlay(fid, name) }
            },
        )
    }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { context ->
            WebView(context).apply {
                webRef.value = this
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    /*
                     * 画幅适配（关键）。
                     *
                     * 设计稿是 390×844 的**固定画布**（`.screen { max-width:390px;
                     * height:844px }`）—— 设计工作台要一个确定尺寸来量对比度、
                     * 排版和对齐，所以画布不能随便改。
                     *
                     * 真机上这么做：
                     *   · `useWideViewPort` 让它有真正的 viewport 概念
                     *   · `loadWithOverviewMode` 把宽 390 的画布等比缩到屏幕宽
                     * 由 [injectRuntimeCss] 额外注入两条只在 App 里生效的规则
                     * （画布铺满、隐藏假状态栏），设计稿文件本身一个字不动。
                     */
                    /*
                     * 视口（踩过的坑）。
                     *
                     * 设计稿里 `.screen` 写死 `max-width:390px`，
                     * 但页面**没有** `<meta name="viewport">`。
                     * 没有 viewport 时 WebView 会用「宽 980px 的虚拟视口」
                     * 再缩放回屏幕宽 —— 而我们的注入样式把 `.screen` 拉成了
                     * `width:100%`（=980），于是整体被缩小，右侧还溢出。
                     *
                     * 正确做法：关掉 wide viewport，让 CSS 像素 = 设备 CSS 像素，
                     * 宽就是 394，`.screen width:100%` 刚好铺满。
                     */
                    useWideViewPort = false
                    loadWithOverviewMode = false
                    builtInZoomControls = false
                    displayZoomControls = false

                    // 安全：不给 file:// 页面跨源读本地文件的能力
                    allowFileAccess = true // assets 需要
                    allowContentAccess = false
                    @Suppress("DEPRECATION")
                    allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    allowUniversalAccessFromFileURLs = false
                }

                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        /*
                         * 白名单：只放行本 App 的 assets。
                         * 设计稿里有 <a href="https://…"> 之类的外链时，
                         * 不让它在 WebView 里跑（应该交给系统浏览器，
                         * 由 shouldOverrideUrlLoading 处理）。
                         */
                        val url = request?.url?.toString().orEmpty()
                        return if (url.startsWith(ASSET_BASE) || url.startsWith("data:")) {
                            null // 交给默认处理（读 assets）
                        } else {
                            WebResourceResponse("text/plain", "utf-8", null)
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.let { injectRuntimeCss(it) }
                        view?.let { injectNavTracker(it) }
                        // 同步历史深度，让 BackHandler 知道退不退
                        view?.let { historyState.intValue = if (it.canGoBack()) 1 else 0 }
                        url?.let(onPageChanged)
                    }

                    /*
                     * 站内链接一律在 WebView 内跳转（默认行为），但要把
                     * 「进过几层」记下来 —— 见 [injectNavTracker]。
                     */
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val url = request?.url?.toString().orEmpty()
                        // 外链交给系统浏览器，不在 App 里开
                        return if (url.startsWith(ASSET_BASE) || url.startsWith("data:")) {
                            false
                        } else {
                            runCatching {
                                view?.context?.startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        request?.url,
                                    )
                                )
                            }
                            true
                        }
                    }
                }

                addJavascriptInterface(effectiveBridge, WebBridge.JS_NAME)

                loadUrl(buildStartUrl(startPage, startState))
            }
        },
    )
}

/** `file:///android_asset/ui/` 前缀。所有页面和资源都在这下面。 */
private const val ASSET_BASE = "file:///android_asset/ui/"

/**
 * 只在 App 里生效的适配样式（设计稿文件不动）。
 *
 * ## 为什么用注入而不是改 tokens.css
 *
 * 设计稿的画布尺寸 390×844 是设计工作台量测的基准 —— 改了它，
 * 对比度检查、排版量测全失真，等于把设计台的验收能力废掉。
 *
 * 所以「真机适配」这一层的责任放在 App 壳上：设计稿保持纯净，
 * App 打开时补两条规则。
 *
 * ## 两条规则各自解决什么
 *
 * 1. `.screen` 铺满屏幕。设计稿写死 `max-width:390px; height:844px`，
 *    真机屏幕更宽更高，不铺满就会——右边一列被裁掉、下方一大片空白。
 * 2. 隐藏设计稿自带的假状态栏。那是给设计稿看的「16:33 / 5G / 80」，
 *    真机上系统状态栏本来就在，两个叠在一起就糊成一团。
 */
private fun injectRuntimeCss(view: WebView) {
    val theme = AppTheme.mode.webThemeName()
    /*
     * 高度用 `position:fixed; inset:0` 而不是 `height:100vh`。
     *
     * 踩过的坑：`.screen` 是 `display:flex; flex-direction:column`，
     * 里面又有 `flex:1` 的滚动区。给它 `height:100vh` 时，
     * 在这台机器的 WebView（viewport 853px）上算出来是 **0** ——
     * 整个画布塌陷成一条线，页面全白。`fixed + inset:0`
     * 不参与父级高度计算，稳。
     */
    val css = """
        .screen {
          max-width: none !important;
          width: 100% !important;
          height: auto !important;
          min-height: 0 !important;
          position: fixed !important;
          top: 0; right: 0; bottom: 0; left: 0;
        }
        html, body { height: 100%; overflow: hidden; }
        .statusbar { display: none !important; }
        /* 系统状态栏是透明的，页面内容会顶到它下面。
           给顶栏让出高度，否则标题被时间和信号图标压住。 */
        .page-head, .subhead, .searchbar-wrap {
          margin-top: env(safe-area-inset-top, 24px) !important;
        }
    """.trimIndent()
    val js = "(function(){" +
        "var m=document.querySelector('meta[name=viewport]');" +
        "if(!m){m=document.createElement('meta');m.name='viewport';document.head.appendChild(m);}" +
        "m.content='width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no';" +
        /*
         * 主题：把原生存的那个值写到 <html data-theme>。
         *
         * 每一页加载都执行，所以「在设置里挑的配色」全站生效；
         * 值来自 SharedPreferences，重启 App 依然在。
         */
        "document.documentElement.setAttribute('data-theme'," + jsString(theme) + ");" +
        "var s=document.getElementById('__app_css__');" +
        "if(!s){s=document.createElement('style');s.id='__app_css__';" +
        "document.head.appendChild(s);}s.textContent=${jsString(css)};})();"
    view.evaluateJavascript(js, null)
}

/** 把任意文本转成 JS 字符串字面量（够用的最小实现，不引 JSON 库）。 */
private fun jsString(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

/**
 * 接管站内导航，把「进过几层」记进原生侧。
 *
 * ## 为什么不能靠 WebView 自己的 canGoBack()
 *
 * 设计稿是**多文件静态页**（`home.html` / `settings.html` …），
 * 浏览器里点 `<a href="settings.html">` 会真的换文档、进 history。
 * 但 WebView 里首次 `loadUrl` 之后 `canGoBack()` 常常是 false ——
 * 它把这次加载当成 history 的第 0 项，站内跳转只 push 不增加可退深度，
 * 于是「按返回」直接退出 App。
 *
 * 这里改成自己记账：拦下站内 `<a>` 的点击，用 `location.href` 跳，
 * 同时把深度报给原生。返回键按深度决定 `goBack()` 还是交给系统。
 *
 * ## 为什么用捕获阶段 + capture
 *
 * 设计稿里的链接没有统一的事件委托，必须在 document 上捕获
 * 才拦得住；`passive:false` 是为了能 `preventDefault`。
 */
private fun injectNavTracker(view: WebView) {
    val js = """
        (function(){
          if (window.__navTracker__) return;
          window.__navTracker__ = true;

          /*
           * 底部导航的四个根页。Master 的规则：在这些页按返回，
           * 直接退出 App（交给系统）；只有子页才回上一级。
           */
          var ROOT_PAGES = ['index.html','home.html','drive.html','settings.html'];

          function pageOf(path) {
            var p = path.split('?')[0].split('#')[0];
            var i = p.lastIndexOf('/');
            return i >= 0 ? p.slice(i + 1) : p;
          }
          function isRoot(path) { return ROOT_PAGES.indexOf(pageOf(path)) >= 0; }

          /*
           * 深度不用累加，直接从「当前页是不是根页」推。
           * 累加会在跨 Tab 跳转时算错（home → settings 应该是 0 而不是 1）。
           */
          window.__depth__ = isRoot(location.pathname) ? 0 : 1;

          function sync() {
            try { AndroidBridge.setDepth(window.__depth__); } catch (e) {}
          }
          sync();

          /*
           * 回显已选主题。
           *
           * 设计稿的选中高亮靠 radio 的 :checked。原生把主题存在
           * SharedPreferences 里，进设置页时要把对应 radio 勾上，
           * 否则用户看到的是「墨青」高亮 —— 而他上次选的是暖白。
           */
          (function restoreTheme(){
            var cur = document.documentElement.getAttribute('data-theme') || 'teal';
            var map = {
              'teal':'th-teal', 'indigo':'th-indigo', 'warm':'th-warm',
              'violet':'th-violet', 'dark':'th-dark', 'system':'th-system'
            };
            var id = map[cur];
            var el = id ? document.getElementById(id) : null;
            if (el) el.checked = true;
          })();

          /*
           * ================= 真实数据注入 =================
           *
           * 设计稿的数字是写死的（25 部作品、1.94 TB…）。这里在页面加载后
           * 用桥接拿到的真实数据覆盖掉 —— 保留设计稿的 DOM 结构和样式，
           * 只换文本/图片/链接目标，所以外观一点都不变。
           *
           * 每个注入点都先判 null：页面类型不对（比如在搜索页找 .stat .n）
           * 时安静跳过，不报错。
           */
          (function hydrate(){
            function q(sel, root){ return (root||document).querySelector(sel); }
            function qa(sel, root){ return [].slice.call((root||document).querySelectorAll(sel)); }

            function fmtBytes(b){
              if (!b || b <= 0) return '';
              var tb = b / 1099511627776;
              if (tb >= 1) return tb.toFixed(2);
              var gb = b / 1073741824;
              return gb.toFixed(gb >= 10 ? 0 : 1);
            }

            /* ---------- 媒体库 / 海报墙（home.html） ---------- */
            var stats = qa('.stats .stat');
            if (stats.length >= 4) {
              try {
                var cat = JSON.parse(AndroidBridge.catalog());
                if (cat && cat.ok) {
                  var nums = [cat.total, cat.tvTotal, cat.movieTotal, cat.varietyTotal];
                  stats.forEach(function(s, i){
                    var n = q('.n', s);
                    if (n && nums[i] != null) n.textContent = nums[i];
                  });
                }
              } catch (e) {}
            }

            /* ---------- 网盘页（drive.html）：账号 + 配额 ---------- */
            var accName = q('.acc-name');
            if (accName) {
              try {
                var acc = JSON.parse(AndroidBridge.account());
                if (acc && acc.ok) {
                  var nameNode = accName.childNodes[0];
                  if (nameNode && acc.nickname) nameNode.textContent = acc.nickname + ' ';
                  var sub = q('.acc-sub');
                  if (sub && acc.displayLabel) sub.textContent = '夸克网盘 · ' + acc.memberType;
                  var quotaNum = q('.quota-num');
                  if (quotaNum && acc.usedBytes > 0) {
                    quotaNum.innerHTML = fmtBytes(acc.usedBytes) +
                      ' <span class="unit">TB 已用</span>';
                  }
                  var pct = q('.quota-pct');
                  if (pct && acc.totalBytes > 0) {
                    var p = Math.round(acc.usedBytes / acc.totalBytes * 100);
                    pct.textContent = '共 ' + fmtBytes(acc.totalBytes) + ' TB · ' + p + '%';
                    var bar = q('.quota-bar i');
                    if (bar) bar.style.width = p + '%';
                  }
                }
              } catch (e) {}
            }
          })();

          document.addEventListener('click', function(e){
            var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
            if (!a) return;
            var href = a.getAttribute('href') || '';
            if (!href || href.charAt(0) === '#' || href.indexOf('javascript:') === 0) return;
            if (href.indexOf('http') === 0) return;      // 外链交给原生
            e.preventDefault();
            // 目标页是不是根页，决定跳过去之后深度是 0 还是 1
            window.__depth__ = isRoot(href) ? 0 : 1;
            sync();
            /*
             * 交给原生 loadUrl，不用 location.href。
             *
             * location.href 在 WebView 里不一定进 history 栈，
             * 会导致 canGoBack() 一直是 false、返回键直接退出 App。
             */
            try { AndroidBridge.navigate(href); }
            catch (err) { location.href = href; }
          }, true);

          /*
           * 主题选择要持久化。
           *
           * 设计稿里主题是 radio（#th-teal / #th-indigo / …），靠 CSS
           * :has(:checked) 当页预览。这只在那一个页面有效 ——
           * 切走再回来就复位，重启 App 更是回默认。
           *
           * 这里把点击接住，把选中的值交给原生存 SharedPreferences。
           * 每页加载时 injectRuntimeCss 会把存下来的值写回 data-theme。
           */
          document.addEventListener('change', function(e){
            var t = e.target;
            if (!t || t.type !== 'radio' || t.name !== 'theme' || !t.id) return;
            var map = {
              'th-teal':'teal', 'th-indigo':'indigo', 'th-warm':'warm',
              'th-violet':'violet', 'th-dark':'dark', 'th-system':'system'
            };
            var v = map[t.id];
            if (!v) return;
            try { AndroidBridge.setTheme(v); } catch (err) {}
            document.documentElement.setAttribute('data-theme', v);
            window.__theme__ = v;
          }, true);
        })();
    """.trimIndent()
    view.evaluateJavascript(js, null)
}

/**
 * 拼起始地址。
 *
 * `state` 参数是设计稿的约定（`?state=empty`），不是给后端的，
 * 所以只做 URL 编码拼接，不解析。
 */
private fun buildStartUrl(page: String, state: String?): String {
    val base = ASSET_BASE + page
    return if (state.isNullOrBlank()) base else "$base?state=$state"
}

/**
 * 原生能力桥：页面里用 `window.AndroidBridge.xxx()` 调。
 *
 * ## 为什么先只放一个空壳
 *
 * 今晚先把「HTML 能跑起来、Tab 能切」打通，桥的具体方法
 * （列目录、取播放地址、读刮削结果）要按页面的真实需求一个个加 ——
 * 先塞一堆用不上的方法只会让它变成没被要求的抽象。
 *
 * 加方法时的规矩：**一个方法对应页面上一个真实交互**，
 * 方法名用动词开头、参数用扁平基本类型（JS 桥不支持复杂对象）。
 */
class WebBridge(
    /**
     * 深度变化回调（在 WebView 的 JS 线程上被调，不能直接改 Compose state，
     * 由调用方切回主线程）。
     */
    private val onDepthChanged: (Int) -> Unit = {},
    /**
     * 站内跳转交给原生执行。
     *
     * ## 为什么不让页面自己 `location.href`
     *
     * `location.href = …` 在 WebView 里有时**不进 history 栈**
     * （首屏 `loadUrl` 之后尤其明显），结果是 `canGoBack()` 永远 false，
     * 按返回直接退出 App。改成原生 `loadUrl()` 发起跳转，
     * history 一定记下，`goBack()` 才靠得住。
     */
    private val onNavigate: (String) -> Unit = {},
    /** 读主题（设计稿的 data-theme 值）。 */
    private val onGetTheme: () -> String = { "teal" },
    /** 存主题，落 SharedPreferences。 */
    private val onSetTheme: (String) -> Unit = {},
    /* 业务数据。都用 JSON 字符串跨桥，页面 JSON.parse。 */
    private val onCatalog: () -> String = { "{}" },
    private val onWork: (Int) -> String = { "{}" },
    private val onAccount: () -> String = { "{}" },
    private val onOthers: () -> String = { "{}" },
    /** 播放：fid + 显示名。原生侧负责取地址、找字幕、开播放页。 */
    private val onPlay: (String, String) -> Unit = { _, _ -> },
) {
    /** 页面报上来的导航深度：0 = 在某个 Tab 根页，>0 = 进了子页。 */
    @Volatile
    var depth: Int = 0
        private set

    @android.webkit.JavascriptInterface
    fun ping(): String = "pong"

    /** 页面每次站内跳转后调这个，把深度同步给原生。 */
    @android.webkit.JavascriptInterface
    fun setDepth(d: Int) {
        val v = d.coerceAtLeast(0)
        depth = v
        onDepthChanged(v)
    }

    /** 页面请求跳转某个站内地址（由原生 loadUrl，保证进 history）。 */
    @android.webkit.JavascriptInterface
    fun navigate(href: String) {
        onNavigate(href)
    }

    /* ---------------- 业务数据（返回 JSON 字符串，页面 JSON.parse） ---------------- */

    /** 媒体库聚合：四类作品 + 各自总数。 */
    @android.webkit.JavascriptInterface
    fun catalog(): String = onCatalog()

    /** 单个作品详情。 */
    @android.webkit.JavascriptInterface
    fun workDetail(tmdbId: Int): String = onWork(tmdbId)

    /** 账号状态 + 配额。 */
    @android.webkit.JavascriptInterface
    fun account(): String = onAccount()

    /** 「其他」分页（非影视视频）。 */
    @android.webkit.JavascriptInterface
    fun others(): String = onOthers()

    /**
     * 播放某个文件。
     *
     * 页面里的 `<a href="#play">` 全部接到这里 —— 换成真实 `fid` 调它，
     * 原生侧走 `playVideo`（取地址 + 找字幕 + 打开 LibVLC 播放页）。
     * 播放页是原生的，WebView 只负责发起。
     *
     * @param fid 网盘文件 id
     * @param name 显示名（可为空，原生会用文件名兜底）
     */
    @android.webkit.JavascriptInterface
    fun play(fid: String, name: String) = onPlay(fid, name)

    /**
     * 读当前主题（设计稿的 `data-theme` 值：teal / indigo / warm / violet / dark / system）。
     *
     * 页面加载时调一次，把 `document.documentElement.dataset.theme` 设成它，
     * 这样「在设置里挑的配色」在每一页都生效，而不是只在设置页预览。
     */
    @android.webkit.JavascriptInterface
    fun getTheme(): String = onGetTheme()

    /**
     * 存主题。页面里选配色时调，落进 SharedPreferences，
     * 重启 App 还在 —— 这是「主题要持久化」的落点。
     */
    @android.webkit.JavascriptInterface
    fun setTheme(value: String) {
        onSetTheme(value)
    }

    companion object {
        const val JS_NAME = "AndroidBridge"
    }
}
