package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * 配色一律从主题读。
 *
 * ## 为什么是 `@Composable get()` 而不是字段
 *
 * 这些名字在文件里被引用了几十处。全改成 `colors.xxx` 是一次
 * 大面积无意义 diff，还容易漏一处就留下写死的深色 —— 真机表现
 * 就是浅色主题下「标题看得见、卡片还是黑的」这种半吊子状态。
 *
 * 定义成 getter 后调用点一个字不用动，读的时候进组合拿当前主题的值。
 */
private val DpBg: Color @Composable get() = LocalAppColors.current.bg
private val DpCard: Color @Composable get() = LocalAppColors.current.surface
private val DpAccent: Color @Composable get() = LocalAppColors.current.accent
private val DpTextMain: Color @Composable get() = LocalAppColors.current.textMain
private val DpTextDim: Color @Composable get() = LocalAppColors.current.textDim
private val DpDanger: Color @Composable get() = LocalAppColors.current.danger
private val DpFolder: Color @Composable get() = LocalAppColors.current.warning

private sealed interface DriveState {
    data object Loading : DriveState
    data class Ready(val entries: List<DriveEntry>) : DriveState
    data class Failed(val message: String) : DriveState
}

/**
 * 一个视频的播放进度快照。
 *
 * 在这个页面里不用 `Playlist.Item` —— 那个带 `name`、`sizeBytes`、
 * `isCurrent` 等一堆播放列表才需要的字段，这里只要进度三件套。
 * 用一个窄的类型，避免为了显示进度去构造半个播放列表。
 */
