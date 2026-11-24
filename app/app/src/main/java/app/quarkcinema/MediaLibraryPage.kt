package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import coil.compose.AsyncImage

/**
 * 媒体库：刮削结果的聚合视图。
 *
 * ## 为什么单独一页
 *
 * 网盘页是「按目录看文件」，媒体库是「按作品看资源」——
 * 两种完全不同的组织方式，塞进一页会互相干扰。
 *
 * ## 和网盘页的关系
 *
 * 入口在网盘管理页顶部（见 `AccountsPage`）。点进来是这一页。
 *
 * ## 三分类
 *
 * 电影 / 剧集 / 其他。用 LazyColumn 竖着排三个横向滑动条，
 * 和爆米花的布局一致 —— 那套布局用户已经熟悉。
 *
 * 每个分类空着就整段不显示（不画一个空标题）。
 */
@Composable
fun MediaLibraryPage(
    viewModel: AppViewModel,
    quark: QuarkApi,
    cookie: String,
    registry: SourceRegistry,
    onBack: () -> Unit,
    /**
     * 是否画左上角返回箭头。
     *
     * 媒体库是底部根 Tab 时不画（`false`）；如果将来从这个页面
     * 再往下推一层（比如未来的「筛选结果」子页复用本页），可以传 `true`。
     */
    showBack: Boolean = false,
    onOpenWork: (MediaLibrary.Work) -> Unit,
    /** 打开「其他视频」分页。 */
    onOpenOther: () -> Unit = {},
    /**
     * 列目录。纠错降级到「其他」前要复核目录内容
     * （安装包目录里没有视频，不该进「其他视频」）。
     */
    listDir: (suspend (String) -> List<DriveEntry>)? = null,
) {
    val colors = LocalAppColors.current
    val appContext = androidx.compose.ui.platform.LocalContext.current

    /*
     * 组件从 ViewModel 拿，不自己建。
     *
     * ScrapeStore / MediaLibrary 都有内存缓存，各页各建一份会让
     * 「在网盘页存的绑定，媒体库读不到」，而且元信息缓存白做。
     */
    val scrape = viewModel.scrape

    var catalog by remember { mutableStateOf<MediaLibrary.Catalog?>(null) }
    var loading by remember { mutableStateOf(true) }
    var refreshTick by remember { mutableStateOf(0) }

    /*
     * 刮削状态来自 ViewModel，不是本页。
     *
     * ## 这是「刮削不依赖前台」的关键
     *
     * 早先所有进度都是 `remember { mutableStateOf(...) }` ——
     * 那是 Composable 的局部状态，页面销毁就没了，而且
     * `rememberCoroutineScope` 会连带取消正在跑的刮削。
     *
     * 现在：
     * ```
     * ScrapeRunner（活到进程结束）
     *      └─ StateFlow<State> → collectAsState → 本页只负责显示
     * ```
     *
     * 用户切走再回来，StateFlow 里还是当前阶段，进度条照样在转。
     */
    val runner = viewModel.scrapeRunner
    val runnerState by runner.state.collectAsState()

    /*
     * 刮削方式。
     *
     * 存在本地 —— 用户选过一次就记住，下次进来还是那种。
     */
    var mode by remember { mutableStateOf(ScrapeMode.load(appContext)) }
    var showModeSheet by remember { mutableStateOf(false) }

    /*
     * 参与刮削的全部源。
     *
     * 开放式开发：刮削器不写死夸克。而且**一次全扫**而不是让用户挑
     * 一个 —— 同一部剧在夸克和 WebDAV 下其实是同一批文件，
     * 分源扫会拿到不同步的增量快照，集数对不上（真机踩过）。
     */
    val sources = remember(refreshTick) { registry.all() }

    /*
     * 长按海报选中的作品 —— 用于弹「重新识别 / 手动纠错」菜单。
     *
     * 为什么放在这里而不是 PosterCard 内部：重扫要调 runner、
     * 完成后要刷新 catalog，这些都是页面级的依赖。
     */
    var longPressedWork by remember { mutableStateOf<MediaLibrary.Work?>(null) }

    /** 手动纠错对话框选中的作品。 */
    var correctingWork by remember { mutableStateOf<MediaLibrary.Work?>(null) }

    /*
     * 「其他视频」的数量。
     *
     * 跟着 catalog 一起刷新 —— 刮削完它可能变多，
     * 入口上的数字要跟上。
     */
    val otherCount = remember(catalog, refreshTick) {
        scrape.otherMedia.count()
    }

    /**
     * 从 ScrapeRunner 的状态推导出 UI 需要的几个布尔/数值。
     *
     * 这样下面那一大片 UI 代码不用改 —— 它们读的还是
     * `scanProgress` / `syncProgress` / `aiRunning` 这些名字，
     * 但值来自 StateFlow 而不是局部状态。
     */
    val scanProgress: LibraryScanner.Progress? =
        (runnerState as? ScrapeRunner.State.Scanning)?.progress
    val syncProgress: DriveSync.Progress? =
        (runnerState as? ScrapeRunner.State.Syncing)?.progress
    val aiRunning: Boolean = runnerState is ScrapeRunner.State.Thinking
    val aiProgress: Pair<Int, Int>? = (runnerState as? ScrapeRunner.State.Thinking)
        ?.let { it.done to it.total }
    val aiProposals: List<ScrapeTools.GroupProposal> =
        (runnerState as? ScrapeRunner.State.Proposing)?.proposals ?: emptyList()
    val metaFilling: Boolean = runnerState is ScrapeRunner.State.Scanning

    /*
     * 源列表变了就更新「哪些源还活着」。
     *
     * 用户删掉 WebDAV 后，绑定表里的 `webdav:1` 记录仍在（保留历史），
     * 但媒体库不该再显示它 —— 点进去源都没了，播不了。
     *
     * 放在这里一次注入，所有 buildCatalog 调用点自动一致。
     */
    LaunchedEffect(refreshTick, sources) {
        scrape.library.aliveSourceIds = sources.map { it.id }.toSet()
    }

    /**
     * 重聚合一次。
     *
     * 扫描过程中每识别出一部就调它 —— 这就是「流式」：
     * 海报一张张出现，而不是等全部扫完才一起冒出来。
     *
     * 定义成局部 lambda 而不是 suspend fun：它要在
     * `LaunchedEffect`、`startScan` 的协程、以及回调里都能调，
     * lambda 捕获当前作用域的 catalog setter 更直接。
     */
    val rebuild: () -> Unit = {
        val bindings = scrape.store.allSeries()
        val files = scrape.store.allFiles()
        catalog = scrape.library.buildCatalog(bindings = bindings, files = files)
    }

    /*
     * 刮削完成后重聚合。
     *
     * ## 为什么必须单独挂一个 effect（真机 bug）
     *
     * 下面那个 `LaunchedEffect(refreshTick)` 只在**进页面/手动刷新**时跑，
     * 它读到的 `bindings` 是那一刻的快照。而刮削是在它之后才把新绑定
     * 写进 `ScrapeStore` 的 —— 于是「刚刮出来的片」不会出现在海报墙上，
     * 用户以为识别失败了（真机案例：`余红旧事（2026）` 绑定和元信息
     * 都写好了，墙上却没有）。
     *
     * 用 `runnerState` 做 key：每识别出一部，`scanAll` 会回调进度，
     * state 变化 → 这里重聚合 → 海报实时冒出来。
     */
    LaunchedEffect(runnerState) {
        if (runnerState is ScrapeRunner.State.Scanning || catalog != null) {
            rebuild()
        }
    }

    /*
     * 加载聚合结果。
     *
     * 分两步：
     *   ① 先用已有元信息聚合（秒出，可能有缺图）
     *   ② 后台补齐缺的详情，补完再聚合一次
     *
     * 不能等全部补完再显示 —— 新库第一次进来要几十个详情请求，
     * 等完可能要半分钟，屏幕一直空着。
     */
    LaunchedEffect(refreshTick) {
        loading = catalog == null

        val bindings = scrape.store.allSeries()
        val files = scrape.store.allFiles()

        // 第一步：能显示多少先显示多少
        catalog = scrape.library.buildCatalog(bindings = bindings, files = files)
        loading = false

        // 第二步：补齐缺的元信息
        val missing = scrape.library.missingMeta(bindings, files)
        if (missing.isEmpty()) return@LaunchedEffect

        /*
         * 这里不再维护 `metaFilling` 标志。
         *
         * 早先它是本页的局部状态，补元信息时置 true 转圈。
         * 现在 spinner 跟着 `ScrapeRunner.State.Scanning` 走 ——
         * 那是「刮削在跑」的准确信号。
         *
         * 进入页面时的补元（别的会话留下的缺图）是**静默**的：
         * 海报一条条出现，不需要一个转圈打断用户。
         */
        for ((tmdbId, mediaType) in missing) {
            val detail = scrape.tmdb?.detail(tmdbId, mediaType) ?: continue
            scrape.library.putMeta(MediaLibrary.metaOf(detail))
            /*
             * 每补一条就重聚合一次 —— 海报一张张冒出来，
             * 比「全部补完再一起出现」体验好得多。
             *
             * 重聚合是纯内存操作，几十条也不卡。
             */
            catalog = scrape.library.buildCatalog(bindings = bindings, files = files)
        }
    }

    /**
     * 启动刮削。
     *
     * ## 交给 ViewModel 的 ScrapeRunner
     *
     * 不在这里 `launch` —— 那样协程绑 Composable 生命周期，
     * 用户切走页面就被取消。
     *
     * `ScrapeRunner` 自己持 scope，活到进程结束；本页只订阅状态。
     */
    fun startScan() {
        /*
         * 一次刮全部源（Master 定调）。
         *
         * ## 为什么不再让用户选「扫哪个源」
         *
         * 夸克和 WebDAV 常指向同一个网盘，分两次扫会让同一部剧
         * 拿到两份不同的增量快照 —— 真机上表现为「同一部剧
         * 夸克 21 集、WebDAV 56 集」，看着像两个数据源打架。
         *
         * 一次全刮 = 所有源对齐到同一时刻的真实结构，结果是单一事实。
         *
         * ## 模式
         *
         * AI 阶段依赖 DriveIndex（夸克专属映射表），所以只要列表里
         * 有外部源就整体走原生 —— 混着跑没有意义，AI 对它们空转。
         */
        val targets: List<MediaSource?> = registry.all().map { it as MediaSource? }
        val hasExternal = targets.any { it?.id != SourceRegistry.QUARK_ID }
        val runMode = if (hasExternal) ScrapeMode.NATIVE else mode
        ScrapeMode.save(appContext, runMode)

        /*
         * 夸克仍走 cookie 注入（登录态会刷新，必须取最新的）。
         * 外部源由 runner 的 currentSource 提供 listDir，不依赖这里。
         */
        viewModel.bindScrapeRunner(
            listDir = { fid -> quark.listDrive(cookie, fid) },
            /*
             * 指纹批量取 —— 增量同步的核心能力。
             *
             * 只有夸克有 `/file/info/path_list`。传的是闭包不是结果，
             * 所以每次刮削都会用**当时最新**的 cookie（登录态会刷新）。
             */
            pathList = { paths -> quark.pathList(cookie, paths) },
        )

        /*
         * 让调试接口也能触发刮削，且走完全相同的源列表。
         *
         * 不共用这段的话，接口触发和用户点「开始」会跑不同的路径 ——
         * 那调试验的就不是用户会遇到的东西。
         */
        viewModel.bindScrapeSources { registry.all() }

        runner.start(runMode, targets)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding(),
    ) {
        // ------------------------------------------------ 顶栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            /*
             * 返回箭头只在「作为子页进来」时才画。
             *
             * 2026-11-25 起媒体库是底部第四个 Tab（根页），根页画返回箭头
             * 是错的 —— 底部已有常驻导航，左上角再给一个「返回」，
             * 用户会以为能退回某个上级，实际只能退出 App。
             */
            if (showBack) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        tint = colors.textMain,
                    )
                }
            } else {
                Spacer(Modifier.width(14.dp))
            }
            Text(
                "媒体库",
                color = colors.textMain,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            /*
             * 这里原先有一个额外的蓝色小圈（metaFilling），但它和右侧
             * 刮削按钮的红色转圈都由 `Scanning` 状态触发 —— 两个圈同时转，
             * 用户还以为出了两套任务。红圈在按钮位置、能点取消，
             * 信息量更全，蓝圈纯属重复噪音，已移除。
             */

            /*
             * 刮削按钮：扫描图标。
             *
             * ## 为什么从文字按钮改成图标
             *
             * 带底色的「刮削」文字块放在顶栏里很突兀 ——
             * 左边是返回箭头（纯图标），右边突然来个色块文字，
             * 像两个不同 App 的控件拼在一起。
             *
             * 改成扫描图标（DocumentScanner）：
             *   · 和返回箭头同一种控件，顶栏视觉统一
             *   · 取景框的图形语义就是「扫描」，一眼能懂
             *   · 说明文字挪到按钮下方，不占顶栏空间
             *
             * ## 运行中切换成转圈
             *
             * 同步阶段也算进行中（那时 scanProgress 还是 null），
             * 所以两个状态都要算 —— 否则同步中停不下来。
             * 点转圈同样能取消。
             */
            val scanning = scanProgress != null || syncProgress != null
            IconButton(
                onClick = {
                    if (scanning) {
                        runner.cancel()
                    } else {
                        showModeSheet = true
                    }
                },
            ) {
                if (scanning) {
                    CircularProgressIndicator(
                        modifier = Modifier.width(20.dp).height(20.dp),
                        color = colors.danger,
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        Icons.Default.DocumentScanner,
                        contentDescription = "刮削",
                        tint = colors.accent,
                    )
                }
            }

            /*
             * 刷新按钮已移除。
             *
             * 它语义不明 —— 用户不知道「刷新」是重新聚合、重新拉详情，
             * 还是重新扫描网盘。三种动作成本差几个数量级，
             * 一个图标说不清，容易误触。
             *
             * 真需要更新时：换刮削方式重新跑，或者切走再切回来
             * （`LaunchedEffect(refreshTick)` 会重跑一次聚合）。
             */
        }

        // ------------------------------------------------ 方式说明
        /*
         * 「选择你刮削的方式」这行小字已移除（2026-11-25）。
         *
         * 它本意是给右上角刮削图标做提示，但它被渲染在顶栏**下方**
         * （海报墙区域的第一行），看起来像整页的副标题 ——
         * 一个根 Tab 页顶着「选择你刮削的方式」很莫名，
         * 用户会以为整页都在等他选点什么。
         *
         * 图标的含义由它自己的 contentDescription("刮削") 和
         * 点开后的 ScrapeModeSheet 承担，不需要额外一行说明。
         */

        // ------------------------------------------------ 方式选择
        if (showModeSheet) {
            ScrapeModeSheet(
                current = mode,
                colors = colors,
                sources = sources,
                /*
                 * 只记选择，不启动。
                 *
                 * 启动由弹窗里的「开始」按钮触发 —— 用户可以先切几下
                 * 比较两种方式的说明，想好了再点开始。
                 */
                onPick = { picked ->
                    mode = picked
                    ScrapeMode.save(appContext, picked)
                },
                onStart = {
                    showModeSheet = false
                    startScan()
                },
                onDismiss = { showModeSheet = false },
            )
        }

        // ------------------------------------------------ AI 状态与提议
        /*
         * AI 刮削的结果展示。
         *
         * ## 为什么提议要用户确认
         *
         * AI 会判错。自动应用意味着用户看到莫名其妙的海报，
         * 而且不知道是哪一步出的错。让他看一眼提议再决定 ——
         * 比事后排查便宜得多。
         */
        if (aiRunning) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.width(12.dp).height(12.dp),
                    color = colors.accent,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = aiProgress?.let { (d, t) -> "AI 分析中 $d/$t 批" } ?: "AI 分析中…",
                    color = colors.textDim,
                    fontSize = 10.sp,
                )
            }
        }

        /*
         * 状态文案。
         *
         * 从 ScrapeRunner 的阶段推导 —— 用户离开再回来时，
         * 这句提示也跟着恢复，不会变成空白。
         */
        val aiMessage: String? = when (val s = runnerState) {
            is ScrapeRunner.State.Syncing -> "正在同步网盘结构…"
            is ScrapeRunner.State.Thinking ->
                if (s.total > 0) "第二步：AI 分析 ${s.done}/${s.total} 批" else "第二步：${s.note}"
            is ScrapeRunner.State.Done -> s.message
            is ScrapeRunner.State.Failed -> s.message
            is ScrapeRunner.State.Cancelled -> "已取消"
            else -> null
        }

        aiMessage?.let { msg ->
            Text(
                text = msg,
                color = if (runnerState is ScrapeRunner.State.Failed) colors.danger else colors.textDim,
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        if (aiProposals.isNotEmpty()) {
            AiProposalPanel(
                proposals = aiProposals,
                colors = colors,
                onApply = {
                    /*
                     * 应用提议。
                     *
                     * ## 必须写两个地方（真机 bug）
                     *
                     * 早先只写了 `driveIndex.rebuildGroups` —— 那是
                     * 映射表（目录树的索引），但媒体库读的是
                     * `ScrapeStore` 里的绑定。两者完全不相通。
                     *
                     * 真机表现：点了「应用」，提示「已应用 N 组」，
                     * 但海报墙**一点变化都没有**。数据写到了没人看的地方。
                     *
                     * 所以这里要做两件事：
                     *
                     * | 目标 | 作用 |
                     * |---|---|
                     * | `DriveIndex` | 建虚拟分组，AI 下轮能看到 |
                     * | `ScrapeStore` | 写绑定，媒体库才能显示 |
                     *
                     * ## 仍然不碰用户网盘
                     *
                     * 两个都是本地数据。分组是引用，不是移动。
                     */
                    val now = System.currentTimeMillis()

                    // ① 映射表：建虚拟分组
                    scrape.driveIndex.rebuildGroups(
                        aiProposals.associate { it.groupName to it.memberFids },
                        syncedAt = now,
                    )

                    // ② 绑定表：让媒体库能显示
                    var written = 0
                    for (p in aiProposals) {
                        for (fid in p.memberFids) {
                            /*
                             * 成员可能是目录，也可能是散装文件。
                             *
                             * 目录写 SeriesBinding（一部剧一个目录），
                             * 文件写 FileBinding —— 两者在媒体库里
                             * 都归到同一个 tmdbId 下。
                             */
                            val node = scrape.driveIndex.node(fid) ?: continue
                            val name = node.name

                            if (node.kind == DriveIndex.NodeKind.Dir) {
                                scrape.store.saveSeries(
                                    ScrapeStore.SeriesBinding(
                                        dirFid = fid,
                                        dirName = name,
                                        mediaType = p.mediaType,
                                        tmdbId = p.tmdbId,
                                        tmdbName = p.groupName,
                                        season = null,
                                        /*
                                         * AI 提议的置信度直接带过来。
                                         *
                                         * 未验证的（tmdbId=0）压到 0.3 以下，
                                         * 界面上会显示「识别可能有误」。
                                         */
                                        confidence = if (p.isVerified) {
                                            p.confidence
                                        } else {
                                            p.confidence.coerceAtMost(0.3f)
                                        },
                                        manual = true,
                                        updatedAt = now,
                                    )
                                )
                                written++
                            } else if (node.kind == DriveIndex.NodeKind.File) {
                                scrape.store.saveFile(
                                    ScrapeStore.FileBinding(
                                        fileFid = fid,
                                        fileName = name,
                                        mediaType = p.mediaType,
                                        tmdbId = p.tmdbId,
                                        tmdbName = p.groupName,
                                        season = 1,
                                        episode = 0,
                                        confidence = if (p.isVerified) {
                                            p.confidence
                                        } else {
                                            p.confidence.coerceAtMost(0.3f)
                                        },
                                        manual = true,
                                        updatedAt = now,
                                    )
                                )
                                written++
                            }
                        }
                    }

                    // ③ 重聚合 —— 海报墙立刻反映变化
                    rebuild()

                    /*
                     * 清掉 Proposing 状态。
                     *
                     * 状态在 runner 里，不能像早先那样直接赋
                     * `aiProposals = emptyList()` —— 那是局部变量了。
                     */
                    runner.clearProposals()
                },
                onDismiss = {
                    runner.clearProposals()
                    rebuild()
                },
            )
        }

        // ------------------------------------------------ 同步进度
        /*
         * 同步阶段单独显示。
         *
         * 不和扫描进度混在一起 —— 同步几秒、扫描几分钟，
         * 混着会让用户看到进度条从 100% 跳回 0%，以为出错了。
         */
        syncProgress?.let { p ->
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "正在同步网盘结构…",
                        color = colors.textDim,
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (p.filesFound > 0) {
                        Text(
                            "已发现 ${p.filesFound} 个视频",
                            color = colors.accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                androidx.compose.material3.LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = colors.accent,
                    trackColor = colors.surfaceHigh,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "已遍历 ${p.dirsDone} 个目录",
                    color = colors.textDim.copy(alpha = 0.7f),
                    fontSize = 10.sp,
                )
            }
        }

        // ------------------------------------------------ 扫描进度
        scanProgress?.let { p ->
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (p.total > 0) {
                            "扫描中 ${p.scanned}/${p.total}"
                        } else {
                            "正在收集目录…"
                        },
                        color = colors.textDim,
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (p.matched > 0) {
                        Text(
                            "已识别 ${p.matched} 部",
                            color = colors.accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                /*
                 * 进度条。
                 *
                 * total 未知时不画动画条 —— 那会让人以为卡住了。
                 * 用一条 indeterminate 的细线提示「在动」。
                 */
                if (p.total > 0) {
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { p.fraction },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                        color = colors.accent,
                        trackColor = colors.surfaceHigh,
                    )
                } else {
                    androidx.compose.material3.LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                        color = colors.accent,
                        trackColor = colors.surfaceHigh,
                    )
                }
                if (p.currentName.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = p.currentName,
                        color = colors.textDim.copy(alpha = 0.7f),
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        // ------------------------------------------------ 扫描结果提示
        /*
         * 结果提示已合并进上面的 `aiMessage`。
         *
         * 早先是独立的 `scanResult`，但它的内容（「扫描完成：N 个目录，
         * 识别出 M 部」）和 `ScrapeRunner.State.Done.message` 是同一件事。
         * 分两处显示会出现两句重复的提示。
         */

        when {
            loading -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = colors.accent)
            }

            catalog?.isEmpty != false -> EmptyLibrary()

            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val c = catalog!!

                if (c.movies.isNotEmpty()) {
                    item { SectionHeader("电影", c.movies.size) }
                    item { WorkRow(c.movies, onOpenWork) { longPressedWork = it } }
                }
                if (c.tvShows.isNotEmpty()) {
                    item { SectionHeader("剧集", c.tvShows.size) }
                    item { WorkRow(c.tvShows, onOpenWork) { longPressedWork = it } }
                }
                if (c.variety.isNotEmpty()) {
                    item { SectionHeader("综艺", c.variety.size) }
                    item { WorkRow(c.variety, onOpenWork) { longPressedWork = it } }
                }

                /*
                 * 「其他」不在首页铺海报。
                 *
                 * Master 的规则：非影视视频（录屏、教程、私人视频）
                 * 没有 TMDB 元信息，混在电影海报里视觉割裂，
                 * 而且用户翻海报是找片看的，被录屏打断很烦。
                 *
                 * 只给一个入口，点进去是缩略图网格。
                 */
                item {
                    OtherMediaEntry(
                        count = otherCount,
                        colors = colors,
                        onClick = onOpenOther,
                    )
                }

                // 署名 —— TMDB 条款硬要求
                item {
                    Spacer(Modifier.height(20.dp))
                    Text(
                        text = TmdbClient.ATTRIBUTION,
                        color = colors.textDim.copy(alpha = 0.6f),
                        fontSize = 9.sp,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
        }

        /*
         * 长按海报弹出的操作菜单。
         *
         * 放在 Column 内、内容之后 —— Dialog 是独立窗口，
         * 位置无所谓，但需要页面级的状态（longPressedWork）。
         */
        val cw = correctingWork
        if (cw != null) {
            CorrectWorkDialog(
                work = cw,
                components = viewModel.scrape,
                colors = colors,
                listDir = listDir,
                onDismiss = { correctingWork = null },
                onCorrected = { rebuild() },
            )
        }

        val lw = longPressedWork
        if (lw != null) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { longPressedWork = null }) {
                WorkActionsDialog(
                    work = lw,
                    colors = colors,
                    onRescan = {
                        longPressedWork = null
                        viewModel.scrapeRunner.rescanWork(lw) {
                            // 完成后重聚合海报墙
                            rebuild()
                        }
                    },
                    onCorrect = {
                        longPressedWork = null
                        correctingWork = lw
                    },
                    onDismiss = { longPressedWork = null },
                )
            }
        }
    }
}

