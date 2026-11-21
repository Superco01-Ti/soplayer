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

        // 第一步：能显示多少先显示多少
        catalog = scrape.library.buildCatalog(bindings = bindings)
        loading = false

        // 第二步：补齐缺的元信息
        val missing = scrape.library.missingMeta(bindings)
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
            catalog = scrape.library.buildCatalog(bindings = bindings)
        }
        metaFilling = false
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
            IconButton(onClick = { refreshTick++ }) {
                Icon(Icons.Default.Refresh, contentDescription = "刷新", tint = colors.textDim)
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