private data class PlaySnapshot(
    val positionMs: Long,
    val durationMs: Long,
    val finished: Boolean,
) {
    /** 0f..1f。时长未知时返回 0（此时不画进度条）。 */
    val fraction: Float
        get() = when {
            finished -> 1f
            durationMs <= 0L -> 0f
            else -> (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
        }

    /** 是否值得显示进度（看过一点或已看完）。 */
    val hasProgress: Boolean
        get() = finished || (positionMs > 10_000L && durationMs > 0L)
}

/**
 * 我的网盘。
 *
 * ## 为什么播放按钮只能在这里
 *
 * 上游搜到的分享属于别人，直接播等于用户在看别人的网盘 ——
 * 既不合逻辑，也让人分不清内容到底进了谁的账户。
 *
 * 正确的产品路径是：
 *   搜到资源 → 转存到自己网盘 → **在这里播放**
 *
 * 所以播放按钮只出现在这个页面，且只对视频文件显示。
 */
@Composable
fun DrivePage(
    quark: QuarkApi,
    source: MediaSource,
    store: CookieStore,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    /**
     * 第二个参数是**同目录的所有条目**。
     *
     * 字幕文件和视频放在同一个文件夹里，只有拿到同级列表才能匹配。
     * 让上层去查而不是在这里查，是因为取下载地址要发网络请求，
     * 属于播放流程的一部分，不该混进列表渲染。
     */
    onPlay: (DriveEntry, List<DriveEntry>) -> Unit,
) {
    val scope = rememberCoroutineScope()

    // 目录栈在 ViewModel 里 —— 返回键必须能看见它才能逐级返回
    val crumbs = viewModel.driveCrumbs
    var state by remember { mutableStateOf<DriveState>(DriveState.Loading) }
    // 刷新计数：转存完回来点一下能重拉
    var reloadTick by remember { mutableStateOf(0) }

    /** 正在重命名的条目；null 表示弹窗关闭。 */
    var renaming by remember { mutableStateOf<DriveEntry?>(null) }

    /*
     * 媒体识别的渐进结果：目录 fid → 是否含媒体。
     *
     * ## `remember` 不能省（真机踩过）
     *
     * 第一版写的是 `val mediaMark = mutableStateMapOf<...>()` ——
     * 少了 `remember`。后果很隐蔽：
     *
     * - 每次重组都新建一个**空** Map
     * - 扫描协程把结果写进**旧**实例
     * - UI 读的是**新**实例，永远读不到
     *
     * 日志看着一切正常（「扫描完成：隐藏 11 个」），界面却一个不变。
     * 凡是 `mutableStateXxxOf` 都必须 `remember`，否则它就不是状态。
     */
    val mediaMark = remember {
        androidx.compose.runtime.mutableStateMapOf<String, Boolean>()
    }

    /** 是否把「非媒体资源」也摆出来（摆出来但不可点）。 */
    val showNonMedia = viewModel.driveShowNonMedia
    val setShowNonMedia: (Boolean) -> Unit = { viewModel.driveShowNonMedia = it }

    /*
     * 播放进度快照。
     *
     * ## 为什么要一次性算好，不让每行自己读
     *
     * `PlaybackProgress` 背后是 SharedPreferences。一个目录可能几十上百
     * 个视频，逐行调 `positionOf` + `durationOf` + `isFinished` 就是
     * 每行三次跨进程-ish 的读，重组时全部重跑 —— 列表会肉眼可见地顿。
     *
     * 按「当前目录的条目列表」做一次 `remember`，一次算完。
     * 目录变了列表引用就变，自然重算。
     *
     * ## 为什么只算视频
     *
     * 文件夹和字幕文件没有播放进度，算它们纯属浪费。
     */
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    val progress: Map<String, PlaySnapshot> = remember(state, uiContext) {
        val entries = (state as? DriveState.Ready)?.entries ?: return@remember emptyMap()
        entries.filter { it.isVideo }.associate { e ->
            e.fid to PlaySnapshot(
                positionMs = PlaybackProgress.positionOf(uiContext, e.fid),
                durationMs = PlaybackProgress.durationOf(uiContext, e.fid),
                finished = PlaybackProgress.isFinished(uiContext, e.fid),
            )
        }
    }

    /** 夸克根是 "0"，外部源根是空串（MediaSource.ROOT）。 */
    val isQuark = source.kind == MediaSource.Kind.QUARK
    val rootPath = if (isQuark) "0" else MediaSource.ROOT
    val currentFid = crumbs.lastOrNull()?.first ?: rootPath

    /*
     * 刮削。
     *
     * ## 识别的是「当前所在目录」而不是「列表里的每一项」
     *
     * 这才是降级链第 1 级的正确用法：用户点进「谷雨」这个文件夹，
     * 我们拿**目录名**去搜 TMDB，认出整部剧，然后把下面每个文件
     * 标成第几集。
     *
     * 如果对列表里每个子目录都去搜一遍，那是 N 次请求，而且识别
     * 结果也没地方显示（用户还没进去）。
     *
     * ## 用 ViewModel 里的共享组件
     *
     * 早先这里 `remember { ScrapeService.createOrNull(...) }` 自己建一份，
     * 后果是 `ScrapeStore` 每次进页面都是新实例 —— 它的内存缓存白做，
     * 而且在 A 页存的绑定，B 页读不到。
     *
     * 改成从 `viewModel.scrape` 拿，全局一份。
     */
    val scrapeService = remember(viewModel) { viewModel.scrape.serviceOrNull() }

    /** 当前目录的识别结果。null = 还没识别过 / 正在识别。 */
    var scrapeOutcome by remember(currentFid) {
        mutableStateOf<ScrapeService.Outcome?>(null)
    }

    /**
     * 上一次识别时的「文件指纹」（fid + 名字的拼接）。
     *
     * 防重复识别用：`state` 进 LaunchedEffect 的 key 之后会因无关
     * 刷新而重跑，靠这个判断「文件真的有变化吗」。
     */
    var scrapeFingerprint by remember(currentFid) { mutableStateOf<String?>(null) }

    /*
     * 扫描用**独立的 scope**，不用 LaunchedEffect 那个。
     *
     * ## 为什么必须分开
     *
     * `LaunchedEffect` 的 key（currentFid / reloadTick）一变，
     * 整个 block 会被取消 —— 连带把正在跑的扫描砍掉。
     * 真机踩过：日志里一片 `The coroutine scope left the composition`，
     * 扫描刚开始就死，结果一个都没标记上。
     *
     * `rememberCoroutineScope` 只要页面还在就一直活着，
     * 只在真正离开页面时才取消，这才是扫描该有的生命周期。
     */
    val scanScope = rememberCoroutineScope()

    LaunchedEffect(currentFid, reloadTick) {
        // 只有夸克需要登录态；外部源用自己的账号凭据
        if (isQuark && !store.hasCookie) {
            state = DriveState.Failed("请先登录夸克网盘")
            return@LaunchedEffect
        }
        /*
         * 只有用户主动点刷新才清缓存。
         * 单纯切目录时缓存仍然有效，能省掉重复请求。
         */
        // 缓存 key 加源前缀，防夸克/WebDAV/SMB 的 path 碰撞
        val cacheKey = MediaSource.key(source.id, currentFid)
        if (reloadTick > 0) {
            MediaScanner.invalidate()
            DriveCache.invalidate(uiContext, cacheKey)
        }

        /*
         * ── 第一步：缓存先上屏 ─────────────────────────────────
         *
         * 有缓存就**不进 Loading**。白屏闪一下是进目录最刺眼的体感问题，
         * 缓存命中时完全没必要闪。
         *
         * 缓存里的 mediaMark 一并恢复，所以列表一出来该藏的目录
         * 已经是藏好的，不会先冒出来再收回去 —— 那是最难看的一种抖动。
         */
        val cached = DriveCache.load(uiContext, cacheKey)
        if (cached != null) {
            mediaMark.clear()
            mediaMark.putAll(cached.mediaMarks)
            state = DriveState.Ready(cached.entries)
        } else {
            state = DriveState.Loading
        }

        /*
         * ── 第二步：后台拉最新列表 ─────────────────────────────
         *
         * 这一步才是「网盘有了新资源要出现、删了要消失」的来源。
         * 缓存只是先给用户看点东西，**不是最终答案**。
         */
        val fresh = try {
            withContext(Dispatchers.IO) { source.listDir(currentFid) }
        } catch (e: Exception) {
            /*
             * 拉取失败：有缓存就继续用缓存，**不要**把界面打成失败。
             *
             * 用户已经看到可用的列表了，一句「读取网盘失败」把它抹掉
             * 是负优化 —— 多数情况只是网络抖一下。只有完全没缓存才报错。
             */
            if (cached == null) {
                state = DriveState.Failed(e.message ?: "读取网盘失败")
            }
            return@LaunchedEffect
        }

        /*
         * 比对：内容和缓存一致时不动 UI。
         *
         * 除了 fid 还要比 name —— 重命名上线后名字会变，
         * 只比 fid 的话改完名字界面不刷新。
         */
        val changed = cached == null ||
            cached.entries.size != fresh.size ||
            cached.entries.zip(fresh).any { (a, b) -> a.fid != b.fid || a.name != b.name }

        if (changed) {
            state = DriveState.Ready(fresh)
            // 目录内容变了，清掉已不存在的目录的标记，避免内存里留垃圾
            if (cached != null) {
                val freshFids = fresh.filter { it.isDir }.map { it.fid }.toSet()
                mediaMark.keys.retainAll(freshFids)
            }
        }

        /*
         * ── 第三步：后台扫媒体标记 ─────────────────────────────
         */
        val ready = state as? DriveState.Ready ?: return@LaunchedEffect
        val dirFids = ready.entries.filter { it.isDir }.map { it.fid }
        if (dirFids.isEmpty()) {
            DriveCache.save(uiContext, cacheKey, ready.entries, mediaMark.toMap())
            return@LaunchedEffect
        }

        /*
         * 只扫**还没标记过**的目录。
         *
         * 从缓存恢复的目录已经有标记，跳过；新出现的目录才需要扫。
         * 这就是「增量」—— 而不是每次都从头来一遍。
         */
        val unscanned = dirFids.filter { mediaMark[it] == null }
        if (unscanned.isEmpty()) {
            DriveCache.save(uiContext, cacheKey, ready.entries, mediaMark.toMap())
            return@LaunchedEffect
        }

        scanScope.launch {
            if (isQuark) {
                MediaScanner.detectAll({ fid -> source.listDir(fid) }, unscanned) { fid, isMedia ->
                    mediaMark[fid] = isMedia
                }
            } else {
                /*
                 * 外部源（WebDAV/SMB）不做非媒体过滤。
                 *
                 * 这些是用户自己的服务，目录结构由用户掌控，
                 * 不像夸克网盘那样有大量「文档工具/备份」垃圾目录。
                 * 而且 WebDAV 的「夸克」这种顶层容器下面视频藏得很深，
                 * BFS 有限预算找不到就误判成非媒体 —— 用户明明知道
                 * 那个目录能进，却被禁用，体验很糟。
                 */
                unscanned.forEach { mediaMark[it] = true }
            }
            /*
             * 扫完落盘。
             *
             * 存**扫描完成后的完整状态**，下次进来能直接复用，
             * 不用重启后的第一轮再扫一遍。
             */
            val snapshot = (state as? DriveState.Ready)?.entries ?: return@launch
            DriveCache.save(uiContext, cacheKey, snapshot, mediaMark.toMap())
        }
    }

    /*
     * 刮削识别。
     *
     * ## key 里必须有 `state`
     *
     * 这是一个**真机上才暴露的 bug**：
     *
     * 早先 key 只有 `(currentFid, reloadTick, scrapeService)`，然后在
     * 函数体里 `val ready = state as? DriveState.Ready ?: return`。
     *
     * 问题：第一次组合时 `state` 还是 `Loading`（网络请求还没回来），
     * 于是直接 return —— 而 `state` 不是 key，它从 Loading 变成 Ready
     * 时这个 effect **不会重跑**。结果：识别一次都没执行过，
     * 界面上永远没有识别区，日志里一条记录都没有。
     *
     * 这类 bug 的隐蔽点在于「代码看着完全正确」—— 逻辑没错，
     * 是 Compose 的重启条件漏了一项。
     *
     * ## 用 `state` 而不是 `readyEntries` 做 key
     *
     * `DriveState.Ready` 是 data class，`entries` 相同时 equals 相等，
     * Compose 不会因「重建了等价对象」而重跑。所以直接用 `state` 安全，
     * 不用再抽一个派生 key。
     *
     * ## 根目录不识别
     *
     * fid = "0" 是网盘顶层的一堆分类文件夹，不是某部剧。
     * 对它搜 TMDB 毫无意义，还白烧一次请求。
     */
    LaunchedEffect(currentFid, reloadTick, scrapeService, state) {

        val svc = scrapeService ?: return@LaunchedEffect
        val crumb = crumbs.lastOrNull() ?: return@LaunchedEffect
        if (currentFid == rootPath) return@LaunchedEffect

        val ready = state as? DriveState.Ready ?: return@LaunchedEffect

        /*
         * 收集要识别的文件。
         *
         * ## 先看当前层，不够再往下钻
         *
         * 真实资源常常是「剧名目录 / 画质分类目录 / 具体文件」三层：
         *
         * ```
         * 伟大的长征/
         *   ├── 4K HDR 高码率 60帧/01.mkv
         *   └── 4K SDR/01.mkv
         * ```
         *
         * 只取当前层会拿到 0 个文件 → 判成「无法识别」。
         * 而让用户点进去，目录名就变成「4K SDR」了 —— 剧名信息丢了。
         *
         * 所以：当前层有音视频就直接用；没有就往下钻一层层的收集。
         * 这样「剧名在上层、文件在下层」的结构也能正确配对。
         */
        val currentFiles = ready.entries
            .filter { it.isMedia }
            .map { ScrapeService.FileInput(fid = it.fid, name = it.name) }

        val files: List<ScrapeService.FileInput> = if (currentFiles.isNotEmpty()) {
            currentFiles
        } else if (ready.entries.any { it.isDir }) {
            MediaTreeWalker.collect(currentFid) { fid ->
                source.listDir(fid)
            }
        } else {
            emptyList()
        }

        /*
         * 防重复识别。
         *
         * `state` 进 key 之后，它从 Ready 变成**另一个** Ready 时
         * effect 会重跑 —— 比如后台扫描完媒体标记后会 setState 一次。
         * 那不该导致再查一遍 TMDB（浪费请求，而且识别区会闪一下）。
         *
         * 判据：这个目录已经有结果了，且文件集合没变，就跳过。
         *
         * 用 fid 集合做比对而不是整个对象：文件名可能被改（重命名），
         * 那时应该重新识别 —— 所以比的是 fid 序列 + 名字。
         */
        val fingerprint = files.joinToString("|") { "${it.fid}:${it.name}" }
        if (scrapeOutcome != null && scrapeFingerprint == fingerprint) {

            return@LaunchedEffect
        }
        scrapeFingerprint = fingerprint


        scrapeOutcome = null
        val outcome = try {
            svc.scrapeDirectory(
                ScrapeService.DirInput(
                    fid = currentFid,
                    name = crumb.second,
                    files = files,
                    sourceId = source.id,
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            /*
             * 识别失败不该影响看片。
             *
             * 网络不通、key 失效、TMDB 挂了 —— 都走这里。
             * 界面上会显示一句「识别失败」而不是彻底静默 ——
             * 静默的话用户会以为功能不存在，反复进目录也找不到原因。
             */
            android.util.Log.w("Scrape", "识别失败：${e.message}")
            ScrapeService.Outcome.Failed(e.message ?: "识别失败")
        }
        scrapeOutcome = outcome

    }

    /*
     * 根容器用 Box。
     *
     * ## 为什么不是 Column
     *
     * 重命名弹窗要盖在整页之上、并且铺满全屏（背后压暗）。
     * 如果把它放在 Column 里当第三个子项，它只会占 Column
     * 分给它的那点高度 —— 而上面那个 LazyColumn 用了
     * `fillMaxSize()`，会把剩余空间吃干净，弹窗直接变 0 高。
     *
     * 这个坑在 FolderPickerSheet 上踩过一次（面板看似打开、
     * 屏幕毫无变化），不再踩第二次：**要盖内容，容器必须是 Box**。
     */
    Box(modifier = Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DpBg)
            /*
             * 让开系统状态栏。
             *
             * `enableEdgeToEdge()` 是全局开的，内容会铺到状态栏底下。
             * 不退避的话标题和返回键会被信号/电量压住 —— 实测就是这样。
             *
             * 播放器是唯一例外：它自己隐藏系统栏做沉浸式，不走这里。
             */
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                // 统一走 ViewModel：它会先退目录、再退页面
                onClick = { viewModel.onBackPressed() },
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = DpTextMain,
                )
            }
            Text(
                text = crumbs.lastOrNull()?.second ?: "我的网盘",
                color = DpTextMain,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { reloadTick += 1 }) {
                Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = DpTextDim)
            }
        }

        if (crumbs.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { viewModel.exitToRoot() }) {
                    Text("我的网盘", color = DpAccent, fontSize = 11.sp)
                }
                Text("/", color = DpTextDim, fontSize = 11.sp)
                Text(
                    crumbs.last().second,
                    color = DpTextDim,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        when (val current = state) {
            is DriveState.Loading -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = DpAccent)
                    Spacer(Modifier.height(12.dp))
                    Text("正在读取网盘…", color = DpTextDim, fontSize = 12.sp)
                }
            }

            is DriveState.Failed -> Box(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(current.message, color = DpDanger, fontSize = 13.sp)
            }

            is DriveState.Ready -> {
                Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                    Spacer(Modifier.height(8.dp))

                    if (current.entries.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("网盘里还没有内容", color = DpTextDim, fontSize = 13.sp)
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "去搜索页找到一个资源，点「转存」",
                                    color = DpTextDim,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    } else {
                        /*
                         * 显示过滤。
                         *
                         * ## 产品规则：只显示视频与音频
                         *
                         * 网盘里混着的图片、文档、压缩包、字幕（.ass/.srt）
                         * 全部不显示。字幕虽然播放时要用，但它是**附属资源**，
                         * 不该在列表里占一行跟影片平起平坐。
                         *
                         * ## 三态
                         *
                         * | 类型 | 显示 | 理由 |
                         * |---|---|---|
                         * | 目录 | 扫到有音视频才显示 | 见 MediaScanner |
                         * | 音视频文件 | 显示 | 就是用户要的 |
                         * | 其他文件 | 藏（可展开） | 图片/文档/压缩包/字幕都是噪音 |
                         */
                        val isHidden: (DriveEntry) -> Boolean = { e ->
                            if (e.isDir) {
                                // 目录：扫完确认没音视频才藏
                                mediaMark[e.fid] == false
                            } else {
                                // 文件：不是音视频就藏。这一条以前漏了，
                                // 导致目录里图片、字体、压缩包全在列表里。
                                !e.isMedia
                            }
                        }
                        val hiddenCount = current.entries.count(isHidden)
                        val visible = current.entries.filter { e ->
                            !isHidden(e) || showNonMedia
                        }

                        Text(
                            buildString {
                                append(current.entries.count { it.isDir })
                                append(" 个文件夹 · ")
                                append(current.entries.count { it.isVideo })
                                append(" 个视频")
                                val audio = current.entries.count { it.isAudio }
                                if (audio > 0) {
                                    append(" · ")
                                    append(audio)
                                    append(" 个音频")
                                }
                            },
                            color = DpTextDim,
                            fontSize = 11.sp,
                        )

                        /*
                         * 识别结果。
                         *
                         * 放在统计信息下面、列表上面 —— 用户一进来先看到
                         * 「这是什么片」，再往下看是第几集。
                         *
                         * 顺序上必须是「先有列表再识别」（识别依赖文件列表），
                         * 所以这里按状态渲染，识别完自动出现，不打断浏览。
                         */
                        scrapeOutcome?.let { outcome ->
                            Spacer(Modifier.height(8.dp))
                            ScrapeCard(outcome)
                        }

                        /*
                         * 隐藏提示条。
                         *
                         * 只在真的有东西被藏起来时出现 —— 没有噪音的目录
                         * 说一句「已隐藏 0 项」纯属打扰。
                         *
                         * 点一下展开/收起：展开后那些项仍然**不可点**，
                         * 因为它们的意义只是「我知道这里有东西，但不用」。
                         */
                        if (hiddenCount > 0) {
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0x14FFFFFF), RoundedCornerShape(6.dp))
                                    .clickable { setShowNonMedia(!showNonMedia) }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (showNonMedia) {
                                        "已显示 $hiddenCount 个非媒体资源（不可交互），点击收起"
                                    } else {
                                        "非媒体资源已隐藏（$hiddenCount 个），点击可显示"
                                    },
                                    color = DpTextDim,
                                    fontSize = 11.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (showNonMedia) "▾" else "▸",
                                    color = DpTextDim,
                                    fontSize = 11.sp,
                                )
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(visible, key = { it.fid }) { entry ->
                                DriveEntryRow(
                                    entry = entry,
                                    disabled = isHidden(entry),
                                    snapshot = progress[entry.fid],
                                    /*
                                     * 集号。
                                     *
                                     * 从识别结果里按 fid 反查 —— 识别时
                                     * `assignEpisodes` 已经算好了每个文件
                                     * 是第几集，这里只是查表显示。
                                     *
                                     * 没识别出来就是 null，行上不显示集号
                                     * （而不是显示「第 0 集」这种垃圾）。
                                     */
                                    episodeLabel = (scrapeOutcome as? ScrapeService.Outcome.Matched)
                                        ?.episodes
                                        ?.firstOrNull { it.fileFid == entry.fid }
                                        ?.let { "第 ${it.episode} 集" },
                                    onOpenDir = { viewModel.enterDir(entry.fid, entry.name) },
                                    onPlay = { onPlay(entry, current.entries) },
                                    /*
                                     * 只有夸克支持重命名 —— 外部源（WebDAV/SMB）
                                     * 的 fid 是路径，走 quark.rename 必然失败，
                                     * 还会弹误导性的「请先登录夸克」。外部源用
                                     * 默认空实现，长按无反应。
                                     */
                                    onRename = if (isQuark) {
                                        { renaming = entry }
                                    } else {
                                        {}
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /*
     * 重命名弹窗。
     *
     * 放在 Column **之后**（Box 的第二个子项），才能覆盖在列表上方。
     */
    renaming?.let { target ->
        RenameDialog(
            entry = target,
            onSubmit = { newName ->
                val cookie = store.cookie
                if (cookie.isNullOrEmpty()) {
                    "登录状态失效，请重新登录"
                } else {
                    try {
                        quark.rename(cookie, target.fid, newName)
                        /*
                         * 成功后让列表重拉。
                         *
                         * `reloadTick++` 会触发那个 `LaunchedEffect` 重跑。
                         * 名字改了，不重拉的话界面仍是旧名字。
                         *
                         * 为什么不本地改内存里的 name：`DriveEntry` 是
                         * 不可变 data class，列表存在 state 里，本地改
                         * 要重建整个 state，比重新拉一次复杂；而且服务端
                         * 可能对名字做了清洗（去空格等），以它返回的为准
                         * 更可靠。
                         */
                        reloadTick++
                        null
                    } catch (e: Exception) {
                        e.message ?: "重命名失败"
                    }
                }
            },
            onDismiss = { renaming = null },
        )
    }
    }
}

/*
 * `combinedClickable` 在 Compose foundation 里还是实验 API。
 *
 * 显式 opt-in 而不是全局 `allWarningsAsErrors=false` ——
 * 只对这一个函数放行，将来升级 Compose 时编译器会重新提醒。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun DriveEntryRow(
    entry: DriveEntry,
    /**
     * 是否为「已确认的非媒体资源」。
     *
     * 这类项只在用户主动展开时才渲染，且**完全不可交互** ——
     * 不响应点击、文字压暗。它们存在的意义只是让用户确认
     * 「系统没把我的东西弄丢」，而不是让他去操作。
     */
    disabled: Boolean = false,
    /** 播放进度。null 表示不是视频、或还没看过。 */
    snapshot: PlaySnapshot? = null,
    /**
     * 刮削识别出的集号标签，如「第 3 集」。
     *
     * null = 没识别出来。**不显示空占位** —— 没识别时说一句
     * 「第 ? 集」是垃圾信息，宁可什么都不显示。
     */
    episodeLabel: String? = null,
    onOpenDir: () -> Unit,
    onPlay: () -> Unit,
    /** 长按重命名。 */
    onRename: () -> Unit = {},
) {
    /*
     * 进度展示规则（与选集面板保持一致）：
     *
     * | 状态 | 右侧文字 | 进度条 |
     * |---|---|---|
     * | 已看完 | 「已看完」 | 满格，压暗 |
     * | 看过一点 | 百分比两位小数 | 实际比例 |
     * | 没看过 | 播放按钮 | 不画 |
     *
     * 没看过的不画空槽 —— 一条空进度条是视觉噪音，反而看不清
     * 哪些真的有进度。
     */
    val showProgress = snapshot != null && snapshot.hasProgress
    val fraction = snapshot?.fraction ?: 0f

    /*
     * 用 Column 包住「主行 + 进度条」。
     *
     * 进度条要通栏画在卡片底部（横跨整行），而 Row 里的子项
     * 只能横向排 —— 所以拆成两行。进度条那块自己有 start/end
     * padding，与文字左缘对齐。
     */
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(DpCard, RoundedCornerShape(8.dp))
            /*
             * 点击和长按都走 combinedClickable。
             *
             * ## 为什么不能写两个修饰符
             *
             * 早先这里是 `.clickable { ... }` 单独一行，再叠一个
             * `.combinedClickable(...)` —— 两者都在抢指针事件，
             * 长按大概率不触发（被前一个 clickable 消费掉了）。
             *
             * 一个修饰符同时声明 onClick 和 onLongClick 才稳。
             *
             * ## 禁用项（非媒体资源）不给长按
             *
             * 它们本来就设计成「不可交互」，允许改名会破坏这个约定。
             */
            .combinedClickable(
                enabled = !disabled,
                onClick = {
                    /*
                     * 音频也走播放。
                     *
                     * 音频和视频在播放器那边是同一套（VLC 都能放），
                     * 区别只是有没有画面。`isMedia` 覆盖两者。
                     */
                    if (entry.isDir) {
                        onOpenDir()
                    } else if (entry.isMedia) {
                        onPlay()
                    }
                },
                onLongClick = onRename,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = when {
                    entry.isDir -> Icons.Default.Folder
                    /*
                     * 音频用音符图标，和视频区分开。
                     *
                     * 虽然都能播，但用户扫列表时需要一眼认出
                     * 「这条是歌不是片」—— 用同一个影片图标会误导。
                     */
                    entry.isAudio -> Icons.Default.MusicNote
                    else -> Icons.Default.Movie
                },
                contentDescription = null,
                tint = when {
                    disabled -> DpTextDim.copy(alpha = 0.35f)
                    entry.isDir -> DpFolder
                    else -> DpTextDim
                },
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    entry.name,
                    color = if (disabled) DpTextDim.copy(alpha = 0.5f) else DpTextMain,
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (entry.readableSize.isNotEmpty() || episodeLabel != null) {
                    Spacer(Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (entry.readableSize.isNotEmpty()) {
                            Text(
                                entry.readableSize,
                                color = DpTextDim.copy(alpha = if (disabled) 0.4f else 1f),
                                fontSize = 10.sp,
                            )
                        }
                        /*
                         * 集号。
                         *
                         * 和文件大小同一行、放在它前面 —— 集号比体积重要，
                         * 用户的视线先扫到「第几集」，再看多大。
                         *
                         * 用主色小标签而不是纯文字：一眼能看出「这是识别
                         * 出来的」而不是文件名的一部分。
                         */
                        episodeLabel?.let { label ->
                            if (entry.readableSize.isNotEmpty()) {
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                text = label,
                                color = DpAccent,
                                fontSize = 10.sp,
                                modifier = Modifier
                                    .background(
                                        DpAccent.copy(alpha = 0.12f),
                                        RoundedCornerShape(4.dp),
                                    )
                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(8.dp))

            when {
                disabled -> Text("非媒体", color = DpTextDim.copy(alpha = 0.5f), fontSize = 10.sp)
                entry.isDir -> Text("›", color = DpTextDim, fontSize = 18.sp)
                /*
                 * 音视频：**进度文字 + 播放按钮并排**。
                 *
                 * 用 `isMedia` 而不是 `isVideo` —— 音频也要有播放按钮。
                 * 音频没有「看到哪」，但 `snapshot` 对它恒为 null
                 * （进度表只收视频），所以 `showProgress` 天然是 false，
                 * 只显示按钮，不会画错进度条。
                 *
                 * ## 一次改错的地方（记下来）
                 *
                 * 我最初写成 `showProgress -> 进度文字`，把播放按钮
                 * 整个顶掉了，理由是「整行本来就能点」。
                 *
                 * 那是想当然：主色按钮是**明确的操作入口**，
                 * 用户扫一眼就知道这里能按。换成一行灰色百分比之后，
                 * 「能点」这件事只存在于设计者的脑子里，界面上没有。
                 * 有进度的视频反倒比没进度的更不像能播的东西，
                 * 逻辑整个反了。
                 *
                 * 正确做法是两者都留：进度说明「看到哪」，
                 * 按钮说明「能播」。信息不冲突，并排占不了多少宽度。
                 */
                entry.isMedia -> {
                    if (showProgress) {
                        ProgressLabel(snapshot!!)
                        Spacer(Modifier.width(8.dp))
                    }
                    Box(
                        modifier = Modifier
                            .background(DpAccent, RoundedCornerShape(6.dp))
                            .clickable(onClick = onPlay)
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        /*
                         * 主色底 + 白字。
                         *
                         * ## 为什么不是绿底黑字
                         *
                         * 早先是 `success` 绿底 + `0xFF06281A` 近黑字：
                         * 深绿配近黑，对比度本来就低，浅色主题下
                         * （success = 0xFF16A34A）更像一块发暗的脏绿。
                         *
                         * 而且全 App 的其他主按钮 —— 搜索页、分享页
                         * 的「转存」—— 用的都是 accent 主色，只有这里
                         * 单独一个绿色，没有任何功能含义上的理由。
                         *
                         * 统一成 accent：视觉一致，白字在任何主题下都够亮。
                         */
                        Text(
                            "播放",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                else -> Text("无法播放", color = DpTextDim, fontSize = 10.sp)
            }
        }

        if (showProgress && !disabled) {
            Box(
                modifier = Modifier
                    .padding(start = 40.dp, end = 12.dp, bottom = 8.dp)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(DpTextDim.copy(alpha = 0.2f), RoundedCornerShape(1.5.dp)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .height(3.dp)
                        .background(
                            // 看完的压暗，避免和「正在看」抢注意力
                            if (snapshot?.finished == true) {
                                DpTextDim.copy(alpha = 0.6f)
                            } else {
                                DpAccent
                            },
                            RoundedCornerShape(1.5.dp),
                        ),
                )
            }
        }
    }
}

/**
 * 右侧的进度文字。
 *
 * 两位小数，`Locale.US` 强制小数点 —— 中文/欧洲 locale 下 `%.2f`
 * 可能输出逗号，和「百分比」的认知不符。
 */
@Composable
private fun ProgressLabel(snapshot: PlaySnapshot) {
    Text(
        text = if (snapshot.finished) {
            "已看完"
        } else {
            String.format(
                java.util.Locale.US,
                "%.2f%%",
                snapshot.fraction * 100f,
            )
        },
        color = if (snapshot.finished) DpTextDim else DpAccent,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
    )
}
