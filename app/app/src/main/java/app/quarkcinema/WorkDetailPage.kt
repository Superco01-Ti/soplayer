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
import androidx.compose.foundation.lazy.items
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
    onPlaySource: (MediaLibrary.Source) -> Unit,
) {
    val colors = LocalAppColors.current

    /** 简介是否展开。默认折叠三行，点「展开」看全文。 */
    var overviewExpanded by remember { mutableStateOf(false) }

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

        // ---------------------------------------------- 资源列表
        item {
            Spacer(Modifier.height(20.dp))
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
