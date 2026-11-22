package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
            Box(modifier = Modifier.fillMaxWidth().height(240.dp)) {
                val backdrop = work.meta.backdropUrl ?: work.meta.posterUrl
                if (backdrop != null) {
                    AsyncImage(
                        model = backdrop,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(Modifier.fillMaxSize().background(colors.surfaceHigh))
                }

                /*
                 * 从透明到背景色的渐变。
                 *
                 * 没有它，图片下沿会「硬切」到页面背景，像图没加载完。
                 * 有了它，标题像是从画面里浮出来的。
                 */
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.45f to Color.Transparent,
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
                        text = if (work.isTv) "剧集" else "电影",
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
        if (work.isTv && currentSeason != null) {
            item {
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
                    episodes = currentSeason.episodes,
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
            }
            items(work.sources, key = { it.dirFid }) { source ->
                SourceRow(source, onPlay = { onPlaySource(source) })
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
                .background(colors.accent, RoundedCornerShape(8.dp))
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
            .background(colors.accent)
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
        // 每行 4 个
        episodes.chunked(4).forEach { row ->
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
                // 补齐空位，保持网格对齐
                repeat(4 - row.size) {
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
     * ## 固定高度是必须的（低级但致命的错）
     *
     * `Row` 默认按每个子项**自己的内容高度**排，不做等高。
     * 于是有「N 版本」角标的格子两行文字、没角标的一行 ——
     * 同一行里高矮参差，网格看着像没对齐的补丁。
     *
     * 所以这里写死一个高度，并且**角标位置始终占位**
     * （没角标时用透明的空文本占一行），保证：
     *   · 所有格子等高
     *   · 集号永远在同一条基线上
     */
    Column(
        modifier = modifier
            .height(CELL_HEIGHT)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.surface)
            .clickable { onPick(ep) }
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "${ep.episode}",
            color = colors.textMain,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.height(2.dp))
        /*
         * 角标位始终存在。
         *
         * 没有多版本时画一条**透明**的同尺寸文字 ——
         * 用 `if` 完全省掉的话，那一格就少一行高度，
         * 又回到高矮参差的老问题。
         */
        Text(
            text = if (ep.hasVariants) "${ep.variants.size} 版本" else "",
            color = if (ep.hasVariants) colors.accent else Color.Transparent,
            fontSize = 8.sp,
            modifier = Modifier
                .background(
                    if (ep.hasVariants) colors.accent.copy(alpha = 0.12f) else Color.Transparent,
                    RoundedCornerShape(3.dp),
                )
                .padding(horizontal = 3.dp, vertical = 1.dp),
        )
    }
}

/**
 * 集格子高度。
 *
 * 按「集号 15sp + 间隙 + 角标 8sp 及其内边距」的实测内容高度取，
 * 留一点余量适配不同字号缩放。
 */
private val CELL_HEIGHT = 54.dp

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