/** 长按海报后的操作菜单。 */
@Composable
private fun WorkActionsDialog(
    work: MediaLibrary.Work,
    colors: AppColors,
    onRescan: () -> Unit,
    onCorrect: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .padding(20.dp),
    ) {
        Text(
            work.title,
            color = colors.textMain,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "当前识别：${work.meta.tmdbId} · ${work.sources.size} 个资源",
            color = colors.textDim,
            fontSize = 11.sp,
        )
        Spacer(Modifier.height(16.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surfaceHigh)
                .clickable { onRescan() }
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("🔄", fontSize = 18.sp)
            Spacer(Modifier.width(12.dp))
            Column {
                Text("TMDB 信息补全", color = colors.textMain, fontSize = 13.sp)
                Text(
                    "重搜匹配 + 重拉海报演职员 + 补全集数与每集信息",
                    color = colors.textDim,
                    fontSize = 10.sp,
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surfaceHigh)
                .clickable { onCorrect() }
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("✏️", fontSize = 18.sp)
            Spacer(Modifier.width(12.dp))
            Column {
                Text("手动纠错", color = colors.textMain, fontSize = 13.sp)
                Text(
                    "从搜索结果里自己选正确的作品",
                    color = colors.textDim,
                    fontSize = 10.sp,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "取消",
            color = colors.textDim,
            fontSize = 12.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onDismiss() }
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun EmptyLibrary() {
    val colors = LocalAppColors.current
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("媒体库还是空的", color = colors.textDim, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            Text(
                "点右上角「刮削」，扫描网盘后就会出现在这里",
                color = colors.textDim.copy(alpha = 0.7f),
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun SectionHeader(title: String, count: Int) {
    val colors = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            color = colors.textMain,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            count.toString(),
            color = colors.textDim,
            fontSize = 12.sp,
        )
    }
}

/**
 * 「其他视频」入口卡片。
 *
 * 首页只给这一个入口，不铺海报 —— 那些是非影视内容，
 * 混进电影海报里视觉割裂，也打断用户翻片。
 */
@Composable
private fun OtherMediaEntry(
    count: Int,
    colors: AppColors,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("📁", fontSize = 18.sp)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "其他视频",
                color = colors.textMain,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                if (count > 0) {
                    "$count 个 · 非影视内容（录屏、教程、私人视频）"
                } else {
                    "识别不出的视频会收在这里"
                },
                color = colors.textDim,
                fontSize = 10.sp,
            )
        }
        if (count > 0) {
            Text(
                "$count",
                color = colors.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.width(6.dp))
        }
        Text("›", color = colors.textDim, fontSize = 16.sp)
    }
}

/** 一行横向滑动的海报。 */
@Composable
private fun WorkRow(
    works: List<MediaLibrary.Work>,
    onOpen: (MediaLibrary.Work) -> Unit,
    onLongPress: (MediaLibrary.Work) -> Unit,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(works, key = { it.tmdbId }) { work ->
            PosterCard(work, onOpen, onLongPress)
        }
    }
}

/**
 * 一张海报卡片。
 *
 * 宽高比 2:3 是电影海报的标准比例 —— 用别的比例裁出来的人脸会变形。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun PosterCard(
    work: MediaLibrary.Work,
    onOpen: (MediaLibrary.Work) -> Unit,
    onLongPress: (MediaLibrary.Work) -> Unit,
) {
    val colors = LocalAppColors.current

    Column(
        modifier = Modifier
            .width(110.dp)
            .clip(RoundedCornerShape(8.dp))
            .combinedClickable(
                onClick = { onOpen(work) },
                onLongClick = { onLongPress(work) },
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.surfaceHigh),
        ) {
            val poster = work.meta.posterUrl
            if (poster != null) {
                AsyncImage(
                    model = poster,
                    contentDescription = work.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                /*
                 * 没有海报：显示标题首字。
                 *
                 * 不画一个灰方块 —— 那看起来像加载失败。
                 * 首字至少能让人认出是哪部。
                 */
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = work.title.take(1),
                        color = colors.textDim,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            /*
             * 评分角标。
             *
             * 只在有评分时显示（TMDB 有些冷门条目是 0 分）。
             */
            if (work.meta.voteAverage > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(5.dp)
                        .background(colors.bg.copy(alpha = 0.82f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "%.1f".format(work.meta.voteAverage),
                        color = colors.accent,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            /*
             * 多资源角标。
             *
             * 只在 >1 时显示 —— 一份资源是常态，标个「1」是噪音。
             */
            if (work.sourceCount > 1) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .background(colors.accentSolid, RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "${work.sourceCount} 版",
                        color = androidx.compose.ui.graphics.Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        Spacer(Modifier.height(5.dp))

        Text(
            text = work.title,
            color = colors.textMain,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = buildString {
                work.meta.year?.let { append(it) }
                if (work.meta.year != null && work.isTv) append(" · ")
                if (work.isTv && work.meta.episodeCount != null) {
                    append("${work.meta.episodeCount} 集")
                }
            },
            color = colors.textDim,
            fontSize = 9.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ============================================================ 刮削方式


/**
 * 方式选择弹窗。
 *
 * ## 为什么用底部弹窗而不是对话框
 *
 * 手机上从底部滑出的面板单手够得到，对话框在屏幕中间，
 * 大屏手机要挪手。而且这个选择不是「危险确认」，
 * 不需要挡住整个屏幕。
 */
@Composable
private fun ScrapeModeSheet(
    current: ScrapeMode,
    colors: AppColors,
    sources: List<MediaSource>,
    onPick: (ScrapeMode) -> Unit,
    onStart: () -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surface, RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                .padding(horizontal = 18.dp, vertical = 18.dp),
        ) {
            Text(
                "选择刮削方式",
                color = colors.textMain,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "两种方式可以随时切换，已识别的结果不会丢",
                color = colors.textDim,
                fontSize = 10.sp,
            )
            Spacer(Modifier.height(14.dp))

            ScrapeMode.entries.forEach { m ->
                val on = m == current
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                        .background(
                            if (on) colors.accent.copy(alpha = 0.10f) else colors.surfaceHigh,
                            RoundedCornerShape(12.dp),
                        )
                        .clickable { onPick(m) }
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = m.title,
                            color = if (on) colors.accent else colors.textMain,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (on) {
                            Text(
                                "当前",
                                color = colors.accent,
                                fontSize = 9.sp,
                                modifier = Modifier
                                    .background(
                                        colors.accent.copy(alpha = 0.15f),
                                        RoundedCornerShape(4.dp),
                                    )
                                    .padding(horizontal = 5.dp, vertical = 2.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = m.detail,
                        color = colors.textDim,
                        fontSize = 10.sp,
                        lineHeight = 15.sp,
                    )
                }
            }

            // ------------------------------------------------ 扫描范围
            Spacer(Modifier.height(10.dp))
            Text(
                "扫描范围",
                color = colors.textMain,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            /*
             * 不再给「扫哪个源」的选择器。
             *
             * 用户的心智是「把我所有东西都扫一遍」，不是「先挑一个源」。
             * 而分源扫的副作用很实际：同一部剧在不同源下的增量快照
             * 不同步，集数会对不上。一次全刮才是单一事实。
             *
             * 这里只**说明**会扫哪些源，不给选择。
             */
            Text(
                text = if (sources.isEmpty()) {
                    "没有可扫描的源"
                } else {
                    "全部 ${sources.size} 个源（一次扫完，结果对齐）"
                },
                color = colors.textDim,
                fontSize = 10.sp,
            )
            Spacer(Modifier.height(8.dp))
            sources.forEach { src ->
                val kindLabel = when (src.kind) {
                    MediaSource.Kind.QUARK -> "夸克"
                    MediaSource.Kind.WEBDAV -> "WebDAV"
                    MediaSource.Kind.SMB -> "SMB"
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp)
                        .background(colors.surfaceHigh, RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "$kindLabel · ${src.displayName}",
                        color = colors.textMain,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Text("参与扫描", color = colors.accent, fontSize = 9.sp)
                }
            }

            Spacer(Modifier.height(4.dp))
            /*
             * 开始 / 取消。
             *
             * 选方式只记选择，启动要显式点「开始」—— 用户可以
             * 先切几下比较说明，想好了再跑。
             *
             * 两个按钮等宽并排，「开始」用主色（这是主要动作），
             * 「取消」用弱色。
             */
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "取消",
                    color = colors.textDim,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .weight(1f)
                        .background(colors.surfaceHigh, RoundedCornerShape(10.dp))
                        .clickable { onDismiss() }
                        .padding(vertical = 12.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                Text(
                    text = "开始",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .weight(1f)
                        .background(colors.accentSolid, RoundedCornerShape(10.dp))
                        .clickable { onStart() }
                        .padding(vertical = 12.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }
}

/**
 * AI 提议面板。
 *
 * 列出 AI 认为该合并的目录组，让用户确认。
 *
 * ## 为什么显示「理由」和「把握度」
 *
 * 用户要判断「这条提议对不对」，得知道 AI 凭什么这么想。
 * 只给结果等于逼他盲信 —— 而 AI 确实会错。
 *
 * 把握度低的用不同颜色标出来，提醒重点看。
 */
@Composable
private fun AiProposalPanel(
    proposals: List<ScrapeTools.GroupProposal>,
    colors: AppColors,
    onApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .background(colors.surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(
            "AI 提议合并 ${proposals.size} 组",
            color = colors.textMain,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            "确认后写入媒体库。你的网盘文件不会被动。",
            color = colors.textDim,
            fontSize = 9.sp,
        )
        Spacer(Modifier.height(10.dp))

        proposals.take(6).forEach { p ->
            Row(verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = p.groupName,
                        color = colors.textMain,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (p.reason.isNotBlank()) {
                        Text(
                            text = p.reason,
                            color = colors.textDim,
                            fontSize = 9.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${p.memberFids.size} 目录",
                    color = colors.textDim,
                    fontSize = 9.sp,
                )
                Spacer(Modifier.width(6.dp))
                /*
                 * 把握度。低于 0.6 用警示色 —— 那些最该被人工看一眼。
                 */
                Text(
                    text = "${(p.confidence * 100).toInt()}%",
                    color = if (p.confidence >= 0.6f) colors.success else colors.warning,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(6.dp))
        }

        if (proposals.size > 6) {
            Text(
                "…还有 ${proposals.size - 6} 组",
                color = colors.textDim,
                fontSize = 9.sp,
            )
            Spacer(Modifier.height(6.dp))
        }

        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "应用",
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .background(colors.accentSolid, RoundedCornerShape(8.dp))
                    .clickable { onApply() }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
            Text(
                "忽略",
                color = colors.textDim,
                fontSize = 11.sp,
                modifier = Modifier
                    .background(colors.surfaceHigh, RoundedCornerShape(8.dp))
                    .clickable { onDismiss() }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}