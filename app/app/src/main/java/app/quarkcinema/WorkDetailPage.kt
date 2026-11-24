package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

/**
 * 作品详情页。
 *
 * ## 布局参考爆米花
 *
 * 从上到下：大背景图 → 标题 + 元信息 → 播放按钮 → 资源列表 →
 * 剧情简介。和爆米花的详情页同构 —— 那套信息层级已经验证过好用。
 *
 * ## 这一页的核心职责：让用户选版本
 *
 * 同一部剧在网盘里可能有多份（不同清晰度、不同字幕组），
 * 详情页把它们列出来让用户挑。这是「聚合」最终的落点 ——
 * 光聚合不让人选，等于没做。
 */
@Composable
fun WorkDetailPage(
    work: MediaLibrary.Work,
    onBack: () -> Unit,
    /**
     * 源的展示标签（`夸克 · 零一` / `WebDAV · 群晖`）。
     * 由上层注入，页面不持有注册表。
     */
    sourceLabelOf: (String) -> String = { it },
    /** 电影：播选中源；剧集：播某一集的某个画质版本。 */
    onPlaySource: (MediaLibrary.Source) -> Unit,
    onPlayVariant: (MediaLibrary.EpisodeVariant) -> Unit = {},
    /**
     * 拉某一季的 TMDB 集信息（集名 + 剧照）。
     *
     * 注入而不是直接建 TmdbClient：页面不认识网络层，单测也能塞假实现。
     * null = 没有这个能力，选集格子只显示集号（优雅降级）。
     *
     * 按季调用，不是按集 —— 一部剧几百集，逐集请求会炸 TMDB 配额。
     */
    episodeInfoOf: (suspend (tvId: Int, season: Int) -> List<TmdbClient.EpisodeInfo>)? = null,
    /** 每季集信息缓存。null = 不缓存，每次都走网络。 */
    infoCache: EpisodeInfoStore? = null,
) {
    val colors = LocalAppColors.current

    /** 简介是否展开。默认折叠三行，点「展开」看全文。 */
    var overviewExpanded by remember { mutableStateOf(false) }

    /*
     * 「源 → 季 → 集」结构。
     *
     * 纯内存计算（集分配在刮削时就落盘了），所以这里不需要
     * LaunchedEffect、不需要 loading 态 —— 进页面即有。
     */
    val groupList = remember(work) { work.seasonGroups() }

    /** 当前选中的源（默认第一个）。 */
    var selectedIdx by remember(work.tmdbId) { mutableStateOf(0) }
    val selected = groupList.getOrNull(selectedIdx)

    /** 当前选中的季（默认该源的第一个季）。 */
    var selectedSeason by remember(work.tmdbId, selectedIdx) { mutableStateOf<Int?>(null) }
    val currentSeason = selected?.seasons?.let { ss ->
        ss.firstOrNull { it.season == selectedSeason } ?: ss.firstOrNull()
    }

    /*
     * 当前季的 TMDB 集信息（集名 + 剧照）。
     *
     * 先查本地缓存 —— 第二次进同一部剧秒出，不走网络。
     * 没命中才按季拉（不是逐集，那会炸配额），拉到后存缓存。
     *
     * 缓存独立成 episode_info.json，不碰绑定表：
     * 那是刮削产物，这是网络补充数据，生命周期不同。
     *
     * 失败就留空：选集格子回退成只显示集号，不影响播放。
     */
    var episodeInfos by remember { mutableStateOf<Map<Int, TmdbClient.EpisodeInfo>>(emptyMap()) }
    LaunchedEffect(work.tmdbId, currentSeason?.season) {
        val seasonNum = currentSeason?.season ?: return@LaunchedEffect
        if (!work.isTv) return@LaunchedEffect

        // ① 先查缓存
        val cached = infoCache?.get(work.tmdbId, seasonNum)
        if (cached != null) {
            episodeInfos = cached.associate { e ->
                e.number to TmdbClient.EpisodeInfo(
                    number = e.number,
                    name = e.name,
                    overview = "",
                    airDate = null,
                    runtime = null,
                    stillPath = e.stillPath,
                )
            }
            return@LaunchedEffect
        }

        // ② 没命中才走网络
        val fetch = episodeInfoOf ?: return@LaunchedEffect
        try {
            val fresh = fetch(work.tmdbId, seasonNum)
            episodeInfos = fresh.associateBy { it.number }
            // 只存必要三件套，不把整条 EpisodeInfo 序列化
            infoCache?.put(
                work.tmdbId,
                seasonNum,
                fresh.map { Triple(it.number, it.name, it.stillPath) },
            )
        } catch (e: Exception) {
            // 拉不到就保持集号视图，不打断用户
            episodeInfos = emptyMap()
        }
    }

    /** 正在挑画质的那一集（null = 未弹窗）。 */
    var pickingEpisode by remember(work.tmdbId) {
        mutableStateOf<MediaLibrary.EpisodeGroup?>(null)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 32.dp),
    ) {
        // ---------------------------------------------- 头图 + 标题
        item {
            /*
             * 头图：最多 3 张轮换，比例放大到 320dp。
             *
             * 用一个 HorizontalPager 而不是三张叠着淡入淡出 ——
             * Pager 天然支持手动滑动，用户想多看两张自己划就行。
             * 自动轮播只是"没动手时的引导"，用户一划就停手。
             */
            val gallery = remember(work.tmdbId) {
                val imgs = work.meta.galleryUrls
                val fallback = listOfNotNull(work.meta.backdropUrl, work.meta.posterUrl)
                (if (imgs.isNotEmpty()) imgs else fallback).distinct().take(3)
            }
            GalleryHeader(
                images = gallery,
                colors = colors,
                onBack = onBack,
            )
        }

        // ---------------------------------------------- 标题区
        item {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text(
                    text = work.title,
                    color = colors.textMain,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                )

                // 原文名（和中文名不同时才显示）
                if (work.meta.let { it.title != it.originalTitle && it.originalTitle.isNotBlank() }) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = work.meta.originalTitle,
                        color = colors.textDim,
                        fontSize = 12.sp,
                    )
                }

                Spacer(Modifier.height(8.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (work.meta.voteAverage > 0) {
                        Text(
                            text = "★ %.1f".format(work.meta.voteAverage),
                            color = colors.accent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.width(12.dp))
                    }
                    work.meta.year?.let {
                        Text(it.toString(), color = colors.textDim, fontSize = 12.sp)
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(
                        // 综艺 / 电影 / 剧集 —— 别再一律写「剧集」
                        text = work.typeLabel,
                        color = colors.textDim,
                        fontSize = 12.sp,
                    )
                    if (work.isTv) {
                        work.meta.seasonCount?.let {
                            Spacer(Modifier.width(12.dp))
                            Text("$it 季", color = colors.textDim, fontSize = 12.sp)
                        }
                        work.meta.episodeCount?.let {
                            Spacer(Modifier.width(6.dp))
                            Text("$it 集", color = colors.textDim, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        /*
         * ---------------------------------------------- 源选择 + 播放
         *
         * 布局（学爆米花）：
         *
         * ```
         * [横向可滑的源条]  夸克·零一 | WebDAV·群晖 | SMB·路由
         * [        大播放按钮        ]
         * ```
         *
         * 源条在播放按钮**之上**：先选「从哪播」，再点播放。
         * 默认选中第一个，用户不选也能直接播。
         */
        item {
            Spacer(Modifier.height(18.dp))
            SourceStrip(
                items = groupList.map { sourceLabelOf(it.source.provider) },
                selectedIndex = selectedIdx,
                onSelect = { selectedIdx = it },
            )
        }

        item {
            Spacer(Modifier.height(12.dp))
            PlayButton(
                label = playButtonLabel(selected, work),
                onClick = {
                    val src = selected?.source ?: return@PlayButton
                    when {
                        // 电影 / 单文件资源 → 直接播这个源
                        work.isMovie || src.isFile -> onPlaySource(src)
                        // 剧集 → 播当前选中季的第 1 集（或最好版本）
                        else -> {
                            val first = currentSeason?.episodes?.firstOrNull()
                            if (first != null) onPlayVariant(first.best) else onPlaySource(src)
                        }
                    }
                },
            )
        }

        /*
         * ---------------------------------------------- 季 / 集
         *
         * 只在剧集且该源确实有集分配时显示。
         *
         * 「网盘里没有第几季的资源就不要显示其他季数」——
         * 所以季标签完全来自数据（`currentSeason`），
         * 不拿 TMDB 的 seasonCount 硬凑。
         */
        if (work.isTv && currentSeason != null) {            item {
                Spacer(Modifier.height(18.dp))
                SeasonTabs(
                    seasons = selected!!.seasons.map { it.season },
                    selected = currentSeason.season,
                    onSelect = { selectedSeason = it },
                )
            }

            item {
                Spacer(Modifier.height(12.dp))
                EpisodeGrid(
                    /*
                     * 把 TMDB 的集名/剧照并进网盘集列表。
                     *
                     * 以网盘的集为准（用户手里有哪些集就显示哪些），
                     * TMDB 只是补充信息 —— 它那边多出来的集不该显示，
                     * 圣女那种"TMDB 有 211 集但网盘只有 26 集"的情况
                     * 必须只显示 26 集。
                     */
                    episodes = currentSeason.episodes.map { ep ->
                        episodeInfos[ep.episode]?.let { info ->
                            ep.copy(
                                title = info.name.takeIf { it.isNotBlank() },
                                stillPath = info.stillPath,
                            )
                        } ?: ep
                    },
                    onPick = { group ->
                        /*
                         * 单版本直接播，多版本弹画质选择。
                         *
                         * 「该集栏提示有重叠资源」—— 用 `hasVariants`
                         * 在格子上打角标。
                         */
                        if (group.hasVariants) {
                            pickingEpisode = group
                        } else {
                            onPlayVariant(group.best)
                        }
                    },
                )
            }
        }

        /*
         * ---------------------------------------------- 回退：目录级列表
         *
         * 旧绑定没有 episodes（刮削升级前存的），拿不到集结构。
         * 这时退回原来的「一个目录一行」，不让用户无路可走。
         */
        if (work.isTv && currentSeason == null) {
            item {
                Spacer(Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "影片版本",
                        color = colors.textMain,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "${work.sourceCount} 个资源",
                        color = colors.textDim,
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(8.dp))
                /*
                 * 说清为什么没有选集。
                 *
                 * 集号完全靠文件名解析（`assignEpisodes`）。命名不规整
                 * 就解析不出来，用户只看到「影片版本」会以为功能坏了。
                 *
                 * 给一句判据 + 可操作的建议，比空着强。
                 */
                Text(
                    "没能从文件名解析出集号，所以按整目录播放。" +
                        "把文件改成「剧名 S01E01」这类命名后，" +
                        "长按海报选「TMDB 信息补全」即可重建选集。",
                    color = colors.textDim,
                    fontSize = 10.sp,
                    lineHeight = 15.sp,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Spacer(Modifier.height(8.dp))
            }
            items(work.sources, key = { it.dirFid }) { source ->
                SourceRow(source, onPlay = { onPlaySource(source) })
            }
        }

        // ---------------------------------------------- 演职员
        if (work.meta.cast.isNotEmpty()) {
            item {
                Spacer(Modifier.height(20.dp))
                CastRow(work.meta.cast, colors = colors)
            }
        }

        // ---------------------------------------------- 简介
        if (work.meta.overview.isNotBlank()) {
            item {
                Spacer(Modifier.height(20.dp))
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Text(
                        "剧情简介",
                        color = colors.textMain,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = work.meta.overview,
                        color = colors.textDim,
                        fontSize = 12.sp,
                        maxLines = if (overviewExpanded) Int.MAX_VALUE else 4,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 18.sp,
                    )
                    if (!overviewExpanded && work.meta.overview.length > 80) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "展开",
                            color = colors.accent,
                            fontSize = 12.sp,
                            modifier = Modifier.clickable { overviewExpanded = true },
                        )
                    }
                }
            }
        }

        // ---------------------------------------------- 署名
        item {
            Spacer(Modifier.height(24.dp))
            Text(
                text = TmdbClient.ATTRIBUTION,
                color = colors.textDim.copy(alpha = 0.6f),
                fontSize = 9.sp,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
    }

    // 画质选择弹窗（多版本时）
    pickingEpisode?.let { group ->
        VariantPickerDialog(
            group = group,
            onPick = { variant ->
                pickingEpisode = null
                onPlayVariant(variant)
            },
            onDismiss = { pickingEpisode = null },
        )
    }
}

/**
 * 详情页头图：最多 3 张横滑 + 自动轮播。
 *
 * ## 为什么用 HorizontalPager 而不是自己叠动画
 *
 * Pager 原生支持手动滑动和吸附，用户想多看两张自己划就行。
 * 自动轮播只是"没动手时的引导"：一旦用户划过，就停在当前页，
 * 不再自作主张跳走 —— 否则用户正看着第一张，画面突然变了很烦。
 *
 * 渐变从 0.5f 起（原来是 0.45f）：头图放大后，标题区需要更长的
 * 过渡才不会有硬切感。
 */
@Composable
private fun GalleryHeader(
    images: List<String>,
    colors: AppColors,
    onBack: () -> Unit,
) {
    val pagerState = rememberPagerState(pageCount = { images.size })
    val scope = rememberCoroutineScope()

    // 自动轮播：只在没交互过时跑；用户划过就停
    var userTouched by remember { mutableStateOf(false) }
    LaunchedEffect(images.size) {
        if (images.size < 2 || userTouched) return@LaunchedEffect
        while (true) {
            delay(4500)
            val next = (pagerState.currentPage + 1) % images.size
            pagerState.animateScrollToPage(next)
        }
    }

    Box(modifier = Modifier.fillMaxWidth().height(320.dp)) {
        if (images.isEmpty()) {
            Box(Modifier.fillMaxSize().background(colors.surfaceHigh))
        } else {
            HorizontalPager(state = pagerState) { page ->
                AsyncImage(
                    model = images[page],
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // 底部指示点：告诉用户有几张、现在第几张
            if (images.size > 1) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 58.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    repeat(images.size) { i ->
                        Box(
                            modifier = Modifier
                                .size(if (pagerState.currentPage == i) 8.dp else 5.dp)
                                .clip(CircleShape)
                                .background(
                                    if (pagerState.currentPage == i) {
                                        Color.White
                                    } else Color.White.copy(alpha = 0.45f),
                                )
                        )
                    }
                }
            }

            /*
             * 透明遮罩拦住 pager 的点击，只让"划"生效。
             * 放在图片之上、指示点之下。
             */
            Box(modifier = Modifier.fillMaxSize().clickable { userTouched = true })
        }

        /*
         * 从透明到背景色的渐变。
         *
         * 没有它，图片下沿会「硬切」到页面背景，像图没加载完。
         */
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.5f to Color.Transparent,
                        1f to colors.bg,
                    )
                )
        )

        IconButton(
            onClick = onBack,
            modifier = Modifier.statusBarsPadding().padding(4.dp),
        ) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "返回",
                tint = Color.White,
            )
        }
    }
}

