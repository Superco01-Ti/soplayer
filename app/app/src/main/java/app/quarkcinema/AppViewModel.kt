package app.quarkcinema

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel

/**
 * 整个 App 的导航与数据状态。
 *
 * ## 为什么必须用 ViewModel
 *
 * 之前这些状态都在 `remember` 里，有两条丢失路径：
 *
 *   1. 按系统返回键 → Activity finish → 重进 onCreate → 全清空
 *   2. 系统回收进程 → 回来时重建 → 全清空
 *
 * 第 1 条是用户最常踩的：搜了 300 多条结果，进文件列表看一眼，
 * 手一滑按了返回，结果没了，又得等 40 秒重搜。
 *
 * ViewModel 挂在 Activity 的 ViewModelStore 上，配置变化（旋转、
 * 深色模式切换）不会重建；配合 [SearchCache] 的磁盘快照，
 * 进程被回收后也能恢复。
 *
 * ## 分享解析也缓存
 *
 * `FilesPage` 每次进入都会重新调 `resolveShare`（要发 2 次 HTTP）。
 * 从文件列表进播放再返回，本来不该重新解析。这里按 shareUrl 缓存，
 * 带 15 分钟 TTL —— 分享失效得重新取，但不能永久缓存。
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {

    // ---------------------------------------------------------------- 导航

    var screen by mutableStateOf<Screen>(Screen.Search)
        private set

    /**
     * 目录栈，每一层是 `fid to 显示名`。栈空表示在根目录。
     *
     * ## 为什么必须放在 ViewModel
     *
     * 之前它建在 Composable 的 `remember` 里，后果是：系统返回键只经过
     * [onBackPressed]，那里只能看见 [screen]，完全不知道"用户正停在第 3
     * 层文件夹" —— 于是无论在哪一层，一次返回就直接跳回搜索页。
     *
     * 提升到这里之后，返回键能先逐层退出目录，退到根目录才切页面。
     *
     * 分享浏览（[FilesPage]）和我的网盘（[DrivePage]）各用一个栈：
     * 两边目录不通用，混在一起会导致从网盘返回时退到分享的某个文件夹。
     */
    val shareCrumbs = mutableStateListOf<Pair<String, String>>()
    val driveCrumbs = mutableStateListOf<Pair<String, String>>()

    /**
     * 「其他视频」里的目录层级（fid to 名字）。
     *
     * ## 为什么放在 ViewModel 而不是页面内部（真机 bug）
     *
     * 之前这里是 `OtherMediaPage` 的 `remember { emptyList() }`。
     * 在目录里点开一个视频 → 进播放器 → 返回，`Screen.OtherMedia`
     * 会被重建，`remember` 归零 —— 用户直接掉回顶层，得重新
     * 一层层点进去找刚才看到第几个。
     *
     * 层级是**导航状态**，不是页面的临时 UI 状态。和 [driveCrumbs]
     * 一样交给 ViewModel 持有，页面只读它 —— 播放器来回一趟，
     * 层级原样还在。
     */
    val otherCrumbs = mutableStateListOf<Pair<String, String>>()

    /**
     * 我的网盘是否展开「非媒体资源」。
     *
     * ## 为什么放在 ViewModel 而不是 DrivePage 里 `remember`
     *
     * 用户点开提示条把隐藏项展开后，往往紧接着就点进某个目录去看 ——
     * 返回时如果状态丢了、又全部收起，就得再点一次，很烦。
     *
     * ## 为什么现在改成持久化
     *
     * 早先这里判断「这是当前这一会儿想不想看噪音的临时意图，
     * 跨进程保留反而奇怪」，所以只活到进程结束。
     *
     * 实际用下来不是这样：习惯展开的用户每次重开 App 都得再点一次，
     * 而他们之所以展开，往往是因为**自己的资源本来就以非标准格式
     * 存在**（比如把剧集当文档存、混着图片目录）—— 那是长期偏好，
     * 不是一次性的临时好奇。
     *
     * 所以改成写 SharedPreferences，记住上次的状态。
     */
    var driveShowNonMedia: Boolean
        get() = _driveShowNonMedia
        set(value) {
            _driveShowNonMedia = value
            runCatching {
                getApplication<Application>()
                    .getSharedPreferences(PREFS_UI, android.content.Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_SHOW_NON_MEDIA, value)
                    .apply()
            }
        }

    private var _driveShowNonMedia by mutableStateOf(
        /*
         * 启动时读上次的状态。
         *
         * 用 constructor 参数 `app` 而不是 `getApplication()` ——
         * 属性初始化阶段 `getApplication()` 还没保证可用，
         * 而 `app` 是构造参数，此时一定有效。
         */
        app.getSharedPreferences(PREFS_UI, android.content.Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOW_NON_MEDIA, false),
    )

    /** 当前页面对应的目录栈。 */
    private fun crumbsOf(current: Screen): MutableList<Pair<String, String>>? =
        when (current) {
            is Screen.Files -> shareCrumbs
            is Screen.Drive -> driveCrumbs
            is Screen.OtherMedia -> otherCrumbs
            else -> null
        }

    fun goSearch() {
        clearCrumbs()
        screen = Screen.Search
        persistRoute()
    }

    /** 切到「我的网盘」账号总览（底部 Tab 之一）。 */
    fun goAccounts() {
        clearCrumbs()
        screen = Screen.Accounts
        persistRoute()
    }

    /** 切到设置页（底部 Tab 之一）。 */
    fun goSettings() {
        clearCrumbs()
        screen = Screen.Settings
        persistRoute()
    }

    /**
     * 进开发者模式。
     *
     * 从设置页进入，返回时回设置页（见 [onBackPressed]）。
     */
    fun goDevMode() {
        screen = Screen.DevMode
        persistRoute()
    }

    /**
     * 进「其他」视频分页。
     *
     * 从媒体库入口进来时**清空层级** —— 用户是在重新开始浏览，
     * 该从顶层看。
     *
     * 从播放器返回**不走这里**（那边直接 `screen = Screen.OtherMedia`），
     * 所以层级保留，用户回到刚才所在的那层目录。
     */
    fun goOtherMedia() {
        otherCrumbs.clear()
        screen = Screen.OtherMedia
        persistRoute()
    }

    /**
     * 刮削要用的源列表。UI 层注入（它持有 registry）。
     *
     * 调试接口也走这里 —— 保证「接口触发」和「用户点开始」
     * 命中完全相同的链路，否则验的不是用户会遇到的东西。
     */
    private var scrapeSourcesProvider: (() -> List<MediaSource>)? = null

    fun bindScrapeSources(provider: () -> List<MediaSource>) {
        scrapeSourcesProvider = provider
        // 统计作品数时也要用同一份源列表（否则「识别出 N 部」会虚高）
        scrapeRunner.bindSources(provider)
    }

    fun sourcesForScrape(): List<MediaSource> = scrapeSourcesProvider?.invoke().orEmpty()

    fun goFiles(hit: SearchHit) {
        clearCrumbs()
        screen = Screen.Files(hit)
        persistRoute()
    }

    /**
     * 进入某个资源源的网盘页。
     *
     * 切源时清目录栈 —— 夸克的 fid 和 WebDAV/SMB 的路径不是一套
     * 寻址，混在栈里会让面包屑和对上级目录都错乱。
     */
    fun goDrive(sourceId: String = SourceRegistry.QUARK_ID) {
        val changed = (screen as? Screen.Drive)?.sourceId != sourceId
        if (changed) clearCrumbs()
        screen = Screen.Drive(sourceId)
        persistRoute()
    }

    /**
     * 去媒体库。
     *
     * ## 为什么清 crumbs
     *
     * crumbs 是「当前目录栈」，属于 [Screen.Drive]。媒体库不是目录树
     * 的一部分，留着 crumbs 会让返回键把用户送回网盘深处 ——
     * 而他明明是从媒体库进来的。
     */
    fun goLibrary() {
        clearCrumbs()
        screen = Screen.Library
        persistRoute()
    }

    /** 打开一部作品的详情。 */
    fun goWorkDetail(work: MediaLibrary.Work) {
        screen = Screen.WorkDetail(work)
        persistRoute()
    }

    /** 在线播放历史（个人观看记录，非推荐）。 */
    fun goOnlineHistory() {
        screen = Screen.OnlineHistory
        persistRoute()
    }

    /** 在线作品详情：从播放历史点进来。 */
    fun goOnlineDetail(workId: String) {
        screen = Screen.OnlineDetail(workId)
        persistRoute()
    }

    fun goPlay(session: PlaySession, title: String, origin: PlayOrigin) {
        screen = Screen.Play(session, title, origin)
        persistRoute()
    }

    /** 进下一层目录。 */
    fun enterDir(fid: String, name: String) {
        crumbsOf(screen)?.add(fid to name)
    }

    /** 退到本页根目录（面包屑上的"根目录"按钮）。 */
    fun exitToRoot() {
        crumbsOf(screen)?.clear()
    }

    private fun clearCrumbs() {
        shareCrumbs.clear()
        driveCrumbs.clear()
        otherCrumbs.clear()
    }

    /**
     * 刮削相关的共享组件。
     *
     * ## 为什么放在 ViewModel 而不是各页面自己建
     *
     * 三个理由：
     *
     * 1. **ScrapeStore 有内存缓存**（绑定表），每页各建一份会读到
     *    不同的实例 —— 在 A 页保存的绑定，B 页看不到。
     * 2. **MediaLibrary 的元信息缓存有几十条**，重建等于每次都要
     *    重新请求 TMDB 详情。
     * 3. 页面切换会重建 Composable，`remember` 活不过去。
     *
     * 放在 ViewModel 里活到进程结束，符合「这些是全局状态」的事实。
     */
    val scrape by lazy { ScrapeComponents(getApplication()) }

    /**
     * 刮削执行器。
     *
     * ## 为什么放在 ViewModel 而不是页面里（这次改造的核心）
     *
     * 早先刮削跑在 `rememberCoroutineScope()` 里 —— 那个 scope 绑
     * Composable 生命周期。用户离开媒体库页（哪怕只是切到网盘页），
     * **刮削会被直接取消**。
     *
     * 放到 ViewModel 后：只要 App 进程活着，刮削就在跑，
     * 与页面进出无关。UI 通过 [ScrapeRunner.state] 订阅进度 ——
     * 中途离开再回来，照样能看到当前阶段。
     *
     * ## 为什么 listDir 在这里传
     *
     * `ScrapeRunner` 需要读网盘，但网盘客户端（`QuarkApi` + cookie）
     * 由 UI 层持有。这里先给一个「等注入」的实现，UI 进入页面时
     * 通过 [bindScrapeRunner] 补上真正的数据源。
     */
    val scrapeRunner: ScrapeRunner by lazy {
        ScrapeRunner(
            components = scrape,
            listDir = { fid -> scrapeListDir?.invoke(fid) ?: emptyList() },
            /*
             * 指纹批量取。
             *
             * 用「每次调用时再查变量」而不是求值时快照 —— 因为
             * `scrapeRunner` 是 lazy 的，可能在 UI 注入之前就被求值。
             * 闭包读的是变量本身，后续注入自然生效。
             *
             * 没注入时抛异常让 runner 捕获并退回全量：比返回空 Map 好，
             * 空 Map 会被当成「所有目录指纹都没回来」→ 全部重列。
             */
            pathList = { paths ->
                val fn = scrapePathList
                    ?: throw IllegalStateException("未注入指纹能力")
                fn(paths)
            },
        )
    }

    /** 网盘列目录的实现。UI 层注入。 */
    private var scrapeListDir: (suspend (String) -> List<DriveEntry>)? = null

    /**
     * 批量取目录指纹的实现（增量同步用）。UI 层注入。
     *
     * 只有夸克有 `path_list`；外部源留空 → 退回全量。
     */
    private var scrapePathList: (suspend (List<String>) -> Map<String, DriveEntry>)? = null

    /**
     * 注入网盘数据源。
     *
     * UI 拿到 cookie 后调用一次。之后即使 UI 销毁，
     * 刮削仍能用这些闭包继续跑（闭包捕获的是 QuarkApi 和 cookie
     * 字符串，不需要 Activity）。
     *
     * @param listDir 列单个目录
     * @param pathList 批量取目录指纹（增量同步用）。null = 这个源没有
     *        该能力（外部源），runner 会退回全量
     */
    fun bindScrapeRunner(
        listDir: suspend (String) -> List<DriveEntry>,
        pathList: (suspend (List<String>) -> Map<String, DriveEntry>)? = null,
    ) {
        scrapeListDir = listDir
        scrapePathList = pathList
    }

    /** 媒体库聚合。快捷方式，避免每处都写 `scrape.library`。 */
    val mediaLibrary: MediaLibrary get() = scrape.library

    /**
     * 请求直接播放某个 fid（深链 / 自动化测试用）。
     *
     * 不在此处发网络请求 —— ViewModel 拿不到 cookie 也不该管 IO。
     * 交给 UI 层在协程里取播放地址，这里只留一个待办标记。
     */
    var directPlayFid by mutableStateOf<String?>(null)
        private set

    /**
     * 深链请求序号。每次请求 +1。
     *
     * 为什么需要它：`directPlayFid` 被消费后会变回 null，如果 UI 用
     * `LaunchedEffect(directPlayFid)` 监听，清空会再触发一次重组，
     * 造成一次无意义的空跑。用序号当 key 就能保证「一次请求跑一次」，
     * 且第二次深链（fid 相同）也能被识别成新请求。
     */
    var directPlayTick by mutableStateOf(0)
        private set

    fun requestDirectPlay(fid: String) {
        directPlayFid = fid
        directPlayTick += 1
    }

    fun consumeDirectPlay(): String? {
        val value = directPlayFid
        directPlayFid = null
        return value
    }

    /* ---------------------------------------------------------------- 外部打开 */

    /**
     * 系统「用其他应用打开」传来的媒体（[android.content.Intent.ACTION_VIEW]）。
     *
     * 与 [requestDirectPlay] 同一套 tick 机制：ViewModel 不碰 IO，
     * 只留待办标记，由 UI 层构造会话去播。
     */
    private var externalUri by mutableStateOf<String?>(null)
    private var externalName by mutableStateOf("")
    var externalPlayTick by mutableStateOf(0)
        private set

    fun requestExternalPlay(uri: String, name: String) {
        externalUri = uri
        externalName = name
        externalPlayTick += 1
    }

    /** 取出待播的外部媒体（uri to 显示名），取完即清。 */
    fun consumeExternalPlay(): Pair<String, String>? {
        val u = externalUri ?: return null
        val n = externalName
        externalUri = null
        externalName = ""
        return u to n
    }

    /**
     * 系统返回键的统一处理。返回 true 表示"我消费了这次返回"。
     *
     * 判断顺序是**由细到粗**：
     *   1. 还在子目录里 → 退一层目录
     *   2. 已在本页根目录 → 退回搜索页
     *   3. 在搜索页      → 返回 false，交给系统退出 App
     */
    fun onBackPressed(): Boolean {
        val current = screen

        // ① 先退目录层级
        val crumbs = crumbsOf(current)
        if (crumbs != null && crumbs.isNotEmpty()) {
            crumbs.removeAt(crumbs.size - 1)
            return true
        }

        // ② 再退页面
        return when (current) {
            // 三个 Tab 根页之间靠底部导航切换，返回键不该拦截
            is Screen.Search, is Screen.Accounts, is Screen.Settings -> false
            is Screen.OnlineSearch -> { goSearch(); true }
            /* 在线历史是媒体库的子页：详情退回历史，历史退回媒体库 */
            is Screen.OnlineDetail -> { goOnlineHistory(); true }
            is Screen.OnlineHistory -> { goLibrary(); true }
            is Screen.Files -> { goSearch(); true }
            /*
             * 网盘目录浏览的上一级是「我的网盘」账号页（它才是入口），
             * 不是搜索页 —— 用户是从账号卡点进来的，退出去该回到那里。
             */
            is Screen.Drive -> { goAccounts(); true }
            /*
             * 媒体库现在是**根 Tab**（2026-11-25 起），不再有「上一级账号页」。
             * 根页的返回键不该被吞掉 —— 交给系统处理（退出 App），
             * 所以这里返回 false。
             *
             * 作品详情的上一级是媒体库：用户是「在库里点了一张海报」
             * 进来的，退出去该回到库里继续挑。
             */
            is Screen.Library -> false
            is Screen.WorkDetail -> { goLibrary(); true }
            /* 开发者模式从设置页进，退回设置页。 */
            is Screen.DevMode -> { goSettings(); true }
            is Screen.OtherMedia -> { goLibrary(); true }
            is Screen.Play -> {
                screen = when (val origin = current.origin) {
                    is PlayOrigin.FromShare -> Screen.Files(origin.hit)
                    is PlayOrigin.FromDrive -> Screen.Drive(origin.sourceId)
                    /*
                     * 从媒体库进的播放：经过作品详情就退回详情，
                     * 否则退回海报墙 —— 都不是网盘页。
                     */
                    is PlayOrigin.FromLibrary ->
                        origin.work?.let { Screen.WorkDetail(it) } ?: Screen.Library
                    // 从「其他视频」进的：退回那个分页继续翻
                    is PlayOrigin.FromOther -> Screen.OtherMedia
                    /* 在线源：从详情页进的退回详情，否则退回搜索页 */
                    is PlayOrigin.FromOnline -> origin.back ?: Screen.OnlineSearch
                    // 外部媒体：没有 App 内上一跳，回媒体库
                    is PlayOrigin.FromExternal -> Screen.Library
                }
                persistRoute()
                true
            }
        }
    }

    /**
     * 现在按返回键，App 内部还有没有退路？
     *
     * ## 为什么单独一个方法
     *
     * [onBackPressed] 会**真的执行**回退动作，不能拿它来「探路」。
     * UI 需要在不产生副作用的前提下知道「该不该拦截返回键」，
     * 所以把判据抽出来。
     *
     * 返回值直接决定 `BackHandler(enabled = ...)`：
     *   · true  → 拦截，调用 onBackPressed 逐级后退
     *   · false → 不拦截，交给系统退出 App
     *
     * 判据必须与 [onBackPressed] 完全一致 —— 两边不一致就会出现
     * 「拦截了但什么都没退」（卡住）或「没拦截却在中间页退出」（丢状态）。
     */
    fun canGoBack(): Boolean {
        val current = screen

        // 子目录还有层级可退
        val crumbs = crumbsOf(current)
        if (crumbs != null && crumbs.isNotEmpty()) return true

        /*
         * 四个 Tab 根页（搜索/媒体库/网盘总览/设置）都是根，没有退路 ——
         * 返回键应交系统退出 App，不能注册 BackHandler 吞掉。
         *
         * 这里必须与 onBackPressed 逐项一致。曾漏了 Library：
         * canGoBack=true 但 onBackPressed=false，BackHandler 吃掉了事件
         * 却什么都不退，用户要按很多次才偶然出桌面。
         */
        return when (current) {
            is Screen.Search, is Screen.Accounts, is Screen.Settings,
            is Screen.Library -> false
            is Screen.Files, is Screen.Drive, is Screen.Play,
            is Screen.WorkDetail, is Screen.DevMode, is Screen.OtherMedia,
            is Screen.OnlineSearch, is Screen.OnlineHistory, is Screen.OnlineDetail -> true
        }
    }

    // ---------------------------------------------------------------- 搜索

    var keyword by mutableStateOf("")
        private set

    var searchState by mutableStateOf<SearchState>(SearchState.Idle)
        private set

    fun updateKeyword(value: String) {
        keyword = value
    }

    fun updateSearchState(value: SearchState) {
        searchState = value
    }

    /**
     * 恢复上次状态 —— 但**只在系统回收进程后重建时**。
     *
     * ## 两种"重开"必须区别对待
     *
     * | 场景 | savedInstanceState | 用户期望 |
     * |---|---|---|
     * | 切后台被系统回收 | **非 null** | 回到原处，结果还在 |
     * | 从最近任务划掉后重开 | **null** | 干净启动，重新开始 |
     * | 旋转屏幕 | ViewModel 不重建，不走这里 | 无缝 |
     *
     * 判据用 `savedInstanceState` 是 Android 的标准做法：
     * Activity 被系统重建时系统会带上它，用户主动杀进程则不会。
     *
     * 主动杀的那次不恢复，顺手把磁盘快照也清掉 —— 否则下次切后台
     * 被回收时，会把一份"上次已作废"的旧结果恢复出来。
     *
     * 登录态不走这里：`CookieStore` 是 SharedPreferences，本来就地持久，
     * 主动杀 app 也不会丢。用户的要求正是"只保留登录态"。
     */
    fun restoreIfRecreated(savedInstanceStatePresent: Boolean) {
        val app = getApplication<Application>()

        if (!savedInstanceStatePresent) {
            /*
             * 干净启动：**不再清空搜索缓存**。
             *
             * ## 这里踩过一个大坑
             *
             * 原先这里调 `SearchCache.clear(app)`。当时缓存只有一份
             * （`search_cache.json`），意义是「上次残留的快照作废」。
             *
             * 后来改成按关键词分文件、并做 stale-while-revalidate，
             * `clear()` 同时变成了「删整个目录」。于是**每次正常启动
             * 都把缓存清空** —— 缓存永远命中不了，用户永远要等上游
             * 聚合那 20 秒。而且因为异常被 catch 吞掉，日志里一点
             * 线索都没有。
             *
             * 现在语义变了：缓存是**资产**不是残留物，
             * 干净启动应该保留它。真要作废由 TTL 和淘汰策略负责。
             * `clear()` 只留给用户手动「清除搜索历史」这类显式动作。
             */
            NavSnapshot.save(app, "")
            return
        }

        /*
         * 进程恢复时不知道上次搜的是什么词，所以取「任意一份」
         * 最近写入的缓存（`loadAny`），不是按词查。
         *
         * 这里也不卡 TTL：过期结果照样先显示出来，总比空白好 ——
         * 用户回来看到的是自己离开时的列表，想刷新再点一次搜索。
         */
        val snapshot = SearchCache.loadAny(app) ?: return

        keyword = snapshot.keyword
        searchState = SearchState.Success(
            hits = snapshot.hits,
            // 恢复的结果没有真实耗时，用缓存年龄表示「来自缓存」
            elapsedMs = snapshot.ageMs,
        )

        /**
         * 恢复到文件列表或网盘，不恢复播放页。
         *
         * `PlaySession` 带 CDN 校验用的 cookie 且有时效，持久化它
         * 等于把凭据落盘、还会恢复出一个必然失效的播放器。
         */
        val route = NavSnapshot.load(app)
        when (route) {
            ROUTE_ACCOUNTS -> screen = Screen.Accounts
            ROUTE_LIBRARY -> screen = Screen.Library
            ROUTE_SETTINGS -> screen = Screen.Settings
            ROUTE_DRIVE -> screen = Screen.Drive(SourceRegistry.QUARK_ID)
            else -> when {
                route?.startsWith(ROUTE_DRIVE_PREFIX) == true -> {
                    // 外部源网盘页：drive:<sourceId>
                    val sid = route.removePrefix(ROUTE_DRIVE_PREFIX)
                    if (sid.isNotBlank()) screen = Screen.Drive(sid)
                }
                route != null -> snapshot.hits.firstOrNull { it.shareUrl == route }?.let {
                    screen = Screen.Files(it)
                }
            }
        }
    }

    /** 页面变化时记一笔，供进程被回收后恢复。 */
    private fun persistRoute() {
        val route = when (val current = screen) {
            is Screen.Search -> ""
            is Screen.OnlineSearch -> ""
            is Screen.OnlineHistory, is Screen.OnlineDetail -> ""
            is Screen.Accounts -> ROUTE_ACCOUNTS
            is Screen.Settings -> ROUTE_SETTINGS
            is Screen.Files -> current.hit.shareUrl
            is Screen.Drive -> if (current.sourceId == SourceRegistry.QUARK_ID) {
                ROUTE_DRIVE
            } else "$ROUTE_DRIVE_PREFIX${current.sourceId}"
            /*
             * 媒体库**要持久化**：它已经是根 Tab（海报墙），
             * 进程被回收后再打开，最自然的就是回到海报墙接着挑片。
             *
             * 作品详情不持久化 —— 它带一整个 Work 对象，落盘要序列化，
             * 收益不抵成本；降级回媒体库即可。
             */
            is Screen.Library -> ROUTE_LIBRARY
            is Screen.WorkDetail -> ""
            // 开发者模式是临时诊断页，重启没必要回来
            is Screen.DevMode -> ""
            is Screen.OtherMedia -> ""
            is Screen.Play -> when (val origin = current.origin) {
                is PlayOrigin.FromShare -> origin.hit.shareUrl
                is PlayOrigin.FromDrive -> if (origin.sourceId == SourceRegistry.QUARK_ID) {
                    ROUTE_DRIVE
                } else "$ROUTE_DRIVE_PREFIX${origin.sourceId}"
                // 媒体库同样不持久化，重启回搜索页即可
                is PlayOrigin.FromLibrary -> ""
                is PlayOrigin.FromOther -> ""
                is PlayOrigin.FromOnline -> ""
                // 外部媒体是系统一次性的打开请求，不持久化
                is PlayOrigin.FromExternal -> ""
            }
        }
        NavSnapshot.save(getApplication(), route)
    }

    /** 搜索成功后落盘，供下次恢复。 */
    fun rememberSearch(keyword: String, hits: List<SearchHit>) {
        SearchCache.save(getApplication(), keyword, hits)
    }

    fun clearSearch() {
        keyword = ""
        searchState = SearchState.Idle
        SearchCache.clear(getApplication())
    }

    // ---------------------------------------------------------------- 分享解析缓存

    private data class CachedListing(
        val listing: DirListing,
        val stoken: String,
        val at: Long,
    )

    /** shareUrl -> 根目录内容。只缓存根目录；子目录按需拉，不占内存。 */
    private val shareCache = mutableMapOf<String, CachedListing>()

    fun cachedShare(shareUrl: String): DirListing? {
        val entry = shareCache[shareUrl] ?: return null
        if (System.currentTimeMillis() - entry.at > SHARE_TTL_MS) {
            shareCache.remove(shareUrl)
            return null
        }
        return entry.listing
    }

    /**
     * 取分享的 stoken。
     *
     * stoken 是进子目录必需的凭据，跟根目录内容一起缓存 ——
     * 否则每次点进文件夹都要重新换一次 token，白多一次请求。
     */
    fun shareStoken(shareUrl: String): String {
        val entry = shareCache[shareUrl] ?: return ""
        if (System.currentTimeMillis() - entry.at > SHARE_TTL_MS) return ""
        return entry.stoken
    }

    fun putShare(shareUrl: String, listing: DirListing, stoken: String) {
        shareCache[shareUrl] = CachedListing(listing, stoken, System.currentTimeMillis())
    }

    // ---------------------------------------------------------------- 转存状态

    /** 转存进度提示，null 表示空闲。 */
    var savingText by mutableStateOf<String?>(null)

    /** 已转存成功的条目名，用来把按钮变成「已转存」。 */
    val savedNames = mutableStateListOf<String>()

    /** 一次性错误提示，UI 显示后调 [consumeError] 清掉。 */
    var lastError by mutableStateOf<String?>(null)

    fun consumeError() {
        lastError = null
    }

    fun markSaved(name: String) {
        if (!savedNames.contains(name)) savedNames.add(name)
        savingText = null
    }

    fun reportError(message: String) {
        lastError = message
        savingText = null
    }

    /**
     * 待转存的上下文：转存页（save.html）要靠它显示「转存什么到哪」。
     *
     * ## 为什么放在 ViewModel 而不是页面参数
     *
     * WebView 的页面之间靠 URL 跳转，没法传对象。而转存上下文
     * （文件名、大小、来源分享）跨页要活到用户选完文件夹 ——
     * 必须是进程内状态，不能跟着某一次 setContent 走。
     *
     * ## 何时清
     *
     * 转存成功/取消后清空。留着会让下一次转存显示上一次的文件名。
     */
    var pendingSave by mutableStateOf<PendingSave?>(null)

    /** 待转存条目。 */
    data class PendingSave(
        /** 要转存的文件/文件夹名（显示用）。 */
        val entryName: String,
        /** 大小（字节），0 表示未知。 */
        val sizeBytes: Long,
        /** 来源说明，例如「来自夸克云搜索」/「来自分享」。 */
        val originLabel: String,
        /** 分享链接（有的话），转存时要用。 */
        val shareUrl: String = "",
        /** 原始 fidToken（分享内文件的转存凭证）。 */
        val fidToken: String = "",
        /**
         * 分享里要转存的那个条目的 fid。
         *
         * 搜索结果只有「分享链接」，具体转存哪个文件/文件夹要解析分享后才知道。
         * 解析结果放这里，save 页选完目标文件夹后直接用。
         */
        val sourceFid: String = "",
    )

    fun beginSave(
        entryName: String,
        sizeBytes: Long = 0,
        originLabel: String = "",
        shareUrl: String = "",
        fidToken: String = "",
        sourceFid: String = "",
    ) {
        pendingSave = PendingSave(entryName, sizeBytes, originLabel, shareUrl, fidToken, sourceFid)
    }

    fun clearSave() {
        pendingSave = null
        saveTargetFid = "0"
        saveTargetName = ""
    }

    /**
     * 只清「待转存条目」，保留目标目录。
     *
     * 转存成功后调：下次进 save 页不该还显示上一部片子，
     * 但连续转存同一部剧的多集时，目标目录不该每次重选。
     */
    fun clearSavePending() {
        pendingSave = null
    }

    /**
     * 转存目标目录。
     *
     * 用户在 save 页点进某个文件夹，就把这里更新成那个目录 ——
     * 底部「转存到 XX ›」显示的路径、以及真正执行转存时用的 toPdirFid，
     * 都读这两个值。`"0"` 是网盘根目录。
     */
    var saveTargetFid by mutableStateOf("0")
    var saveTargetName by mutableStateOf("")

    fun setSaveTarget(fid: String, name: String) {
        saveTargetFid = fid
        saveTargetName = name
    }

    private companion object {
        /**
         * 分享解析结果的缓存时长。
         *
         * 比搜索快照短：分享被删/改权限是常事，缓存太久点进去只会报错。
         * 15 分钟够覆盖"进列表 → 回搜索 → 再进列表"这个来回。
         */
        const val SHARE_TTL_MS = 15 * 60 * 1000L

        /** UI 偏好的 SharedPreferences 文件名。和会话/主题分开，互不干扰。 */
        const val PREFS_UI = "ui_prefs"

        /** 网盘页是否展开非媒体资源。 */
        const val KEY_SHOW_NON_MEDIA = "drive_show_non_media"

        /** 路由哨兵：表示上次停在「我的网盘」（夸克）。 */
        const val ROUTE_DRIVE = "__drive__"

        /** 外部源网盘页路由前缀：`drive:<sourceId>`。 */
        const val ROUTE_DRIVE_PREFIX = "drive:"

        /** 路由哨兵：上次停在「我的网盘」账号总览（底部 Tab）。 */
        const val ROUTE_ACCOUNTS = "__accounts__"

        /** 路由哨兵：上次停在「媒体库」海报墙（底部 Tab）。 */
        const val ROUTE_LIBRARY = "__library__"

        /** 路由哨兵：上次停在「设置」（底部 Tab）。 */
        const val ROUTE_SETTINGS = "__settings__"
    }
}

