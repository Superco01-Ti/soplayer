package app.soplayer

import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import androidx.activity.ComponentActivity
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * 配色一律从主题读，不写死。
 *
 * ## 为什么用 @Composable getter 而不是字段
 *
 * 这些名字在 SearchPage 里被引用了二十多处。全改成 `colors.xxx`
 * 是一次大面积无意义 diff，还容易漏一处就留下一个写死的深色。
 *
 * 定义成 `@Composable get()` 之后调用点一个字都不用动：
 * 读 `TextMain` 时进组合、拿当前主题的值。换主题整棵树重组，
 * 颜色自然跟着换。
 *
 * 前提是只在 composable 上下文里读 —— 本文件确实如此。
 */
private val Bg: Color @Composable get() = LocalAppColors.current.bg
private val Card: Color @Composable get() = LocalAppColors.current.surface
private val Accent: Color @Composable get() = LocalAppColors.current.accent
private val TextMain: Color @Composable get() = LocalAppColors.current.textMain
private val TextDim: Color @Composable get() = LocalAppColors.current.textDim
private val Warn: Color @Composable get() = LocalAppColors.current.warning
private val Danger: Color @Composable get() = LocalAppColors.current.danger
private val Ok: Color @Composable get() = LocalAppColors.current.success

class MainActivity : ComponentActivity() {

    /**
     * 启动时可以直接带一个关键词，用于自动化测试与将来的分享跳转。
     *
     * `adb shell am start -n app.soplayer/.MainActivity -e keyword 繁花`
     *
     * 原因是 adb 的 `input text` 传不了中文 —— 设备没装 ADBKeyboard 时
     * 没法用模拟输入验证搜索。走 Intent extra 绕开这个限制。
     */
    private var initialKeyword: String = ""

    private val viewModel: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        /*
         * 载入播放器可调参数。
         *
         * 必须在任何 Composable 读 PlayerConfig 之前完成，
         * 否则首帧会用默认值、然后闪一下变成配置值。
         */
        PlayerConfig.load(this)

        /*
         * 恢复「上次同步走了哪条路」。
         *
         * 开发者模式最常用的场景是「刚才刮削不对劲，打开看看」——
         * 而那时往往已经重启过 App。不落盘的话这里只会显示「未运行」。
         */
        SyncTrace.attach(this)

        /*
         * 恢复开发者模式调试开关的副作用。
         *
         * `persist_logs` 存的是布尔值，但真正写文件要靠
         * DevLog.setPersistFile 注入路径 —— 那个调用只在点开关那一刻发生。
         * 不在这里补一次的话，重启后开关回显 true，日志却没落盘
         * （存住了但没生效，比存不住更隐蔽）。
         */
        DevMode.restore(this)

        /*
         * 开启免编译调参通道（仅 debug）。
         *
         *   adb shell am broadcast -a app.qc.config --es k subtitleScale --ef v 1.4
         *
         * 改完立刻生效，省掉一轮 50 秒的编译+安装+起播。
         */
        ConfigChannel.install(this)

        /**
         * 只有系统回收进程后重建时才恢复状态。
         *
         * savedInstanceState 为 null 说明是全新启动（用户主动杀 app 后
         * 重开、或首装）—— 那种情况用户期望干净开始，只保留登录态。
         */
        viewModel.restoreIfRecreated(savedInstanceState != null)

        initialKeyword = intent?.getStringExtra(EXTRA_KEYWORD).orEmpty()

        /**
         * 直接播放某个 fid。
         *
         * 用途有两个：
         *   1. 深链：从别处带着 fid 跳进来直接播（将来网页/分享会用到）
         *   2. 排查问题时不依赖点击坐标 —— 自动化脚本能确定性地复现播放
         *
         * `adb shell am start -n app.soplayer/.MainActivity -e playFid <fid>`
         */
        intent?.getStringExtra(EXTRA_PLAY_FID)?.takeIf { it.isNotBlank() }?.let {
            viewModel.requestDirectPlay(it)
        }

        /* 系统「用其他应用打开」：把 URI 记下来，由 AppRoot 构造播放会话 */
        handleExternalView(intent)

        /*
         * 通知权限（Android 13+）。
         *
         * ## 为什么要在这里主动要
         *
         * 播放时用前台服务挂媒体通知，系统岛 / 锁屏的控制入口就是那个通知。
         * Android 13 起通知是运行时权限：不授予时服务仍能跑（前台态成立），
         * 但用户完全看不到通知 —— 也就没有任何后台控制入口，
         * 表现就是「说好的岛没出来」，而且不报任何错。
         *
         * 启动时问一次（用户拒绝后再问系统不会弹，属正常行为），
         * 不阻断任何功能，也不写在播放路径里打断起播。
         */
        requestNotificationPermissionIfNeeded()

        enableEdgeToEdge()
        // 主题是长期偏好，启动时读一次
        AppTheme.load(this)
        setContent {
            /*
             * 主题包裹。
             *
             * `LocalAppColors` 用 staticCompositionLocalOf 提供，
             * 换主题时整棵树重组一次 —— 这正是我们要的效果，
             * 而 static 版本比 dynamic 版本在这个场景下更省。
             */
            val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
            val colors = AppTheme.resolve(systemDark)

            androidx.compose.runtime.CompositionLocalProvider(
                LocalAppColors provides colors,
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = colors.bg) {
                    /*
                     * 入口在 AppRoot：它负责「播放页原生 / 其余 WebView」的分流，
                     * 而且 `playVideo` 是它的局部函数（依赖 registry / cookie /
                     * 字幕逻辑），在这一层拿不到。
                     */
                    AppRoot(viewModel = viewModel, initialKeyword = initialKeyword)
                }
            }
        }
    }

    /**
     * App 已在运行时又收到新 intent（深链二次触发）。
     *
     * 不加这个的话，`am start` 一句 "intent has been delivered to currently
     * running top-most instance" 就把深链吞了 —— 表现是"点了没反应"，
     * 排查时极易误判成代码没生效。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val fid = intent.getStringExtra(EXTRA_PLAY_FID)
        android.util.Log.d("MainActivity", "onNewIntent fid=$fid")
        fid?.takeIf { it.isNotBlank() }?.let {
            viewModel.requestDirectPlay(it)
            android.util.Log.d("MainActivity", "requestDirectPlay tick=${viewModel.directPlayTick}")
        }
        /* 已在运行时又被「打开方式」唤起 */
        handleExternalView(intent)
        /* 更新通知点进来：已在前台，直接拉起安装 */
        handleUpdateInstallIntent(intent)
    }

    /**
     * 更新下载完成的通知点进来时拉起安装器。
     *
     * ## 为什么在这里
     *
     * 后台下载完不自动弹安装（平台也限制后台拉 Activity），
     * 所以完成态只挂在系统通知上：点通知 → 进 App → 到这里
     * 才真正执行 installApk。用户切回前台没点通知时，
     * 下次点通知或手动检查更新仍能装（APK 还在 cacheDir/updates）。
     */
    private fun handleUpdateInstallIntent(intent: Intent?) {
        if (intent?.action != UpdateDownloader.ACTION_INSTALL) return
        val path = intent.getStringExtra(UpdateDownloader.EXTRA_APK_PATH).orEmpty()
        if (path.isBlank()) return
        runCatching { WebSupport.installApkStatic(this, path) }
            .onFailure { e ->
                android.util.Log.w("MainActivity", "拉起安装失败：${e.message}")
            }
    }

    /**
     * 系统「用其他应用打开」的媒体：记下 URI 名称，交给 AppRoot 建会话。
     *
     * `data` 为空、或不是 VIEW 的都忽略（点图标启动、深链 extra 走别的路）。
     */
    private fun handleExternalView(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val scheme = uri.scheme.orEmpty()
        if (scheme !in setOf("content", "file", "http", "https")) return
        /* 显示名优先用 ContentResolver 查到的文件名（file:// 取路径末段） */
        val name = runCatching {
            if (scheme == "content") {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                }
            } else {
                null
            }
        }.getOrNull()
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "外部媒体"
        android.util.Log.i("MainActivity", "外部打开: $uri name=$name")
        viewModel.requestExternalPlay(uri.toString(), name)
    }

    /**
     * Android 13+ 的通知权限。
     *
     * ## 不申请会怎样
     *
     * 播放时前台服务照常运行、`startForeground` 也不报错，
     * 但通知不显示 —— 系统岛、锁屏、通知栏全都看不到，
     * 用户眼里就是「后台控制没做出来」。这类失败不抛异常，
     * 所以必须主动申请，不能等它自己好。
     *
     * 拒绝也不影响播放；下次启动会再问一次（系统在用户选择
     * 「不再询问」后不再弹窗，属平台行为）。
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) return
        runCatching {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFICATION,
            )
        }.onFailure { e ->
            android.util.Log.w("MainActivity", "申请通知权限失败：${e.message}")
        }
    }

    companion object {
        const val EXTRA_KEYWORD = "keyword"
        const val EXTRA_PLAY_FID = "playFid"

        /** 通知权限的请求码。 */
        private const val REQ_NOTIFICATION = 1001
    }
}

