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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import java.io.File

/**
 * 「其他」视频分页。
 *
 * ## 为什么单独一页
 *
 * 这些是用户网盘里**不是影视**的视频（录屏、教程、私人视频、游戏录像…）。
 * 它们没有 TMDB 元信息 —— 没有海报、没有简介、没有评分。
 *
 * 放进首页海报墙会有两个问题：
 * 1. 视觉上不一致（一张灰图突兀地插在电影海报里）
 * 2. 用户翻海报是找片看的，混进一堆录屏会干扰
 *
 * ## 目录可以进去
 *
 * 「其他」条目有两种：单个文件、一个目录（里面多个视频）。
 * **点目录不应该直接播** —— 用户不知道里面是什么、想播哪一个。
 * 点进去列出来让他选，这才是正常直觉。
 *
 * 这个页面内部维护一个「当前在哪个目录」的栈，不新增 Screen ——
 * 它只是一个浏览层级，不是独立功能。
 */
@Composable
fun OtherMediaPage(
    viewModel: AppViewModel,
    components: ScrapeComponents,
    /** 列目录。传 null 表示没有列目录能力（只显示顶层）。 */
    listDir: (suspend (String) -> List<DriveEntry>)?,
    /**
     * 取一张缩略图（网络）。返回 WebP 字节。
     *
     * 传 null = 没有取图能力，全部用占位图。
     *
     * 这份实现**只负责网络**：拿字节、存本地由这里管，
     * 命中缓存根本不调它。
     */
    fetchThumb: (suspend (fid: String) -> ByteArray?)? = null,
    onBack: () -> Unit,
    /** 播一个具体视频。 */
    onPlay: (fid: String, name: String, sourceId: String) -> Unit,
) {
    val colors = LocalAppColors.current

    /*
     * 当前目录层级 —— 读 ViewModel 的，不是页面内部状态。
     *
     * ## 为什么（真机 bug，Master 报的）
     *
     * 早先这里是 `remember { emptyList() }`。在目录里点开一个视频
     * 进播放器、再返回时，`Screen.OtherMedia` 被重建，`remember`
     * 归零 —— 用户直接掉回顶层，得重新一层层点进去。
     *
     * 层级是**导航状态**，该和屏幕栈同生命周期，所以放 ViewModel。
     * 播放器来回一趟，它原样还在。
     *
     * 顺带：返回键也不用自己拦了 —— `otherCrumbs` 进了
     * ViewModel 的 `crumbsOf`，全局 `onBackPressed` 会先退目录层。
     */
    val crumbs = viewModel.otherCrumbs
    var entries by remember { mutableStateOf<List<DriveEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    /*
     * 长按选中的条目 —— 弹纠错对话框。
     *
     * 只在顶层有意义：目录内的视频是网盘里的具体文件，
     * 不是「其他」条目，纠错要纠那个条目。
     */
    var correcting by remember { mutableStateOf<OtherMediaStore.Item?>(null) }
    /** 纠错成功后的刷新计数。 */
    var refreshTick by remember { mutableStateOf(0) }

    /*
     * 缩略图加载状态。
     *
     * key = fid，value = 本地文件。只存"已经下载好"的 ——
     * 没下载的不在这里，UI 直接显示占位。
     */
    var thumbState by remember { mutableStateOf<Map<String, File>>(emptyMap()) }

    // 当前目录：层级栈顶。null = 顶层
    val currentDirFid = crumbs.lastOrNull()?.first
    val currentDirName = crumbs.lastOrNull()?.second
    val topItems = remember(refreshTick, crumbs.size) { components.otherMedia.all() }

    /*
     * 当前目录属于哪个源。
     *
     * 层级栈里只存了 fid + 名字，没存 sourceId —— 从顶层条目里
     * 查一下即可（同一个 fid 只可能属于一个源）。查不到就退回夸克：
     * 现在能进「其他视频」的源只有夸克。
     */
    val dirSourceId: String = remember(currentDirFid, topItems) {
        topItems.firstOrNull { it.fid == currentDirFid }?.sourceId
            ?: SourceRegistry.QUARK_ID
    }

    // 进入某个目录时列它的内容
    LaunchedEffect(currentDirFid) {
        val dirFid = currentDirFid ?: run {
            entries = emptyList()
            return@LaunchedEffect
        }
        val list = listDir ?: run {
            error = "当前源不支持列目录"
            return@LaunchedEffect
        }
        loading = true
        error = null
        try {
            entries = list(dirFid).filter { !it.isDir && it.isMedia }
            if (entries.isEmpty()) error = "这个文件夹里没有视频"
        } catch (e: Exception) {
            error = "列目录失败：${e.message}"
            entries = emptyList()
        } finally {
            loading = false
        }

        /*
         * 目录内的视频也要缩略图（真机反馈：点进去后全是占位字母）。
         *
         * 这些不是「其他」条目，是网盘里的具体文件，所以不在
         * topItems 里 —— 之前那次预取完全没覆盖它们。
         *
         * 和顶层共用同一个 ThumbStore（key 都是 fid），
         * 所以从目录里看过的图，回到顶层同样命中缓存。
         */
        val fetch = fetchThumb ?: return@LaunchedEffect
        val thumbs = components.thumbs

        // 先显示已有缓存
        val init = HashMap<String, File>()
        for (e in entries) {
            if (thumbs.has(e.fid)) init[e.fid] = thumbs.fileOf(e.fid)
        }
        if (init.isNotEmpty()) thumbState = thumbState + init

        for (e in entries) {
            if (thumbs.has(e.fid)) continue
            try {
                val bytes = fetch(e.fid) ?: continue
                if (thumbs.save(e.fid, bytes)) {
                    thumbState = thumbState + (e.fid to thumbs.fileOf(e.fid))
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (ex: Exception) {
                // 单张失败不影响别的
            }
        }
    }

    /*
     * 预取缩略图。
     *
     * ## 为什么预取而不是"格子用到才拉"（LazyGrid 的坑）
     *
     * LazyGrid 会反复重组，格子滚出屏幕再滚回来就重新触发加载。
     * 而一张缩略图要走「302 拿 CDN 地址 + 下载字节」两步网络 ——
     * 反复触发会把流量和配额都烧掉，用户还看到图在闪。
     *
     * 这里一进页面把缺的一次性拉完（已有缓存直接跳过），
     * 拉完塞进 thumbState，格子只做**本地文件**加载：零网络、零闪动。
     *
     * 并发 3：夸克对突发请求不友好；本来就是后台任务，
     * 用户先看到占位图，图一张张补上。
     */
    LaunchedEffect(refreshTick, topItems.size) {
        val fetch = fetchThumb ?: return@LaunchedEffect
        val thumbs = components.thumbs

        // 先显示已有缓存，不等网络
        val initial = HashMap<String, File>()
        for (it in topItems) {
            if (thumbs.has(it.fid)) initial[it.fid] = thumbs.fileOf(it.fid)
        }
        if (initial.isNotEmpty()) thumbState = initial

        val missing = topItems.filter { !thumbs.has(it.fid) }
        if (missing.isEmpty()) return@LaunchedEffect

        /*
         * 逐张拉（不并发）。
         *
         * 一开始想开 3 路并发，但在 Compose 的 LaunchedEffect 里
         * 用 async 需要显式作用域，代码反而绕；而实际场景里
         * 「其他视频」通常只有个位数条目，串行几秒就拉完了，
         * 用户看占位图一张张变图，体感没差别。
         *
         * 真到几十张时再引入并发 —— 那时也应该是后台任务，
         * 不该占着这个页面的 effect。
         */
        for (item in missing) {
            try {
                val bytes = fetch(item.fid) ?: continue
                if (thumbs.save(item.fid, bytes)) {
                    thumbState = thumbState + (item.fid to thumbs.fileOf(item.fid))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 单张失败不影响别的，格子保持占位图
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
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "←",
                color = colors.textMain,
                fontSize = 20.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        /*
                         * 走全局的返回逻辑（ViewModel.onBackPressed）。
                         *
                         * 它会先退目录层级（otherCrumbs 已在 crumbsOf 里），
                         * 退完才退出页面 —— 和系统返回键完全同一条路径。
                         * 自己判 dirStack 的话，两处逻辑就会各走各的。
                         */
                        onBack()
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column {
                Text(
                    currentDirName ?: "其他视频",
                    color = colors.textMain,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    when {
                        loading -> "正在读取…"
                        error != null -> error!!
                        currentDirFid != null -> "${entries.size} 个视频"
                        topItems.isEmpty() -> "没有识别不出的视频"
                        else -> "${topItems.size} 项 · 非影视内容"
                    },
                    color = colors.textDim,
                    fontSize = 10.sp,
                )
            }
        }

        // ------------------------------------------------ 内容
        if (currentDirFid == null) {
            TopLevelGrid(
                items = topItems,
                colors = colors,
                thumbState = thumbState,
                onOpenDir = { item ->
                    // 把目录压进 ViewModel 的层级栈 —— 播放器来回也不丢
                    viewModel.otherCrumbs.add(item.fid to item.name)
                },
                onPlayFile = { item -> onPlay(item.fid, item.name, item.sourceId) },
                onLongPress = { item -> correcting = item },
            )
        } else {
            DirContentGrid(
                entries = entries,
                colors = colors,
                thumbState = thumbState,
                onPlay = { e -> onPlay(e.fid, e.name, dirSourceId) },
            )
        }
    }

    /*
     * 长按纠错对话框。
     *
     * 放在 Column 外面（Dialog 是独立窗口），但要在同一个
     * Composable 作用域里才能改 correcting 状态。
     */
    correcting?.let { item ->
        CorrectOtherDialog(
            item = item,
            components = components,
            colors = colors,
            onDismiss = { correcting = null },
            onCorrected = { refreshTick++ },
        )
    }
}

/** 顶层：「其他」条目。 */
@Composable
private fun TopLevelGrid(
    items: List<OtherMediaStore.Item>,
    colors: AppColors,
    /** fid → 已缓存的本地缩略图文件。没有就显示占位。 */
    thumbState: Map<String, File>,
    onOpenDir: (OtherMediaStore.Item) -> Unit,
    onPlayFile: (OtherMediaStore.Item) -> Unit,
    onLongPress: (OtherMediaStore.Item) -> Unit,
) {
    if (items.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("这里还是空的", color = colors.textDim, fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    "刮削时认不出是哪部影视的视频会收在这里",
                    color = colors.textDim.copy(alpha = 0.7f),
                    fontSize = 11.sp,
                )
            }
        }
        return
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(items, key = { it.fid }) { item ->
            OtherCell(
                name = item.name,
                thumbnail = thumbState[item.fid],
                isDir = item.isDir,
                colors = colors,
                onClick = {
                    // 目录 → 进去；文件 → 直接播
                    if (item.isDir) onOpenDir(item) else onPlayFile(item)
                },
                onLongClick = { onLongPress(item) },
            )
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

/** 目录内：可播的视频列表。 */
@Composable
private fun DirContentGrid(
    entries: List<DriveEntry>,
    colors: AppColors,
    /** fid → 已缓存的本地缩略图文件。和顶层共用同一个缓存。 */
    thumbState: Map<String, File>,
    onPlay: (DriveEntry) -> Unit,
) {
    if (entries.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("没有可播放的视频", color = colors.textDim, fontSize = 12.sp)
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(entries, key = { it.fid }) { e ->
            OtherCell(
                name = e.name,
                thumbnail = thumbState[e.fid],
                isDir = false,
                colors = colors,
                onClick = { onPlay(e) },
            )
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

/** 一个「其他」格子（顶层条目和目录内视频共用）。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun OtherCell(
    name: String,
    /** 本地缓存的缩略图文件。null = 没有缓存，显示占位。 */
    thumbnail: File?,
    isDir: Boolean,
    colors: AppColors,
    onClick: () -> Unit,
    /** 长按纠错。目录内的视频不需要，传 null。 */
    onLongClick: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(6.dp))
                .background(colors.surfaceHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (thumbnail != null) {
                AsyncImage(
                    model = thumbnail,
                    contentDescription = name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {                /*
                 * 没有缩略图 → 首字占位。
                 *
                 * 用首字而不是灰块：用户能立刻认出是哪个文件，
                 * 而灰块看起来像加载失败（这个教训在 PosterCard 上踩过）。
                 */
                Text(
                    text = if (isDir) "📁" else name.take(1).uppercase(),
                    color = colors.accent.copy(alpha = 0.65f),
                    fontSize = if (isDir) 22.sp else 26.sp,
                    fontWeight = FontWeight.Bold,
                )
            }

            if (isDir) {
                Text(
                    "文件夹",
                    color = colors.textMain,
                    fontSize = 8.sp,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .background(colors.bg.copy(alpha = 0.72f), RoundedCornerShape(3.dp))
                        .padding(horizontal = 3.dp, vertical = 1.dp),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            name,
            color = colors.textMain,
            fontSize = 10.sp,
            lineHeight = 13.sp,
            maxLines = 2,
        )
    }
}
