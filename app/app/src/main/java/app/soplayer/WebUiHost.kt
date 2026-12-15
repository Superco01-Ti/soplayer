package app.soplayer

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 用 WebView 承载 `design/ui-templates/` 打包进 `assets/ui/` 的静态设计稿。
 *
 * UI 唯一源码位于 `design/ui-templates/`（由 Gradle `syncDesignUi` 同步进 APK）；
 * 适配样式与数据桥脚本外置在 `assets/ui-bridge/`，原生仅负责白名单拦截、
 * 生命周期同步与能力桥分发。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebUiHost(
    startPage: String = "home.html",
    startState: String? = null,
    active: Boolean = true,
    bridge: WebBridge? = null,
    data: WebData? = null,
    /** 杂项能力（AI 配置 / 自建源 / 缩略图 / 搜索历史）。 */
    support: WebSupport? = null,
    onPlay: (String, String, Boolean, String) -> Unit = { _, _, _, _ -> },
    onListDir: (fid: String, sourceId: String, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
    onSearch: (keyword: String, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    /**
     * 检测搜索结果的资源有效性：逐条推 {index, valid}（页面 __onLinkChecked）。
     * 只有 valid=false 会被页面屏蔽，null/未知不动。
     */
    onCheckLinks: (urlsJson: String, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    /** 取消正在跑的资源检测（用户关掉开关）。 */
    onCancelCheck: () -> Unit = {},
    /** 在线源（荐片）搜索：异步，结果交 deliver（页面 __onOnlineSearch）。 */
    onOnlineSearch: (String, (String) -> Unit) -> Unit = { _, deliver -> deliver("{}") },
    /** 在线源作品详情：异步，结果交 deliver（页面 __onOnlineManifest）。 */
    onOnlineManifest: (String, (String) -> Unit) -> Unit = { _, deliver -> deliver("{}") },
    /** 在线源播放：workId / 集号 / 线路 / 作品元数据 JSON，结果交 deliver（页面 __onOnlinePlay）。 */
    onPlayOnline: (String, Int, String, String, (String) -> Unit) -> Unit = { _, _, _, _, deliver -> deliver("{}") },
    /** 在线播放历史列表：同步返回 JSON（页面直接渲染）。 */
    onOnlineHistory: () -> String = { "{}" },
    /** 在线作品详情：异步，结果交 deliver（页面 __onOnlineWorkDetail）。 */
    onOnlineWorkDetail: (String, (String) -> Unit) -> Unit = { _, deliver -> deliver("{}") },
    /** 从历史页进入在线作品详情（同步原生 screen，返回语义正确）。 */
    onOpenOnlineDetail: (String) -> Unit = {},
    /** 请求系统读媒体权限（必须由 Activity 层发起，拿得到 launcher）。 */
    onRequestLocalMediaPermission: () -> Unit = {},
    /** 播放本机某条媒体：uri + 显示名。 */
    onPlayLocal: (String, String) -> Unit = { _, _ -> },
    /** 读媒体权限结果序号：变化即通知页面重拉本机列表。 */
    localMediaVersion: Int = 0,
    /** 该次请求是否已授权。 */
    localMediaGranted: Boolean = false,
    onSaveFolders: (fid: String, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    onLoadSeason: (tmdbId: Int, season: Int, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
    /** 批量查播放进度（详情页选集用）。参数是 fid 的 JSON 数组。 */
    onProgresses: (String) -> String = { "{}" },
    /** 执行转存：异步跑完把结果 JSON 交给 deliver（页面 __onSaveResult）。 */
    onDoSaveRequest: (deliver: (String) -> Unit) -> Unit = { deliver -> deliver("{}") },
    /** 浏览分享目录：结果交给 deliver（页面 __onShareListing）。 */
    onListShareRequest: (shareUrl: String, fid: String, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
    /** 转存分享条目：结果交给 deliver（页面 __onSaveResult）。 */
    onSaveShareEntryRequest: (shareUrl: String, fid: String, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
    /**
     * 批量转存分享里的多个条目（夸克原生 fid_list 数组能力）。
     * entriesJson 是 [{fid,fidToken,name,size,isDir},…]，结果交给 deliver。
     */
    onSaveShareEntriesRequest: (shareUrl: String, entriesJson: String, toPdirFid: String, deliver: (String) -> Unit) -> Unit =
        { _, _, _, deliver -> deliver("{}") },
    /** 重命名：结果交给 deliver（页面 __onRenameResult）。 */
    onRenameRequest: (fid: String, newName: String, sourceId: String, deliver: (String) -> Unit) -> Unit =
        { _, _, _, deliver -> deliver("{}") },

    /* ---- 全量适配：杂项能力 ---- */
    /** 测试 AI 连通性：结果交给 deliver（页面 __onAiTest）。 */
    onTestAiRequest: (String, String, String, String, (String) -> Unit) -> Unit =
        { _, _, _, _, deliver -> deliver("{}") },
    /** 拉取模型列表：结果交给 deliver（页面 __onAiModels）。 */
    onAiModelsRequest: (String, String, String, String, (String) -> Unit) -> Unit =
        { _, _, _, _, deliver -> deliver("{}") },
    /** AI 优化字幕：源字幕路径 + 进度/结果推送（页面 __onSubtitlePolish）。 */
    onPolishSubtitleRequest: (String, (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    /** 检查更新：结果推页面 __onUpdateCheck。 */
    onCheckUpdateRequest: ((String) -> Unit) -> Unit = { deliver -> deliver("{}") },
    /** 忽略某个版本：记下版本号，启动自动检测不再弹。 */
    onIgnoreUpdateRequest: (String) -> Unit = {},
    /**
     * 桥就绪回调：入参是「往页面推更新结果」的函数。
     *
     * ## 为什么需要它
     *
     * 启动自动检测要在 Compose 层查完更新后把结果推给页面 ——
     * 但推送能力在 WebBridge 内部，Compose 层拿不到实例。
     * 通过这个回调回填一个只推 __onUpdateCheck 的函数，
     * 启动检测就能复用手动检查的同一条推送通道，
     * 并在调用前先判忽略（手动检查不判）。
     */
    onUpdateCheckReady: ((String) -> Unit) -> Unit = {},
    /** 下载并安装新版本：进度推 __onUpdateProgress，结果推 __onUpdateResult。 */
    onUpdateDownloadRequest: (String, (String) -> Unit, (String) -> Unit) -> Unit =
        { _, _, _ -> },
    /** 缩略图：结果交给 deliver（页面 __onThumb）。 */
    onThumbnailRequest: (fid: String, deliver: (String) -> Unit) -> Unit = { _, deliver -> deliver("{}") },

    /* ---- 全量适配：纠错与重新识别 ---- */
    /** 搜 TMDB 候选：结果交给 deliver（页面 __onCorrectSearch）。 */
    onCorrectSearchRequest: (keyword: String, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    /** 换 TMDB 归属：结果交给 deliver（页面 __onCorrectResult）。 */
    onCorrectRebindRequest: (tmdbId: Int, newTmdbId: Int, title: String, mediaType: Int, deliver: (String) -> Unit) -> Unit =
        { _, _, _, _, deliver -> deliver("{}") },
    /** 改分类：结果交给 deliver（页面 __onCorrectResult）。 */
    onCorrectCategoryRequest: (tmdbId: Int, category: String, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
    /** 降级到「其他视频」：结果交给 deliver（页面 __onCorrectResult）。 */
    onCorrectMoveOtherRequest: (tmdbId: Int, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    /** 重新识别单部：结果交给 deliver（页面 __onRescanResult）。 */
    onRescanWorkRequest: (tmdbId: Int, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    /** 「其他视频」条目认领：结果交给 deliver（页面 __onCorrectResult）。 */
    onClaimOtherRequest: (fid: String, tmdbId: Int, title: String, mediaType: Int, deliver: (String) -> Unit) -> Unit =
        { _, _, _, _, deliver -> deliver("{}") },
    /**
     * 拉起夸克登录（独立 Activity，结果异步回填）。
     * 登录成功后原生侧刷新账号快照，页面靠 [onAccountChanged] 得知。
     */
    onLogin: () -> Unit = {},
    /** 退出网盘登录。返回 JSON（ok / error），同步返回。 */
    onLogout: () -> String = { "{}" },
    /** 重新加载当前页（原生 loadPage，避免 location.reload 走网络出错页）。 */
    onReloadPage: () -> Unit = {},
    /**
     * 启动/取消刮削。mode 用 `ScrapeMode` 的字符串名。
     * 进度由 [onScrapeState] 推给页面。
     */
    onStartScrape: (mode: String) -> Unit = {},
    /** TMDB 凭证是否可用（未配置或格式无效都算不可用）。页面点刮削前先问它。 */
    onTmdbReady: () -> Boolean = { true },
    onCancelScrape: () -> Unit = {},
    /** 订阅刮削状态：状态变化时回调，参数是 JSON。 */
    subscribeScrapeState: (deliver: (String) -> Unit) -> Unit = { _ -> },
    /** 确认刮削终态已展示，让后端清回 Idle（避免每次进页面重弹）。 */
    onAckScrape: () -> Unit = {},
    /** 记录待转存上下文（搜索结果点转存时写入）。 */
    onBeginSave: (title: String, shareUrl: String, sizeBytes: Long) -> Unit =
        { _, _, _ -> },
    /**
     * 登录态版本号。
     *
     * 登录走独立 Activity，回到 WebView 时页面**不会重载** ——
     * 早先靠 visibilitychange 猜，切屏才生效，体验断档。
     * 原生登录成功后把版本号 +1，这里 LaunchedEffect 监听到就主动
     * 推 `window.__onLoginResult` 给页面，页面立刻切到「连接成功」。
     */
    loginVersion: Int = 0,
    onPageChanged: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    /*
     * WebView 池（Master 要求切 tab 无缝 + 跟手）：
     * 4 个底部 tab 页各一个常驻 WebView，切页只切 visibility，不重载；
     * 另有一个 sub WebView 承载详情页等动态页（带 query 才需要重载）。
     * 单 WebView + loadDataWithBaseURL 每次整页重建 = 白闪，已证伪。
     */
    val tabViews = remember { mutableMapOf<String, WebView>() }
    var subView by remember { mutableStateOf<WebView?>(null) }
    val activeKey = remember { mutableStateOf(startPage) }
    val lastTabKey = remember { mutableStateOf("home.html") }
    var containerRef by remember { mutableStateOf<android.widget.FrameLayout?>(null) }
    val historyState = remember { mutableIntStateOf(0) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val context = LocalContext.current
    val pageBg = AppTheme.resolve(androidx.compose.foundation.isSystemInDarkTheme()).bg.toArgb()

    /**
     * 子页导航栈（自管，不用 WebView 历史）。
     *
     * ## 为什么不能用 subView.canGoBack()
     *
     * 所有子页共用一个 subView，它的 WebView 历史会**跨流程累积**：
     * 先从网盘进过目录，后来从搜索进详情，返回时 canGoBack 退到的是
     * 那个网盘目录 —— 用户看到「从搜索结果返回却到了我的网盘」。
     *
     * 改成自己记一串 href：进子页 push，返回 pop；栈空就回来源 tab。
     * 这样「逐级返回」和「回到来源页」各有一条确定的规则。
     */
    val subStack = remember { androidx.compose.runtime.mutableStateListOf<String>() }
    /** 进入当前子页流程时所在的 tab（返回到底回到它）。 */
    var subOriginTab by remember { mutableStateOf("home.html") }

    /** 遍历全部 WebView（主题广播用）。 */
    fun allViews(): List<WebView> = tabViews.values + listOfNotNull(subView)

    /** 当前显示的 WebView。 */
    fun activeWv(): WebView? = tabViews[activeKey.value] ?: subView

    /**
     * 切到某个 tab / 子页 —— 纯原生 visibility 切换，零重组、零重载。
     * 用 INVISIBLE（保留尺寸）而非 GONE，避免 VISIBLE 时重新测量多一帧。
     */
    fun showView(key: String) {
        val c = containerRef ?: return
        val target = if (key == "__sub__") subView else tabViews[key]
        for (i in 0 until c.childCount) {
            c.getChildAt(i).visibility = android.view.View.INVISIBLE
        }
        target?.visibility = android.view.View.VISIBLE
        target?.bringToFront()
        activeKey.value = key
        if (key in ROOT_ASSET_PAGES) {
            lastTabKey.value = key
            /* 回到 tab 根页：返回键交给系统，同时清掉上一条子页流程 */
            historyState.intValue = 0
            subStack.clear()
        }
    }

    /*
     * 统一的页面加载入口：读 HTML 字节 → 内联 CSS/JS → loadDataWithBaseURL。
     *
     * ## 为什么不用 loadUrl(file://)
     *
     * file:// 请求不会回调 shouldInterceptRequest（Android WebView 已知行为），
     * 所以没法在字节流里注入。用 loadDataWithBaseURL 把内联后的 HTML
     * 直接喂给 WebView，baseURL 仍指向 assets 目录 —— 页面里的相对资源
     * （tokens.css / assets 下的图片）照常能加载。
     *
     * ## 为什么这样能消灭闪屏
     *
     * 浏览器解析到的 HTML 已经带着最终 CSS 和数据渲染脚本，
     * 只渲染一次。不再有「先画设计稿原样、onPageFinished 后再画一遍」的
     * 双重绘制，切换页面自然就不闪了。
     */
    fun loadPage(wv: WebView, href: String, state: String? = null) {
        val page = href.substringAfter(ASSET_BASE).substringBefore('?').substringBefore('#')
        /*
         * href 的 query 必须显式传给 HTML ——
         * loadDataWithBaseURL 后 location.search 是空的（实测），
         * 靠 historyUrl 带 query 不解决问题。脚本统一读 window.__QUERY__。
         */
        val query = href.substringAfter('?', "").substringBefore('#')
        val ctx = wv.context.applicationContext
        val html = BridgeAssets.inlineHtml(ctx, ASSET_BASE + page, query)
        if (html == null) {
            wv.loadUrl(resolveAssetUrl(href))
            return
        }
        val historyUrl = ASSET_BASE + page + if (query.isBlank()) "" else "?$query"
        wv.loadDataWithBaseURL(ASSET_BASE, html, "text/html", "utf-8", historyUrl)
    }

    /**
     * 导航分流：tab 页直接切可见性（零闪）；动态页用 sub WebView 加载。
     */
    fun routeNavigate(href: String) {
        mainHandler.post {
            val page = pageBaseName(href)
            if (page in ROOT_ASSET_PAGES) {
                showView(page)
            } else {
                val sub = subView ?: return@post
                /* 第一次离开 tab 进子页：记下来源，返回到底时回它 */
                if (subStack.isEmpty()) {
                    subOriginTab = activeKey.value.takeIf { it in ROOT_ASSET_PAGES }
                        ?: lastTabKey.value
                }
                if (subStack.lastOrNull() != href) subStack.add(href)
                loadPage(sub, href)
                showView("__sub__")
            }
        }
    }

    /**
     * 页面声明的回退目标页（骨架 `data-back` 的 href）。
     *
     * ## 为什么需要它（真机 bug）
     *
     * 在线详情页骨架写的是 href="online-history.html"，
     * 但 `onGoBack = { fallback -> routeGoBack() }` 把参数丢了，
     * 栈空时直接清栈回来源 Tab —— 用户从详情返回就落到媒体库根页，
     * 而不是他声明的播放历史页。
     *
     * 现在：栈退不动时先按这个 href 导航，真跳不了才回来源 Tab。
     */
    var backFallbackHref: String = ""

    /**
     * 返回：先让页面消费内部状态，再沿自管栈逐级退，栈空回声明的回退页。
     *
     * 完全不看 WebView 的 canGoBack —— 那个历史跨流程累积，会把用户
     * 带回上一次别处的页面（曾经的「搜索结果返回却到我的网盘」）。
     */
    fun routeGoBack() {
        mainHandler.post {
            /* 逐级：栈里还有上一页就退上去 */
            if (subStack.size > 1) {
                subStack.removeAt(subStack.size - 1)
                val prev = subStack.last()
                subView?.let { loadPage(it, prev) }
                showView("__sub__")
                return@post
            }
            /*
             * 栈空：先按页面声明的回退目标导航（骨架 data-back 的 href）。
             * 在线详情 → 播放历史根页，而不是来源 Tab（媒体库）。
             * 目标为空或就是根页时，才清栈回来源 Tab。
             *
             * href 归一：骨架写相对名（online-history.html），
             * loadPage 吃完整 URL —— 缺前缀时补上 ASSET_BASE。
             * 在线历史页是 MEDIA 子页但不是 Tab 根页，
             * 进 subView 压栈，和正常点进详情同一条路。
             */
            val rawTarget = backFallbackHref.trim()
            val target = when {
                rawTarget.isBlank() -> ""
                rawTarget.startsWith(ASSET_BASE) -> rawTarget
                rawTarget.contains("://") -> rawTarget
                else -> ASSET_BASE + rawTarget.trimStart('/')
            }
            val targetPage = target.substringAfter(ASSET_BASE).substringBefore('?').substringBefore('#')
            subStack.clear()
            if (target.isNotBlank() && targetPage.isNotBlank() && targetPage !in ROOT_ASSET_PAGES) {
                /* 子页目标：压栈进 subView，和正常导航一致 */
                subStack.add(target)
                subView?.let { loadPage(it, target) }
                showView("__sub__")
            } else if (targetPage.isNotBlank() && targetPage in ROOT_ASSET_PAGES) {
                /* 根页目标：切到对应 Tab */
                showView(targetPage)
            } else {
                showView(subOriginTab)
            }
        }
    }

    LaunchedEffect(active, activeKey.value) {
        val cur = activeWv() ?: return@LaunchedEffect
        if (active) cur.onResume() else cur.onPause()
    }

    /* 切主题时同步更新所有 WebView 的垫片底色 */
    LaunchedEffect(pageBg) {
        allViews().forEach { it.setBackgroundColor(pageBg) }
    }

    /*
     * 销毁走 AndroidView 的 dispose 回调（见下方），不再用
     * DisposableEffect(Unit) + webRef.value —— 那是可变的全局引用，
     * 重组时序错乱时旧实例的 onDispose 会 destroy 掉**新建的** WebView，
     * 表现就是返回后偶发白屏（URL 停在空的 data:）。
     */

    /*
     * 什么时候拦返回键：
     * · **只在子页里**（activeKey == "__sub__"），且栈里还有上一页或页面有内部深度
     * · tab 根页一律不拦 —— 交给外层 Compose 判断，最终退到系统桌面
     *
     * 早先少了「只在子页」这个条件：根页上残留的 depth>0 会让这里拦下返回，
     * 然后切到另一个 tab，用户永远退不出 App。
     */
    BackHandler(
        enabled = active && activeKey.value == "__sub__" &&
            (subStack.size > 1 || historyState.intValue > 0),
    ) {
        val wv = activeWv()
        if (wv == null) {
            routeGoBack()
            return@BackHandler
        }
        wv.evaluateJavascript("(function(){return !!(window.__pageBack && window.__pageBack());})()") { consumed ->
            if (consumed != "true") {
                mainHandler.post {
                    /* 页面没消费：先看栈里还有没有上一页，没有就回来源 tab */
                    if (subStack.size > 1) {
                        routeGoBack()
                    } else {
                        subStack.clear()
                        showView(subOriginTab)
                    }
                }
            }
        }
    }

    /*
     * 登录完成 → 主动推给当前页面。
     *
     * 独立 Activity 返回时页面不重载，必须由原生告知。
     * 推一份最新账号快照，页面据此切「连接成功」并刷新网盘页数据。
     */
    LaunchedEffect(loginVersion) {
        if (loginVersion <= 0) return@LaunchedEffect
        val acc = data?.account() ?: "{}"
        mainHandler.post {
            val arg = jsString(acc)
            /* 账号相关 tab 主动重载一次（登录低频，一次闪可接受），其余广播 */
            listOf("home.html", "drive.html").forEach { key ->
                tabViews[key]?.let { loadPage(it, buildStartUrl(key, null), null) }
            }
            allViews().forEach { view ->
                view.evaluateJavascript("window.__onLoginResult && window.__onLoginResult($arg);", null)
            }
        }
    }

    /* 读媒体权限结果回来 → 通知页面（只在「本机媒体」页重拉自己，不重载） */
    LaunchedEffect(localMediaVersion) {
        if (localMediaVersion <= 0) return@LaunchedEffect
        mainHandler.post {
            val arg = if (localMediaGranted) "true" else "false"
            allViews().forEach { view ->
                view.evaluateJavascript(
                    "window.__onLocalMediaPermission && window.__onLocalMediaPermission($arg);",
                    null,
                )
            }
        }
    }

    /* 启动自动检测专用：把一次检查结果广播给所有已有 WebView（顶层函数没有桥实例时用）。 */
    fun pushUpdateCheckToPages(json: String) {
        mainHandler.post {
            val arg = jsString(json)
            allViews().forEach { view ->
                view.evaluateJavascript(
                    "window.__onUpdateCheck && window.__onUpdateCheck($arg);",
                    null,
                )
            }
        }
    }

    /*
     * 每个 WebView 一个 bridge 实例：闭包捕获自己的 wv，
     * 异步 push 结果只回推给发起它的那页，不会串台到别的 tab。
     */
    fun createBridge(wv: WebView): WebBridge {
        val appCtx = context.applicationContext
        fun evalCallback(fn: String, json: String) {
            mainHandler.post {
                val arg = jsString(json)
                wv.evaluateJavascript("window.$fn && window.$fn($arg);", null)
            }
        }
        /*
         * 刮削状态推送的稳定回调（每个 WebView 固定一个实例）。
         *
         * 多页面广播按这个对象的**身份**去重：同一 WebView 重载后再
         * subscribeScrape 拿到的还是同一个 deliver，上层不会为它重复
         * 起 collector。早先是每次 subscribe 现造 lambda 且全局只留
         * 最后一个 collector —— 分类页一进就抢走首页的订阅（真机）。
         */
        val scrapeDeliver: (String) -> Unit = { json -> evalCallback("__onScrapeState", json) }

        return WebBridge(
            appContext = appCtx,
            /* WebBridge 自己不认识 WebView —— 推结果的事交给外面做 */
            push = { fn, json -> evalCallback(fn, json) },
            /*
             * 弹输入法：JS focus() 能建立输入连接，但 Android 不会
             * 自动 show 键盘（真机 mServedView 有值、mInputShown=false）。
             * 这里对 WebView 显式调 showSoftInput。
             */
            onImeRequest = {
                mainHandler.post {
                    wv.requestFocus()
                    val imm = appCtx.getSystemService(Context.INPUT_METHOD_SERVICE)
                        as? android.view.inputmethod.InputMethodManager
                    imm?.showSoftInput(wv, 0)
                }
            },
            onDepthChanged = { d ->
                mainHandler.post {
                    /*
                     * 只有子页的深度有意义。tab 根页恒为 0 ——
                     * 否则页面上报的 1 会一直留着，根目录按返回也不退系统。
                     */
                    if (activeWv() === wv && activeKey.value == "__sub__") {
                        historyState.intValue = d
                    }
                }
            },
            onNavigate = { href -> routeNavigate(href) },
            onGoBack = { fallback -> backFallbackHref = fallback; routeGoBack() },
            /* 用户原始选择（设置页单选要显示「跟随系统」） */
            onGetTheme = { AppTheme.mode.webThemeName() },
            /*
             * 实际渲染主题：tokens.css 没有 data-theme="system"，
             * 传入会落回默认（靛蓝）而非真正跟随。解析成 indigo / dark。
             */
            onGetResolvedTheme = {
                if (AppTheme.mode == ThemeMode.SYSTEM) {
                    val night = appCtx.resources.configuration.uiMode and
                        android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
                    if (night) "dark" else "indigo"
                } else {
                    AppTheme.mode.webThemeName()
                }
            },
            /*
             * 同步设 mode —— AppTheme.set 里 mode 是 mutableStateOf（同步写），
             * 只有 SharedPreferences 落盘是 apply()（异步但不影响读）。
             * 不能 mainHandler.post：点击后立刻 getResolvedTheme() 会读到旧值。
             */
            onSetTheme = { value ->
                ThemeMode.byWebName(value)?.let { AppTheme.set(appCtx, it) }
                /* 广播到所有 WebView：只改 data-theme，不重载（零闪） */
                val resolved = if (AppTheme.mode == ThemeMode.SYSTEM) {
                    val night = appCtx.resources.configuration.uiMode and
                        android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
                    if (night) "dark" else "indigo"
                } else AppTheme.mode.webThemeName()
                val radioId = when (value) {
                    "teal" -> "th-teal"; "indigo" -> "th-indigo"; "warm" -> "th-warm"
                    "violet" -> "th-violet"; "dark" -> "th-dark"; "system" -> "th-system"
                    else -> null
                }
                mainHandler.post {
                    allViews().forEach { view ->
                        val js = "(function(){document.documentElement.setAttribute('data-theme',${jsString(resolved)});" +
                            (radioId?.let { "var e=document.getElementById(${jsString(it)});if(e)e.checked=true;" } ?: "") +
                            "})()"
                        view.evaluateJavascript(js, null)
                    }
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
            /* 清缓存：网盘 Range 缓存 + 在线 HLS 分片缓存一起清 */
            onClearCache = {
                val a = runCatching { PlayCache.clear(appCtx) }.getOrDefault(0L)
                val b = HlsProxy.clearAll(appCtx)
                a + b
            },
            onDev = { data?.dev() ?: "{}" },
            onSetDevSwitch = { key, enabled -> data?.setDevSwitch(key, enabled) ?: "{}" },
            onCrumbs = { data?.crumbs() ?: "{}" },
            onSaveContext = { data?.saveContext() ?: "{}" },
            onSaveFoldersRequest = { fid ->
                onSaveFolders(fid) { json -> evalCallback("__onSaveDirs", json) }
            },
            onLoadSeasonRequest = { tmdbId, season ->
                onLoadSeason(tmdbId, season) { json -> evalCallback("__onSeasonEpisodes", json) }
            },
            onProgresses = { fidsJson -> onProgresses(fidsJson) },
            onAttachSearch = { data?.attachSearch() ?: "{}" },
            onPlay = { fid, name, isArchive, sourceId ->
                mainHandler.post { if (fid.isNotBlank()) onPlay(fid, name, isArchive, sourceId) }
            },
            onListDir = { fid, sourceId ->
                onListDir(fid, sourceId) { json -> evalCallback("__onDir", json) }
            },
            onSearch = { keyword ->
                onSearch(keyword) { json -> evalCallback("__onSearch", json) }
            },
            onCheckLinks = { urlsJson ->
                onCheckLinks(urlsJson) { json -> evalCallback("__onLinkChecked", json) }
            },
            onCancelCheck = { onCancelCheck() },
            onOnlineSearch = { kw ->
                onOnlineSearch(kw) { json -> evalCallback("__onOnlineSearch", json) }
            },
            onOnlineManifest = { wid ->
                onOnlineManifest(wid) { json -> evalCallback("__onOnlineManifest", json) }
            },
            onPlayOnline = { wid, ep, line, meta ->
                onPlayOnline(wid, ep, line, meta) { json -> evalCallback("__onOnlinePlay", json) }
            },
            onOnlineHistory = { onOnlineHistory() },
            onOnlineWorkDetail = { wid ->
                onOnlineWorkDetail(wid) { json -> evalCallback("__onOnlineWorkDetail", json) }
            },
            onOpenOnlineDetail = { wid -> onOpenOnlineDetail(wid) },
            /* ---- 全量适配新增：登录 / 刮削 / 转存 ---- */
            onLoginRequest = { mainHandler.post { onLogin() } },
            /*
             * 退出登录是**同步**调用（页面要立刻知道成没成），
             * 不像登录那样弹 Activity，所以不 post 到主线程。
             */
            onLogoutRequest = onLogout,
            /*
             * 重载必须走原生 loadPage（主线程），不能用 location.reload ——
             * 页面是 loadDataWithBaseURL 加载的内存数据，JS 重载会去请求
             * baseURL，落到 Android WebView 的通用网络错误页。
             */
            onReloadPage = {
                mainHandler.post {
                    val key = activeKey.value
                    val wv = activeWv() ?: return@post
                    loadPage(wv, buildStartUrl(key, null), null)
                }
            },
            onStartScrapeRequest = { mode -> mainHandler.post { onStartScrape(mode) } },
            onTmdbReady = onTmdbReady,
            onCancelScrapeRequest = { mainHandler.post { onCancelScrape() } },
            onBeginSaveRequest = { title, shareUrl, size ->
                mainHandler.post { onBeginSave(title, shareUrl, size) }
            },
            /* 刮削状态：页面订阅后，每次状态变化推给 window.__onScrapeState */
            onSubscribeScrape = { subscribeScrapeState(scrapeDeliver) },
            onScrapeStateNow = { data?.scrapeStateNow() ?: "{}" },
            onAckScrape = { mainHandler.post { onAckScrape() } },
            onSaveTmdbKey = { key -> data?.saveTmdbKey(key) ?: "{}" },
            onSetScrapeMode = { id -> data?.saveScrapeMode(id) ?: "{}" },
            onAcceptProposals = { idx -> data?.acceptProposals(idx) ?: "{}" },
            onRejectProposals = { data?.rejectProposals() ?: "{}" },
            onDoSave = { onDoSaveRequest { json -> evalCallback("__onSaveResult", json) } },
            onListShare = { url, fid ->
                onListShareRequest(url, fid) { json -> evalCallback("__onShareListing", json) }
            },
            onSaveShareEntry = { url, fid ->
                onSaveShareEntryRequest(url, fid) { json -> evalCallback("__onSaveResult", json) }
            },
            onSaveShareEntries = { url, entriesJson, toPdirFid ->
                onSaveShareEntriesRequest(url, entriesJson, toPdirFid) { json ->
                    evalCallback("__onSaveResult", json)
                }
            },
            onRename = { fid, name, src ->
                onRenameRequest(fid, name, src) { json -> evalCallback("__onRenameResult", json) }
            },
            /* ---- 全量适配：杂项能力 ---- */
            onAiConfig = { support?.aiConfig() ?: "{}" },
            onSaveAiConfig = { p, b, k, m -> support?.saveAiConfig(p, b, k, m) ?: "{}" },
            onTestAi = { p, u, k, m, deliver ->
                onTestAiRequest(p, u, k, m) { json -> deliver(json) }
            },
            onAiModels = { p, u, k, m, deliver ->
                onAiModelsRequest(p, u, k, m) { json -> deliver(json) }
            },
            onPolishSubtitle = { url, deliver ->
                onPolishSubtitleRequest(url) { json -> deliver(json) }
            },
            onCheckUpdate = { deliver -> onCheckUpdateRequest { json -> deliver(json) } },
            onIgnoreUpdate = { version -> onIgnoreUpdateRequest(version) },
            onUpdateDownload = { url, onProgress, onResult ->
                onUpdateDownloadRequest(url, onProgress, onResult)
            },
            onSetAutoClean = { enabled -> data?.saveAutoClean(enabled) ?: "{}" },
            onExternalSources = { support?.externalSources() ?: "{}" },
            onSetSourceEnabled = { id, en -> support?.setSourceEnabled(id, en) ?: "{}" },
            onRemoveSource = { id -> support?.removeSource(id) ?: "{}" },
            onClearSearchHistory = { support?.clearSearchHistory() ?: "{}" },
            onThumbnail = { fid, deliver -> onThumbnailRequest(fid) { json -> deliver(json) } },
            /* ---- 全量适配：纠错与重新识别 ---- */
            onCorrectSearch = { kw, deliver -> onCorrectSearchRequest(kw) { json -> deliver(json) } },
            onCorrectRebind = { id, nid, title, mt, deliver ->
                onCorrectRebindRequest(id, nid, title, mt) { json -> deliver(json) }
            },
            onCorrectCategory = { id, cat, deliver ->
                onCorrectCategoryRequest(id, cat) { json -> deliver(json) }
            },
            onCorrectMoveOther = { id, deliver ->
                onCorrectMoveOtherRequest(id) { json -> deliver(json) }
            },
            onRescanWork = { id, deliver ->
                onRescanWorkRequest(id) { json -> deliver(json) }
            },
            onClaimOther = { fid, id, title, mt, deliver ->
                onClaimOtherRequest(fid, id, title, mt) { json -> deliver(json) }
            },
            onOtherMedia = { data?.otherMedia() ?: "{}" },
            onLocalMedia = { data?.localMedia() ?: "{}" },
            onRequestLocalMediaPermission = onRequestLocalMediaPermission,
            onPlayLocal = { uri, name -> onPlayLocal(uri, name) },
        )
    }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { ctx ->
            val container = android.widget.FrameLayout(ctx).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                )
            }
            fun newWv(): WebView = WebView(ctx).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(pageBg)
                isFocusable = true
                isFocusableInTouchMode = true
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    /* TMDB 海报带一年缓存头，LOAD_DEFAULT 走标准 HTTP 磁盘缓存 */
                    cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                    useWideViewPort = false
                    loadWithOverviewMode = false
                    builtInZoomControls = false
                    displayZoomControls = false
                    allowFileAccess = true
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
                        val url = request?.url?.toString().orEmpty()
                        if (!url.startsWith(ASSET_BASE)) {
                            val host = request?.url?.host?.lowercase().orEmpty()
                            return if (url.startsWith("data:") || host in IMAGE_HOST_ALLOWLIST) {
                                null
                            } else {
                                WebResourceResponse("text/plain", "utf-8", null)
                            }
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        url?.let(onPageChanged)
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val url = request?.url?.toString().orEmpty()
                        if (url.startsWith(ASSET_BASE) || url.startsWith("data:")) return false
                        runCatching {
                            view?.context?.startActivity(Intent(Intent.ACTION_VIEW, request?.url))
                        }
                        return true
                    }
                }
                addJavascriptInterface(createBridge(this), WebBridge.JS_NAME)
                /*
                 * 回填更新结果推送函数（启动自动检测用）。
                 *
                 * WebView 创建后桥已有推送能力，此时把
                 * 「推 __onUpdateCheck」的函数交给上层，
                 * 上层查完、判完忽略后直接调它即可。
                 */
                runCatching {
                    onUpdateCheckReady { json ->
                        pushUpdateCheckToPages(json)
                    }
                }
                visibility = android.view.View.INVISIBLE
            }

            /*
             * 初始 tab 最先加载并显示（用户第一眼看到它），
             * 其余 tab 随后预加载 —— 首次切 tab 也是零闪。
             */
            val initialTab = if (startPage in ROOT_ASSET_PAGES) startPage else "home.html"
            val first = newWv().also { tabViews[initialTab] = it; container.addView(it) }
            loadPage(first, buildStartUrl(initialTab, null), null)

            (ROOT_ASSET_PAGES - initialTab).forEach { key ->
                val wv = newWv().also { tabViews[key] = it; container.addView(it) }
                loadPage(wv, buildStartUrl(key, null), null)
            }
            subView = newWv().also { container.addView(it) }
            containerRef = container

            if (startPage in ROOT_ASSET_PAGES) {
                showView(startPage)
            } else {
                subView?.let { loadPage(it, buildStartUrl(startPage, startState), startState) }
                showView("__sub__")
            }
            container
        },
        /* 只销毁本 AndroidView 创建的容器里那批 WebView */
        onRelease = { container ->
            for (i in 0 until container.childCount) {
                (container.getChildAt(i) as? WebView)?.let { wv ->
                    wv.stopLoading()
                    wv.destroy()
                }
            }
            tabViews.clear()
            subView = null
            containerRef = null
        },
    )
}

private const val ASSET_BASE = "file:///android_asset/ui/"
private val ROOT_ASSET_PAGES = setOf("index.html", "home.html", "drive.html", "settings.html")
/** WebView 允许加载的外域图片 host：媒体库海报 + 在线源荐片封面。 */
private val IMAGE_HOST_ALLOWLIST = setOf("image.tmdb.org", "static.szqng.com")

private fun pageBaseName(url: String?): String {
    val clean = url.orEmpty().substringBefore('?').substringBefore('#')
    val slash = clean.lastIndexOf('/')
    return if (slash >= 0) clean.substring(slash + 1) else clean
}

private fun isRootAssetUrl(url: String?): Boolean = pageBaseName(url) in ROOT_ASSET_PAGES

private fun resolveAssetUrl(href: String): String =
    if (href.startsWith("http") || href.startsWith("file:")) href else ASSET_BASE + href

private fun buildStartUrl(page: String, state: String?): String {
    val base = ASSET_BASE + page
    if (state.isNullOrBlank()) return base
    val sep = if ('?' in page) '&' else '?'
    return "$base${sep}state=$state"
}

private fun jsString(value: String): String = JSONObject.quote(value)

/** 读取并缓存 `assets/ui-bridge/` 静态运行时资源。 */
private object BridgeAssets {
    private const val BRIDGE_ROOT = "ui-bridge/"
    private val cache = ConcurrentHashMap<String, String>()

    private val PAGE_SCRIPTS = mapOf(
        "home.html" to "pages/home.js",
        "all-tv.html" to "pages/home.js",
        "all-movie.html" to "pages/home.js",
        "all-variety.html" to "pages/home.js",
        "other.html" to "pages/home.js",
        "detail.html" to "pages/detail.js",
        "index.html" to "pages/search.js",
        "search.html" to "pages/search.js",
        "drive.html" to "pages/drive.js",
        "drive-files.html" to "pages/drive.js",
        "save.html" to "pages/save.js",
        "settings.html" to "pages/settings.js",
        "dev.html" to "pages/settings.js",
        "connect.html" to "pages/connect.js",
        "share-files.html" to "pages/share-files.js",
        "online-history.html" to "pages/online-history.js",
        "online-detail.html" to "pages/online-detail.js",
        "local-media.html" to "pages/local-media.js",
    )

    /**
     * 把运行时资源内联进 HTML，让浏览器一次解析就是最终形态。
     *
     * @return 内联后的 HTML 文本；读取失败返回 null（走原始字节流，退化为无桥接）。
     */
    fun inlineHtml(context: Context, url: String?, query: String = ""): String? {
        val name = pageBaseName(url)
        val assetPath = url.orEmpty()
            .substringAfter(ASSET_BASE)
            .substringBefore('?')
        val original = runCatching {
            context.assets.open("ui/$assetPath").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: return null

        val css = read(context, "runtime.css")
        val core = read(context, "bridge-core.js")
        val pageScript = PAGE_SCRIPTS[name]?.let { read(context, it) }.orEmpty()

        /*
         * CSS 用 <style> 直接内联到 </head> 前 —— 解析到 head 就生效，
         * body 渲染时已经是铺满画布的最终样式。
         *
         * JS 内联到 </body> 前（DOM 已就绪，脚本可直接查节点），
         * 且用 try/catch 包裹，单个页面脚本报错不影响其他部分。
         */
        val cssTag = if (css.isNotEmpty()) {
            "<style id=\"qc-runtime-css\">\n$css\n</style>\n"
        } else {
            ""
        }

        val scripts = buildString {
            /*
             * loadDataWithBaseURL 会让 location.pathname 停在 baseURL
             * （file:///android_asset/ui/），页面名丢失。注入 __PAGE__
             * 让 bridge-core.js 的 page() 能拿到真实页面名。
             */
            append("<script>window.__PAGE__ = ${jsString(name)}; window.__QUERY__ = ${jsString(query)};</script>\n")
            if (core.isNotEmpty()) {
                append("<script>\ntry {\n$core\n} catch (e) { console.error('bridge-core', e); }\n</script>\n")
            }
            if (pageScript.isNotEmpty()) {
                append("<script>\ntry {\n$pageScript\n} catch (e) { console.error('page-script', e); }\n</script>\n")
            }
        }

        var result = original
        if (cssTag.isNotEmpty()) {
            result = if (result.contains("</head>", ignoreCase = true)) {
                result.replaceFirst("</head>", "$cssTag</head>", ignoreCase = true)
            } else {
                cssTag + result
            }
        }
        if (scripts.isNotEmpty()) {
            result = if (result.contains("</body>", ignoreCase = true)) {
                result.replaceFirst("</body>", "$scripts</body>", ignoreCase = true)
            } else {
                result + scripts
            }
        }
        return result
    }

    private fun read(context: Context, relativePath: String): String =
        cache.getOrPut(relativePath) {
            runCatching {
                context.assets.open(BRIDGE_ROOT + relativePath).bufferedReader(Charsets.UTF_8).use {
                    it.readText()
                }
            }.getOrDefault("")
        }
}

/**
 * 原生能力桥：Web 页面通过 `window.AndroidBridge` 调用。
 * 每个方法对应一个真实交互或同步只读快照查询。
 */
class WebBridge(
    /**
     * 应用上下文：少数同步查询（版本号）需要 PackageManager。
     *
     * 可空是为了让不需要这些查询的构造点（测试、纯渲染路径）不用硬塞一个。
     */
    private val appContext: android.content.Context? = null,
    /**
     * 把结果推给页面上的 `window.<fn>(json)`。
     *
     * 由 effectiveBridge 注入（那边有 evalCallback，能访问 WebView）。
     * WebBridge 自己只是纯 Kotlin 类，不认识 WebView。
     */
    private val push: (String, String) -> Unit = { _, _ -> },
    /** 页面请求弹输入法：由 effectiveBridge 注入（那边能访问 WebView）。 */
    private val onImeRequest: () -> Unit = {},
    private val onDepthChanged: (Int) -> Unit = {},
    private val onNavigate: (String) -> Unit = {},
    private val onGoBack: (String) -> Unit = {},
    private val onGetTheme: () -> String = { "indigo" },
    /** 实际渲染主题解析：跟随系统→indigo/dark。 */
    private val onGetResolvedTheme: () -> String = { "indigo" },
    private val onSetTheme: (String) -> Unit = {},
    private val onCatalog: () -> String = { "{}" },
    private val onWork: (Int) -> String = { "{}" },
    private val onAccount: () -> String = { "{}" },
    private val onOthers: () -> String = { "{}" },
    private val onSources: () -> String = { "{}" },
    private val onImageUrl: (String, String) -> String = { _, _ -> "" },
    private val onHero: () -> String = { "{}" },
    private val onSettings: () -> String = { "{}" },
    private val onClearCache: () -> Long = { 0L },
    private val onDev: () -> String = { "{}" },
    private val onTmdbReady: () -> Boolean = { true },
    private val onSetDevSwitch: (String, Boolean) -> String = { _, _ -> "{}" },
    private val onCrumbs: () -> String = { "{}" },
    private val onSaveContext: () -> String = { "{}" },
    private val onSaveFoldersRequest: (String) -> Unit = {},
    private val onLoadSeasonRequest: (Int, Int) -> Unit = { _, _ -> },
    private val onProgresses: (String) -> String = { "{}" },
    private val onAttachSearch: () -> String = { "{}" },
    private val onPlay: (String, String, Boolean, String) -> Unit = { _, _, _, _ -> },
    private val onListDir: (String, String) -> Unit = { _, _ -> },
    private val onSearch: (String) -> Unit = {},
    private val onCheckLinks: (String) -> Unit = {},
    private val onCancelCheck: () -> Unit = {},
    private val onOnlineSearch: (String) -> Unit = {},
    private val onOnlineManifest: (String) -> Unit = {},
    private val onPlayOnline: (String, Int, String, String) -> Unit = { _, _, _, _ -> },
    private val onOnlineHistory: () -> String = { "{}" },
    private val onOnlineWorkDetail: (String) -> Unit = {},
    private val onOpenOnlineDetail: (String) -> Unit = {},
    /* ---- 全量适配新增 ---- */
    private val onLoginRequest: () -> Unit = {},
    /** 退出网盘登录。返回 JSON（ok / error），与其它写操作同口径。 */
    private val onLogoutRequest: () -> String = { "{}" },
    /** 重新加载当前页（走原生 loadPage，不走 WebView 的 location.reload）。 */
    private val onReloadPage: () -> Unit = {},
    private val onStartScrapeRequest: (String) -> Unit = {},
    private val onCancelScrapeRequest: () -> Unit = {},
    private val onBeginSaveRequest: (String, String, Long) -> Unit = { _, _, _ -> },
    private val onSubscribeScrape: () -> Unit = {},
    /** 主动读当前刮削状态（补推送丢失）。 */
    private val onScrapeStateNow: () -> String = { "{}" },
    private val onAckScrape: () -> Unit = {},
    private val onSaveTmdbKey: (String) -> String = { "{}" },
    /** 设置识别方式（原生 / AI）。 */
    private val onSetScrapeMode: (String) -> String = { "{}" },
    /** 应用 AI 提议（indices 逗号分隔）。 */
    private val onAcceptProposals: (String) -> String = { "{}" },
    /** 忽略全部提议。 */
    private val onRejectProposals: () -> String = { "{}" },
    /** 执行转存：异步，结果推给 window.__onSaveResult。 */
    private val onDoSave: () -> Unit = {},
    /** 浏览分享目录：异步，结果推给 window.__onShareListing。 */
    private val onListShare: (String, String) -> Unit = { _, _ -> },
    /** 转存分享条目：异步，结果推给 window.__onSaveResult。 */
    private val onSaveShareEntry: (String, String) -> Unit = { _, _ -> },
    private val onSaveShareEntries: (String, String, String) -> Unit = { _, _, _ -> },
    /** 重命名：异步，结果推给 window.__onRenameResult。 */
    private val onRename: (String, String, String) -> Unit = { _, _, _ -> },

    /* ---- 全量适配：杂项能力（AI 配置 / 自建源 / 缩略图 / 搜索历史） ---- */
    /** AI 配置现状。同步返回 JSON。 */
    private val onAiConfig: () -> String = { "{}" },
    /** 保存 AI 配置。同步返回 JSON。 */
    private val onSaveAiConfig: (String, String, String, String) -> String = { _, _, _, _ -> "{}" },
    /** 测试 AI 连通性：异步，结果推给 window.__onAiTest。 */
    private val onTestAi: (String, String, String, String, (String) -> Unit) -> Unit =
        { _, _, _, _, deliver -> deliver("{}") },
    /** 拉取模型列表：异步，结果推给 window.__onAiModels。 */
    private val onAiModels: (String, String, String, String, (String) -> Unit) -> Unit =
        { _, _, _, _, deliver -> deliver("{}") },
    /** AI 优化字幕：trackUrl + 进度/结果推送。 */
    private val onPolishSubtitle: (String, (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    /** 检查更新。 */
    private val onCheckUpdate: ((String) -> Unit) -> Unit = { deliver -> deliver("{}") },
    /** 忽略某个版本（启动自动检测不再弹，手动检查不受影响）。 */
    private val onIgnoreUpdate: (String) -> Unit = {},
    /** 下载并安装更新：(apkUrl, 进度回调, 结果回调)。 */
    private val onUpdateDownload: (String, (String) -> Unit, (String) -> Unit) -> Unit =
        { _, _, _ -> },
    /** 设置「启动时清理旧解压副本」。同步返回 JSON。 */
    private val onSetAutoClean: (Boolean) -> String = { "{}" },
    /** 自建源列表。同步返回 JSON。 */
    private val onExternalSources: () -> String = { "{}" },
    /** 启用/停用自建源。同步返回 JSON。 */
    private val onSetSourceEnabled: (String, Boolean) -> String = { _, _ -> "{}" },
    /** 移除自建源。同步返回 JSON。 */
    private val onRemoveSource: (String) -> String = { "{}" },
    /** 清空搜索历史。同步返回 JSON。 */
    private val onClearSearchHistory: () -> String = { "{}" },
    /** 视频缩略图：异步，结果推给 window.__onThumb。 */
    private val onThumbnail: (String, deliver: (String) -> Unit) -> Unit = { _, deliver -> deliver("{}") },

    /* ---- 全量适配：纠错与重新识别 ---- */
    /** 搜 TMDB 候选：异步，结果推给 window.__onCorrectSearch。 */
    private val onCorrectSearch: (String, deliver: (String) -> Unit) -> Unit = { _, deliver -> deliver("{}") },
    /** 换 TMDB 归属：异步，结果推给 window.__onCorrectResult。 */
    private val onCorrectRebind: (Int, Int, String, Int, deliver: (String) -> Unit) -> Unit =
        { _, _, _, _, deliver -> deliver("{}") },
    /** 改分类：异步，结果推给 window.__onCorrectResult。 */
    private val onCorrectCategory: (Int, String, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
    /** 降级到「其他视频」：异步，结果推给 window.__onCorrectResult。 */
    private val onCorrectMoveOther: (Int, deliver: (String) -> Unit) -> Unit = { _, deliver -> deliver("{}") },
    /** 重新识别单部：异步，结果推给 window.__onRescanResult。 */
    private val onRescanWork: (Int, deliver: (String) -> Unit) -> Unit = { _, deliver -> deliver("{}") },
    /** 「其他视频」条目认领成影视：异步，结果推给 window.__onCorrectResult。 */
    private val onClaimOther: (String, Int, String, Int, deliver: (String) -> Unit) -> Unit =
        { _, _, _, _, deliver -> deliver("{}") },
    /** 「其他视频」列表：同步返回 JSON。 */
    private val onOtherMedia: () -> String = { "{}" },
    /** 本机音视频列表：同步返回 JSON（未授权时带 needPermission）。 */
    private val onLocalMedia: () -> String = { "{}" },
    /** 请求系统读媒体权限（弹系统授权框）。 */
    private val onRequestLocalMediaPermission: () -> Unit = {},
    /** 播放本机某条媒体（uri, 显示名）。 */
    private val onPlayLocal: (String, String) -> Unit = { _, _ -> },
) {
    @Volatile
    var depth: Int = 0
        private set

    @JavascriptInterface
    fun ping(): String = "pong"

    @JavascriptInterface
    fun setDepth(d: Int) {
        val v = d.coerceAtLeast(0)
        depth = v
        onDepthChanged(v)
    }

    @JavascriptInterface
    fun navigate(href: String) = onNavigate(href)

    @JavascriptInterface
    fun goBack(fallbackHref: String) = onGoBack(fallbackHref)

    @JavascriptInterface
    fun catalog(): String = onCatalog()

    @JavascriptInterface
    fun workDetail(tmdbId: Int): String = onWork(tmdbId)

    @JavascriptInterface
    fun account(): String = onAccount()

    @JavascriptInterface
    fun others(): String = onOthers()

    @JavascriptInterface
    fun sources(): String = onSources()

    @JavascriptInterface
    fun imageUrl(path: String, size: String): String = onImageUrl(path, size)

    @JavascriptInterface
    fun hero(): String = onHero()

    /** 批量查播放进度：fidsJson 是 fileFid 的 JSON 数组。同步返回。 */
    @JavascriptInterface
    fun episodeProgresses(fidsJson: String): String = onProgresses(fidsJson)

    /** 页面已聚焦输入框，请原生弹出输入法。 */
    @JavascriptInterface
    fun requestIme() = onImeRequest()

    @JavascriptInterface
    fun settings(): String = onSettings()

    @JavascriptInterface
    fun clearCache(): Long = onClearCache()

    @JavascriptInterface
    fun dev(): String = onDev()

    /** 开发者模式开关（含三个调试开关）：写进 prefs，页面重载后仍在。 */
    @JavascriptInterface
    fun setDevSwitch(key: String, enabled: Boolean): String = onSetDevSwitch(key, enabled)

    @JavascriptInterface
    fun crumbs(): String = onCrumbs()

    @JavascriptInterface
    fun saveContext(): String = onSaveContext()

    @JavascriptInterface
    fun saveFolders(fid: String) = onSaveFoldersRequest(fid)

    @JavascriptInterface
    fun loadSeason(tmdbId: Int, season: Int) = onLoadSeasonRequest(tmdbId, season)

    @JavascriptInterface
    fun listDir(fid: String, sourceId: String) = onListDir(fid, sourceId)

    @JavascriptInterface
    fun search(keyword: String) = onSearch(keyword)

    /**
     * 检测搜索结果的资源有效性。
     * @param urlsJson [{url, shareId},…]，逐条结果推 window.__onLinkChecked
     */
    @JavascriptInterface
    fun checkLinks(urlsJson: String) = onCheckLinks(urlsJson)

    /** 取消正在跑的资源检测（用户关开关）。 */
    @JavascriptInterface
    fun cancelCheck() = onCancelCheck()

    // ---- 在线源（荐片）----
    @JavascriptInterface
    fun onlineSearch(keyword: String) = onOnlineSearch(keyword)

    @JavascriptInterface
    fun onlineManifest(workId: String) = onOnlineManifest(workId)

    @JavascriptInterface
    fun playOnline(workId: String, episodeIndex: Int, lineKey: String, metaJson: String) =
        onPlayOnline(workId, episodeIndex, lineKey, metaJson)

    @JavascriptInterface
    fun onlineHistory() = onOnlineHistory()

    @JavascriptInterface
    fun onlineWorkDetail(workId: String) = onOnlineWorkDetail(workId)

    @JavascriptInterface
    fun openOnlineDetail(workId: String) = onOpenOnlineDetail(workId)

    /* ============ 本机音视频 ============ */

    @JavascriptInterface
    fun localMedia(): String = onLocalMedia()

    @JavascriptInterface
    fun requestLocalMediaPermission() = onRequestLocalMediaPermission()

    @JavascriptInterface
    fun playLocal(uri: String, name: String) = onPlayLocal(uri, name)

    /**
     * 页面重建后取回当前搜索状态（不重发请求）。
     *
     * 结果通过 push("__onSearch", json) 推给新页面 ——
     * 搜索只跑一次，切页来回不会反复搜（Master：从一而终）。
     */
    @JavascriptInterface
    fun attachSearch(keyword: String) {
        val json = onAttachSearch()
        push("__onSearch", json)
    }

/**
     * 播放某个文件。
     *
     * @param isArchive 这是压缩包 → 播放前自动云解压（无感）。
     *   页面侧本来就有这个信息（episodes JSON 里的 variants[].isArchive）。
     */
    @JavascriptInterface
    fun play(fid: String, name: String, isArchive: Boolean) =
        onPlay(fid, name, isArchive, "")

    /** 从指定资源源播放某个文件（「其他视频」等多源直播用）。 */
    @JavascriptInterface
    fun playFrom(fid: String, name: String, isArchive: Boolean, sourceId: String) =
        onPlay(fid, name, isArchive, sourceId)

    @JavascriptInterface
    fun getTheme(): String = onGetTheme()

    /** 实际渲染主题：跟随系统时给出 indigo / dark，供页面设 data-theme。 */
    @JavascriptInterface
    fun getResolvedTheme(): String = onGetResolvedTheme()

    @JavascriptInterface
    fun setTheme(value: String) = onSetTheme(value)

    /* ============ 全量适配新增能力 ============ */

    /** 拉起夸克登录（独立 Activity）。 */
    @JavascriptInterface
    fun login() = onLoginRequest()

    /**
     * 退出网盘登录。
     *
     * 清掉本机保存的 cookie / 昵称 / 会员信息 / 容量快照，
     * 页面随后重新拉 account() 就会回到「未登录」态。
     *
     * ## 为什么必须有（真机缺口）
     *
     * 早先只有 login()，没有对称的退出入口 —— 用户一旦登录，
     * 想换号或断开授权只能卸载 App。这是功能缺失，不是小瑕疵。
     *
     * 只清**凭据**，不动媒体库 / 刮削结果 / 观看进度：
     * 那些是用户自己的数据，退出登录不该连坐。
     */
    @JavascriptInterface
    fun logout(): String = onLogoutRequest()

    /**
     * 重新加载当前页（走原生 loadPage，从 assets 重新内联注入）。
     *
     * ## 为什么页面不能自己 location.reload()
     *
     * 页面是 `loadDataWithBaseURL` 加载的内存数据，不是真 URL。
     * JS 里 location.reload() 会去请求那个 baseURL，结果是 Android
     * WebView 的通用「网页无法打开」页 —— 真机：点退出后看到的不是
     * App 的未登录态，而是系统错误页，得重启 App 才恢复。
     *
     * 原生这里按当前 key 重新走一遍 loadPage，才是正确的重载姿势。
     */
    @JavascriptInterface
    fun reloadPage() = onReloadPage()

    /**
     * TMDB 凭证是否可用。
     *
     * 页面点「开始刮削」前先问这个：未配置或格式无效返回 false，
     * 页面就弹「尚未配置或配置错 TMDB」提示，不启动刮削。
     */
    @JavascriptInterface
    fun tmdbReady(): Boolean = onTmdbReady()

    /** 开始刮削。mode = `auto` / `full` / `incremental`。 */
    @JavascriptInterface
    fun startScrape(mode: String) = onStartScrapeRequest(mode)

    /** 取消正在跑的刮削。 */
    @JavascriptInterface
    fun cancelScrape() = onCancelScrapeRequest()

    /**
     * 记录待转存上下文（搜索结果点「转存到网盘」时调）。
     * 之后进 save.html 就能显示「转存什么」。
     */
    @JavascriptInterface
    fun beginSave(title: String, shareUrl: String, sizeBytes: Double) =
        onBeginSaveRequest(title, shareUrl, sizeBytes.toLong())

    /** 订阅刮削状态：订阅后每次变化推给 `window.__onScrapeState`。 */
    @JavascriptInterface
    fun subscribeScrape() = onSubscribeScrape()

    /**
     * 主动读一次当前刮削状态（同步返回）。
     *
     * ## 为什么需要它（真机 bug）
     *
     * 页面里 `subscribeScrape()` 的调用点在 `window.__onScrapeState`
     * 定义**之前** —— 后端收到订阅后立刻推送当前状态，
     * 此时 `evalCallback("__onScrapeState", …)` 找不到函数，
     * 那次推送就静默丢了。
     *
     * 后果：刮削中途失败，后端已进 Failed 态，页面却永远停在
     * 「正在识别文件 57/126」不动 —— 用户以为还在跑，实际早结束了。
     *
     * 页面初始化完成后调一次这个补上，不依赖推送时序。
     */
    @JavascriptInterface
    fun scrapeStateNow(): String = onScrapeStateNow()

    /**
     * 确认终态已展示完（Done/Failed/Cancelled），让后端清回 Idle。
     * 不调的话终态是粘性的，每次进页面都会重弹完成提示。
     */
    @JavascriptInterface
    fun ackScrape() = onAckScrape()

    /** 保存 TMDB 凭证（设置页输入框提交）。返回 `{"ok":…}`。 */
    @JavascriptInterface
    fun saveTmdbKey(key: String): String = onSaveTmdbKey(key)

    /**
     * 设置识别方式（原生 native / AI ai）。
     *
     * 模式选择已从媒体库刮削面板搬到设置页 —— 那里选中后写到
     * ScrapeMode 持久化，媒体库点刮削时读同一个值。
     */
    @JavascriptInterface
    fun setScrapeMode(id: String): String = onSetScrapeMode(id)

    /**
     * 应用 AI 提议：把用户勾选的那几组写成真实绑定。
     *
     * ## 为什么必须有（真机缺口）
     *
     * AI 刮削跑完只把提议放在内存里，早先的前端只拿到一个
     * `count`，既看不到内容、也没有「接受」这个动作 ——
     * 提议下次刮削就被清掉，AI 那一轮的成果等于白跑。
     *
     * @param indices 勾选的提议下标，逗号分隔（对应 proposals 数组）
     * @return JSON：applied 条数 + 每条改绑明细
     */
    @JavascriptInterface
    fun acceptProposals(indices: String): String = onAcceptProposals(indices)

    /** 忽略全部提议（不落盘）。 */
    @JavascriptInterface
    fun rejectProposals(): String = onRejectProposals()

    /**
     * 设置「启动时清理旧解压副本」。
     *
     * 云解压体系的一部分：解压产物会占用户容量，
     * 开了这个开关后每次启动只清掉账本里记的那批。
     */
    @JavascriptInterface
    fun setAutoClean(enabled: Boolean): String = onSetAutoClean(enabled)

    /**
     * 执行转存（save 页点「转存到当前文件夹」）。
     *
     * 结果异步推给 `window.__onSaveResult`：
     * 成功 → 页面切 done 态；失败 → 切 failed 态显示真实原因。
     */
    @JavascriptInterface
    fun doSave() = onDoSave()

    /**
     * 浏览分享目录（分享浏览页）。
     *
     * 参数 shareUrl 是搜索结果里的分享链接，fid 是分享内的目录 fid
     * （`"0"` 是根）。结果异步推给 `window.__onShareListing`。
     */
    @JavascriptInterface
    fun listShare(shareUrl: String, fid: String) = onListShare(shareUrl, fid)

    /** 转存分享里的某个条目。结果推 `window.__onSaveResult`。 */
    @JavascriptInterface
    fun saveShareEntry(shareUrl: String, fid: String) = onSaveShareEntry(shareUrl, fid)

    /**
     * 批量转存分享里的多个条目。
     *
     * @param entriesJson [{fid,fidToken,name,size,isDir},…]
     * @param toPdirFid 目标网盘文件夹 fid（"0" 是根目录）
     * 结果推 `window.__onSaveResult`。
     */
    @JavascriptInterface
    fun saveShareEntries(shareUrl: String, entriesJson: String, toPdirFid: String) =
        onSaveShareEntries(shareUrl, entriesJson, toPdirFid)

    /**
     * 重命名文件或文件夹。
     *
     * sourceId 是当前源的 id（quark / webdav:1 / smb:1）。
     * 只有夸克支持重命名 —— 外部源的 fid 是路径，
     * quark.rename 必然失败，还会弹误导性的「请先登录夸克」。
     *
     * 结果异步推给 `window.__onRenameResult`：
     * 成功 → 页面刷新目录；失败 → 弹层里显示原因。
     */
    @JavascriptInterface
    fun rename(fid: String, newName: String, sourceId: String) = onRename(fid, newName, sourceId)

    /* ============ 全量适配：杂项能力 ============ */

    /** AI 配置现状。 */
    @JavascriptInterface
    fun aiConfig(): String = onAiConfig()

    /** 保存 AI 配置（provider / baseUrl / apiKey / model）。 */
    @JavascriptInterface
    fun saveAiConfig(provider: String, baseUrl: String, apiKey: String, model: String): String =
        onSaveAiConfig(provider, baseUrl, apiKey, model)

    /**
     * 测试 AI 连通性。结果推 `window.__onAiTest`。
     *
     * 带上表单当前值：用户填完 Key 不点保存，直接测也要能用。
     * 参数顺序必须与 settings.js 的调用完全一致 —— WebView 的
     * @JavascriptInterface 参数对不上会报 Method not found。
     */
    @JavascriptInterface
    fun testAi(provider: String, baseUrl: String, apiKey: String, model: String) =
        onTestAi(provider, baseUrl, apiKey, model) { json -> push("__onAiTest", json) }

    /** 拉取可用模型列表（同样吃表单当前值）。结果推 `window.__onAiModels`。 */
    @JavascriptInterface
    fun listAiModels(provider: String, baseUrl: String, apiKey: String, model: String) =
        onAiModels(provider, baseUrl, apiKey, model) { json -> push("__onAiModels", json) }

    /**
     * AI 优化字幕。
     *
     * 异步跑，过程与结果都推 `window.__onSubtitlePolish`：
     *   {event:"progress", done, total}        进度
     *   {event:"batch", index, total, ...}     每批概况（含改动样本）
     *   {event:"done", vttPath, stats}         完成，给出新字幕路径
     *   {event:"error", error}                 失败
     */
    @JavascriptInterface
    fun polishSubtitle(trackUrl: String) =
        onPolishSubtitle(trackUrl) { json -> push("__onSubtitlePolish", json) }

    /** 检查更新。结果推 `window.__onUpdateCheck`。 */
    @JavascriptInterface
    fun checkUpdate() = onCheckUpdate { json -> push("__onUpdateCheck", json) }

    /**
     * 启动自动检测专用：把一次 checkUpdate 的结果直接推给页面。
     *
     * 和 [checkUpdate] 的区别：这个不重新发请求 ——
     * 调用方（MainActivity 启动检测）已经查过、判过忽略，
     * 拿着现成 JSON 推过来即可。手动检查走原 [checkUpdate]，
     * 不受忽略记忆影响。
     */
    fun pushUpdateCheck(json: String) {
        push("__onUpdateCheck", json)
    }

    /** 下载并安装新版本。进度推 `__onUpdateProgress`，结果推 `__onUpdateResult`。 */
    @JavascriptInterface
    fun downloadAndInstall(apkUrl: String) = onUpdateDownload(
        apkUrl,
        { json -> push("__onUpdateProgress", json) },
        { json -> push("__onUpdateResult", json) },
    )

    /**
     * 忽略某个版本：启动自动检测下次不再弹该版本。
     *
     * 手动检查更新不受影响（仍可查到、仍可更新），
     * 装上该版本后忽略记忆自然失效（见 UpdatePrefs.shouldAutoPrompt）。
     */
    @JavascriptInterface
    fun ignoreUpdate(version: String) {
        if (version.isNotBlank()) onIgnoreUpdate(version)
    }

    /** 当前版本号（同步，页面一进来就能显示）。 */
    @JavascriptInterface
    fun appVersion(): String {
        return runCatching {
            val ctx = appContext ?: return "{}"
            val pm = ctx.packageManager
            val v = pm.getPackageInfo(ctx.packageName, 0).versionName ?: ""
            org.json.JSONObject().put("version", v).toString()
        }.getOrElse { "{}" }
    }

    /** 自建源列表。 */
    @JavascriptInterface
    fun externalSources(): String = onExternalSources()

    /** 启用 / 停用自建源。 */
    @JavascriptInterface
    fun setSourceEnabled(id: String, enabled: Boolean): String = onSetSourceEnabled(id, enabled)

    /** 移除自建源。 */
    @JavascriptInterface
    fun removeSource(id: String): String = onRemoveSource(id)

    /** 清空搜索历史。 */
    @JavascriptInterface
    fun clearSearchHistory(): String = onClearSearchHistory()

    /** 视频缩略图（base64）。结果推 `window.__onThumb`。 */
    @JavascriptInterface
    fun thumbnail(fid: String) = onThumbnail(fid) { json -> push("__onThumb", json) }

    /* ============ 全量适配：纠错与重新识别 ============ */

    /** 搜 TMDB 候选。结果推 `window.__onCorrectSearch`。 */
    @JavascriptInterface
    fun correctSearch(keyword: String) = onCorrectSearch(keyword) { json ->
        push("__onCorrectSearch", json)
    }

    /** 换 TMDB 归属。结果推 `window.__onCorrectResult`。 */
    @JavascriptInterface
    fun correctRebind(tmdbId: Int, newTmdbId: Int, title: String, mediaType: Int) =
        onCorrectRebind(tmdbId, newTmdbId, title, mediaType) { json ->
            push("__onCorrectResult", json)
        }

    /** 改分类（movie / tv / variety）。结果推 `window.__onCorrectResult`。 */
    @JavascriptInterface
    fun correctCategory(tmdbId: Int, category: String) =
        onCorrectCategory(tmdbId, category) { json -> push("__onCorrectResult", json) }

    /** 降级到「其他视频」。结果推 `window.__onCorrectResult`。 */
    @JavascriptInterface
    fun correctMoveOther(tmdbId: Int) =
        onCorrectMoveOther(tmdbId) { json -> push("__onCorrectResult", json) }

    /** 重新识别单部。结果推 `window.__onRescanResult`。 */
    @JavascriptInterface
    fun rescanWork(tmdbId: Int) =
        onRescanWork(tmdbId) { json -> push("__onRescanResult", json) }

    /** 「其他视频」条目认领成影视。结果推 `window.__onCorrectResult`。 */
    @JavascriptInterface
    fun claimOther(fid: String, tmdbId: Int, title: String, mediaType: Int) =
        onClaimOther(fid, tmdbId, title, mediaType) { json ->
            push("__onCorrectResult", json)
        }

    /** 「其他视频」列表。 */
    @JavascriptInterface
    fun otherMedia(): String = onOtherMedia()

    companion object {
        const val JS_NAME = "AndroidBridge"
    }
}

