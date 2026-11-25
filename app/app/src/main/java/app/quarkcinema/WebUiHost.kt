package app.quarkcinema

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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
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
    onPlay: (String, String) -> Unit = { _, _ -> },
    onListDir: (fid: String, sourceId: String, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
    onSearch: (keyword: String, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    onSaveFolders: (fid: String, deliver: (String) -> Unit) -> Unit =
        { _, deliver -> deliver("{}") },
    onLoadSeason: (tmdbId: Int, season: Int, deliver: (String) -> Unit) -> Unit =
        { _, _, deliver -> deliver("{}") },
    onPageChanged: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val webRef = remember { mutableStateOf<WebView?>(null) }
    val historyState = remember { mutableIntStateOf(0) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val context = LocalContext.current

    fun navigateOrBack(fallbackHref: String, tryHistoryBack: Boolean) {
        mainHandler.post {
            val wv = webRef.value ?: return@post
            if (tryHistoryBack && wv.canGoBack()) {
                wv.goBack()
            } else {
                wv.loadUrl(resolveAssetUrl(fallbackHref))
            }
        }
    }

    LaunchedEffect(active, webRef.value) {
        val wv = webRef.value ?: return@LaunchedEffect
        if (active) wv.onResume() else wv.onPause()
    }

    DisposableEffect(Unit) {
        onDispose {
            webRef.value?.destroy()
            webRef.value = null
        }
    }

    BackHandler(enabled = active && historyState.intValue > 0) {
        navigateOrBack("home.html", tryHistoryBack = true)
    }

    val effectiveBridge = remember(bridge) {
        val appCtx = context.applicationContext
        fun evalCallback(fn: String, json: String) {
            mainHandler.post {
                val arg = jsString(json)
                webRef.value?.evaluateJavascript("window.$fn && window.$fn($arg);", null)
            }
        }

        WebBridge(
            onDepthChanged = { d -> mainHandler.post { historyState.intValue = d } },
            onNavigate = { href -> navigateOrBack(href, tryHistoryBack = false) },
            onGoBack = { fallback -> navigateOrBack(fallback, tryHistoryBack = true) },
            onGetTheme = { AppTheme.mode.webThemeName() },
            onSetTheme = { value ->
                mainHandler.post { ThemeMode.byWebName(value)?.let { AppTheme.set(appCtx, it) } }
            },
            onCatalog = { data?.catalog() ?: "{}" },
            onWork = { id -> data?.work(id) ?: "{}" },
            onAccount = { data?.account() ?: "{}" },
            onOthers = { data?.others() ?: "{}" },
            onSources = { data?.sources() ?: "{}" },
            onImageUrl = { p, s -> data?.imageUrl(p, s) ?: "" },
            onHero = { data?.hero() ?: "{}" },
            onSettings = { data?.settings() ?: "{}" },
            onClearCache = { runCatching { PlayCache.clear(appCtx) }.getOrDefault(0L) },
            onDev = { data?.dev() ?: "{}" },
            onCrumbs = { data?.crumbs() ?: "{}" },
            onSaveContext = { data?.saveContext() ?: "{}" },
            onSaveFoldersRequest = { fid ->
                onSaveFolders(fid) { json -> evalCallback("__onSaveDirs", json) }
            },
            onLoadSeasonRequest = { tmdbId, season ->
                onLoadSeason(tmdbId, season) { json -> evalCallback("__onSeasonEpisodes", json) }
            },
            onPlay = { fid, name ->
                mainHandler.post { if (fid.isNotBlank()) onPlay(fid, name) }
            },
            onListDir = { fid, sourceId ->
                onListDir(fid, sourceId) { json -> evalCallback("__onDir", json) }
            },
            onSearch = { keyword ->
                onSearch(keyword) { json -> evalCallback("__onSearch", json) }
            },
        )
    }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                webRef.value = this
                isFocusable = true
                isFocusableInTouchMode = true
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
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
                        val allowed = url.startsWith(ASSET_BASE) ||
                            url.startsWith("data:") ||
                            url.startsWith("https://image.tmdb.org/")
                        return if (allowed) null else WebResourceResponse("text/plain", "utf-8", null)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.let {
                            BridgeAssets.inject(it, url)
                            historyState.intValue = if (it.canGoBack() && !isRootAssetUrl(url)) 1 else 0
                        }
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

                addJavascriptInterface(effectiveBridge, WebBridge.JS_NAME)
                loadUrl(buildStartUrl(startPage, startState))
            }
        },
    )
}

private const val ASSET_BASE = "file:///android_asset/ui/"
private val ROOT_ASSET_PAGES = setOf("index.html", "home.html", "drive.html", "settings.html")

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
    )

    fun inject(view: WebView, url: String?) {
        val appCtx = view.context.applicationContext
        val css = read(appCtx, "runtime.css")
        val core = read(appCtx, "bridge-core.js")
        val pageScript = PAGE_SCRIPTS[pageBaseName(url)]?.let { read(appCtx, it) }.orEmpty()

        val cssLoader = if (css.isNotEmpty()) {
            """
            (function(){
              var id = 'qc-runtime-css';
              var el = document.getElementById(id) || document.createElement('style');
              el.id = id;
              el.textContent = ${jsString(css)};
              if (!el.parentNode && document.head) document.head.appendChild(el);
            })();
            """.trimIndent()
        } else {
            ""
        }

        val bundle = buildString {
            if (cssLoader.isNotEmpty()) appendLine(cssLoader)
            if (core.isNotEmpty()) appendLine(core)
            if (pageScript.isNotEmpty()) appendLine(pageScript)
        }
        if (bundle.isNotEmpty()) {
            view.evaluateJavascript(bundle, null)
        }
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
    private val onDepthChanged: (Int) -> Unit = {},
    private val onNavigate: (String) -> Unit = {},
    private val onGoBack: (String) -> Unit = {},
    private val onGetTheme: () -> String = { "teal" },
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
    private val onCrumbs: () -> String = { "{}" },
    private val onSaveContext: () -> String = { "{}" },
    private val onSaveFoldersRequest: (String) -> Unit = {},
    private val onLoadSeasonRequest: (Int, Int) -> Unit = { _, _ -> },
    private val onPlay: (String, String) -> Unit = { _, _ -> },
    private val onListDir: (String, String) -> Unit = { _, _ -> },
    private val onSearch: (String) -> Unit = {},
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

    @JavascriptInterface
    fun settings(): String = onSettings()

    @JavascriptInterface
    fun clearCache(): Long = onClearCache()

    @JavascriptInterface
    fun dev(): String = onDev()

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

    @JavascriptInterface
    fun play(fid: String, name: String) = onPlay(fid, name)

    @JavascriptInterface
    fun getTheme(): String = onGetTheme()

    @JavascriptInterface
    fun setTheme(value: String) = onSetTheme(value)

    companion object {
        const val JS_NAME = "AndroidBridge"
    }
}
