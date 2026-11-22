package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
    onBack: () -> Unit,
    onOpenWork: (MediaLibrary.Work) -> Unit,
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
    var metaFilling by remember { mutableStateOf(false) }

    /** 扫描进度。null = 没在扫描。 */
    var scanProgress by remember { mutableStateOf<LibraryScanner.Progress?>(null) }

    /*
     * 同步进度。
     *
     * 扫描前先同步网盘结构（见 startScan），这是那一阶段的进度。
     * 和 scanProgress 分开是因为两阶段耗时差异大：
     * 同步几秒，扫描几分钟 —— 混在一个进度条里会让用户以为卡住了。
     */
    var syncProgress by remember { mutableStateOf<DriveSync.Progress?>(null) }

    /*
     * 刮削方式。
     *
     * 存在本地 —— 用户选过一次就记住，下次进来还是那种。
     * 不每次重选：他既然选了 AI，说明认可那种方式。
     */
    var mode by remember { mutableStateOf(loadScrapeMode(appContext)) }
    var showModeSheet by remember { mutableStateOf(false) }

    /* AI 刮削的进度与结果。 */
    var aiRunning by remember { mutableStateOf(false) }
    var aiProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var aiMessage by remember { mutableStateOf<String?>(null) }
    var aiProposals by remember { mutableStateOf<List<ScrapeTools.GroupProposal>>(emptyList()) }
    /** 上一次扫描结果。 */
    var scanResult by remember { mutableStateOf<LibraryScanner.Result?>(null) }

    val scope = androidx.compose.runtime.rememberCoroutineScope()
    /** 扫描任务句柄，用于取消。 */
    var scanJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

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

        metaFilling = true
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
        metaFilling = false
    }

    suspend fun runNativeScan(svc: ScrapeService) {
        scanProgress = LibraryScanner.Progress(0, 0, "正在扫描目录…", 0)

        val scanner = LibraryScanner(
            listDir = { fid -> quark.listDrive(cookie, fid) },
            scrape = svc,
            store = scrape.store,
        )

        try {
            scanResult = scanner.scanAll { p ->
                scanProgress = p
                rebuild()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            scanResult = LibraryScanner.Result(0, 0, 0, cancelled = true)
        } catch (e: Exception) {
            android.util.Log.w("Scrape", "原生扫描失败：${e.message}")
            scanResult = LibraryScanner.Result(0, 0, 0, cancelled = true)
        }
    }

    /**
     * AI 刮削：映射表 + 模型判断。
     *
     * ## 流程
     *
     * ```
     * 映射表 → 分批 → 每批一轮对话 → 提议
     *                                    ↓
     *                            用户确认后落库
     * ```
     *
     * ## 为什么提议要用户确认
     *
     * AI 会判错。自动应用意味着用户看到莫名其妙的海报，
     * 而且不知道是哪一步出的错。
     *
     * 让他看一眼提议再决定 —— 比事后排查便宜得多。
     */
    suspend fun runAiScan(svc: ScrapeService) {
        val aiConfig = AiConfig(appContext)
        if (!aiConfig.isReady) {
            aiMessage = "还没配置 AI，去设置里填一下"
            return
        }

        val tmdb = scrape.tmdb
        if (tmdb == null) {
            aiMessage = "AI 刮削需要 TMDB 凭证"
            return
        }

        /*
         * ① 先跑原生识别打底（真机教训）。
         *
         * ## 为什么不能跳过这一步
         *
         * 早先 AI 模式**完全跳过**原生识别，只写 AI 的提议。
         * 真机结果：原生能识别 9 部，AI 模式只出 4 部 ——
         * 谷雨、伟大的长征、偷窥者全丢了。
         *
         * 原因很直白：原生擅长「名字规范、带季集标记」的资源，
         * 那些目录 AI 根本不会被问到（`collectCandidates` 只挑
         * 混装目录和污染名），于是两头都不管。
         *
         * 正确的关系是**叠加**不是**替代**：
         *
         * ```
         * ① 原生识别 → 打底（覆盖大部分规范资源）
         * ② AI 判断  → 补充（混装目录、污染名、跨目录合并）
         * ```
         */
        aiMessage = "第一步：规则识别打底…"
        runNativeScan(svc)

        val nativeCount = scrape.store.allSeries().size + scrape.store.allFiles().size

        /*
         * ② 再让 AI 补充。
         */
        aiMessage = "第二步：AI 判断需要合并的目录…"
        aiRunning = true

        try {
            val tools = ScrapeTools(
                driveIndex = scrape.driveIndex,
                tmdb = tmdb,
            ).withBudget(ScrapeTools.Budget())

            val orch = AiScrapeOrchestrator(
                client = AiClient(aiConfig),
                tools = tools,
                config = aiConfig,
            )

            val outcome = orch.run { done, total, note ->
                aiProgress = done to total
                aiMessage = "第二步：$note"
            }

            aiProposals = outcome.proposals
            aiRunning = false

            if (outcome.proposals.isEmpty()) {
                aiMessage = if (outcome.failedBatches > 0) {
                    "规则识别 $nativeCount 条；AI 有 ${outcome.failedBatches} 批出错，检查 API 配置"
                } else {
                    "规则识别 $nativeCount 条；AI 没找到需要额外合并的目录"
                }
            } else {
                aiMessage = "规则识别 $nativeCount 条；AI 另有 ${outcome.proposals.size} 组建议合并"
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            aiRunning = false
            aiMessage = "已取消（规则识别的结果已保留）"
        } catch (e: Exception) {
            aiRunning = false
            aiMessage = "AI 刮削失败：${e.message}"
        }
    }
    /**
     * 启动全库扫描。
     *
     * ## 流式的关键
     *
     * `onProgress` 每处理完一个目录就回调一次，回调里做两件事：
     *
     *   1. 更新进度条
     *   2. **重聚合一次** —— 刚识别出的那部剧立刻出现在海报墙上
     *
     * 所以扫描过程中用户会看到海报一张张冒出来，而不是等全部扫完
     * 才 «哗» 地出现一堆。
     */
    fun startScan() {
        val svc = viewModel.scrape.serviceOrNull() ?: return

        /*
         * 记住选择。
         *
         * 弹窗里选的时候已经存过一次，这里再存一次是**幂等兜底**：
         * 将来如果从别处（比如设置页、快捷方式）调 startScan，
         * 也不会漏记。多写一次 prefs 的成本可以忽略。
         */
        saveScrapeMode(appContext, mode)

        scanJob = scope.launch {
            scanResult = null

            /*
             * ① 先同步网盘结构到映射表。
             *
             * ## 两种模式都需要
             *
             * 原生模式本来不依赖映射表，但同步本身很快（几秒到几十秒），
             * 而且同步完能让后续的「列目录」走本地缓存 —— 整体更快。
             *
             * AI 模式则**必须**有映射表：AI 要一次看到整棵树才能判断
             * 「这几个目录是不是同一部剧」，而 API 一次只能列一层。
             *
             * 同步失败不阻断 —— 原生模式照样能跑，AI 模式会退化成
             * 目录级识别（仍然比什么都不做好）。
             */
            try {
                val sync = DriveSync(
                    listDir = { fid -> quark.listDrive(cookie, fid) },
                    index = scrape.driveIndex,
                )
                syncProgress = DriveSync.Progress(0, 0, 0, "正在同步网盘结构…")
                sync.sync { p -> syncProgress = p }
                syncProgress = null
            } catch (e: kotlinx.coroutines.CancellationException) {
                syncProgress = null
                scanResult = LibraryScanner.Result(0, 0, 0, cancelled = true)
                return@launch
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "同步网盘失败：${e.message}")
                syncProgress = null
            }

            /*
             * ② 按模式走不同的识别路径。
             */
            when (mode) {
                ScrapeMode.NATIVE -> runNativeScan(svc)
                ScrapeMode.AI -> runAiScan(svc)
            }

            /*
             * ③ 补齐元信息（两种模式共用）。
             *
             * 识别出的新条目还没有海报 —— 这里统一拉详情。
             * 每条拉完立刻重聚合，海报一张张出现。
             */
            try {
                val bindings = scrape.store.allSeries()
                val files = scrape.store.allFiles()
                val missing = scrape.library.missingMeta(bindings, files)
                if (missing.isNotEmpty()) {
                    metaFilling = true
                    for ((tmdbId, mediaType) in missing) {
                        val detail = scrape.tmdb?.detail(tmdbId, mediaType) ?: continue
                        scrape.library.putMeta(MediaLibrary.metaOf(detail))
                        rebuild()
                    }
                    metaFilling = false
                }
            } finally {
                scanProgress = null
                syncProgress = null
                scanJob = null
            }
        }
    }

    /**
     * 原生刮削：规则 + 分数阈值。
     *
     * `onProgress` 每处理完一个目录就回调一次，回调里重聚合 ——
     * 刚识别出的那部剧立刻出现在海报墙上。
     */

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
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = colors.textMain,
                )
            }
            Text(
                "媒体库",
                color = colors.textMain,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            if (metaFilling) {
                CircularProgressIndicator(
                    modifier = Modifier.width(16.dp).height(16.dp),
                    color = colors.accent,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(12.dp))
            }

            /*
             * 刮削按钮（扁平式）。
             *
             * ## 为什么做成有底色的扁平按钮
             *
             * 早先只是两个纯文字（「刮削」），在顶栏里和标题抢视觉，
             * 又不像可点的东西 —— 用户第一眼找不到入口。
             *
             * 扁平按钮（filled tonal）的好处：
             *   · 有边界，一眼知道能点
             *   · 用 accent 的浅色底，不像实心按钮那么重，
             *     不会盖过「媒体库」这个标题
             *   · 高度和图标按钮对齐，顶栏看起来整齐
             *
             * ## 运行中切换成「停止」
             *
             * 同步阶段也算进行中（那时 scanProgress 还是 null），
             * 所以两个状态都要算 —— 否则同步中停不下来。
             */
            val scanning = scanProgress != null || syncProgress != null
            Row(
                modifier = Modifier
                    .background(
                        if (scanning) colors.danger.copy(alpha = 0.12f)
                        else colors.accent.copy(alpha = 0.12f),
                        RoundedCornerShape(8.dp),
                    )
                    .clickable {
                        if (scanning) {
                            scanJob?.cancel()
                        } else {
                            showModeSheet = true
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (scanning) {
                    CircularProgressIndicator(
                        modifier = Modifier.width(11.dp).height(11.dp),
                        color = colors.danger,
                        strokeWidth = 1.5.dp,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = if (scanning) "停止" else "刮削",
                    color = if (scanning) colors.danger else colors.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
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
         * 按钮下方的小字：当前选的是哪种方式 + 一句话说明。
         *
         * 不塞进按钮里 —— 说明文字太长会把顶栏撑变形，
         * 而且用户需要的是「知道自己在用什么」，不是「每次点都读一遍」。
         */
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = mode.title,
                color = colors.accent,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = mode.hint,
                color = colors.textDim,
                fontSize = 10.sp,
                modifier = Modifier.weight(1f),
            )
        }

        // ------------------------------------------------ 方式选择
        if (showModeSheet) {
            ScrapeModeSheet(
                current = mode,
                colors = colors,
                /*
                 * 只记选择，不启动。
                 *
                 * 启动由弹窗里的「开始」按钮触发 —— 用户可以先切几下
                 * 比较两种方式的说明，想好了再点开始。
                 */
                onPick = { picked ->
                    mode = picked
                    saveScrapeMode(appContext, picked)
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

        aiMessage?.let { msg ->
            Text(
                text = msg,
                color = colors.textDim,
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

                    aiMessage = "已应用 ${aiProposals.size} 组，写入 $written 个条目"
                    aiProposals = emptyList()
                },
                onDismiss = {
                    aiProposals = emptyList()
                    aiMessage = "已忽略这些提议"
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
        scanResult?.let { r ->
            if (!r.cancelled) {
                Text(
                    text = "扫描完成：${r.scanned} 个目录，识别出 ${r.matched} 部",
                    color = colors.success,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }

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
                    item { WorkRow(c.movies, onOpenWork) }
                }
                if (c.tvShows.isNotEmpty()) {
                    item { SectionHeader("剧集", c.tvShows.size) }
                    item { WorkRow(c.tvShows, onOpenWork) }
                }
                if (c.others.isNotEmpty()) {
                    item { SectionHeader("其他", c.others.size) }
                    item { WorkRow(c.others, onOpenWork) }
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

/** 一行横向滑动的海报。 */
@Composable
private fun WorkRow(
    works: List<MediaLibrary.Work>,
    onOpen: (MediaLibrary.Work) -> Unit,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(works, key = { it.tmdbId }) { work ->
            PosterCard(work, onOpen)
        }
    }
}

/**
 * 一张海报卡片。
 *
 * 宽高比 2:3 是电影海报的标准比例 —— 用别的比例裁出来的人脸会变形。
 */
@Composable
private fun PosterCard(work: MediaLibrary.Work, onOpen: (MediaLibrary.Work) -> Unit) {
    val colors = LocalAppColors.current

    Column(
        modifier = Modifier
            .width(110.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable { onOpen(work) },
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
                        .background(colors.accent, RoundedCornerShape(4.dp))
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
 * 刮削方式。
 *
 * ## 两种的本质区别
 *
 * | | 原生 | AI |
 * |---|---|---|
 * | 怎么判 | 正则 + 分数阈值 | 模型读目录树后判断 |
 * | 成本 | 只打 TMDB | TMDB + 模型 token |
 * | 擅长 | 名字规范、带季集标记 | 混装目录、盗版站污染名 |
 * | 速度 | 快（几分钟） | 慢（取决于模型） |
 *
 * 不是「AI 一定更好」—— 名字本来就规范的资源，原生更快更省。
 * 所以让用户选，而不是替他想。
 */
enum class ScrapeMode(
    val id: String,
    val title: String,
    val hint: String,
    val detail: String,
) {
    NATIVE(
        id = "native",
        title = "原生刮削",
        hint = "按文件名和目录名识别",
        detail = "用规则解析文件名、搜 TMDB、按分数阈值判定。" +
            "快、省额度，适合名字规范的资源。",
    ),
    AI(
        id = "ai",
        title = "AI 刮削",
        hint = "AI 读目录树后判断",
        detail = "先同步整个网盘建映射表，再让 AI 比较目录内容后判断。" +
            "擅长混装目录和带推广词的文件名，但会消耗模型 token。",
    );

    companion object {
        fun of(id: String?): ScrapeMode = entries.firstOrNull { it.id == id } ?: NATIVE
    }
}

/** 记住用户选的方式。 */
private fun loadScrapeMode(context: android.content.Context): ScrapeMode {
    val prefs = context.getSharedPreferences("scrape_mode", android.content.Context.MODE_PRIVATE)
    return ScrapeMode.of(prefs.getString("mode", null))
}

private fun saveScrapeMode(context: android.content.Context, mode: ScrapeMode) {
    context.getSharedPreferences("scrape_mode", android.content.Context.MODE_PRIVATE)
        .edit()
        .putString("mode", mode.id)
        .apply()
}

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
                        .background(colors.accent, RoundedCornerShape(10.dp))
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
                    .background(colors.accent, RoundedCornerShape(8.dp))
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