/**
 * 演职员头像横滑列表。
 *
 * ## 为什么头像缺失也要画圆圈
 *
 * TMDB 不少人没上传头像（profile_path 为 null）。不画的话那一格
 * 直接消失，用户看到的是一串断档。画一个带首字的圆圈，
 * 至少知道"这里有个人"。
 */
@Composable
private fun CastRow(cast: List<TmdbClient.CastInfo>, colors: AppColors) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(
            "演职员",
            color = colors.textMain,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(10.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(cast, key = { it.id }) { c ->
                Column(
                    modifier = Modifier.width(64.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(colors.surfaceHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        val avatar = c.avatarUrl
                        if (avatar != null) {
                            AsyncImage(
                                model = avatar,
                                contentDescription = c.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Text(
                                text = c.name.take(1),
                                color = colors.textDim,
                                fontSize = 20.sp,
                            )
                        }
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        text = c.name,
                        color = colors.textMain,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = c.character,
                        color = colors.textDim,
                        fontSize = 9.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * 一个可播放的资源。
 *
 * 显示的是「哪个目录 + 多少集」而不是清晰度 —— 因为我们不解析
 * 每个文件的画质（那要逐个探测，成本太高）。目录名里通常带画质，
 * 用户自己看得懂。
 */
@Composable
private fun SourceRow(
    source: MediaLibrary.Source,
    onPlay: () -> Unit,
) {
    val colors = LocalAppColors.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.surface)
            .clickable(onClick = onPlay)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = source.dirName.ifBlank { "未命名目录" },
                color = colors.textMain,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = buildString {
                    append(source.provider)
                    if (source.isFile) {
                        /*
                         * 单文件资源 —— 不显示集数。
                         *
                         * 它本身就是一部完整的片（散装目录里的独立视频），
                         * 写「1 集」反而让人以为还有别的集。
                         */
                        append(" · 单个文件")
                    } else if (source.episodeCount > 0) {
                        append(" · ")
                        append(source.episodeCount)
                        append(" 集")
                    }
                    /*
                     * 置信度低时提示。
                     *
                     * 用户点错了版本会看到不相干的集数，一句提示
                     * 能让他意识到「这个可能认错了」。
                     */
                    if (source.confidence < 0.5f) {
                        append(" · 识别可能有误")
                    }
                },
                color = colors.textDim,
                fontSize = 10.sp,
            )
        }

        Spacer(Modifier.width(10.dp))

        Box(
            modifier = Modifier
                .background(colors.accentSolid, RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.width(14.dp).height(14.dp),
                )
                Spacer(Modifier.width(2.dp))
                Text("播放", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// ============================================================ 源条 / 播放 / 季集

/**
 * 横向可滑的源列表。
 *
 * 每个标签是「平台 · 名称」，选中态用主色描边。
 * 只有一个源时也照常显示 —— 用户需要知道内容来自哪里。
 */
@Composable
private fun SourceStrip(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    if (items.isEmpty()) return
    val colors = LocalAppColors.current
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(items) { idx, label ->
            val on = idx == selectedIndex
            Text(
                text = label,
                color = if (on) colors.accent else colors.textDim,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (on) colors.accent.copy(alpha = 0.12f) else colors.surface)
                    .clickable { onSelect(idx) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

/** 大播放按钮。 */
@Composable
private fun PlayButton(label: String, onClick: () -> Unit) {
    val colors = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(colors.accentSolid)
            .clickable(onClick = onClick)
            .padding(vertical = 13.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Default.PlayArrow,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.width(20.dp).height(20.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 播放按钮文案：电影显示片长，剧集显示「播放第 1 集」。 */
private fun playButtonLabel(
    selected: MediaLibrary.SourceSeasons?,
    work: MediaLibrary.Work,
): String {
    if (selected == null) return "播放"
    if (work.isMovie) return "播放"
    val first = selected.seasons.firstOrNull()?.episodes?.firstOrNull()
    return if (first != null) "播放 第 ${first.episode} 集" else "播放"
}

/**
 * 季标签。
 *
 * 只显示**网盘里真实存在**的季 —— 数据来自该源的集分配，
 * 不拿 TMDB 的 seasonCount 硬凑（用户会点进一个空季）。
 */
@Composable
private fun SeasonTabs(
    seasons: List<Int>,
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    val colors = LocalAppColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        seasons.forEach { s ->
            val on = s == selected
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "第 $s 季",
                    color = if (on) colors.textMain else colors.textDim,
                    fontSize = 14.sp,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier.clickable { onSelect(s) },
                )
                Spacer(Modifier.height(4.dp))
                // 选中下划线
                Box(
                    modifier = Modifier
                        .width(if (on) 28.dp else 0.dp)
                        .height(2.dp)
                        .background(colors.accent, RoundedCornerShape(1.dp)),
                )
            }
        }
    }
}

/**
 * 集网格。
 *
 * 每格显示集号；多画质版本打「N 版本」角标。
 * 点单版本直接播，点多版本弹画质选择。
 */
@Composable
private fun EpisodeGrid(
    episodes: List<MediaLibrary.EpisodeGroup>,
    onPick: (MediaLibrary.EpisodeGroup) -> Unit,
) {
    if (episodes.isEmpty()) return
    val colors = LocalAppColors.current
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        /*
         * 每行 3 个（原来是 4 个）。
         *
         * 加了剧照后格子是 16:9 的图，一行 4 个在手机上每张只有
         * 70dp 宽，剧照看不清、集名也挤成两行。3 个刚好能看清画面，
         * 集名一行放得下。
         */
        episodes.chunked(3).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                row.forEach { ep ->
                    EpisodeCell(
                        ep = ep,
                        colors = colors,
                        modifier = Modifier.weight(1f),
                        onPick = onPick,
                    )
                }
                repeat(3 - row.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun EpisodeCell(
    ep: MediaLibrary.EpisodeGroup,
    colors: AppColors,
    modifier: Modifier = Modifier,
    onPick: (MediaLibrary.EpisodeGroup) -> Unit,
) {
    /*
     * 剧照 + 集号 + 集名。
     *
     * ## 为什么集名/剧照的缺失也必须占位
     *
     * TMDB 不一定每集都有剧照和名字，而 LazyColumn 里同一行的格子
     * 必须等高 —— 有剧照的格子高、没剧照的矮，网格会参差得像补丁。
     * 所以图片框**始终存在**，没剧照时画首字占位；
     * 集名也是**始终占一行**，没名字时画透明文本。
     */
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(colors.surface)
            .clickable { onPick(ep) },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(8.dp))
                .background(colors.surfaceHigh),
            contentAlignment = Alignment.Center,
        ) {
            val still = ep.stillUrl
            if (still != null) {
                AsyncImage(
                    model = still,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    text = "${ep.episode}",
                    color = colors.textDim.copy(alpha = 0.5f),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
            }

            // 集号角标：始终在左下角，有剧照时压在图上
            Text(
                /*
                 * 综艺要带分段：`E1 上` / `E1 纯享版`。
                 *
                 * 不带的话「第1期上」和「纯享版第1期」都显示成 E1，
                 * 用户分不出哪个是正片（真机：披荆斩棘 62 个文件）。
                 */
                text = buildString {
                    append("E").append(ep.episode)
                    ep.partHint?.let { append(" ").append(it) }
                },
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(5.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(3.dp))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )

            // 多版本角标：右上角
            if (ep.hasVariants) {
                Text(
                    text = "${ep.variants.size}版",
                    color = Color.White,
                    fontSize = 8.sp,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .background(colors.accentSolid.copy(alpha = 0.9f), RoundedCornerShape(3.dp))
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }

        Spacer(Modifier.height(5.dp))
        /*
         * 集名固定一行；没有 TMDB 集名时用分段标记兜底。
         *
         * 综艺的分段比 TMDB 集名更可信 —— TMDB 那边一期是一集，
         * 本地一期可能拆成上/中/下好几个文件。没名字至少让人知道
         * 这一格是「上」还是「花絮」。
         */
        Text(
            text = ep.title ?: ep.partHint ?: "",
            color = colors.textMain,
            fontSize = 10.sp,
            lineHeight = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}

/**
 * 画质选择弹窗。
 *
 * 同一集有多个画质资源时弹出，让用户按画质/帧率挑。
 * 排序：好的在前（`QualityTags.rank` 降序）。
 */
@Composable
private fun VariantPickerDialog(
    group: MediaLibrary.EpisodeGroup,
    onPick: (MediaLibrary.EpisodeVariant) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalAppColors.current
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "第 ${group.episode} 集 · ${group.variants.size} 个版本",
                color = colors.textMain,
                fontSize = 15.sp,
            )
        },
        text = {
            Column {
                group.variants.forEach { v ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.surfaceHigh)
                            .clickable { onPick(v) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = v.quality.summary,
                                color = colors.textMain,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = v.fileName,
                                color = colors.textDim,
                                fontSize = 9.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.width(18.dp).height(18.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text("取消", color = colors.textDim)
            }
        },
    )
}
