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
    /**
     * 列目录（fid, sourceId, 回填）。原生在协程里跑完后调「回填」，
     * 把 JSON 交回来，这里负责推给页面的 `window.__onDir`。
     */
    onListDir: (fid: String, sourceId: String, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
    /**
     * 搜索（关键词，回填）。原生跑完流式搜索后调「回填」，
     * 这里推给页面的 `window.__onSearch`。
     */
    onSearch: (keyword: String, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    /**
     * 转存目标文件夹（fid, 回填）。原生跑完 `quark.listAll` 后
     * 推给页面的 `window.__onSaveDirs`。
     */
    onSaveFolders: (fid: String, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    /**
     * 拉某季单集命名 + 剧照（tmdbId, season, 回填）。
     * 原生跑完（先查 EpisodeInfoStore 缓存，未命中走 TMDB）后
     * 推给页面的 `window.__onSeasonEpisodes`。
     */
    onLoadSeason: (tmdbId: Int, season: Int, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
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
            onSources = { data?.sources() ?: "{}" },
            onImageUrl = { p, s -> data?.imageUrl(p, s) ?: "" },
            onHero = { data?.hero() ?: "{}" },
            onSettings = { data?.settings() ?: "{}" },
            onClearCache = { runCatching { PlayCache.clear(context) }.getOrDefault(0L) },
            onDev = { data?.dev() ?: "{}" },
            onCrumbs = { data?.crumbs() ?: "{}" },
            onSaveContext = { data?.saveContext() ?: "{}" },
            onSaveFoldersRequest = { fid ->
                /*
                 * deliver 在这里注入 —— 「怎么把结果推回页面」是
                 * WebView 层的责任，桥接方法不该知道 window.__onSaveDirs。
                 */
                onSaveFolders(fid) { json ->
                    mainHandler.post {
                        val arg = jsString(json)
                        webRef.value?.evaluateJavascript(
                            "window.__onSaveDirs && window.__onSaveDirs($arg);",
                            null,
                        )
                    }
                }
            },
            onLoadSeasonRequest = { tmdbId, season ->
                onLoadSeason(tmdbId, season) { json ->
                    mainHandler.post {
                        val arg = jsString(json)
                        webRef.value?.evaluateJavascript(
                            "window.__onSeasonEpisodes && window.__onSeasonEpisodes($arg);",
                            null,
                        )
                    }
                }
            },
            onPlay = { fid, name ->
                mainHandler.post { if (fid.isNotBlank()) onPlay(fid, name) }
            },
            onListDir = { fid, sourceId ->
                /*
                 * 原生在协程里跑完 → 把 JSON 推给页面的 window.__onDir。
                 *
                 * deliver 可能在任意线程被调，必须切回主线程才能碰 WebView。
                 */
                onListDir(fid, sourceId) { json ->
                    mainHandler.post {
                        val arg = jsString(json)
                        webRef.value?.evaluateJavascript(
                            "window.__onDir && window.__onDir($arg);",
                            null,
                        )
                    }
                }
            },
            onSearch = { keyword ->
                onSearch(keyword) { json ->
                    mainHandler.post {
                        val arg = jsString(json)
                        webRef.value?.evaluateJavascript(
                            "window.__onSearch && window.__onSearch($arg);",
                            null,
                        )
                    }
                }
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
                         * 白名单：
                         *   · 本 App 的 assets（页面、样式、图标）
                         *   · TMDB 的图片 CDN（海报、剧照）
                         *   · data:（内联图标）
                         *
                         * 为什么要放 TMDB 图片：设计稿里海报是渐变色块占位，
                         * 真实数据接入后必须显示真海报，而海报是 TMDB 的 CDN。
                         * 只放行 `image.tmdb.org` 这一个域，页面脚本仍然不能
                         * 任意联网（其余请求一律返回空）。
                         */
                        val url = request?.url?.toString().orEmpty()
                        val allowed = url.startsWith(ASSET_BASE) ||
                            url.startsWith("data:") ||
                            url.startsWith("https://image.tmdb.org/")
                        return if (allowed) null else WebResourceResponse("text/plain", "utf-8", null)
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
        /*
         * ============ 系统栏退避（重要） ============
         *
         * ## 为什么要在这里做
         *
         * 设计稿每页都自带一个假状态栏（「16:33 / 5G / 80」），
         * 上面那行已经把它藏了 —— 真机上系统状态栏才是真的。
         * 但**藏掉之后，原来被它占着的高度就空不出来了**：
         * 页面顶部内容（返回箭头、页面标题、播放器片名）会直接顶到
         * 系统的时钟和信号图标上，两者叠在一起谁也读不清。
         *
         * ## 为什么不能只靠 safe-area-inset-*
         *
         * 沉浸式全屏下 WebView 常把 `env(safe-area-inset-top)` 报成 0。
         * 所以每个值都给**像素兜底**：Android 状态栏通常 24–30px、
         * 导航条约 20–48px，取 28 / 20 能盖住绝大多数机器；
         * 真拿到安全区值时它更大，自动覆盖兜底值。
         *
         * ## 覆盖哪些
         *
         * 所有可能的「顶栏」与「底栏」类名一次列全 ——
         * 漏一个就会在下一次新页面上重现同样的问题。
         */
        .page-head,
        .subhead,
        .searchbar-wrap,
        .detail-top,
        .lib-head {
          margin-top: env(safe-area-inset-top, 28px) !important;
        }
        /* 播放页顶栏是 absolute，margin 不生效，要用 padding */
        .player-top {
          margin-top: 0 !important;
          padding-top: calc(10px + env(safe-area-inset-top, 28px)) !important;
        }
        /* 分享页顶栏同理 */
        .share-head {
          margin-top: 0 !important;
          padding-top: calc(8px + env(safe-area-inset-top, 28px)) !important;
        }
        /* 底部：tabbar / 固定操作栏都要让开导航条 */
        .tabbar {
          padding-bottom: env(safe-area-inset-bottom, 20px) !important;
        }
        .save-bar {
          padding-bottom: calc(10px + env(safe-area-inset-bottom, 20px)) !important;
        }
        /* 播放页底部控件行同理 */
        .player-bottom {
          padding-bottom: calc(8px + env(safe-area-inset-bottom, 20px)) !important;
        }
        /*
         * 语义文字色：设计稿只有 `.ok-txt`（成功绿），
         * 缺「警告/未配置」那一档。数据接真之后经常需要表达
         * 「没配置」「测试失败」，补一个跟随主题的 warn 色。
         */
        .warn-txt {
          color: var(--warning, #B45309) !important;
          font-weight: 600;
        }
        /*
         * ============ 详情页三态互斥（补设计稿的缺口） ============
         *
         * ## 设计稿缺了什么
         *
         * detail.html 有 tv / movie / variety 三套内容，靠
         * `<html data-state>` 切换。但它只写了「显示当前态」：
         *   [data-state="variety"] .variety-only { display: block }
         * **没写「隐藏另外两态」**。
         *
         * 结果是：综艺作品下 `.tv-only` 那 6 条假剧集行照样渲染，
         * 屏幕上一半是《披荆斩棘》一半是别的剧本名。
         *
         * 这里按状态把**非当前态的列表类元素**压掉。
         * 只针对 `.ep-list` / `.seasons` / `.eps-grid` 这些结构性容器，
         * 不碰行内的 `<span class="tv-only">`（那些靠设计稿自己的规则）。
         */
        [data-state="tv"] .ep-list.variety-only,
        [data-state="tv"] .ep-list.movie-only,
        [data-state="tv"] .seasons.variety-only,
        [data-state="tv"] .eps-grid.variety-only,
        [data-state="variety"] .ep-list.tv-only,
        [data-state="variety"] .ep-list.movie-only,
        [data-state="variety"] .seasons.tv-only,
        [data-state="variety"] .eps-grid.tv-only,
        [data-state="movie"] .ep-list.tv-only,
        [data-state="movie"] .ep-list.variety-only,
        [data-state="movie"] .seasons.tv-only,
        [data-state="movie"] .eps-grid.tv-only {
          display: none !important;
        }
        /*
         * 真实剧照压字：加深设计稿已有的 `--media-mask`。
         *
         * ## 为什么是改变量，不是加新遮罩
         *
         * 设计稿里 `.hero-img::after { background: var(--media-mask) }`
         * **本来就有**遮罩，只是按深色占位图调的（底部 .76 / 中段 .30）。
         * 接了 TMDB 真图之后画面亮得多，那个浓度不够，白字读不清。
         *
         * 早先我另加了一层 `.hero::after` —— 那是错的：同一位置叠两层遮罩，
         * 调一层看不出效果，还会把 `.hero-badge` 的绝对定位搅乱
         * （角标被挤进正常流，跑到标题左上角）。正确做法是调原来那个变量。
         */
        /*
         * 底部遮罩：因为文字块占了画面下半部（标题在距底 58% 处），
         * 遮罩的暗部必须覆盖到那一层，不能等到很靠底才变暗。
         */
        :root {
          --media-mask: linear-gradient(
            to top,
            rgba(0,0,0,.94) 0%,
            rgba(0,0,0,.86) 28%,
            rgba(0,0,0,.70) 46%,
            rgba(0,0,0,.40) 62%,
            rgba(0,0,0,.12) 78%,
            transparent 94%
          ) !important;
        }
        /*
         * 文字投影：遮罩之外的第二道保险。
         *
         * 有些剧照是纯白棚拍（比如《谷雨》），光把遮罩压到 .78
         * 仍然压不住白底上的白字；再压下去画面就全黑了，
         * 失去放海报的意义。投影只加在字上、不牺牲画面，是最划算的一手。
         */
        .hero-kicker, .hero-body h2, .hero-body h1, .hero-meta,
        .poster-hero .hero-info h1, .poster-hero .hero-meta {
          text-shadow: 0 1px 3px rgba(0,0,0,.72), 0 2px 10px rgba(0,0,0,.55);
        }
        /*
         * 层级：文字在遮罩之上。
         *
         * ## 只给 z-index，绝不碰 position（踩过坑）
         *
         * 设计稿里 `.hero-body` 是 `position:absolute; bottom:0` ——
         * 文字贴着画面底部。早先为了「把文字提到遮罩之上」顺手写了
         * `position: relative`，直接把 absolute 覆盖掉：
         * 文字块从底部弹回顶部，正好压在剧照最亮的区域（《谷雨》那张
         * 白棚拍上几乎读不出来）。
         *
         * 定位元素本身就能参与 z-index 排序，不需要 position 也能提层级 ——
         * 只写 z-index 就够了。
         */
        .hero-body {
          z-index: 2;
        }
        .hero-badge {
          z-index: 3;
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

            /* ---------- 海报卡渲染（home / all-* / other） ----------
             *
             * 设计稿的卡片是写死的。这里用真实数据重建，**复用同样的 class**
             * （.gcard/.poster/.badge/.t/.s），所以样式一点没变。
             *
             * 三种去处：
             *   · 有 tmdbId → detail.html?work=<id>（详情页据此拉数据）
             *   · 「其他」视频 → 直接播（没有 TMDB 元信息）
             */
            function posterCard(w, cls){
              var a = document.createElement('a');
              a.className = (cls || 'gcard');
              a.href = 'detail.html?work=' + w.tmdbId;
              var p = document.createElement('div');
              p.className = 'poster';
              var img = AndroidBridge.imageUrl(w.posterPath || '', 'small');
              if (img) {
                p.style.backgroundImage = 'url("' + img + '")';
                p.style.backgroundSize = 'cover';
                p.style.backgroundPosition = 'center';
              } else {
                // 没海报时保留设计稿的渐变色块，不至于空白
                p.style.background = 'linear-gradient(160deg,#3A1A4A,#1A0B22)';
              }
              if (w.sourceCount > 1) {
                var b1 = document.createElement('span');
                b1.className = 'badge badge-accent';
                b1.textContent = w.sourceCount + '\u7248';
                p.appendChild(b1);
              }
              if (w.voteAverage > 0) {
                var b2 = document.createElement('span');
                b2.className = 'badge badge-score';
                b2.textContent = w.voteAverage.toFixed(1);
                p.appendChild(b2);
              }
              a.appendChild(p);

              var t = document.createElement('div');
              t.className = 't';
              t.textContent = w.title;
              a.appendChild(t);

              var s = document.createElement('div');
              s.className = 's';
              var bits = [];
              if (w.year) bits.push(w.year);
              if (w.episodeCount > 0) bits.push(w.episodeCount + ' \u96c6');
              else if (w.isMovie) bits.push('\u7535\u5f71');
              s.textContent = bits.join(' \u00b7 ');
              a.appendChild(s);
              return a;
            }

            /*
             * 定位 .rail 轨道。
             *
             * 设计稿的结构是 `<section class="rail"><header>剧集 <span>14</span>
             * …</header><div class="rail-scroll"><a class="mini">…`。
             * 早期版本按 `.rail-head`/`h2` 找标题，对不上真实 DOM ——
             * 现在直接遍历 section.rail，用它的文本开头匹配。
             */
            function railByLabel(label){
              var rails = qa('section.rail');
              for (var i = 0; i < rails.length; i++) {
                var head = rails[i].querySelector('.rail-head, .rail-title, h2, header') || rails[i];
                var txt = (head.textContent || '').trim();
                if (txt.indexOf(label) === 0 || txt.indexOf(label) >= 0) return rails[i];
              }
              return null;
            }

            /*
             * 清空容器并显示空态。
             *
             * ## 为什么这个函数是必须的
             *
             * 设计稿里每页都塞了假卡片（为了在设计台里看得出效果）。
             * 如果真实数据为空时我们「跳过不处理」，那些假卡片就会
             * 原样留在屏幕上 —— 用户看到 12 部不存在的片子，点下去
             * 还没反应（href 被 cleanFakes 清了）。
             *
             * 所以规矩是：**拿到真实数据就必然覆盖，空也是真实的空**。
             * 宁可显示「还没有内容」，也不能显示别人的假内容。
             */
            function emptyState(host, text){
              if (!host) return;
              host.innerHTML = '';
              var e = document.createElement('div');
              e.className = 'empty-only';
              e.style.cssText = 'padding:32px 16px;text-align:center;color:var(--text-dim);font-size:13px;line-height:1.6;';
              e.textContent = text;
              host.appendChild(e);
            }

            function fillRailSection(section, works){
              if (!section) return;
              /*
               * 卡片容器。
               *
               * 设计稿结构：`section.rail > header + div.rail-scroll > a.mini*`。
               * 真实 DOM 里可能没有 .rail-scroll（直接挂在 section 下），
               * 所以先试容器，再退回 section 本身。
               */
              var box = section.querySelector('.rail-scroll, .scroll-x, .rail-body') || section;
              /*
               * 找第一个卡片，用它定位「卡片所在的那一层父节点」。
               *
               * 关键点：必须**清空那一层的所有卡片**再追加，
               * 否则真实数据会接在设计稿的假卡片后面（剧集变成 14 假 + 14 真）。
               * 早先版本只删了 parentNode === 自己的，漏掉了嵌套情况。
               */
              var firstCard = box.querySelector('a.mini, a.gcard, .mini, .gcard');
              if (!firstCard) {
                // 连模板卡片都没有：整个轨道就没得填
                if (!works || !works.length) return;
                return;
              }
              var parent = firstCard.parentNode;
              [].slice.call(parent.children).forEach(function(n){
                if (n.matches && n.matches('a.mini, a.gcard, .mini, .gcard, .empty-only')) {
                  parent.removeChild(n);
                }
              });
              /*
               * 真实数据为空 → 清掉假卡片、显示空态。
               *
               * 早先是 `if (!works.length) return`，结果假卡片原样留着 ——
               * 「其他」分类真实是 0 条，页面上却摆着 4 张不存在的片。
               */
              if (!works || !works.length) {
                emptyState(parent, '这个分类下还没有内容');
                var c0 = section.querySelector('.rail-head .n, .rail-title .n, header .n, .count');
                if (c0) c0.textContent = '0';
                return;
              }
              works.forEach(function(w){ parent.appendChild(posterCard(w, 'mini')); });
              /*
               * 顺带把轨道标题上的计数改对（设计稿写死「剧集 14」）。
               */
              var cnt = section.querySelector('.rail-head .n, .rail-title .n, header .n, .count');
              if (cnt) cnt.textContent = works.length;
            }

            var isHome = /home\.html/.test(location.pathname);
            if (isHome) {
              try {
                var c2 = JSON.parse(AndroidBridge.catalog());
                if (c2 && c2.ok) {
                  fillRailSection(railByLabel('\u5267\u96c6'), c2.tvShows);
                  fillRailSection(railByLabel('\u7535\u5f71'), c2.movies);
                  fillRailSection(railByLabel('\u7efc\u827a'), c2.variety);
                  fillRailSection(railByLabel('\u5176\u4ed6'), c2.others);
                }
              } catch (e) {}

              /*
               * hero 主视觉「继续观看」。
               *
               * 设计稿里这块写死了《伟大的长征》第 14 集。真实数据由
               * 原生 `hero()` 算：挑有播放进度且没看完的那一集，
               * 一部都没看过时退回第一部剧集。
               */
              try {
                var h = JSON.parse(AndroidBridge.hero());
                if (h && h.ok) {
                  var hero = q('.hero');
                  if (hero) {
                    // 背景大图
                    var bgUrl = AndroidBridge.imageUrl(h.backdropPath || '', 'backdrop');
                    if (bgUrl) {
                      var img = q('.hero-img', hero);
                      if (img) {
                        img.style.backgroundImage = 'url("' + bgUrl + '")';
                        img.style.backgroundSize = 'cover';
                        img.style.backgroundPosition = 'center';
                      }
                    }
                    /*
                     * 标题选择器要覆盖设计稿的真实结构。
                     *
                     * 设计稿里是 `<div class="hero-body"><div class="hero-kicker">…</div>
                     * <h2>伟大的长征</h2><div class="hero-meta">…` ——
                     * 标题是**裸 h2，没有 class**。早先只找 `.hero-title, h1`，
                     * 匹配不到，于是 hero 图换成了《谷雨》，标题还留着
                     * 《伟大的长征》—— 同屏两个片名，最刺眼的那种不一致。
                     */
                    var titleEl = hero.querySelector('.hero-title, .hero-body h2, .hero-body h1, h2, h1');
                    if (titleEl) titleEl.textContent = h.title;
                    var kicker = q('.hero-kicker', hero);
                    if (kicker) {
                      kicker.textContent = h.hasProgress
                        ? ('\u4e0a\u6b21\u770b\u5230 ' + Math.round(h.positionMs / 60000) + ' \u5206\u949f\u524d')
                        : '\u8fd8\u6ca1\u5f00\u59cb\u770b';
                    }
                    // meta 行：2026 · 全 30 集 · 看到 E20 · 还剩 10 集
                    var meta = hero.querySelector('.hero-meta');
                    if (meta) {
                      var bits = [];
                      if (h.year) bits.push(String(h.year));
                      if (h.episodeCount > 0) bits.push('\u5168 ' + h.episodeCount + ' \u96c6');
                      if (h.hasProgress && h.resumeEpisode > 0) {
                        bits.push('\u770b\u5230 E' + h.resumeEpisode);
                        if (h.episodeCount > h.resumeEpisode) {
                          bits.push('\u8fd8\u5269 ' + (h.episodeCount - h.resumeEpisode) + ' \u96c6');
                        }
                      }
                      meta.textContent = bits.join(' \u00b7 ');
                    }
                    // 角标「第 N 集 / 总数」
                    var badge = q('.hero-badge', hero);
                    if (badge && h.resumeEpisode > 0 && h.episodeCount > 0) {
                      badge.textContent = '\u7b2c ' + h.resumeEpisode + ' \u96c6 / ' + h.episodeCount;
                    }
                    // 进度条
                    if (h.durationMs > 0 && h.positionMs > 0) {
                      var fill = q('.hero-progress i, .progress-line i', hero);
                      if (fill) {
                        fill.style.width = Math.min(100, h.positionMs / h.durationMs * 100) + '%';
                      }
                    }
                    // 播放按钮接到真实作品
                    var cta = q('.hero-cta', hero);
                    if (cta) {
                      cta.href = 'detail.html?work=' + h.tmdbId;
                    }
                  }
                }
              } catch (e) {}
            }

            /* ---------- 「全部」网格页（all-tv / all-movie / all-variety） ---------- */
            var isAll = /all-(tv|movie|variety)\.html/.test(location.pathname);
            if (isAll) {
              try {
                var c3 = JSON.parse(AndroidBridge.catalog());
                var pick = null;
                if (c3 && c3.ok) {
                  pick = /all-tv/.test(location.pathname) ? c3.tvShows
                       : /all-movie/.test(location.pathname) ? c3.movies
                       : c3.variety;
                }
                var grid = q('.grid');
                if (grid) {
                  if (pick && pick.length) {
                    grid.innerHTML = '';
                    pick.forEach(function(w){ grid.appendChild(posterCard(w, 'gcard')); });
                  } else {
                    // 真实数据为空 → 清掉设计稿假卡片，显示空态
                    emptyState(grid, '这个分类下还没有内容\n去「网盘」里刮削一次试试');
                  }
                }
              } catch (e) {}
            }

            /* ---------- 「其他」分页 ---------- */
            if (/other\.html/.test(location.pathname)) {
              try {
                var c4 = JSON.parse(AndroidBridge.others());
                var g2 = q('.grid');
                if (g2) {
                  if (c4 && c4.ok && c4.items && c4.items.length) {
                    g2.innerHTML = '';
                    c4.items.forEach(function(w){ g2.appendChild(posterCard(w, 'gcard')); });
                  } else {
                    /*
                     * 真实数据为空 → 必须清掉设计稿的 12 张假卡片。
                     * 之前是「空就跳过」，于是 12 部不存在的片子留在页面上。
                     */
                    emptyState(g2, '还没有非影视视频\n媒体库扫到的其他视频会出现在这里');
                  }
                }
              } catch (e) {}
            }

            /* ---------- 目录浏览（drive-files.html） ----------
             *
             * ## 为什么用回调而不是同步返回
             *
             * 列目录要打网盘 API（挂起 + 网络往返）。桥方法同步，
             * 在里面阻塞会把 JS 线程钉死。所以原生跑完协程后
             * 调 `window.__onDir(json)`。
             *
             * ## 渲染策略
             *
             * 保留设计稿的 `.grp`（分组标题）和整体骨架，只重建
             * 文件夹/视频条目 —— 类的名字、结构完全照设计稿，
             * 样式一点都不动。
             */
            window.__onDir = function(json){
              var data;
              try { data = JSON.parse(json); } catch (e) { return; }
              if (!data || !data.ok) return;

              /*
               * ============ 面包屑（真实路径） ============
               *
               * 设计稿把面包屑写死成「我的网盘 › 影视 › 伟大的长征 › 4K HDR」，
               * 并默认勾上 `#qv-show` 那档 —— 于是真机上一进根目录，
               * 顶上就显示这部用户根本没有的片子当「当前目录」。
               *
               * 这里直接按真实 crumbs 重建，并切到 root 档
               * （root 档会按设计稿规则隐藏面包屑容器，副标题另写）。
               */
              try {
                var cr = JSON.parse(AndroidBridge.crumbs());
                var rootRadio = document.getElementById('qv-root');
                if (rootRadio) rootRadio.checked = true;
                var otherRadios = ['qv-movies', 'qv-show', 'qv-sub'];
                otherRadios.forEach(function(id){
                  var r = document.getElementById(id);
                  if (r) r.checked = false;
                });

                var cLine = q('.crumbs-line');
                var cWrap = q('.crumbs');
                var items = (cr && cr.ok && cr.items) ? cr.items : [];
                if (cLine) {
                  cLine.innerHTML = '';
                  if (items.length > 1) {
                    /*
                     * 有层级 → 显示「我的网盘 › 影视 › 当前目录」。
                     * 第一项（根）永远显示；最后一项是当前目录，不可点。
                     */
                    items.forEach(function(it, idx){
                      if (idx > 0) {
                        var sep = document.createElement('span');
                        sep.className = 'sep';
                        sep.textContent = '\u203a';
                        cLine.appendChild(sep);
                      }
                      var span = document.createElement('span');
                      if (idx === items.length - 1) {
                        span.className = 'cur';
                        span.textContent = it.name;
                      } else {
                        span.textContent = it.name;
                      }
                      cLine.appendChild(span);
                    });
                  }
                }
                /*
                 * 当前目录名（副标题区）。
                 * 设计稿写死「伟大的长征」，换成真实当前目录名。
                 */
                var curName = items.length ? items[items.length - 1].name : '\u6211\u7684\u7f51\u76d8';
                var subName = q('.src-sub');
                if (subName) {
                  /*
                   * `.src-sub` 里有「夸克网盘 · 零一」这样的源标识，
                   * 结构是「源 · 昵称」。只替换掉那段假目录名，保留源标识。
                   */
                  var acc2 = null;
                  try { acc2 = JSON.parse(AndroidBridge.account()); } catch (e2) {}
                  var label = (acc2 && acc2.ok && acc2.nickname
                    ? '\u5938\u514b\u7f51\u76d8 \u00b7 ' + acc2.nickname
                    : '\u5938\u514b\u7f51\u76d8');
                  subName.textContent = label;
                }
              } catch (e) {}

              var host = q('[data-dir-host]') || q('.dir-content') || q('.scroll');
              if (!host) return;

              // 清掉设计稿的骨架内容
              host.innerHTML = '';

              var dirs = data.entries.filter(function(e){ return e.isDir; });
              var files = data.entries.filter(function(e){ return !e.isDir; });

              function fmtSize(b){
                if (!b || b <= 0) return '';
                var gb = b / 1073741824;
                if (gb >= 1) return gb.toFixed(gb >= 10 ? 1 : 2) + ' GB';
                return (b / 1048576).toFixed(0) + ' MB';
              }

              if (dirs.length) {
                var g = document.createElement('div');
                g.className = 'grp';
                g.innerHTML = '\u6587\u4ef6\u5939 <span class="n">' + dirs.length + '</span>';
                host.appendChild(g);

                dirs.forEach(function(e){
                  var a = document.createElement('a');
                  a.className = 'folder';
                  a.href = 'drive-files.html?fid=' + encodeURIComponent(e.fid);
                  a.innerHTML =
                    '<div class="ico"><svg width="19" height="19" viewBox="0 0 24 24" fill="none" ' +
                    'stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
                    '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>' +
                    '</svg></div>' +
                    '<div class="body"><div class="name"></div><div class="meta"></div></div>' +
                    '<svg class="arrow" width="17" height="17" viewBox="0 0 24 24" fill="none" ' +
                    'stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round">' +
                    '<path d="m9 6 6 6-6 6"/></svg>';
                  q('.name', a).textContent = e.name;
                  q('.meta', a).textContent = '\u76ee\u5f55';
                  host.appendChild(a);
                });
              }

              if (files.length) {
                var g2 = document.createElement('div');
                g2.className = 'grp';
                g2.innerHTML = '\u6587\u4ef6 <span class="n">' + files.length + '</span>';
                host.appendChild(g2);

                files.forEach(function(e){
                  var a = document.createElement('a');
                  a.className = 'vid';
                  /*
                   * 播放入口：交给原生 LibVLC。
                   * 不用 href="#play" —— 那是设计稿的假链接。
                   */
                  a.href = 'javascript:void(0)';
                  a.addEventListener('click', function(ev){
                    ev.preventDefault();
                    try { AndroidBridge.play(e.fid, e.name); } catch (err) {}
                  });
                  a.innerHTML =
                    '<div class="thumb"><div class="play"><i></i></div></div>' +
                    '<div class="body"><div class="name"></div><div class="meta"></div></div>';
                  q('.name', a).textContent = e.name;
                  q('.meta', a).textContent = fmtSize(e.size);
                  host.appendChild(a);
                });
              }
            };

            /*
             * 目录页启动时拉根目录。
             *
             * fid 从 URL 取（`?fid=xxx`），没有就是根 "0"。
             * sourceId 从 `?src=` 取，默认夸克。
             */
            if (/drive-files\.html/.test(location.pathname)) {
              var params = new URLSearchParams(location.search);
              var fid = params.get('fid') || '0';
              var src = params.get('src') || 'quark';
              try { AndroidBridge.listDir(fid, src); } catch (e) {}
            }

            /* ================= 作品详情（detail.html） =================
             *
             * 从 URL 的 `?work=<tmdbId>` 取作品，渲染真实标题/简介/海报/季集。
             * 没带参数（比如直接点设计稿的静态链接进来）时不做任何事，
             * 保留设计稿的样子 —— 那种情况是设计预览。
             */
            if (/detail\.html/.test(location.pathname)) {
              var dp = new URLSearchParams(location.search);
              var wid = dp.get('work');
              if (wid) {
                try {
                  var d = JSON.parse(AndroidBridge.workDetail(parseInt(wid, 10)));
                  if (d && d.ok && d.work) {
                    var w = d.work;

                    // 背景大图
                    var bd = AndroidBridge.imageUrl(w.backdropPath || w.posterPath || '', 'backdrop');
                    if (bd) {
                      var heroImg = q('.backdrop-img, .hero-img, .poster-hero');
                      if (heroImg) {
                        heroImg.style.backgroundImage = 'url("' + bd + '")';
                        heroImg.style.backgroundSize = 'cover';
                        heroImg.style.backgroundPosition = 'center';
                      }
                    }

                    // 标题 / 原名 / 年份 / 评分
                    var hTitle = q('.hero-info h1, .title-main, h1');
                    if (hTitle) hTitle.textContent = w.title;

                    var orig = q('.title-orig, .original-title');
                    if (orig) orig.textContent = w.originalTitle || '';

                    var yr = q('.title-year, .year');
                    if (yr && w.year) yr.textContent = String(w.year);

                    var score = q('.rate .num, .vote, .score');
                    if (score && w.voteAverage > 0) {
                      score.textContent = w.voteAverage.toFixed(1);
                    }

                    // meta 行（类型 · 集数 · 来源数）
                    var dMeta = q('.hero-meta, .meta-line');
                    if (dMeta) {
                      var mbits = [];
                      if (w.isMovie) mbits.push('\u7535\u5f71');
                      else if (w.isTv) mbits.push('\u5267\u96c6');
                      if (w.episodeCount > 0) mbits.push('\u5168 ' + w.episodeCount + ' \u96c6');
                      if (w.sourceCount > 0) mbits.push(w.sourceCount + ' \u4e2a\u6765\u6e90');
                      dMeta.textContent = mbits.join(' \u00b7 ');
                    }

                    // 简介
                    var syn = q('.synopsis, .overview, .intro');
                    if (syn && w.overview) syn.textContent = w.overview;

                    /*
                     * 播放入口：接真实的「播第一集」。
                     *
                     * 详情页的主按钮在设计稿里是 `#play`。这里换成
                     * 调原生 —— 取该作品第一个源的第一个文件。
                     * 真正的「选集播放」等选集列表接完再做。
                     */
                    var playBtn = q('.btn-play, .hero-cta');
                    if (playBtn) {
                      playBtn.href = 'javascript:void(0)';
                      playBtn.addEventListener('click', function(ev){
                        ev.preventDefault();
                        try {
                          var first = w.sources && w.sources[0];
                          if (first && first.dirFid) {
                            AndroidBridge.play(first.dirFid, w.title);
                          }
                        } catch (err) {}
                      });
                    }

                    /*
                     * ============ 选集列表（真实季集） ============
                     *
                     * ## 为什么这段是必须的
                     *
                     * 设计稿详情页的选集区是**写死的假集数**
                     * （「第 1 期 · 选人环节 上」「42 分钟」）。真实作品
                     * 可能有 124 集 —— 不重渲染的话，用户看到的永远是
                     * 设计稿那几条，点进去还是假锚点。
                     *
                     * ## 状态要对上
                     *
                     * detail.html 有三态：tv / movie / variety，
                     * 靠 `<html data-state>` + CSS 决定显示哪一套列表。
                     * 不设状态就会停在设计稿的默认值（tv），
                     * 于是综艺作品看到的是剧集那套假数据。
                     */
                    document.documentElement.setAttribute(
                      'data-state',
                      w.isMovie ? 'movie' : (w.isVariety ? 'variety' : 'tv')
                    );

                    /*
                     * ============ 演职员（真实 TMDB credits） ============
                     *
                     * ## 数据是真的，别再当成假数据删
                     *
                     * `Meta.cast` 来自 TMDB `append_to_response=credits`
                     * （见 TmdbClient.parseCast），已落盘在绑定缓存里。
                     * 结构：id / name / character / avatarUrl。
                     *
                     * 设计稿那个「演职员 26」是写死的数字，真实人数以
                     * cast 数组长度为准；一个都没有时才隐藏整块。
                     */
                    var cast = w.cast || [];
                    /*
                     * 设计稿的真实结构（别猜，抄它）：
                     *
                     *   <div class="sec"><h2>演职员</h2><span class="n">26</span></div>
                     *   <div class="cast"><div class="p">…</div>…</div>
                     *
                     * 标题块和列表是**兄弟节点**，`.cast` 不在 `.sec` 里面。
                     * 早先我在 `.sec` 内部找 `.cast`，永远找不到，
                     * 于是设计稿那 5 个假演员（黄旼炫 / 李宗贤…）一直留在页面上。
                     */
                    var castHead = null;
                    var secs = qa('.sec');
                    for (var si2 = 0; si2 < secs.length; si2++) {
                      var hh = secs[si2].querySelector('h2');
                      if (hh && (hh.textContent || '').indexOf('\u6f14\u804c\u5458') >= 0) {
                        castHead = secs[si2];
                        break;
                      }
                    }
                    var castList = q('.cast');

                    if (castHead) {
                      if (!cast.length) {
                        /*
                         * 真的没有演职员数据（老缓存 / TMDB 没返回）。
                         * 标题块和列表一起隐藏，不留「演职员 26」这种假数字。
                         */
                        castHead.style.display = 'none';
                        if (castList) castList.style.display = 'none';
                      } else {
                        castHead.style.display = '';
                        var cCount = castHead.querySelector('.n');
                        if (cCount) cCount.textContent = String(cast.length);

                        if (castList) {
                          castList.style.display = '';
                          castList.innerHTML = '';
                          cast.forEach(function(p){
                            var a = document.createElement('a');
                            a.className = 'p';
                            a.href = 'javascript:void(0)';
                            a.innerHTML =
                              '<div class="face"><i></i></div>' +
                              '<div class="nm"></div>' +
                              '<div class="ch"></div>';
                            var face = q('.face i', a);
                            if (p.avatarUrl) {
                              face.style.backgroundImage = 'url("' + p.avatarUrl + '")';
                              face.style.backgroundSize = 'cover';
                              face.style.backgroundPosition = 'center';
                            } else if (face) {
                              // 没头像 → 名字首字，不留一个空渐变圆
                              face.textContent = (p.name || '?').charAt(0);
                              face.style.cssText = 'display:flex;align-items:center;' +
                                'justify-content:center;font-size:20px;color:var(--text-dim);';
                            }
                            q('.nm', a).textContent = p.name || '';
                            /* 设计稿的角色带「饰 」前缀，保持一致 */
                            q('.ch', a).textContent = p.character ? '\u9970 ' + p.character : '';
                            castList.appendChild(a);
                          });
                        }
                      }
                    }

                    var providers = d.providers || [];
                    if (providers.length) {
                      // 取第一个源的第一季做默认展示
                      var sg = providers[0];
                      var eps = [];
                      (sg.seasons || []).forEach(function(se){
                        (se.episodes || []).forEach(function(ep){ eps.push(ep); });
                      });
                      eps.sort(function(a,b){ return a.episode - b.episode; });

                      var stateCls = w.isMovie ? 'movie' : (w.isVariety ? 'variety' : 'tv');
                      var list = q('.ep-list.' + stateCls + '-only') || q('.ep-list');

                      if (list) {
                        list.innerHTML = '';
                        if (!eps.length) {
                          emptyState(list, '这个来源下还没识别出集数');
                        } else {
                          eps.forEach(function(ep){
                            var a = document.createElement('a');
                            a.className = 'ep-row';
                            a.href = 'javascript:void(0)';
                            var qi = '';
                            if (ep.variants && ep.variants.length) {
                              var v0 = ep.variants[0];
                              qi = v0.isArchive ? '云解压' : '';
                              if (v0.quality) qi = (qi ? qi + ' · ' : '') + v0.quality;
                            }
                            a.innerHTML =
                              '<div class="still"><span class="badge-num"></span></div>' +
                              '<div class="body"><div class="t"></div>' +
                              '<div class="s"><span class="q"></span></div></div>';
                            q('.badge-num', a).textContent = String(ep.episode);
                            /*
                             * 标题回退。
                             *
                             * 转义层级注意：这段 JS 在 Kotlin 三引号字符串里，
                             * Unicode 转义要写**单反斜杠**（U+7B2C / U+96C6），
                             * 写成双反斜杠会变成字面量 `\u7b2c`，界面上直接
                             * 显示成这串字符。
                             */
                            q('.t', a).textContent =
                              ep.title && ep.title.length ? ep.title : ('\u7b2c ' + ep.episode + ' \u96c6');
                            var qEl = q('.q', a);
                            if (qEl) qEl.textContent = qi;

                            /*
                             * 点集数 → 直接播这一集。
                             * fid 来自该集第一个变体（真实文件 id）。
                             */
                            a.addEventListener('click', function(ev){
                              ev.preventDefault();
                              var v = ep.variants && ep.variants[0];
                              if (v && v.fileFid) {
                                try { AndroidBridge.play(v.fileFid, w.title + ' E' + ep.episode); }
                                catch (err) {}
                              }
                            });
                            list.appendChild(a);
                          });
                        }
                      }

                      // 集数标题上的计数：用**真实文件数**，不是 TMDB 集名数
                      var cntEl = q('.section-eps .n, .ep-count');
                      if (cntEl) cntEl.textContent = String(eps.length);

                      /*
                       * ============ 拉真实集名 + 单集剧照 ============
                       *
                       * ## 为什么这里要再拉一次
                       *
                       * `EpisodeGroup.title` / `stillPath` 在绑定表里是空的 ——
                       * 落盘时故意不存（几百集 × 标题会让绑定文件涨到几 MB），
                       * 设计上就是「详情页打开时按季异步补」。
                       *
                       * 所以上面渲染出来的是「第 N 集」+ 无剧照，**不是数据没有**。
                       * 这里按真实季号去补，拿回来重绘一遍。
                       *
                       * 记下当前季号，回调里对得上才重绘（防止切作品时串数据）。
                       */
                      window.__curTmdbId__ = w.tmdbId;
                      var seasonNo = (sg.seasons && sg.seasons[0] && sg.seasons[0].season != null)
                        ? sg.seasons[0].season : 1;
                      window.__curSeason__ = seasonNo;
                      try { AndroidBridge.loadSeason(w.tmdbId, seasonNo); } catch (e3) {}
                    }
                  }
                } catch (e) {}
              }
            }

            /* ================= 搜索首页「最近在看」（index.html） =================
             *
             * 设计稿写死《伟大的长征》第 14 集。这里换成 hero() 算出来的那一集
             * —— 和媒体库 hero 用同一份数据，两处不会打架。
             * 没有任何观看记录时整块隐藏（不显示一部用户没看过的片）。
             */
            if (/index\.html/.test(location.pathname)) {
              try {
                var ri = JSON.parse(AndroidBridge.hero());
                var resume = q('.resume');
                if (resume) {
                  if (ri && ri.ok && ri.hasProgress) {
                    var tn = q('.n', resume);
                    if (tn) tn.textContent = ri.title;
                    var tp = q('.p', resume);
                    if (tp) {
                      var leftMin = ri.durationMs > 0
                        ? Math.max(0, Math.round((ri.durationMs - ri.positionMs) / 60000))
                        : 0;
                      tp.textContent = '\u7b2c ' + ri.resumeEpisode + ' \u96c6' +
                        (leftMin > 0 ? ' \u00b7 \u8fd8\u5269 ' + leftMin + ' \u5206\u949f' : '');
                    }
                    resume.href = 'detail.html?work=' + ri.tmdbId;
                    // 缩略图
                    var rthumb = q('.thumb', resume);
                    var rurl = AndroidBridge.imageUrl(ri.backdropPath || '', 'small');
                    if (rthumb && rurl) {
                      rthumb.style.backgroundImage = 'url("' + rurl + '")';
                      rthumb.style.backgroundSize = 'cover';
                      rthumb.style.backgroundPosition = 'center';
                    }
                  } else {
                    /*
                     * 没看过任何东西 → 整块撤掉。
                     *
                     * 留着它只会显示一部用户没看过的片子，
                     * 点进去还得再找一遍 —— 不如不显示。
                     */
                    resume.parentNode && resume.parentNode.removeChild(resume);
                  }
                }
              } catch (e) {}
            }

            /* ================= 搜索结果（search.html） =================
             *
             * 用户在搜索框回车 → `AndroidBridge.search(词)` → 原生跑真实搜索
             * → 回调 `window.__onSearch(json)` 渲染。
             *
             * 设计稿的 `.hit` 是分享结果卡片（标题 + 文件数 + 大小）。
             * 真实的 SearchHit 只有标题和分享链接 —— 文件数/大小要打开
             * 分享才知道，所以那两段按需隐藏，不编假数字。
             */
            window.__onSearch = function(json){
              var d;
              try { d = JSON.parse(json); } catch (e) { return; }
              if (!d) return;

              var host = q('.results-only .scroll, .results-only');
              if (!host) return;

              // 清掉设计稿的假结果
              [].slice.call(host.querySelectorAll('.hit, .blk, .group-label')).forEach(function(n){
                n.parentNode && n.parentNode.removeChild(n);
              });

              if (!d.ok) {
                var errBox = document.createElement('div');
                errBox.className = 'empty-only';
                errBox.textContent = '\u641c\u7d22\u51fa\u9519\uff1a' + (d.error || '\u672a\u77e5');
                host.appendChild(errBox);
                return;
              }

              if (!d.hits || !d.hits.length) {
                var empty = document.createElement('div');
                empty.className = 'empty-only';
                empty.textContent = '\u6ca1\u627e\u5230\u300c' + d.keyword + '\u300d\u7684\u8d44\u6e90';
                host.appendChild(empty);
                return;
              }

              var label = document.createElement('div');
              label.className = 'group-label';
              label.textContent = '\u627e\u5230 ' + d.count + ' \u4e2a\u7ed3\u679c';
              host.appendChild(label);

              d.hits.forEach(function(h){
                var a = document.createElement('a');
                a.className = 'hit';
                a.href = 'javascript:void(0)';
                a.dataset.kind = 'share';
                a.innerHTML =
                  '<div class="thumb ico">' +
                  '<svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
                  'stroke-width="2" stroke-linecap="round" stroke-linejoin="round">' +
                  '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>' +
                  '</svg></div>' +
                  '<div class="body"><div class="name"></div><div class="sub"></div></div>';
                q('.name', a).textContent = h.title;
                var sub = q('.sub', a);
                if (sub) {
                  /*
                   * 副信息只放真实已知的：是不是精选。
                   * 不编「62 个文件 · 218 GB」—— 那是打开分享才有的事实。
                   */
                  sub.textContent = h.curated ? '\u7cbe\u9009\u8d44\u6e90' : '';
                }
                /*
                 * 点结果 → 打开分享的目录列表（交给原生解析 shareUrl）。
                 * 这里先用 drive-files 页，分享解析等桥接补 `openShare`。
                 */
                a.addEventListener('click', function(ev){
                  ev.preventDefault();
                  try { AndroidBridge.navigate('drive-files.html?share=' + encodeURIComponent(h.shareUrl)); }
                  catch (err) {}
                });
                host.appendChild(a);
              });

              // 切到「有结果」状态
              document.documentElement.setAttribute('data-state', 'results');
            };

            /* ================= 搜索页初始态清洗 =================
             *
             * 设计稿 search.html 预置了 8 条假结果（「全 60 集」「62 个文件 ·
             * 218 GB」），为的是在设计台里看得出效果。但真机上用户一进搜索页
             * 还没搜，看到的就是这批别人的片 —— 必须清掉。
             *
             * 只在「没有真实结果」时清：真的搜过之后 __onSearch 会重写整块。
             * 用户历史词（hist-chip）保留 —— 那是他自己的。
             */
            if (/search\.html/.test(location.pathname)) {
              (function cleanSearchFakes(){
                var host = q('.results-only .scroll, .results-only');
                if (!host) return;
                /*
                 * 有没有 page 带着 ?state=results 来？
                 * 带了说明是从搜索结果跳回来的，但静态 HTML 里那些
                 * 结果仍然是假的（真实结果在跳转后丢了）——
                 * 所以照样清，让用户重新搜。
                 */
                var fakes = [].slice.call(host.querySelectorAll('.hit'));
                if (fakes.length) {
                  fakes.forEach(function(n){ n.parentNode && n.parentNode.removeChild(n); });
                  var gl = host.querySelector('.group-label');
                  if (gl) gl.parentNode.removeChild(gl);
                  /*
                   * 清完之后如果页面还处在 results 态，会显示一片空白 ——
                   * 切成空态，提示用户输入关键词。
                   */
                  if (document.documentElement.getAttribute('data-state') === 'results') {
                    document.documentElement.setAttribute('data-state', 'default');
                  }
                }
              })();
            }

            /* ================= 设置页（settings.html） =================
             *
             * 设计稿这几行全是占位：版本 1.8.0、缓存 128MB/1.0GB、
             * TMDB「已配置」、AI「已配置 · 上次测试通过」、云解压「已关闭」。
             * 全部换成真值 —— 每项都有真实存储，见 WebData.settings()。
             */
            if (/settings\.html/.test(location.pathname)) {
              try {
                var st = JSON.parse(AndroidBridge.settings());
                if (st && st.ok) {

                  /* ---- 版本号 ---- */
                  var ver = q('.ver');
                  if (ver && st.version) {
                    /*
                     * `.ver` 是「版本号<br>说明」两段。
                     *
                     * 不能直接 textContent = … —— 那会把 `<br>` 一起吃掉，
                     * 两行挤成一行。这里重建：保留原来的说明文字，
                     * 换掉版本号那一段。
                     */
                    var note = '';
                    var pieces = (ver.innerHTML || '').split(/<br\s*\/?>/i);
                    if (pieces.length > 1) {
                      note = pieces.slice(1).join(' ');
                    }
                    ver.innerHTML = 'SoPlayer ' + st.version +
                      (note ? '<br>' + note : '');
                  }

                  /* ---- 播放缓存 ---- */
                  var cu = q('.cache-used');
                  var ce = q('.cache-empty');
                  var cached = st.cache && st.cache.usedBytes > 0;
                  if (cu) {
                    cu.textContent = cached
                      ? ('\u5df2\u7528 ' + st.cache.usedText + ' \u00b7 \u4e0a\u9650 ' + st.cache.capacityText)
                      : '';
                    cu.style.display = cached ? '' : 'none';
                  }
                  if (ce) {
                    ce.style.display = cached ? 'none' : '';
                    if (!cached) ce.textContent = '\u770b\u8fc7\u7684\u7247\u6bb5\u4f1a\u7f13\u5b58\u5230\u672c\u5730\uff0c\u91cd\u770b\u79d2\u5f00';
                  }
                  // 没有缓存时「清空」按钮禁用
                  var clrBtn = q('label[for="cache-clr"]');
                  if (clrBtn && !cached) {
                    clrBtn.style.opacity = '.4';
                    clrBtn.style.pointerEvents = 'none';
                  }

                  /* ---- TMDB 凭证 ---- */
                  var tmdbSum = q('.fold:has(#fd-tmdb) .sum-s') || qa('.sum-s')[0];
                  if (tmdbSum) {
                    if (st.tmdb && st.tmdb.configured) {
                      /*
                       * kindLabel 本身就带括号（「API 密钥（v3）」），
                       * 外面**不要再套一层**，否则变成「已配置（API 密钥（v3））」。
                       */
                      tmdbSum.innerHTML = '<span class="ok-txt">\u5df2\u914d\u7f6e</span> \u00b7 ' +
                        (st.tmdb.kindLabel || '');
                    } else {
                      tmdbSum.innerHTML = '<span class="warn-txt">\u672a\u914d\u7f6e</span> \u00b7 \u586b\u4e0a API key \u624d\u80fd\u8bc6\u522b\u5f71\u7247';
                    }
                  }

                  /* ---- AI 功能 ---- */
                  var folds = qa('.fold');
                  var aiSum = null;
                  for (var fi = 0; fi < folds.length; fi++) {
                    if ((folds[fi].textContent || '').indexOf('AI \u529f\u80fd') >= 0) {
                      aiSum = folds[fi].querySelector('.sum-s');
                      break;
                    }
                  }
                  if (aiSum) {
                    if (st.ai && st.ai.ready) {
                      var tail;
                      if (st.ai.lastTestAt > 0) {
                        tail = st.ai.lastTestOk
                          ? '<span class="ok-txt">\u5df2\u914d\u7f6e \u00b7 \u4e0a\u6b21\u6d4b\u8bd5\u901a\u8fc7</span>'
                          : '<span class="warn-txt">\u5df2\u914d\u7f6e \u00b7 \u4e0a\u6b21\u6d4b\u8bd5\u5931\u8d25</span>';
                      } else {
                        tail = '<span class="ok-txt">\u5df2\u914d\u7f6e</span> \u00b7 \u5c1a\u672a\u6d4b\u8bd5';
                      }
                      aiSum.innerHTML = '\u63a5\u5165\u81ea\u5df1\u7684\u6a21\u578b API\uff0c\u8f85\u52a9\u522e\u524a\u4e0e\u5b57\u5e55\u751f\u6210 \u00b7 ' + tail;
                    } else {
                      aiSum.innerHTML = '\u63a5\u5165\u81ea\u5df1\u7684\u6a21\u578b API\uff0c\u8f85\u52a9\u522e\u524a\u4e0e\u5b57\u5e55\u751f\u6210 \u00b7 <span class="warn-txt">\u672a\u914d\u7f6e</span>';
                    }
                  }

                  /* ---- 云解压自动清理 ----
                   *
                   * 设计稿这行放了**两个并存的 span**：
                   *   .sum-clean-off  「已关闭 · 仅手动清理」
                   *   .sum-clean-on   「已开启 · 启动时按台账清理过期目录」
                   * 它们由 fold 的 :checked 状态互斥显示。
                   *
                   * ## 踩过的坑
                   *
                   * 我先按真实值显式设了两个 span 的 display ——
                   * 结果两个都被 CSS 的折叠规则压成 none，`.sum-s` 里
                   * 剩下的文本节点直接暴露，显示成一串重复的半截话。
                   *
                   * 正确做法：**别跟设计稿的状态机较劲**，直接把两个 span
                   * 都删掉，往 `.sum-s` 里写一段确定的文本。
                   */
                  var cOn = q('.sum-clean-on');
                  var cOff = q('.sum-clean-off');
                  if (cOn || cOff) {
                    var host2 = (cOn || cOff).parentElement;
                    var autoOn = !!(st.archive && st.archive.autoCleanOnStart);
                    var dName = (st.archive && st.archive.dirName) || '';
                    if (cOn) cOn.parentNode && cOn.parentNode.removeChild(cOn);
                    if (cOff) cOff.parentNode && cOff.parentNode.removeChild(cOff);
                    if (host2) {
                      host2.textContent = autoOn
                        ? ('\u5df2\u5f00\u542f \u00b7 \u542f\u52a8\u65f6\u6309\u53f0\u8d26\u6e05\u7406\u8fc7\u671f\u76ee\u5f55 /' + dName)
                        : ('\u5df2\u5173\u95ed \u00b7 \u4ec5\u624b\u52a8\u6e05\u7406 /' + dName);
                    }
                  }

                  /* ---- 开发者模式：按实际是否 debug 包显示 ---- */
                  var eState = q('.e-state');
                  if (eState) {
                    eState.textContent = st.debug ? '\u53ef\u7528' : '\u4ec5\u8c03\u8bd5\u7248';
                  }

                  /* ---- 缓存清空按钮接真实操作 ---- */
                  if (clrBtn && cached) {
                    clrBtn.addEventListener('click', function(ev){
                      ev.preventDefault();
                      try { AndroidBridge.clearCache(); } catch (err) {}
                      if (cu) cu.textContent = '\u5df2\u6e05\u7a7a';
                      if (ce) ce.style.display = '';
                      clrBtn.style.opacity = '.4';
                      clrBtn.style.pointerEvents = 'none';
                    });
                  }
                }
              } catch (e) {}
            }

            /* ================= 网盘页存储源（drive.html） =================
             *
             * 设计稿写死了 3 个源：夸克 / 家庭 NAS / 办公室共享。
             * 后两个是**不存在的**（IP、共享名都要么是假的要么没配）。
             * 真实源只有：夸克（内置，登录即有）+ 用户自己配的 WebDAV/SMB。
             *
             * 所以这段要做两件事：
             *   1. 删掉设计稿的两个假源
             *   2. 按真实配置重建外层源行，并更新「N 个已接入」计数
             */
            if (/drive\.html/.test(location.pathname)) {
              try {
                var acc0 = JSON.parse(AndroidBridge.account());
                var srcs = JSON.parse(AndroidBridge.sources());
                var list = q('.source-list');
                if (list) {
                  list.innerHTML = '';

                  /* 夸克是内置源：只要登录就该出现 */
                  if (acc0 && acc0.ok && acc0.loggedIn) {
                    var quarkRow = document.createElement('a');
                    quarkRow.className = 'source';
                    quarkRow.href = 'drive-files.html?fid=0&src=quark';
                    quarkRow.innerHTML =
                      '<div class="mark quark">\u5938</div>' +
                      '<div class="body"><div class="name">\u5938\u514b\u7f51\u76d8</div>' +
                      '<div class="addr"></div></div>' +
                      '<span class="state on"><span class="dot"></span>\u5df2\u8fde\u63a5</span>' +
                      '<svg class="chev" width="16" height="16" viewBox="0 0 24 24" fill="none" ' +
                      'stroke="currentColor" stroke-width="2.1" stroke-linecap="round" ' +
                      'stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>';
                    q('.addr', quarkRow).textContent =
                      (acc0.nickname || '\u5df2\u767b\u5f55') +
                      (acc0.memberType ? ' \u00b7 ' + acc0.memberType : '');
                    list.appendChild(quarkRow);
                  }

                  /* 用户自建源（WebDAV / SMB） */
                  var items = (srcs && srcs.ok && srcs.items) ? srcs.items : [];
                  items.forEach(function(s){
                    var a = document.createElement('a');
                    a.className = 'source';
                    /*
                     * 已启用的源直接进目录；未启用的跳连接页修复。
                     * 别让用户点一个连不上的源还以为能看。
                     */
                    a.href = s.enabled
                      ? ('drive-files.html?fid=&src=' + encodeURIComponent(s.id))
                      : ('connect.html?state=' + (s.kind === 'smb' ? 'smb' : 'webdav'));

                    var kindLabel = s.kind === 'smb' ? 'SMB' : 'WebDAV';
                    a.innerHTML =
                      '<div class="mark nas">' +
                      '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
                      'stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
                      '<rect x="2" y="3" width="20" height="6" rx="2"/>' +
                      '<rect x="2" y="15" width="20" height="6" rx="2"/>' +
                      '<path d="M6 6h.01M6 18h.01"/></svg></div>' +
                      '<div class="body"><div class="name"></div><div class="addr"></div></div>' +
                      '<span class="state ' + (s.enabled ? 'on' : 'off') + '">' +
                      '<span class="dot"></span>' + (s.enabled ? '\u5df2\u8fde\u63a5' : '\u672a\u542f\u7528') +
                      '</span>' +
                      '<svg class="chev" width="16" height="16" viewBox="0 0 24 24" fill="none" ' +
                      'stroke="currentColor" stroke-width="2.1" stroke-linecap="round" ' +
                      'stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>';

                    q('.name', a).textContent = s.displayName;
                    q('.addr', a).textContent = kindLabel +
                      (s.baseUrl ? ' \u00b7 ' + s.baseUrl.replace(/^https?:\/\//, '').replace(/\/$/, '') : '');
                    list.appendChild(a);
                  });

                  /* 「N 个已接入」：只数真正可用的 */
                  var heads = qa('.sec-head');
                  for (var hi = 0; hi < heads.length; hi++) {
                    if ((heads[hi].textContent || '').indexOf('\u5b58\u50a8\u6e90') >= 0) {
                      /*
                       * 计数写在 h2 后面那个裸 span 里（没有 class），
                       * 所以按「文本里带『个已接入』」定位，不靠类名。
                       */
                      var spans = heads[hi].querySelectorAll('span');
                      for (var si = 0; si < spans.length; si++) {
                        if ((spans[si].textContent || '').indexOf('\u5df2\u63a5\u5165') >= 0) {
                          var enabledCount = (acc0 && acc0.ok && acc0.loggedIn ? 1 : 0) +
                            items.filter(function(s){ return s.enabled; }).length;
                          spans[si].textContent = enabledCount + ' \u4e2a\u5df2\u63a5\u5165';
                          break;
                        }
                      }
                      break;
                    }
                  }

                  /* 一个源都没有（没登录且没配）→ 显示空态 */
                  if (!list.children.length) {
                    emptyState(list, '\u8fd8\u6ca1\u6709\u8fde\u63a5\u4efb\u4f55\u5b58\u50a8\u6e90\n\u5148\u8fde\u4e0a\u5938\u514b\u7f51\u76d8\u6216\u5bb6\u5ead NAS');
                  }
                }
              } catch (e) {}
            }

            /* ================= 开发者模式（dev.html） =================
             *
             * 设计稿这里是**编出来的一整套诊断数据**：
             * 「已索引条目 1,284 条（42 目录）」「缓存 3.4 MB」「2 分钟前」
             * 「48 部 · 264 集」「94.2%」「cursor #91840」「380 ms」
             * 「SoPlayer 1.8.0」「Android 15 · arm64-v8a」
             * 以及 6 条假日志。全部换成 RuntimeSnapshot + DevLog 的真值。
             *
             * 这是最容易骗人的一页 —— 它长得就像诊断工具，
             * 显示的却全是假的。诊断数据假 = 排查时被带偏方向。
             */
            if (/dev\.html/.test(location.pathname)) {
              try {
                var dv = JSON.parse(AndroidBridge.dev());
                if (dv && dv.ok && dv.snapshot) {
                  var sn = dv.snapshot;

                  function fmtBytes(b){
                    if (!b || b <= 0) return '0 B';
                    if (b >= 1048576) return (b / 1048576).toFixed(1) + ' MB';
                    if (b >= 1024) return (b / 1024).toFixed(0) + ' KB';
                    return b + ' B';
                  }

                  /*
                   * 每个 .kv-row 按「左侧标签」定位后改右侧值。
                   * 不按行号硬编码 —— 设计稿改动行序时不会错位。
                   */
                  function setKv(label, value){
                    var rows = qa('.kv-row');
                    for (var i = 0; i < rows.length; i++) {
                      var k = rows[i].querySelector('.kv-k');
                      if (k && (k.textContent || '').trim() === label) {
                        var v = rows[i].querySelector('.kv-v');
                        if (v) v.textContent = value;
                        return true;
                      }
                    }
                    return false;
                  }

                  /* --- 网盘索引 --- */
                  setKv('\u5df2\u7d22\u5f15\u6761\u76ee',
                    sn.indexNodes.toLocaleString() + ' \u6761\uff08' + sn.indexDirs + ' \u76ee\u5f55\uff09');
                  setKv('\u7f13\u5b58\u5927\u5c0f', fmtBytes(sn.indexBytes));
                  setKv('\u6700\u8fd1\u540c\u6b65', sn.lastSyncedLabel);

                  /* --- 识别结果 --- */
                  setKv('\u5df2\u5339\u914d\u5f71\u7247',
                    sn.seriesBindings + ' \u90e8 \u00b7 ' + sn.fileBindings + ' \u96c6');
                  /*
                   * 「待整理目录」和「海报缓存命中」没有对应真实指标 ——
                   * 直接删掉这两行，不保留编出来的数字。
                   */
                  var dropLabels = ['\u5f85\u6574\u7406\u76ee\u5f55', '\u6d77\u62a5\u7f13\u5b58\u547d\u4e2d'];
                  dropLabels.forEach(function(lb){
                    var rows = qa('.kv-row');
                    for (var i = 0; i < rows.length; i++) {
                      var k = rows[i].querySelector('.kv-k');
                      if (k && (k.textContent || '').trim() === lb) {
                        rows[i].parentNode.removeChild(rows[i]);
                        break;
                      }
                    }
                  });

                  /* --- 上次同步走哪条路 --- */
                  setKv('\u6267\u884c\u8def\u5f84', sn.lastSyncMode + (sn.lastSyncDetail ? ' \u00b7 ' + sn.lastSyncDetail : ''));
                  var heads3 = qa('.dev-card .c-head');
                  for (var ci = 0; ci < heads3.length; ci++) {
                    if ((heads3[ci].textContent || '').indexOf('\u4e0a\u6b21\u540c\u6b65') >= 0) {
                      var badge = heads3[ci].querySelector('.kv-v');
                      if (badge) badge.textContent = sn.lastSyncMode || '\u672a\u8fd0\u884c';
                    }
                  }
                  /* 「本次耗时」没有真实计时，删掉 */
                  var rows2 = qa('.kv-row');
                  for (var ri = 0; ri < rows2.length; ri++) {
                    var kk = rows2[ri].querySelector('.kv-k');
                    if (kk && (kk.textContent || '').trim() === '\u672c\u6b21\u8017\u65f6') {
                      rows2[ri].parentNode.removeChild(rows2[ri]);
                      break;
                    }
                  }

                  /* --- 设备 --- */
                  setKv('\u5e94\u7528\u7248\u672c', 'SoPlayer ' + (AndroidBridge.settings &&
                    (function(){ try { return JSON.parse(AndroidBridge.settings()).version; } catch(e){ return ''; } })() || ''));
                  /*
                   * 「系统环境」用真实 UA 拼，不再写死 Android 15 / arm64。
                   */
                  var ua = navigator.userAgent || '';
                  var andMatch = ua.match(/Android\s+([\d.]+)/);
                  var abi = /arm64|aarch64/i.test(ua) ? 'arm64-v8a' : (/arm/i.test(ua) ? 'armeabi-v7a' : '');
                  setKv('\u7cfb\u7edf\u73af\u5883',
                    (andMatch ? 'Android ' + andMatch[1] : '\u672a\u77e5\u7cfb\u7edf') +
                    (abi ? ' \u00b7 ' + abi : ''));

                  /* --- 日志：用真实 DevLog 渲染 --- */
                  var logBox = q('.log-lines');
                  if (logBox) {
                    logBox.innerHTML = '';
                    var logs = dv.logs || [];
                    if (!logs.length) {
                      emptyState(logBox, '\u6682\u65e0\u65e5\u5fd7\n\u5f00\u542f\u5f00\u53d1\u8005\u6a21\u5f0f\u540e\u624d\u4f1a\u8bb0\u5f55');
                    } else {
                      /*
                       * DevLog 的一行格式是：
                       *   `2026-11-25 05:02:11.123 I/QuarkSyncEngine: msg`
                       * 设计稿要的是三段：时间 / 级别 / 正文。
                       * 拆不开就整行显示，不硬凑。
                       */
                      logs.forEach(function(line){
                        var m = String(line).match(/^(\S+\s+[\d:.]+)\s+([IWEF])\/(.*)$/);
                        var d = document.createElement('div');
                        d.className = 'log-line';
                        if (m) {
                          var lvl = m[2] === 'I' ? 'INFO' : m[2] === 'W' ? 'WARN' : m[2] === 'E' ? 'ERR' : m[2];
                          var lvlCls = m[2] === 'W' ? 'lvl-w' : (m[2] === 'E' ? 'lvl-e' : 'lvl-i');
                          d.innerHTML = '<span class="t"></span><span class="' + lvlCls + '"></span><span></span>';
                          d.children[0].textContent = m[1];
                          d.children[1].textContent = lvl;
                          d.children[2].textContent = m[3];
                        } else {
                          d.textContent = String(line);
                        }
                        logBox.appendChild(d);
                      });
                    }
                  }

                  /* 状态卡右上角的「正常」按真实开关态 */
                  var okBadges = qa('.dev-card .c-head .kv-v.ok');
                  if (okBadges.length && okBadges[0]) {
                    okBadges[0].textContent = sn.devMode ? '\u8fd0\u884c\u4e2d' : '\u672a\u5f00\u542f';
                  }
                }
              } catch (e) {}
            }

            /* ================= 转存页（save.html） =================
             *
             * 设计稿整页写死：「伟大的长征 2026 全60集 4K 珍藏版」
             * 「128.5 GB · 来自夸克云搜索」「剧集 24 个文件夹」
             * 「电影 38 个文件」「纪录片」。
             *
             * 真机上转存任何东西都显示这部片子 —— 这就是最典型的
             * 「假数据让人以为功能坏了」。全部换成真实上下文。
             */
            if (/save\.html/.test(location.pathname)) {
              try {
                var sc = JSON.parse(AndroidBridge.saveContext());
                if (sc && sc.ok) {
                  if (!sc.hasPending) {
                    /*
                     * 没有待转存上下文（用户直接打开这页）：
                     * 清掉假文件卡，提示从搜索结果进入。
                     */
                    var card0 = q('.file-card, .file-head, .txt');
                    var wrap0 = card0 ? (card0.closest('.file-card') || card0.parentNode) : null;
                    if (wrap0) {
                      emptyState(wrap0, '\u8fd8\u6ca1\u9009\u8981\u8f6c\u5b58\u7684\u4e1c\u897f\n\u4ece\u641c\u7d22\u7ed3\u679c\u6216\u7f51\u76d8\u91cc\u9009\u4e00\u4e2a');
                    }
                  } else {
                    var tEl = q('.txt .t');
                    if (tEl) tEl.textContent = sc.entryName;
                    var sEl = q('.txt .s');
                    if (sEl) {
                      var sizeTxt = sc.sizeBytes > 0
                        ? (sc.sizeBytes >= 1073741824
                            ? (sc.sizeBytes / 1073741824).toFixed(1) + ' GB'
                            : (sc.sizeBytes / 1048576).toFixed(0) + ' MB')
                        : '';
                      sEl.textContent = (sizeTxt ? sizeTxt + ' \u00b7 ' : '') +
                        (sc.originLabel || '');
                    }
                  }
                }

                /*
                 * 文件夹列表：真实 quark.listAll（只列目录）。
                 * 设计稿那三个假文件夹（剧集/电影/纪录片）会被整块替换。
                 */
                try { AndroidBridge.saveFolders('0'); } catch (e2) {}
              } catch (e) {}
            }

            /*
             * 转存目标文件夹回调。
             *
             * 和 FolderPickerSheet 同一个 API（quark.listAll），
             * 只列目录、按名字排序 —— 两个入口看到同一份目录。
             */
            window.__onSaveDirs = function(json){
              var d;
              try { d = JSON.parse(json); } catch (e) { return; }
              if (!d || !d.ok) return;
              var box = q('.folders');
              if (!box) return;
              box.innerHTML = '';
              var items = d.items || [];
              if (!items.length) {
                emptyState(box, '\u8fd9\u4e2a\u76ee\u5f55\u4e0b\u6ca1\u6709\u5b50\u6587\u4ef6\u5939');
                return;
              }
              items.forEach(function(it){
                var lab = document.createElement('label');
                lab.className = 'folder';
                lab.innerHTML =
                  '<div class="ico">' +
                  '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
                  'stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
                  '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>' +
                  '</svg></div>' +
                  '<div class="body"><div class="name"></div><div class="meta"></div></div>' +
                  '<svg class="arrow" width="17" height="17" viewBox="0 0 24 24" fill="none" ' +
                  'stroke="currentColor" stroke-width="2.1" stroke-linecap="round" ' +
                  'stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>';
                q('.name', lab).textContent = it.name;
                /*
                 * 子项数只在网盘真的给了才显示 ——
                 * 不编「24 个文件夹」这种数字。
                 */
                q('.meta', lab).textContent = it.itemCount > 0
                  ? (it.itemCount + ' \u4e2a\u5b50\u9879')
                  : '\u76ee\u5f55';
                /* 点进去继续浏览下一层 */
                lab.addEventListener('click', function(ev){
                  ev.preventDefault();
                  try { AndroidBridge.saveFolders(it.fid); } catch (e) {}
                });
                box.appendChild(lab);
              });
            };

            /*
             * ============ 集名 + 单集剧照回调 ============
             *
             * 原生补完（缓存或 TMDB）推回来，给选集行换：
             *   · 集名   → `.t`
             *   · 剧照   → `.still` 的 background-image
             *
             * 只改已有的行、不重建 —— 重建会丢掉用户刚才点的位置和滚动。
             */
            window.__onSeasonEpisodes = function(json){
              var d;
              try { d = JSON.parse(json); } catch (e) { return; }
              if (!d || !d.ok) return;
              /*
               * 对得上才改：用户可能在等待期间切到了别的作品。
               */
              if (d.tmdbId !== window.__curTmdbId__) return;

              var byNum = {};
              (d.episodes || []).forEach(function(e){ byNum[e.number] = e; });

              var stateCls = document.documentElement.getAttribute('data-state') === 'variety'
                ? 'variety-only' : 'tv-only';
              var list = q('.ep-list.' + stateCls) || q('.ep-list');
              if (!list) return;

              [].slice.call(list.querySelectorAll('.ep-row')).forEach(function(row){
                var numEl = row.querySelector('.badge-num');
                if (!numEl) return;
                var n = parseInt(numEl.textContent, 10);
                var info = byNum[n];
                if (!info) return;

                /* 集名：真实名字优先，没有就保留「第 N 集」 */
                var t = row.querySelector('.t');
                if (t && info.name) t.textContent = info.name;

                /* 单集剧照 */
                if (info.stillUrl) {
                  var still = row.querySelector('.still');
                  if (still) {
                    still.style.backgroundImage = 'url("' + info.stillUrl + '")';
                    still.style.backgroundSize = 'cover';
                    still.style.backgroundPosition = 'center';
                    /*
                     * 集号角标要有底衬才读得清 —— 剧照是亮的时
                     * 白字会糊。用半透明黑底，跟设计稿的角标风格一致。
                     */
                    if (numEl) {
                      numEl.style.background = 'rgba(0,0,0,.62)';
                      numEl.style.color = '#fff';
                      numEl.style.borderRadius = '4px';
                      numEl.style.padding = '1px 5px';
                    }
                  }
                }
              });
            };

            /* ================= 假数据清洗 =================
             *
             * 设计稿里还有一批写死的东西，接真实数据后它们会「露馅」：
             * 点了没反应、或者显示的是别人的片名。这里统一清掉。
             *
             * 原则：**能接真数据的接真数据，接不了的隐去**，
             * 绝不保留一个看起来能点、点下去什么都不发生的假控件。
             */
            (function cleanFakes(){
              /*
               * 1. 所有还指向 `#play` / `#e1` / `#p2` 这类锚点的链接。
               *
               *    它们是设计稿的占位交互。真实播放入口由数据渲染时
               *    绑到 AndroidBridge.play，这些残留的锚点在真实数据
               *    渲染后已经不该存在；万一还在，就让它们变成不可点，
               *    而不是点了没反应。
               */
              qa('a[href^="#"]').forEach(function(a){
                var href = a.getAttribute('href') || '';
                if (href === '#' ) return;
                /*
                 * 纯锚点用于页内滚动（如目录页的 `#here`），
                 * 这类保留 —— 只清「看起来像资源 id」的那些。
                 */
                if (/^#(play|e\d+|p\d+|ep\d+)$/i.test(href)) {
                  a.removeAttribute('href');
                  a.style.cursor = 'default';
                  a.setAttribute('aria-disabled', 'true');
                }
              });

              /*
               * 2. 「其他」分页：设计稿有 12 张假卡片，
               *    真实数据的数量由 catalog 决定。如果真实数据为空，
               *    这里不做事（下面是空态处理）。
               */

              /*
               * 3. 空态：真实数据为空时，把「N 部作品」这类计数清零，
               *    避免 0 部作品却写着 25。
               */
              var statNums = qa('.stats .stat .n');
              if (statNums.length) {
                var allZero = statNums.every(function(n){ return n.textContent === '0'; });
                if (allZero) {
                  var host = q('.stats');
                  if (host) host.style.display = 'none';
                }
              }
            })();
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
           * 搜索框：回车提交。
           *
           * 设计稿的搜索框是 `input.searchfield`，按回车没有行为
           * （那是静态稿）。这里接上真实搜索。
           */
          document.addEventListener('keydown', function(e){
            if (!e.target || !e.target.classList) return;
            if (!e.target.classList.contains('searchfield')) return;
            if (e.key !== 'Enter') return;
            var kw = (e.target.value || '').trim();
            if (!kw) return;
            e.preventDefault();
            try { AndroidBridge.search(kw); } catch (err) {}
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
    /** 外部源列表。 */
    private val onSources: () -> String = { "{}" },
    /** TMDB 图片地址拼装。 */
    private val onImageUrl: (String, String) -> String = { _, _ -> "" },
    /** 首页 hero「继续观看」。 */
    private val onHero: () -> String = { "{}" },
    /** 设置页全部状态。 */
    private val onSettings: () -> String = { "{}" },
    /** 清空播放缓存。 */
    private val onClearCache: () -> Long = { 0L },
    /** 开发者模式数据。 */
    private val onDev: () -> String = { "{}" },
    /** 面包屑。 */
    private val onCrumbs: () -> String = { "{}" },
    /** 转存页上下文。 */
    private val onSaveContext: () -> String = { "{}" },
    /** 转存目标文件夹（fid）。由 WebUiHost 注入 deliver 后推给页面。 */
    private val onSaveFoldersRequest: (String) -> Unit = { },
    /** 拉某季单集信息（tmdbId, season）。由 WebUiHost 注入 deliver 后推给页面。 */
    private val onLoadSeasonRequest: (Int, Int) -> Unit = { _, _ -> },
    /** 播放：fid + 显示名。原生侧负责取地址、找字幕、开播放页。 */
    private val onPlay: (String, String) -> Unit = { _, _ -> },
    /** 列目录：目录 fid + 资源源 id。结果通过页面的 window.__onDir 回调。 */
    private val onListDir: (String, String) -> Unit = { _, _ -> },
    /** 搜索：关键词。结果通过页面 window.__onSearch 回调。 */
    private val onSearch: (String) -> Unit = {},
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

    /** 外部源列表（WebDAV / SMB）。 */
    @android.webkit.JavascriptInterface
    fun sources(): String = onSources()

    /** TMDB 图片地址：path（/abc.jpg）+ size（small|big|backdrop）。 */
    @android.webkit.JavascriptInterface
    fun imageUrl(path: String, size: String): String = onImageUrl(path, size)

    /** 首页 hero「继续观看」：从播放进度推出来的那一集。 */
    @android.webkit.JavascriptInterface
    fun hero(): String = onHero()

    /** 设置页全部状态（版本/缓存/TMDB/AI/云解压）。 */
    @android.webkit.JavascriptInterface
    fun settings(): String = onSettings()

    /** 清空播放缓存，返回清掉的字节数（页面据此更新显示）。 */
    @android.webkit.JavascriptInterface
    fun clearCache(): Long = onClearCache()

    /** 开发者模式：运行时快照 + 日志。 */
    @android.webkit.JavascriptInterface
    fun dev(): String = onDev()

    /** 当前目录面包屑（真实导航路径）。 */
    @android.webkit.JavascriptInterface
    fun crumbs(): String = onCrumbs()

    /** 转存页上下文（转存什么）。 */
    @android.webkit.JavascriptInterface
    fun saveContext(): String = onSaveContext()

    /**
     * 转存目标文件夹（**异步**）。结果走 `window.__onSaveDirs(json)`。
     * 和 FolderPickerSheet 同一个 API。
     */
    @android.webkit.JavascriptInterface
    fun saveFolders(fid: String) {
        onSaveFoldersRequest(fid)
    }

    /**
     * 拉某一季的单集命名 + 剧照（**异步**）。
     * 结果走 `window.__onSeasonEpisodes(json)`。
     */
    @android.webkit.JavascriptInterface
    fun loadSeason(tmdbId: Int, season: Int) {
        onLoadSeasonRequest(tmdbId, season)
    }

    /**
     * 列目录（**异步**）。
     *
     * ## 为什么这个不是同步返回
     *
     * 列目录要打网盘 API，是挂起函数 + 网络往返。JS 桥的方法是同步的，
     * 在这里阻塞会把 WebView 的 JS 线程钉死（整个页面卡死）。
     * 所以协议是：原生在协程里跑完，再回调页面上的 `window.__onDir(json)`。
     *
     * 页面侧用法：
     * ```js
     * window.__onDir = function(json){ render(JSON.parse(json)); };
     * AndroidBridge.listDir('0', 'quark');
     * ```
     *
     * @param fid 目录 id，"0" 是根
     * @param sourceId 资源源（quark / webdav:1 / smb:1…）
     */
    @android.webkit.JavascriptInterface
    fun listDir(fid: String, sourceId: String) {
        onListDir(fid, sourceId)
    }

    /**
     * 搜索（**异步**）。结果通过 `window.__onSearch(json)` 回调。
     *
     * 和 [listDir] 一样：搜索是网络往返 + 流式聚合（上游要 20 多秒），
     * 不能在 JS 线程上同步等。
     */
    @android.webkit.JavascriptInterface
    fun search(keyword: String) {
        onSearch(keyword)
    }

    /**
     * 播放某个文件。
     *
     * 页面里的 `<a href="#play">` 换成真实 `fid` 后调它，
     * 原生侧走 `playVideo`（取地址 + 找字幕 + 打开 LibVLC）。
     * 播放页是原生的，WebView 只负责发起。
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


