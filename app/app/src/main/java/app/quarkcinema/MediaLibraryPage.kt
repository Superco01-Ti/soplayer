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
        scanJob = scope.launch {
            scanResult = null

            /*
             * ① 先同步网盘结构到映射表。
             *
             * ## 为什么先做这一步
             *
             * 同步只拉目录结构（纯 IO），不碰 TMDB。它有两个作用：
             *
             *   1. **快**：几秒到几十秒，用户马上看到「找到 N 个视频」
             *   2. **给 AI 备料**：AI 需要整棵树才能判断
             *      「这几个目录是不是同一部剧」
             *
             * 同步失败不阻断扫描 —— 只是 AI 少一份材料，
             * 传统识别照样能跑。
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
             * ② 再扫描识别。
             *
             * `onProgress` 每处理完一个目录就回调一次，回调里做两件事：
             *   1. 更新进度条
             *   2. **重聚合一次** —— 刚识别出的那部剧立刻出现在海报墙上
             *
             * 所以扫描过程中用户会看到海报一张张冒出来，而不是等全部
             * 扫完才 «哗» 地出现一堆。
             */
            scanProgress = LibraryScanner.Progress(0, 0, "正在扫描目录…", 0)

            val scanner = LibraryScanner(
                listDir = { fid -> quark.listDrive(cookie, fid) },
                scrape = svc,
                store = scrape.store,
            )

            try {
                val result = scanner.scanAll { p ->
                    scanProgress = p
                    /*
                     * 流式：每扫一个就重聚合。
                     *
                     * 只在「有变化」时重聚合才划算，但判断「有没有变化」
                     * 要额外记账 —— 而重聚合是纯内存操作，
                     * 一百条也用不了几毫秒，直接做更简单。
                     */
                    rebuild()
                }
                scanResult = result
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 用户主动取消，不算错误
                scanResult = LibraryScanner.Result(0, 0, 0, cancelled = true)
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "扫描失败：${e.message}")
                scanResult = LibraryScanner.Result(0, 0, 0, cancelled = true)
            } finally {
                scanProgress = null
                syncProgress = null
                scanJob = null
                /*
                 * 扫完补齐元信息。
                 *
                 * 扫描时识别出的新条目还没有海报 —— 这里统一拉详情。
                 * 每条拉完立刻重聚合，海报一张张出现。
                 */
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
            }
        }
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
             * 扫描按钮。
             *
             * 扫描中是「停止」，空闲时是「扫描网盘」。
             *
             * ## 为什么不用一个常驻的「+」图标
             *
             * 这个动作成本很高（几十次网络请求、几十秒），
             * 用户必须知道自己在触发什么。文字按钮说明成本，
             * 图标只会让人随手一点。
             *
             * ## 同步阶段也算「进行中」
             *
             * 同步是扫描的前置步骤，那时 scanProgress 还是 null，
             * 但用户需要能中途停下 —— 所以两个状态都要算。
             */
            val scanning = scanProgress != null || syncProgress != null
            Text(
                text = if (scanning) "停止" else "扫描网盘",
                color = colors.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clickable {
                        if (scanning) {
                            scanJob?.cancel()
                        } else {
                            startScan()
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )

            IconButton(onClick = { refreshTick++ }) {
                Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = colors.textDim)
            }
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
                "去网盘里进一个剧集目录，识别成功后就会出现在这里",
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