/**
 * 把夸克的报错原文翻成人话。
 *
 * ## 为什么需要
 *
 * 夸克的重名报错是 `file is doloading[存在同名文件]（code=23008）`
 * —— 英文 + 方括号 + 错误码。原样上屏用户看不懂，
 * 只能看到一串乱码般的报错。已知的那几种翻成一句话，
 * 认不出来的原样返回（至少不丢信息）。
 */
private fun renameErrorText(raw: String?): String {
    val msg = raw.orEmpty()
    return when {
        msg.contains("存在同名文件") || msg.contains("23008") ->
            "已经有同名的文件了，换个名字试试"
        msg.contains("名字不能为空") -> "名字不能为空"
        msg.contains("不能包含 /") -> "名字不能包含 /"
        msg.contains("非法字符") -> "名字里有不能用的字符"
        msg.isBlank() -> "重命名失败"
        else -> msg
    }
}

/** 纠错失败时的统一响应。 */
private fun correctError(message: String): String = org.json.JSONObject().apply {
    put("ok", false)
    put("error", message)
}.toString()

@Composable
private fun AppRoot(viewModel: AppViewModel, initialKeyword: String = "") {
    val context = androidx.compose.ui.platform.LocalContext.current
    val store = remember { CookieStore(context) }
    val kuakeku = remember { KuakekuClient() }
    val quark = remember { QuarkApi() }
    val registry = remember { SourceRegistry(context, quark) { store.cookie } }
    /*
     * 夸克昵称给源标签用（`夸克 · 零一`）。
     * registry 不持有 CookieStore，由这里注入取值方式。
     */
    remember(store) { registry.nicknameOf = { store.nickname } }

    /*
     * Web 页面的数据供给。
     *
     * 整个 AppRoot 生命周期只建一份 —— 里面的 catalog 构建会读
     * ScrapeStore 的内存缓存，每次重组新建一份等于把缓存全丢掉。
     */
    val webData = remember(viewModel) { WebData(viewModel) }
    /* 转存业务流程（解析分享 → 挑源条目 → saveToDrive），和 UI 解耦 */
    val saveService = remember(viewModel, quark) { SaveService(quark, viewModel) }
    /* 杂项能力：AI 配置 / 自建源 / 缩略图 / 搜索历史 */
    val webSupport = remember(viewModel, quark) { WebSupport(viewModel, quark) }

    /**
     * 按 tmdbId 从媒体库里找作品。
     *
     * 纠错的对象就是媒体库里的一部作品 —— 页面传 tmdbId 回来，
     * 这里再从聚结果里定位到它（含 sources，纠错要改的就是它们）。
     */
    fun findWork(tmdbId: Int): MediaLibrary.Work? {
        val scrape = viewModel.scrape
        val cat = scrape.library.buildCatalog(
            bindings = scrape.store.allSeries(),
            files = scrape.store.allFiles(),
            /*
             * 刻意不传 excludeSourceIds：纠错/重扫要能定位到所有作品，
             * 包括当前登录态下隐藏的源（否则退出登录就连纠错都做不了）。
             * 展示层隐藏只作用于 WebData 的几个读接口。
             */
        )
        return (cat.movies + cat.tvShows + cat.variety + cat.others)
            .firstOrNull { it.tmdbId == tmdbId }
    }

    /* 纠错业务逻辑（纯 Kotlin，与 Composable 共用同一份） */
    val correctService = remember(viewModel, quark, registry) {
        CorrectService(
            components = viewModel.scrape,
            listDir = { fid ->
                /* 降级到「其他」前要复核目录里有没有视频 */
                quark.listDrive(store.cookie, fid)
            },
            listSourceDir = { sourceId, fid ->
                if (sourceId == SourceRegistry.QUARK_ID) {
                    quark.listDrive(store.cookie, fid)
                } else {
                    registry.get(sourceId)?.listDir(fid) ?: emptyList()
                }
            },
        )
    }

    val scope = rememberCoroutineScope()

    /*
     * 启动自动检测更新。
     *
     * ## 流程
     *
     * App 启动后延迟 1.2 秒查一次（不挡首帧）。有新版且未忽略过该版本时，
     * 把结果推给当前页面（更新面板走既有 __onUpdateCheck 通道，
     * 和手动检查同一套 UI）。
     *
     * 点「忽略」记版本号（UpdatePrefs.ignoredVersion），
     * 装上该版本后 shouldAutoPrompt 自然失效（current==latest）；
     * 手动检查更新不受忽略影响。
     *
     * ## 就绪竞态（真机踩坑）
     *
     * 推送函数由 WebUiHost 的 onUpdateCheckReady 回填，
     * WebView 还没创建完时它为 null。早先直接 `?.invoke` 跳过，
     * 这次启动就永远不弹了（日志只有「查到了」没有后续）。
     *
     * 现在：查到结果先存进 pendingUpdateJson；推送函数就绪时
     * 若有待推结果立刻补推一次。只推一次，推完清空。
     */
    var pushUpdateCheck by remember { mutableStateOf<((String) -> Unit)?>(null) }
    var pendingUpdateJson by remember { mutableStateOf<String?>(null) }

    /* 推送函数就绪（WebView 创建完）→ 补推一次待推的检查结果 */
    LaunchedEffect(pushUpdateCheck) {
        val fn = pushUpdateCheck ?: return@LaunchedEffect
        val pending = pendingUpdateJson ?: return@LaunchedEffect
        pendingUpdateJson = null
        fn.invoke(pending)
    }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(1200)
        val json = withContext(kotlinx.coroutines.Dispatchers.IO) {
            webSupport.checkUpdate()
        }
        val d = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return@LaunchedEffect
        if (!d.optBoolean("ok") || !d.optBoolean("hasUpdate")) return@LaunchedEffect
        val latest = d.optString("latest")
        val current = d.optString("current")
        if (latest.isBlank() || d.optString("apkUrl").isBlank()) return@LaunchedEffect
        val prefs = UpdatePrefs(context)
        if (!prefs.shouldAutoPrompt(latest, current)) {
            android.util.Log.i("UpdateCheck", "自动检测：$latest 已被忽略，本次不弹")
            return@LaunchedEffect
        }
        val fn = pushUpdateCheck
        if (fn != null) {
            fn.invoke(json)
        } else {
            android.util.Log.i("UpdateCheck", "自动检测：页面未就绪，结果暂存待补推")
            pendingUpdateJson = json
        }
    }
    /*
     * 资源检测代次：关开关/新搜索时递增，正在跑的循环据此停下。
     * 放 AppRoot 内（WebUiHost 调用同在这里），协程捕获的是 .intValue 快照。
     */
    val checkGeneration = remember { mutableIntStateOf(0) }

    /*
     * 刮削状态订阅的 Job。
     *
     * 页面重新订阅时要先取消旧的 —— 否则每进一次媒体库就多一个
     * collector 往同一个 WebView 推状态，重复且泄漏。
     */
    /*
     * 刮削状态订阅表：每个订阅它的 WebView 一条 collector
     * （见下面的 subscribeScrapeState 处理）。
     *
     * ## 为什么是表不是单个 Job（真机 bug）
     *
     * 早先只留一个 collector：谁后订阅就取消前一个 —— 首页预加载时
     * 订阅了，切去「全部」分类页后订阅被抢走，回首页再点刮削时
     * 推送全发往分类页，首页从不重绘（海报看不到流式出现）。
     *
     * 键是 WebUiHost 里每个 WebView 固定的 deliver 回调对象（按身份），
     * 值是该订阅的 Job。同一 WebView 重载重复订阅时按同一个 deliver 去重。
     */
    val scrapeCollectors = remember {
        java.util.concurrent.ConcurrentHashMap<(String) -> Unit, kotlinx.coroutines.Job>()
    }
    DisposableEffect(Unit) {
        onDispose {
            scrapeCollectors.values.forEach { it.cancel() }
            scrapeCollectors.clear()
        }
    }

    var busyText by remember { mutableStateOf<String?>(null) }
    var transientError by remember { mutableStateOf<String?>(null) }

    /*
     * 本机音视频的读媒体权限。
     *
     * 授权结果要能传回页面（页面据此重拉列表），所以用版本号驱动
     * WebUiHost 里的 LaunchedEffect 推 window.__onLocalMediaPermission。
     */
    var localMediaVersion by remember { mutableIntStateOf(0) }
    var localMediaGranted by remember { mutableStateOf(false) }
    val localMediaPermLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        localMediaGranted = grants.values.any { it }
        localMediaVersion += 1
    }

    /*
     * 播放缓存占用。
     *
     * 进入首页时量一次、清理后再量一次。不做定时刷新 ——
     * 播放过程中这个数字一直在变，实时显示反而让人盯着看它跳动，
     * 而用户真正需要的只是「占了多少、要不要清」。
     */
    var cacheBytes by remember { mutableStateOf(0L) }

    LaunchedEffect(Unit) {
        cacheBytes = withContext(Dispatchers.IO) { PlayCache.usedBytes(context) }
    }

    /*
     * 启动时的云解压清理（可选功能）。
     *
     * ## 三个前提，缺一不跑
     *
     * ① 用户**明确勾选**了开关（默认关闭）
     * ② 已登录夸克（清理要走网盘接口）
     * ③ 账本里确实有自己解压出来的记录
     *
     * ## 为什么放在启动
     *
     * 解压产物只在「看那部片」期间有用。下次打开 App 时它们
     * 既占容量又没意义 —— 这是最自然的清理时机，也符合
     * 「播完后清理」的语义（播完 → 退出 → 下次启动清掉）。
     *
     * 静默执行、不打断用户；失败也不提示（下次启动再试）。
     */
    LaunchedEffect(Unit) {
        val cfg = ArchiveConfig(context)
        if (!cfg.autoCleanOnStart) return@LaunchedEffect
        if (!store.hasCookie) return@LaunchedEffect

        val ledger = ArchiveLedger(context)
        if (ledger.count() == 0) return@LaunchedEffect

        withContext(Dispatchers.IO) {
            runCatching {
                val svc = ArchiveService(context, quark, ledger)
                val n = svc.cleanAll(store.cookie)
                if (n > 0) Log.i("Archive", "启动清理：删掉 $n 个云解压产物")
            }.onFailure {
                Log.w("Archive", "启动清理失败（下次再试）：${it.message}")
            }
        }
    }

    val cacheInfo = if (cacheBytes > 0) {
        "已用 ${PlayCache.formatSize(cacheBytes)} · 上限 " +
            PlayCache.formatSize(PlayCache.capacityBytes(context))
    } else {
        "看过的片段会缓存到本地，重看秒开"
    }    // 登录态变化要能触发重组，所以单独用一个版本号
    var sessionVersion by remember { mutableStateOf(0) }

    /*
     * 把源列表绑给 ViewModel / ScrapeRunner。
     *
     * ## 为什么放在 Activity 层而不是媒体库页
     *
     * 用户删掉一个源（比如移除 WebDAV）后，媒体库不该再显示它的内容 ——
     * 绑定表里的 `webdav:1` 记录还留着（保留历史），但点进去源都没了。
     *
     * 如果绑定放在媒体库页里，只有进过那个页面才生效：用户删完源
     * 直接回媒体库，看到的还是旧数据。放在这里，任何页面读到的
     * 都是当前真实源列表。
     */
    LaunchedEffect(sessionVersion) {
        viewModel.bindScrapeSources { registry.all() }
    }

    /*
     * 调试服务在 Activity 层 attach。
     *
     * ## 为什么不放在开发者模式页
     *
     * 那个页面要手动进入才 attach —— 意味着「App 刚启动时
     * 调不到接口」，而这恰恰是最需要观察的时候（启动即刮削）。
     *
     * 放在这里，只要用户在设置里开过开关，启动就自动监听。
     */
    LaunchedEffect(Unit) {
        DevServerHolder.attach(
            context,
            DevHandlers(
                context = context.applicationContext,
                components = viewModel.scrape,
                viewModel = viewModel,
                quark = quark,
                cookieOf = { store.cookie },
            ),
        )
    }

    /**
     * 系统返回键的逐级回退。
     *
     * ## 之前为什么退不出 App
     *
     * 上一版是 `BackHandler(enabled = true) { viewModel.onBackPressed() }` ——
     * 无条件拦截，并且**丢掉了返回值**。
     *
     * `onBackPressed()` 返回 false 的意思是「我不处理，交给系统」，
     * 但因为 BackHandler 已经把事件吃下来了，系统永远收不到 ——
     * 表现就是：在主页按返回、滑动返回，全都没反应，App 卡在那里。
     *
     * ## 现在的判据：只在自己还有退路时才拦截
     *
     * `canGoBack` 为 true（在播放页/网盘/子目录）→ 拦截，逐级后退。
     * 为 false（已在搜索主页）→ **不注册 BackHandler**，让系统的
     * 返回手势/返回键正常退出 App。
     *
     * 这样「逐级返回」和「回到桌面」两个诉求都满足。
     */
    val canGoBack = viewModel.canGoBack()

    BackHandler(enabled = canGoBack) {
        viewModel.onBackPressed()
    }

    /** 登录走独立 Activity（WebView + 输入法在 Compose 里不工作）。 */
    val launchLogin = rememberLoginLauncher { cookie ->
        scope.launch {
            val account = SessionProbe.probe(cookie)
            /*
             * 会员与容量单独取一次。
             *
             * 它和账号信息不在同一个接口上 —— `/account/info` 只给
             * 昵称头像，会员类型和容量在 `drive-member-h.quark.cn`。
             * 失败不阻断登录（返回 null），只是少显示容量那一行。
             */
            val member = SessionProbe.fetchMember(cookie)
            store.saveSession(cookie, account, member)
            sessionVersion += 1
            transientError = null
        }
    }

    /**
     * 当前正在跑的搜索任务。
     *
     * ## 为什么必须留一个引用
     *
     * 流式搜索会持续几十秒。用户中途改词再搜一次，旧任务不会自己停 ——
     * 两个流同时往同一个 `searchState` 里写，界面就会来回跳，
     * 最后停在谁那儿全看时序。
     *
     * 这是流式改造**之前**就存在的隐患（只是当时搜索是一次性的、
     * 窗口很短），流式把它放大了。
     */
    var searchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun runSearch() {
        val term = viewModel.keyword.trim()
        if (term.isEmpty()) return
        /*
         * 先取消上一个 —— 见 searchJob 的说明。
         * 取消要在 scope.launch 之前，否则新旧会短暂并存。
         */
        searchJob?.cancel()

        /*
         * ## stale-while-revalidate
         *
         * 上游聚合热门片要 22 秒，这 22 秒让用户盯着转圈是不可接受的。
         *
         * 所以分两步：
         *   1. 有缓存 → **立刻**显示（哪怕过期），并标注「刷新中」
         *   2. 无论有没有缓存 → 后台继续拉新，拿到后整体替换
         *
         * 关键：**缓存不是终点，只是起点**。结果实时变化（上游会
         * 源源不断加新分享），只读缓存会让用户永远看到旧列表。
         *
         * 缓存里的链接可能已失效（分享被删/改权限），所以显示时
         * 带一句提示；用户点开报错会自己重搜，比空等 22 秒好。
         */
        val cached = SearchCache.load(context, term)

        searchJob = scope.launch {
            transientError = null
            val started = System.currentTimeMillis()

            if (cached != null) {
                viewModel.updateSearchState(
                    SearchState.Success(
                        hits = cached.hits,
                        elapsedMs = cached.ageMs,
                        streaming = true,
                    )
                )
            } else {
                viewModel.updateSearchState(SearchState.Loading)
            }

            try {
                val hits = kuakeku.search(term) { partial ->
                    /*
                     * 收到一批就上屏。
                     *
                     * 用 `Success(streaming = true)` 而不是 `Loading`：
                     * Loading 会把已有结果清空，用户就会看到列表
                     * 「出来→消失→再出来」的闪动。
                     *
                     * 回调在 IO 线程，但这里只写不读 —— Compose 的
                     * MutableState 写入本身线程安全。
                     */
                    viewModel.updateSearchState(
                        SearchState.Success(
                            hits = partial,
                            elapsedMs = System.currentTimeMillis() - started,
                            streaming = true,
                        )
                    )
                }
                // 流结束：标记完成
                viewModel.updateSearchState(
                    SearchState.Success(
                        hits = hits,
                        elapsedMs = System.currentTimeMillis() - started,
                        streaming = false,
                    )
                )
                // 落盘，供下次 stale-while-revalidate 用
                viewModel.rememberSearch(term, hits)
            } catch (e: kotlinx.coroutines.CancellationException) {
                /*
                 * 被新搜索顶掉了，正常情况。
                 *
                 * 必须重新抛出 —— 吞掉会让协程以为正常结束，
                 * 上层结构化的取消语义就断了。
                 */
                throw e
            } catch (e: Exception) {
                /*
                 * 刷新失败但手里有缓存 → **不要**把界面打成失败态。
                 *
                 * 用户已经看到可用的列表了，一句「搜索失败」把它
                 * 抹掉是负优化。只在完全没结果时才报错。
                 */
                if (cached == null) {
                    viewModel.updateSearchState(SearchState.Failure(e.message ?: "搜索失败"))
                } else {
                    viewModel.updateSearchState(
                        SearchState.Success(
                            hits = cached.hits,
                            elapsedMs = cached.ageMs,
                            streaming = false,
                        )
                    )
                    transientError = "刷新失败（${e.message ?: "网络异常"}），显示的是缓存结果"
                }
            }
        }
    }

    LaunchedEffect(initialKeyword) {
        if (initialKeyword.isNotBlank()) {
            viewModel.updateKeyword(initialKeyword)
            runSearch()
        }
    }

    /**
     * 取播放地址 + 找同目录字幕，然后进播放页。
     *
     * ## 为什么抽出来
     *
     * 之前这里有两份几乎一样的代码：
     *   · 「我的网盘」列表点击 → 取地址 + 找字幕
     *   · 深链（playFid）→ **只取地址，不找字幕**
     *
     * 结果是从深链进去的视频永远没有字幕（复活男就是这么暴露的）。
     * 这种分叉不能靠"记得两边都改"来维护 —— 合并成一处。
     *
     * ## siblings 的作用
     *
     * 字幕靠「同目录其它文件」匹配，拿不到目录清单就没法找。
     * 深链只有 fid 没有目录信息，所以要自己查一次父目录。
     *
     * @param siblings 已知的同目录条目。null 表示需要自己查（深链路径）
     * @param displayName 列表里显示的名字。null 时用文件名
     */

    /**
     * 压缩包 → 云解压 → 返回可播的产物 fid。
     *
     * ## 这是播放链路里的无感自动环节
     *
     * 上游把剧集打包成压缩包是常态（不是例外），
     * 而压缩包不能直接播 —— VLC 不认 zip/rar 里的视频流。
     * 所以用户点某一集时，这里自动走一遍云解压，
     * 拿产物里的真实视频继续播。用户全程无感。
     *
     * ## 产物落在哪
     *
     * `/SoPlay云解压`（根目录下的专用目录）——
     * 用户一眼能看出「这些是 App 产生的」。
     * 同时记进账本，设置页开了「自动清理」的话下次启动会清掉。
     *
     * ## 挑哪个产物
     *
     * 一个压缩包通常就是一集（上游按集打包），
     * 但保险起见按**集号**匹配：解压出多个视频时，
     * 挑集号与当前这集一致的那个。
     * 匹配不上就取第一个 —— 宁可播错一集，也不能播不了。
     *
     * @param archiveFid 压缩包 fid
     * @param displayName 当前集的标题（用来对集号）
     * @return 产物里可播视频的 fid
     */
    suspend fun extractForPlay(archiveFid: String, displayName: String?): String {
        val cookie = store.cookie
        if (cookie.isBlank()) throw IllegalStateException("请先登录夸克网盘")

        /* 压缩包名：优先用页面给的标题，退回 fid（错误提示用得上） */
        val archiveName = displayName?.substringBefore(" E")?.trim().orEmpty().ifBlank { archiveFid }

        val ledger = ArchiveLedger(context)
        val svc = ArchiveService(context, quark, ledger)

        busyText = "正在云解压…"
        val videos = svc.extractAndFindVideo(
            cookie = cookie,
            archiveFid = archiveFid,
            archiveName = archiveName,
            onProgress = { stage -> busyText = stage },
        )

        if (videos.isEmpty()) {
            throw IllegalStateException("解压完成，但里面没找到可播放的视频")
        }
        if (videos.size == 1) return videos[0].fid

        /*
         * 多个产物：按集号挑。
         *
         * 标题形如「剧名 E12」→ 取 12；
         * 产物名形如「12.mp4」/「剧名.S01.E12.mkv」→ 也解析出 12。
         */
        val wantEpisode = displayName?.substringAfterLast(" E", "")?.trim()?.toIntOrNull()
        val picked = if (wantEpisode != null) {
            videos.firstOrNull { v ->
                val ep = NameParser.parseFile(v.name).episode
                ep == wantEpisode
            }
        } else {
            null
        }
        if (picked != null) {
            Log.i("Archive", "云解压产物 ${videos.size} 个，按集号 $wantEpisode 选中 ${picked.name}")
            return picked.fid
        }

        Log.w("Archive", "云解压产物 ${videos.size} 个，集号对不上（想要 $wantEpisode），取第一个")
        return videos[0].fid
    }
    /**
     * Web 页面用的搜索：跑真实搜索并返回 hits。
     *
     * ## 和 runSearch() 的区别
     *
     * `runSearch()` 是给旧 Compose 搜索页的 —— 它边搜边写
     * `viewModel.searchState`，UI 靠重组刷新。
     * Web 页面拿不到 Compose state，需要一次性的结果 JSON，
     * 所以这里复用同一个底层客户端（`kuakeku.search`，流式回调），
     * 等它跑完再返回。
     *
     * @return 搜索结果列表（与旧页面同一份数据）
     */
    /**
     * @param onProgress 上游每推来一批新结果就回调一次（流式）。
     *   当前累计的全量列表 —— 页面直接重绘，不用自己合并。
     */
    suspend fun searchForWeb(
        keyword: String,
        onProgress: ((List<SearchHit>) -> Unit)? = null,
    ): List<SearchHit> {
        val term = keyword.trim()
        if (term.isEmpty()) return emptyList()
        // 先给缓存（如果命中）—— 用户立刻看到东西，而不是干等 20 秒
        val cached = SearchCache.load(context, term)
        if (cached != null && cached.hits.isNotEmpty()) {
            // 后台继续刷新，刷新到的新结果也流式推给页面
            scope.launch {
                runCatching {
                    kuakeku.search(term) { hits -> onProgress?.invoke(hits) }
                }
            }
            return cached.hits
        }
        /*
         * 真机 bug：早先这里传空 lambda `{}`，上游 SSE 每批推来的结果
         * 全被丢掉，只有整条流结束才一次性交全量 —— 用户看到的是
         * 「干等 26 秒、然后一下全出来」，完全没有流式。
         * 现在把回调透传出去：只要收到第一批（哪怕 1 条）就立刻显示。
         */
        return kuakeku.search(term) { hits -> onProgress?.invoke(hits) }
    }

    suspend fun playVideo(
        fid: String,
        siblings: List<DriveEntry>?,
        displayName: String?,
        sourceId: String = SourceRegistry.QUARK_ID,
        /**
         * 播放来源，决定退出播放页回到哪。
         *
         * null 时按 [PlayOrigin.FromDrive] 处理（网盘页点播的常规路径）。
         * 从媒体库海报墙/作品详情进来的必须显式传
         * [PlayOrigin.FromLibrary] —— 否则退出去会落到网盘页，
         * 而用户上一跳根本不是那里。
         */
        origin: PlayOrigin? = null,
        /**
         * 这是不是压缩包。
         *
         * ## 为什么需要这个参数
         *
         * 压缩包**不能直接播**（VLC 不认 zip/rar 里的视频流），
         * 必须先云解压成真实文件。
         *
         * 页面侧本来就有这个信息（[MediaLibrary.EpisodeVariant.isArchive]
         * 一路传到 episodes JSON），传过来省一次网络往返 ——
         * 靠后端查文件名判断的话，播放前要多等一次 /file/info。
         */
        isArchive: Boolean = false,
    ) {
        busyText = "正在获取播放地址…"
        transientError = null
        try {
            val source = registry.get(sourceId)
                ?: throw IllegalStateException("资源源不可用：$sourceId")

            /*
             * ============ 压缩包 → 云解压 → 播产物 ============
             *
             * 上游把剧集打包成压缩包（这是常态，不是例外），
             * 直接播压缩包等于播了个寂寞。
             *
             * 这里做的是**无感的自动环节**：用户点某一集，
             * 该集是压缩包 → 自动云解压 → 拿产物里的视频 → 继续播。
             *
             * 解压产物落在 /SoPlay云解压（专用目录），
             * 并记进账本 —— 设置页开了「自动清理」的话，
             * 下次启动会清掉（见 ArchiveService.cleanAll）。
             */
            var playFid = fid
            if (isArchive) {
                /*
                 * 云解压是**夸克专属**能力（/archive/unarchive 是夸克的接口）。
                 * 外部源（WebDAV/SMB）走不了 —— 它们的 fid 是路径，
                 * 拿路径去请求夸克必然失败。
                 *
                 * 显式拦一道，不靠「外部源恰好不会传 isArchive」这种巧合。
                 */
                if (sourceId != SourceRegistry.QUARK_ID) {
                    throw IllegalStateException("这个存储不支持云解压")
                }
                playFid = extractForPlay(fid, displayName)
            }

            /*
             * 夸克要单独找字幕：session.cookie 含合并过的 __puus，
             * OSS 下载地址校验需要它，而且这一步和 source.playOf 分开
             * 才能复用深链补齐逻辑。外部源（WebDAV/SMB）没有外挂字幕，
             * source.playOf 已返回可播的 session。
             */
            val session: PlaySession
            val name: String
            if (sourceId == SourceRegistry.QUARK_ID) {
                val cookie = store.cookie
                val base = quark.createPlaySession(cookie, playFid)
                busyText = "正在加载字幕…"
                val n = displayName ?: quark.fileNameOf(cookie, playFid)
                val peers = siblings ?: quark.siblingsOf(cookie, playFid)
                val subs = try {
                    quark.findSubtitlesFor(
                        cookie = base.cookie, videoName = n,
                        siblings = peers, cacheDir = context.cacheDir,
                    )
                } catch (e: Exception) {
                    Log.w("MainActivity", "找字幕失败（不影响播放）：${e.message}")
                    emptyList()
                }
                session = base.copy(
                    subtitles = subs,
                    fileName = n,
                    sourceId = SourceRegistry.QUARK_ID,
                )
                name = n
            } else {
                session = source.playOf(fid, siblings)
                name = displayName ?: source.displayNameOf(fid)
            }

            busyText = null
            viewModel.goPlay(session, name, origin ?: PlayOrigin.FromDrive(sourceId))
        } catch (e: Exception) {
            busyText = null
            transientError = e.message ?: "播放失败"
        }
    }


    /**
     * 用户在选集面板里选定了具体文件 → 播放。
     *
     * ## 设计被纠正过（记下来）
     *
     * 最初这里是 `playSource(source)`：列目录、排序、**自动播第一个**。
     * Master 指出「播放来源应可选，而非强制指定」。
     *
     * 那个做法的问题：
     *   · 用户点播放，结果放了第 1 集 —— 而他想看第 5 集
     *   · 按文件名排序在真实命名下经常不准
     *     （`第10集` 会排在 `第2集` 前面）
     *   · 一个剧集目录可能有 60 个文件，直接开播等于替用户猜
     *
     * 现在改成：点资源 → 弹 [EpisodePickerSheet] → 用户自己选 → 到这里。
     *
     * @param siblings 选集面板当时看到的**完整列表**（含子目录之外的其他文件），
     *        传给播放器用于字幕匹配和选集面板
     */
    suspend fun playChosen(file: DriveEntry, siblings: List<DriveEntry>) {
        playVideo(
            fid = file.fid,
            siblings = siblings,
            displayName = file.name,
        )
    }
    /**
     * 处理深链直接播放。
     *
     * key 用 `viewModel.directPlayFid` 而不是 Unit —— 这样 App 已在运行时
     * 再次收到深链（onNewIntent）也能重新触发。用 Unit 的话只在首次组合
     * 跑一次，第二次深链会被静默吞掉。
     */
    LaunchedEffect(viewModel.directPlayTick) {
        if (viewModel.directPlayTick == 0) return@LaunchedEffect
        val fid = viewModel.consumeDirectPlay() ?: return@LaunchedEffect
        if (!store.hasCookie) {
            transientError = "请先登录夸克网盘"
            launchLogin()
            return@LaunchedEffect
        }
        busyText = "正在获取播放地址…"
        playVideo(fid = fid, siblings = null, displayName = null)
    }

    /**
     * 处理系统「用其他应用打开」的媒体。
     *
     * 与深链同理用 tick 当 key：App 已在运行时再次被唤起也能触发。
     * 外部媒体的 URL 直接交给 VLC（content:// 由 WebView→VLC 的
     * content 支持处理），不走网盘 cookie/代理那一套。
     */
    LaunchedEffect(viewModel.externalPlayTick) {
        if (viewModel.externalPlayTick == 0) return@LaunchedEffect
        val (rawUri, name) = viewModel.consumeExternalPlay() ?: return@LaunchedEffect
        val lower = rawUri.lowercase()
        val session = PlaySession(
            mediaUrl = rawUri,
            cookie = "",
            isHls = lower.contains(".m3u8") || lower.contains("mpegurl"),
            durationMs = 0L,
            width = 0,
            height = 0,
            /* fid 用 URI 本身：进度记忆按文件稳定，重开同一文件能续播 */
            fid = "ext:$rawUri",
            directPlay = true,
            fileName = name,
            sourceId = SourceRegistry.EXTERNAL_ID,
        )
        viewModel.goPlay(session, name, PlayOrigin.FromExternal(rawUri))
    }


    /*
     * 页面容器。
     *
     * ## 为什么底部导航放在这里而不是每个页面自己画
     *
     * 根页（搜索/网盘/设置）要带导航栏，子页（目录/文件/播放器）
     * 不能带 —— 集中在一处分发，判断一次就够了。
     * 让每个页面自己关心「我该不该有导航栏」是重复且容易漏的。
     */
    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f)) {
            /*
             * 分流：播放页原生，其余全部 WebView（设计稿）。
             *
             * ## 为什么播放必须原生
             *
             * LibVLC 是原生解码器 + Surface，塞不进 WebView；
             * 设计稿也**没有播放页**（欠着的），这块本来就该原生。
             * 播放器复用原有的 VlcPlayerScreen —— 切集、字幕、
             * 播放列表逻辑一行没改。
             *
             * ## 为什么先判 Play
             *
             * 播放是全屏沉浸的，不该被底部 Tab 占位。
             */
            val current = viewModel.screen
            if (current is Screen.Play) {
                VlcPlayerScreen(
                    session = current.session,
                    displayName = current.title,
                    onBack = { viewModel.onBackPressed() },
                    api = quark,
                    /*
                     * 海报路径：fid → 绑定 → tmdbId → 元信息。
                     *
                     * ## 为什么必须向上找父目录（真机踩到）
                     *
                     * 绑定是**目录级**的：`奥德赛` 这个目录绑到 tmdbId，
                     * 而播放传进来的是**文件** fid。早先只查
                     * loadFile(fid) 和 loadSeries(fid) 都命中不了，
                     * 于是 tumdbId=0、海报永远空 —— 通知里只剩片名。
                     *
                     * 现在的查找顺序：
                     *   ① 文件级绑定（单文件被单独认领的情况）
                     *   ② 本 fid 是否是目录且已绑
                     *   ③ 沿 DriveIndex 的父目录链往上找（最多 6 层），
                     *      第一个已绑的目录就是它所属的作品
                     */
                    posterPathOf = { fid ->
                        runCatching {
                            val scrape = viewModel.scrape
                            val idx = scrape.driveIndex

                            fun boundTmdbOf(f: String): Int {
                                scrape.store.loadFile(f)?.tmdbId?.takeIf { it > 0 }?.let { return it }
                                scrape.store.loadSeries(f)?.tmdbId?.takeIf { it > 0 }?.let { return it }
                                return 0
                            }

                            var tmdbId = boundTmdbOf(fid)
                            if (tmdbId <= 0) {
                                /* 沿父目录往上找，最多 6 层（深层分类目录） */
                                var cur = idx.node(fid)?.parentFid.orEmpty()
                                var depth = 0
                                while (cur.isNotBlank() && cur != "0" && depth < 6) {
                                    tmdbId = boundTmdbOf(cur)
                                    if (tmdbId > 0) break
                                    cur = idx.node(cur)?.parentFid.orEmpty()
                                    depth++
                                }
                            }
                            if (tmdbId <= 0) "" else scrape.library.meta(tmdbId)?.posterPath.orEmpty()
                        }.getOrDefault("")
                    },
                    listDir = { fid ->
                        if (current.session.sourceId == SourceRegistry.QUARK_ID) {
                            quark.siblingsOf(store.cookie, fid)
                        } else {
                            registry.get(current.session.sourceId)?.listDir(fid) ?: emptyList()
                        }
                    },
                    onPickEpisode = { fid, name ->
                        scope.launch {
                            if (current.session.sourceId == SourceRegistry.ONLINE_ID) {
                                /* 在线源：fid = jp:{workId}:{epIndex}，切集重新取直链 */
                                val parts = fid.split(":")
                                val workId = parts.getOrNull(1).orEmpty()
                                val epIndex = parts.getOrNull(2)?.toIntOrNull() ?: 0
                                webData.playOnlineByIndex(workId, epIndex)
                            } else {
                                playVideo(
                                    fid = fid, siblings = null, displayName = name,
                                    sourceId = current.session.sourceId,
                                    origin = current.origin,
                                )
                            }
                        }
                    },
                )
            } else {
                /*
                 * 设计稿 WebView。`startPage` 跟着当前 Screen 走，
                 * 这样深链/恢复路由能落到对的那一页。
                 *
                 * 底部 Tab 由页面自己画（设计稿的一部分），
                 * Compose 这边不再画第二个。
                 */
                WebUiHost(
                    startPage = current.webPageName(),
                    bridge = WebBridge(),
                    data = webData,
                    support = webSupport,
                    onLoadSeason = { tmdbId, season, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val json = try {
                                webData.loadSeason(tmdbId, season)
                            } catch (e: Exception) {
                                webData.dirError(e.message ?: "拉取集信息失败")
                            }
                            deliver(json)
                        }
                    },
                    /* 详情页选集进度：批量读 PlaybackProgress，同步返回 */
                    onProgresses = { fidsJson -> webData.progresses(fidsJson) },
                    onPlay = { fid, name, isArchive, sourceId ->
                        scope.launch {
                            val resolvedSource = sourceId.ifBlank {
                                viewModel.scrape.otherMedia.get(fid)?.sourceId
                                    ?: SourceRegistry.QUARK_ID
                            }
                            playVideo(
                                fid = fid,
                                siblings = null,
                                displayName = name.ifBlank { null },
                                sourceId = resolvedSource,
                                origin = PlayOrigin.FromLibrary(null),
                                isArchive = isArchive,
                            )
                        }
                    },
                    /*
                     * 列目录：页面点进某个文件夹时调，原生拉真实列表再推回去。
                     *
                     * 夸克走 `quark.listDrive`；外部源（WebDAV/SMB）走各自的
                     * `listDir`。两者都是挂起函数，所以在 IO 协程里跑，
                     * 结果交给 `deliver`（会切回主线程推给 WebView）。
                     */
                    onListDir = { fid, sourceId, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val json = try {
                                val entries = if (sourceId == SourceRegistry.QUARK_ID) {
                                    quark.listDrive(store.cookie, fid)
                                } else {
                                    registry.get(sourceId)?.listDir(fid) ?: emptyList()
                                }
                                webData.dirJson(fid, sourceId, entries)
                            } catch (e: Exception) {
                                webData.dirError(e.message ?: "列目录失败")
                            }
                            deliver(json)
                        }
                    },
                    /*
                     * 搜索：页面提交关键词 → 原生走真实搜索 → 结果推回去。
                     *
                     * 这里不走 `runSearch()` —— 那个是给旧 Compose 搜索页用的，
                     * 直接改 `viewModel.searchState`。Web 页面要的是 JSON，
                     * 所以复用同一套底层（SearchCache + searchPhases），
                     * 只把出口换成 deliver。
                     */
                    onSaveFolders = { fid, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val json = try {
                                webData.saveFolders(fid)
                            } catch (e: Exception) {
                                webData.dirError(e.message ?: "读取文件夹失败")
                            }
                            deliver(json)
                        }
                    },
                    onSearch = { keyword, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            /*
                             * 流式搜索：上游 SSE 每推一批就立刻转成 JSON 推给页面，
                             * 只要收到 1 条就显示，不等整条流结束。
                             */
                            /*
                             * 搜索状态由原生统一持有（viewModel.searchState），
                             * 页面切走/重建后回来靠 attachSearch 取回当前状态 ——
                             * 搜索只发一次，来回切页不重搜（Master：从一而终）。
                             */
                            viewModel.updateKeyword(keyword)
                            viewModel.updateSearchState(SearchState.Loading)
                            try {
                                val hits = searchForWeb(keyword) { partial ->
                                    viewModel.updateSearchState(
                                        SearchState.Success(partial, 0L, streaming = true)
                                    )
                                    deliver(webData.searchJson(keyword, partial))
                                }
                                if (hits.isNotEmpty()) {
                                    viewModel.rememberSearch(keyword, hits)
                                }
                                viewModel.updateSearchState(
                                    SearchState.Success(hits, 0L, streaming = false)
                                )
                                /* 流结束补一次终态（含缓存/去重后的最终结果） */
                                deliver(webData.searchJson(keyword, hits))
                            } catch (e: Exception) {
                                viewModel.updateSearchState(
                                    SearchState.Failure(e.message ?: "搜索失败")
                                )
                                deliver(webData.searchError(e.message ?: "搜索失败"))
                            }
                        }
                    },
                    /*
                     * 资源有效性检测：接入 kuakeku.com /api/link_check。
                     *
                     * 用户主动开了开关就是满血版：全部检测，不设条数上限。
                     * 小并发 6 分批（对齐 kuakeku 站点自己的 checkBatchSize），
                     * 每条完成即推给页面 —— 收到一条就屏蔽一条，流式视觉。
                     * 并发 6 而不是几百，是不轰炸上游；不是阉割检测范围。
                     */
                    onCheckLinks = { urlsJson, deliver ->
                        checkGeneration.intValue++
                        val myGen = checkGeneration.intValue
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val arr = runCatching { org.json.JSONArray(urlsJson) }.getOrNull()
                                ?: return@launch
                            val items = (0 until arr.length()).mapNotNull { i ->
                                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                                val url = o.optString("url", "")
                                if (url.isBlank()) return@mapNotNull null
                                url to o.optString("shareId", "")
                            }
                            coroutineScope {
                                for (batch in items.chunked(6)) {
                                    /* 用户关了开关（gen 变了）→ 立刻停，不再打请求/推结果 */
                                    if (checkGeneration.intValue != myGen) break
                                    batch.map { pair ->
                                        val url = pair.first
                                        val shareId = pair.second
                                        async(kotlinx.coroutines.Dispatchers.IO) {
                                            val valid = kuakeku.checkLink(url, "夸克网盘")
                                            /* 检测结果回来时若已取消，也不推给页面 */
                                            if (checkGeneration.intValue == myGen) {
                                                deliver(org.json.JSONObject()
                                                    .put("shareId", shareId)
                                                    .put("valid", valid)
                                                    .toString())
                                            }
                                        }
                                    }.awaitAll()
                                }
                            }
                            /* 全部检完（且未被取消）：推 done，页面收起「正在检测」 */
                            if (checkGeneration.intValue == myGen) {
                                deliver(org.json.JSONObject().put("done", true).toString())
                            }
                        }
                    },
                    /* 用户关掉检测开关：递增代次，正在跑的循环下一批就停 */
                    onCancelCheck = { checkGeneration.intValue++ },
                    /* ---- 在线源（荐片）：搜索/详情/播放 ---- */
                    onOnlineSearch = { keyword, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            try { deliver(webData.onlineSearch(keyword)) }
                            catch (e: Exception) { deliver(webData.dirError(e.message ?: "在线搜索失败")) }
                        }
                    },
                    onOnlineManifest = { workId, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            try { deliver(webData.onlineManifest(workId)) }
                            catch (e: Exception) { deliver(webData.dirError(e.message ?: "读取剧集失败")) }
                        }
                    },
                    onPlayOnline = { workId, episodeIndex, lineKey, metaJson, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val m = runCatching { org.json.JSONObject(metaJson) }.getOrNull()
                            deliver(webData.playOnline(
                                workId = workId,
                                episodeIndex = episodeIndex,
                                lineKey = lineKey,
                                title = m?.optString("title", "").orEmpty().ifBlank { workId },
                                kind = m?.optString("kind", "series").orEmpty(),
                                year = m?.optInt("year", 0) ?: 0,
                                area = m?.optString("area", "").orEmpty(),
                                posterUrl = m?.optString("posterUrl", "").orEmpty(),
                                score = m?.optInt("score", 0) ?: 0,
                                language = m?.optString("language", "").orEmpty(),
                                synopsis = m?.optString("synopsis", "").orEmpty(),
                                backdropUrl = m?.optString("backdropUrl", "").orEmpty(),
                                heatScore = m?.optInt("heatScore", 0) ?: 0,
                                classes = m?.optJSONArray("classes")?.let { a ->
                                    (0 until a.length()).map { a.optString(it) }
                                }.orEmpty(),
                                credits = m?.optJSONArray("credits")?.let { a ->
                                    (0 until a.length()).mapNotNull { i ->
                                        val c = a.optJSONObject(i) ?: return@mapNotNull null
                                        OnlineCredit(
                                            name = c.optString("name"),
                                            role = c.optString("role"),
                                            sortOrder = c.optInt("sortOrder"),
                                        )
                                    }
                                }.orEmpty(),
                                epTotal = m?.optInt("epTotal", 0) ?: 0,
                                episodesJson = m?.optJSONArray("episodes")?.toString()
                                    .takeUnless { it.isNullOrBlank() } ?: "[]",
                                fromDetail = m?.optBoolean("fromDetail", false) ?: false,
                            ))
                        }
                    },
                    onOnlineHistory = { webData.onlineHistory() },
                    onOpenOnlineDetail = { workId -> viewModel.goOnlineDetail(workId) },
                    onRequestLocalMediaPermission = {
                        localMediaPermLauncher.launch(LocalMedia.requiredPermissions())
                    },
                    onPlayLocal = { uri, name -> viewModel.requestExternalPlay(uri, name) },
                    localMediaVersion = localMediaVersion,
                    localMediaGranted = localMediaGranted,
                    onOnlineWorkDetail = { workId, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            try { deliver(webData.onlineWorkDetail(workId)) }
                            catch (e: Exception) { deliver(webData.dirError(e.message ?: "读取详情失败")) }
                        }
                    },
                    /* ---- 全量适配：登录 / 刮削 / 转存 ---- */
                    loginVersion = sessionVersion,
                    onLogin = { launchLogin() },
                    /*
                     * 退出网盘登录（真机缺口：早先只有登录没有退出，
                     * 用户想换号或断开授权只能卸载 App）。
                     *
                     * 两处都要清：
                     *  · CookieStore 的 prefs —— account() 读的是它，
                     *    不清就还显示已登录
                     *  · WebView 的 CookieManager —— 不清的话重新登录会
                     *    带着旧 cookie 直接跳过扫码、又回到原账号，
                     *    「退出」就没意义了
                     *
                     * 只清**凭据**：媒体库、刮削结果、观看进度都是
                     * 用户自己的数据，退出登录不该连坐。
                     */
                    onLogout = {
                        /*
                         * 只同步清 CookieStore，**立刻返回**。
                         *
                         * ## 为什么不能在这里同步清 CookieManager（真机卡死）
                         *
                         * 第一版把 removeAllCookies(null) + flush() 写在这里，
                         * 结果页面永远停在「正在退出…」—— 实测 login 态确实
                         * 清掉了（prefs 变成空 map），但返回值没回到页面。
                         *
                         * 原因：这个回调由 @JavascriptInterface 触发，跑在
                         * WebView 的 JS 线程上。CookieManager 内部要回主线程
                         * 做 cookie 存储清理，flush() 又要等磁盘落盘 ——
                         * 在 JS 线程里等这两件事，等于把 JS 线程钉死，
                         * 页面拿不到返回值，按钮就一直停在中间态。
                         *
                         * 正确做法：prefs 清完就返回（account() 读的是它，
                         * 已经能立刻反映未登录），CookieManager 整个丢主线程
                         * 异步做 —— 连 getInstance() 都不在 JS 线程碰，
                         * 它内部也可能要求主线程。
                         */
                        runCatching {
                            store.clear()
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                runCatching {
                                    android.webkit.CookieManager.getInstance().apply {
                                        removeAllCookies(null)
                                        flush()
                                    }
                                }
                            }
                            org.json.JSONObject().apply {
                                put("ok", true)
                            }.toString()
                        }.getOrElse { e ->
                            org.json.JSONObject().apply {
                                put("ok", false)
                                put("error", e.message ?: "退出失败")
                            }.toString()
                        }
                    },
                    /*
                     * TMDB 凭证判据（点刮削前页面会先问这个）。
                     *
                     * 用 ScrapeConfig.looksValid 的粗校验：
                     * 没配置、或填的东西明显不是 v3 key / v4 token，
                     * 都算不可用 —— 页面就弹「尚未配置或配置错 TMDB」。
                     * 真正的 401（key 格式对但没权限）留给刮削时暴露。
                     */
                    onTmdbReady = {
                        val cfg = ScrapeConfig(context)
                        cfg.looksValid(cfg.tmdbApiKey)
                    },
                    onStartScrape = { _ ->
                        /*
                         * 识别方式（原生 / AI）已从媒体库刮削面板迁到
                         * 设置页「影视识别（刮削）」—— 这里不再信前端传参，
                         * 一律读设置页持久化的 ScrapeMode。
                         *
                         * 这样用户在设置页选一次，之后任何入口点刮削
                         * 都按同一个选择走，不会出现"面板选原生、
                         * 设置页选了 AI 却仍跑原生"的错位。
                         */
                        val cookie = store.cookie
                        if (cookie.isBlank()) {
                            transientError = "请先连接夸克网盘"
                        } else {
                            /*
                             * 刮削依赖必须先绑：`bindScrapeRunner` 原先由
                             * 已删除的 MediaLibraryPage 调用，Web 化之后没人绑，
                             * runner 会拿不到 listDir。这里补上（和 DevHandlers 一致）。
                             */
                            viewModel.bindScrapeRunner(
                                listDir = { fid -> quark.listDrive(cookie, fid) },
                                pathList = { paths -> quark.pathList(cookie, paths) },
                            )
                            viewModel.scrapeRunner.start(ScrapeMode.load(viewModel.getApplication()))
                        }
                    },
                    onCancelScrape = { viewModel.scrapeRunner.cancel() },
                    onAckScrape = { viewModel.scrapeRunner.acknowledgeTerminal() },
                    /*
                     * 刮削状态订阅：**多页面各自订阅，互不抢占**。
                     *
                     * ## 真机 bug（清数据后重刮看不到海报刷新）
                     *
                     * 早先只有一个全局 collector：谁后调 subscribeScrape
                     * 就 cancel 掉前一个。首页预加载时订阅了；用户切去
                     * 「全部」分类页（同一个 home.js，另一支订阅）后，
                     * 订阅被分类页抢走 —— 之后在首页点刮削，推送全发往
                     * 分类页，首页再也不重绘，直到重启重新加载页面。
                     *
                     * 现在按 deliver 身份（每个 WebView 一个稳定实例）各建一条
                     * collector，状态变化广播到所有已订阅页面；同一 WebView
                     * 重复订阅（页面重载）不重复起，只补推当前状态。
                     */
                    subscribeScrapeState = { deliver ->
                        val existing = scrapeCollectors[deliver]
                        if (existing != null && existing.isActive) {
                            /* 已订阅过：立刻补推当前状态，让刚重载的页面跟上 */
                            scope.launch { deliver(webData.scrapeState(viewModel.scrapeRunner.state.value)) }
                        } else {
                            val job = scope.launch {
                                viewModel.scrapeRunner.state.collect { st ->
                                    deliver(webData.scrapeState(st))
                                }
                            }
                            scrapeCollectors[deliver] = job
                        }
                    },
                    onBeginSave = { title, shareUrl, sizeBytes ->
                        viewModel.beginSave(
                            entryName = title,
                            sizeBytes = sizeBytes,
                            originLabel = "来自夸克云搜索",
                            shareUrl = shareUrl,
                        )
                    },
                    /*
                     * 执行转存。
                     *
                     * 走 SaveService（解析分享 → 挑源条目 → saveToDrive），
                     * 结果交给 deliver 推给页面切 done/failed 态。
                     */
                    onDoSaveRequest = { deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val targetFid = viewModel.saveTargetFid
                            val targetName = viewModel.saveTargetName
                            val json = try {
                                val cookie = store.cookie
                                val saved = saveService.save(cookie, targetFid)
                                webData.saveResult(saved, targetFid, targetName)
                            } catch (e: Exception) {
                                webData.saveError(e.message ?: "转存失败")
                            }
                            deliver(json)
                        }
                    },
                    /*
                     * 浏览分享目录（分享浏览页）。
                     *
                     * 根目录要先 resolveShare 换 stoken（新点的资源缓存里没有），
                     * 子目录直接用缓存里的 stoken。这套逻辑照抄重构前的
                     * FilesPage —— 那时踩过「空 stoken → guest missing pwd_id」。
                     */
                    onListShareRequest = { shareUrl, fid, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val json = try {
                                val cookie = store.cookie
                                if (cookie.isBlank()) throw IllegalStateException("请先登录夸克网盘")
                                val listing = if (fid == "0") {
                                    viewModel.cachedShare(shareUrl) ?: run {
                                        val fresh = quark.resolveShare(cookie, shareUrl)
                                        viewModel.putShare(shareUrl, fresh, fresh.stoken)
                                        fresh
                                    }
                                } else {
                                    val stoken = viewModel.shareStoken(shareUrl)
                                    if (stoken.isEmpty()) {
                                        throw IllegalStateException("登录态已失效，请退出后重新登录")
                                    }
                                    val pwdId = shareUrl.substringAfterLast('/').substringBefore('?')
                                    quark.listShareDir(cookie, pwdId, stoken, fid)
                                }
                                webData.shareListing(listing, viewModel.shareCrumbs.toList())
                            } catch (e: Exception) {
                                webData.saveError(e.message ?: "读取分享失败")
                            }
                            deliver(json)
                        }
                    },
                    /*
                     * 转存分享里的某个条目。
                     *
                     * 和 save 页的 doSave 不同：这里直接指定源条目，
                     * 不需要「挑最大的」那套启发式 —— 用户点哪个就是哪个。
                     */
                    onSaveShareEntryRequest = { shareUrl, fid, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val json = try {
                                val cookie = store.cookie
                                if (cookie.isBlank()) throw IllegalStateException("请先登录夸克网盘")
                                val listing = viewModel.cachedShare(shareUrl)
                                    ?: quark.resolveShare(cookie, shareUrl).also {
                                        viewModel.putShare(shareUrl, it, it.stoken)
                                    }
                                val entry = listing.entries.firstOrNull { it.fid == fid }
                                    ?: throw IllegalStateException("找不到要转存的条目")
                                val saved = quark.saveToDrive(
                                    cookie = cookie,
                                    listing = listing,
                                    entry = entry,
                                    toPdirFid = viewModel.saveTargetFid,
                                )
                                viewModel.markSaved(saved)
                                webData.saveResult(saved, viewModel.saveTargetFid, viewModel.saveTargetName)
                            } catch (e: Exception) {
                                webData.saveError(e.message ?: "转存失败")
                            }
                            deliver(json)
                        }
                    },
                    /*
                     * 批量转存分享里的多个条目（搜索结果转存页多选后提交）。
                     *
                     * entriesJson 带条目详情（fid/fidToken/name/size/isDir）——
                     * 这些来自前端浏览过的各级目录，不必在这里反查（
                     * 子目录条目根本不在根 listing 里）。
                     */
                    onSaveShareEntriesRequest = { shareUrl, entriesJson, toPdirFid, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val json = try {
                                val cookie = store.cookie
                                if (cookie.isBlank()) throw IllegalStateException("请先登录夸克网盘")
                                val arr = org.json.JSONArray(entriesJson)
                                val entries = (0 until arr.length()).mapNotNull { i ->
                                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                                    val fid = o.optString("fid", "")
                                    if (fid.isBlank()) return@mapNotNull null
                                    DriveEntry(
                                        fid = fid,
                                        fidToken = o.optString("fidToken", ""),
                                        name = o.optString("name", ""),
                                        size = o.optLong("size", 0L),
                                        isDir = o.optBoolean("isDir", false),
                                    )
                                }
                                if (entries.isEmpty()) throw IllegalStateException("没有要转存的条目")
                                val listing = viewModel.cachedShare(shareUrl)
                                    ?: quark.resolveShare(cookie, shareUrl).also {
                                        viewModel.putShare(shareUrl, it, it.stoken)
                                    }
                                val targetFid = toPdirFid.ifBlank { viewModel.saveTargetFid }
                                val saved = quark.saveToDriveBatch(
                                    cookie = cookie,
                                    listing = listing,
                                    entries = entries,
                                    toPdirFid = targetFid,
                                )
                                viewModel.markSaved(saved)
                                webData.saveResult(saved, targetFid, viewModel.saveTargetName)
                            } catch (e: Exception) {
                                webData.saveError(e.message ?: "转存失败")
                            }
                            deliver(json)
                        }
                    },
                    /*
                     * 重命名。
                     *
                     * 只有夸克支持 —— 外部源（WebDAV/SMB）的 fid 是路径，
                     * quark.rename 必然失败，还会弹误导性的「请先登录夸克」。
                     * 页面侧已经禁了外部源的长按，这里再挡一道。
                     */
                    onRenameRequest = { fid, newName, sourceId, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val json = try {
                                if (sourceId != SourceRegistry.QUARK_ID) {
                                    throw IllegalStateException("自建存储不支持重命名")
                                }
                                val cookie = store.cookie
                                if (cookie.isBlank()) throw IllegalStateException("登录状态失效，请重新登录")
                                val ok = quark.rename(cookie, fid, newName)
                                if (!ok) throw IllegalStateException("重命名失败")
                                webData.renameResult(fid, newName)
                            } catch (e: Exception) {
                                webData.renameError(renameErrorText(e.message))
                            }
                            deliver(json)
                        }
                    },
                    /* ---- 全量适配：杂项能力 ---- */
                    onTestAiRequest = { provider, baseUrl, apiKey, model, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            deliver(webSupport.testAiConfig(provider, baseUrl, apiKey, model))
                        }
                    },
                    onAiModelsRequest = { provider, baseUrl, apiKey, model, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            deliver(webSupport.listAiModels(provider, baseUrl, apiKey, model))
                        }
                    },
                    /*
                     * AI 优化字幕：跑起来后进度一条条推给页面。
                     *
                     * 优化一集要几十批，全程静默等于「点了没反应」——
                     * 所以每批都把概况推上去，页面据此刷进度条和改动样本。
                     */
                    onPolishSubtitleRequest = { trackUrl, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val ai = AiConfig(context)
                            if (!ai.isReady) {
                                deliver(
                                    org.json.JSONObject().apply {
                                        put("event", "error")
                                        put("error", "先在设置页配好 AI（地址、Key、模型）")
                                    }.toString(),
                                )
                                return@launch
                            }
                            val outcome = SubtitlePolishService.polish(
                                context = context,
                                rawPath = trackUrl,
                                ai = ai,
                                cacheDir = java.io.File(context.cacheDir, "ai-subs"),
                                onProgress = { done, total ->
                                    deliver(
                                        org.json.JSONObject().apply {
                                            put("event", "progress")
                                            put("done", done)
                                            put("total", total)
                                        }.toString(),
                                    )
                                },
                                onBatch = { info ->
                                    deliver(
                                        org.json.JSONObject().apply {
                                            put("event", "batch")
                                            put("index", info.index)
                                            put("total", info.total)
                                            put("changed", info.changed)
                                            put("skipped", info.skipped)
                                            put("failed", info.failed)
                                            put("samples", org.json.JSONArray().also { arr ->
                                                info.samples.forEach { s ->
                                                    arr.put(
                                                        org.json.JSONObject().apply {
                                                            put("before", s.before)
                                                            put("after", s.after)
                                                            put("removed", s.removed)
                                                        },
                                                    )
                                                }
                                            })
                                        }.toString(),
                                    )
                                },
                            )
                            deliver(
                                org.json.JSONObject().apply {
                                    put("event", if (outcome.ok) "done" else "error")
                                    if (outcome.ok) {
                                        put("vttPath", outcome.vttPath)
                                        put("total", outcome.total)
                                        put("changed", outcome.changed)
                                        put("skipped", outcome.skipped)
                                        put("failedBatches", outcome.failedBatches)
                                    } else {
                                        put("error", outcome.error)
                                    }
                                }.toString(),
                            )
                        }
                    },
                    /*
                     * 更新下载：走后台服务，App 切后台仍继续。
                     *
                     * ## 为什么不用 updateTo 一条龙
                     *
                     * updateTo 是「下载完直接 installApk」——
                     * 后台时拉安装器会被系统拦，且用户没机会决定何时装。
                     * 新的要求是：后台下载、完成不自动弹、
                     * 点通知或回前台才装。所以这里只启动服务，
                     * 进度由服务自己的通知显示，页面侧的
                     * __onUpdateProgress 保留（前台时还能看到行内进度）。
                     */
                    onUpdateDownloadRequest = { url, onProgress, onResult ->
                        val version = runCatching {
                            url.substringAfterLast("/v", "").substringBefore("/")
                        }.getOrDefault("")
                        /*
                         * 注册页面进度桥：后台服务下载时同时回喂本页
                         * __onUpdateProgress（行内进度条），结果回来
                         * 走 onResult。服务自己摘桥，这里不重复摘。
                         */
                        UpdateDownloader.pageProgress = { done, total ->
                            onProgress(
                                org.json.JSONObject()
                                    .put("done", done)
                                    .put("total", total)
                                    .toString(),
                            )
                        }
                        UpdateDownloader.pageResult = { ok, error ->
                            if (ok) {
                                onResult(org.json.JSONObject().put("ok", true).toString())
                            } else {
                                onResult(
                                    org.json.JSONObject()
                                        .put("ok", false)
                                        .put("error", error ?: "下载失败")
                                        .toString(),
                                )
                            }
                        }
                        UpdateDownloader.start(context, url, version)
                    },
                    onCheckUpdateRequest = { deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            deliver(webSupport.checkUpdate())
                        }
                    },
                    onIgnoreUpdateRequest = { version ->
                        UpdatePrefs(context).ignoredVersion = version
                    },
                    /* 启动自动检测的推送函数回填（见上面 LaunchedEffect） */
                    onUpdateCheckReady = { pushFn ->
                        pushUpdateCheck = pushFn
                    },
                    onThumbnailRequest = { fid, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            deliver(webSupport.thumbnail(fid))
                        }
                    },
                    /* ---- 全量适配：纠错与重新识别 ---- */
                    onCorrectSearchRequest = { keyword, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            deliver(correctService.search(keyword))
                        }
                    },
                    onCorrectRebindRequest = { tmdbId, newTmdbId, title, mediaType, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val work = findWork(tmdbId)
                            if (work == null) {
                                deliver(correctError("找不到这部作品"))
                            } else {
                                deliver(correctService.rebind(work, newTmdbId, title, mediaType))
                            }
                        }
                    },
                    onCorrectCategoryRequest = { tmdbId, category, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val work = findWork(tmdbId)
                            if (work == null) {
                                deliver(correctError("找不到这部作品"))
                            } else {
                                deliver(correctService.setCategory(work, category))
                            }
                        }
                    },
                    onCorrectMoveOtherRequest = { tmdbId, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val work = findWork(tmdbId)
                            if (work == null) {
                                deliver(correctError("找不到这部作品"))
                            } else {
                                deliver(correctService.moveToOther(work))
                            }
                        }
                    },
                    onRescanWorkRequest = { tmdbId, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val work = findWork(tmdbId)
                            if (work == null) {
                                deliver(correctError("找不到这部作品"))
                            } else {
                                /*
                                 * 重扫前必须先绑 listDir（真机 bug：火旺补集永远 0 集）。
                                 *
                                 * scrapeRunner 的 listDir 是
                                 *   `{ fid -> scrapeListDir?.invoke(fid) ?: emptyList() }`
                                 * —— 没绑就静默返回空列表，不报错。
                                 *
                                 * 而 bindScrapeRunner 原先只在「开始刮削」里调。
                                 * 用户没点过刮削、直接用长按菜单补全时，
                                 * scrapeListDir 是 null → 列目录拿 0 个文件 →
                                 * 日志「补集分配 [火旺] 本层=0 合计=0」→ 集数永远 0。
                                 *
                                 * 这里补上绑定，和 onStartScrape 保持同一口径。
                                 */
                                val cookie = store.cookie
                                if (cookie.isBlank()) {
                                    deliver(correctError("请先连接夸克网盘"))
                                } else {
                                    viewModel.bindScrapeRunner(
                                        listDir = { fid -> quark.listDrive(cookie, fid) },
                                        pathList = { paths -> quark.pathList(cookie, paths) },
                                    )
                                    viewModel.scrapeRunner.rescanWork(work) { ok ->
                                        deliver(
                                            org.json.JSONObject().apply {
                                                put("ok", ok)
                                                if (!ok) put("error", "重新识别失败")
                                                else put("text", "已重新识别")
                                            }.toString()
                                        )
                                    }
                                }
                            }
                        }
                    },
                    onClaimOtherRequest = { fid, tmdbId, title, mediaType, deliver ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val item = viewModel.scrape.otherMedia.get(fid)
                            if (item == null) {
                                deliver(correctError("找不到这条内容"))
                            } else {
                                deliver(correctService.claimFromOther(item, tmdbId, title, mediaType))
                            }
                        }
                    },
                )
            }
        }
    }

    // 全局遮罩：转存 / 取播放地址期间挡住交互，避免重复点击
    val overlay = viewModel.savingText ?: busyText
    overlay?.let { text ->
        Box(
            modifier = Modifier.fillMaxSize().background(Color(0xCC000000)),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Accent)
                Spacer(Modifier.height(16.dp))
                Text(text, color = TextMain, fontSize = 14.sp)
            }
        }
    }
}

