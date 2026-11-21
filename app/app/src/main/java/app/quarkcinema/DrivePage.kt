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
import kotlinx.coroutines.launch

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

    val currentFid = crumbs.lastOrNull()?.first ?: "0"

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

    /*
     * 上次扫描过的目录集合。
     *
     * 防止同一个目录被反复扫。真机日志见过每 7~8 秒重复触发一次
     * （`LaunchedEffect` 因为上层状态变化重启），虽然缓存让第二次
     * 瞬间完成，但 `mediaMark.clear()` + 重填会让列表闪一下，
     * 而且白跑一遍协程调度。
     */
    var lastScannedDirs by remember { mutableStateOf<List<String>?>(null) }

    LaunchedEffect(currentFid, reloadTick) {
        if (!store.hasCookie) {
            state = DriveState.Failed("请先登录夸克网盘")
            return@LaunchedEffect
        }
        /*
         * 只有用户主动点刷新（reloadTick 变化）才清缓存。
         * 单纯切目录时缓存仍然有效，能省掉重复请求。
         */
        if (reloadTick > 0) {
            MediaScanner.invalidate()
            lastScannedDirs = null
        }

        state = DriveState.Loading
        state = try {
            val loaded = quark.listDrive(store.cookie, currentFid)
            DriveState.Ready(loaded)
        } catch (e: Exception) {
            DriveState.Failed(e.message ?: "读取网盘失败")
        }

        /*
         * 列表已上屏，再在后台扫目录。
         *
         * 顺序很重要：先 setState 让用户立刻看到东西，再逐格标记。
         * 反过来的话首屏要多等好几秒（几十个目录 × 每次请求）。
         */
        val ready = state as? DriveState.Ready ?: return@LaunchedEffect
        val dirFids = ready.entries.filter { it.isDir }.map { it.fid }
        if (dirFids.isEmpty()) return@LaunchedEffect
        if (lastScannedDirs == dirFids) return@LaunchedEffect
        lastScannedDirs = dirFids

        mediaMark.clear()
        scanScope.launch {
            MediaScanner.detectAll(quark, store.cookie, dirFids) { fid, isMedia ->
                mediaMark[fid] = isMedia
            }
        }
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
                         * 媒体识别过滤。
                         *
                         * 三态处理，每一态都有明确理由：
                         *
                         * | 状态 | 显示 | 理由 |
                         * |---|---|---|
                         * | 是文件 | 显示 | 文件本身就能判（视频/字幕），不需要扫 |
                         * | 还没扫完 | 显示 | 先给用户看到东西，扫完再收敛，避免首屏空白 |
                         * | 扫完=非媒体 | 藏（可展开） | 这才是要清理的噪音 |
                         */
                        val isHidden: (DriveEntry) -> Boolean = { e ->
                            e.isDir && mediaMark[e.fid] == false
                        }
                        val hiddenCount = current.entries.count(isHidden)
                        val visible = current.entries.filter { e ->
                            !isHidden(e) || showNonMedia
                        }

                        Text(
                            "${current.entries.count { it.isDir }} 个文件夹 · " +
                                "${current.entries.count { it.isVideo }} 个视频",
                            color = DpTextDim,
                            fontSize = 11.sp,
                        )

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
                                    onOpenDir = { viewModel.enterDir(entry.fid, entry.name) },
                                    onPlay = { onPlay(entry, current.entries) },
                                    /*
                                     * 长按重命名。
                                     *
                                     * 不用「每行加个铅笔按钮」——
                                     * 那会让每一行多一个图标，列表立刻变吵，
                                     * 而重命名是低频操作，不值得常驻占位。
                                     *
                                     * 长按是文件管理器里重命名的通用手势，
                                     * 用户不用学。
                                     */
                                    onRename = { renaming = entry },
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
                    if (entry.isDir) onOpenDir() else if (entry.isVideo) onPlay()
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
                imageVector = if (entry.isDir) Icons.Default.Folder else Icons.Default.Movie,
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
                if (entry.readableSize.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        entry.readableSize,
                        color = DpTextDim.copy(alpha = if (disabled) 0.4f else 1f),
                        fontSize = 10.sp,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))

            when {
                disabled -> Text("非媒体", color = DpTextDim.copy(alpha = 0.5f), fontSize = 10.sp)
                entry.isDir -> Text("›", color = DpTextDim, fontSize = 18.sp)
                /*
                 * 视频：**进度文字 + 播放按钮并排**。
                 *
                 * ## 一次改错的地方（记下来）
                 *
                 * 我最初写成 `showProgress -> 进度文字`，把播放按钮
                 * 整个顶掉了，理由是「整行本来就能点」。
                 *
                 * 那是想当然：绿色按钮是**明确的操作入口**，
                 * 用户扫一眼就知道这里能按。换成一行灰色百分比之后，
                 * 「能点」这件事只存在于设计者的脑子里，界面上没有。
                 * 有进度的视频反倒比没进度的更不像能播的东西，
                 * 逻辑整个反了。
                 *
                 * 正确做法是两者都留：进度说明「看到哪」，
                 * 按钮说明「能播」。信息不冲突，并排占不了多少宽度。
                 */
                entry.isVideo -> {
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
