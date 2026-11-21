package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/*
 * 配色一律从主题读。理由同 DrivePage：getter 让调用点不用动，
 * 也不会漏下写死的色值。
 */
private val FpBg: Color @Composable get() = LocalAppColors.current.bg
private val FpCard: Color @Composable get() = LocalAppColors.current.surface
private val FpAccent: Color @Composable get() = LocalAppColors.current.accent
private val FpTextMain: Color @Composable get() = LocalAppColors.current.textMain
private val FpTextDim: Color @Composable get() = LocalAppColors.current.textDim
private val FpDanger: Color @Composable get() = LocalAppColors.current.danger
private val FpOk: Color @Composable get() = LocalAppColors.current.success
private val FpFolder: Color @Composable get() = LocalAppColors.current.warning

/** 一层目录的加载状态。 */
private sealed interface LayerState {
    data object Loading : LayerState
    data class Ready(val listing: DirListing) : LayerState
    data class Failed(val message: String) : LayerState
}

/**
 * 分享资源浏览页。
 *
 * ## 这里只做「看」和「转存」，不做播放
 *
 * 上游分享里的东西不属于用户，直接播放等于用户在看别人的网盘。
 * 正确的路径是：先转存到自己网盘 → 去「我的网盘」里播。
 *
 * 所以这个页面的操作只有两种：
 *   · 文件夹 → 点进去看下一层
 *   · 文件   → 转存到自己网盘
 *
 * ## 为什么按层加载而不是一次拉完
 *
 * 之前把整个分享树压平成一个列表，后果是：几十集的剧集铺成几百行，
 * 用户既看不清结构，也没法整包转存一个文件夹。
 */
@Composable
fun FilesPage(
    hit: SearchHit,
    quark: QuarkApi,
    store: CookieStore,
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    // 目录栈在 ViewModel 里 —— 返回键必须能看见它才能逐级返回
    val crumbs = viewModel.shareCrumbs
    var state by remember { mutableStateOf<LayerState>(LayerState.Loading) }

    val currentFid = crumbs.lastOrNull()?.first ?: "0"

    LaunchedEffect(hit.shareUrl, currentFid) {
        if (!store.hasCookie) {
            state = LayerState.Failed("请先登录夸克网盘")
            return@LaunchedEffect
        }

        // 根目录命中缓存时直接显示，不重复请求
        if (currentFid == "0") {
            viewModel.cachedShare(hit.shareUrl)?.let {
                state = LayerState.Ready(it)
                return@LaunchedEffect
            }
        }

        state = LayerState.Loading
        state = try {
            if (currentFid == "0") {
                /**
                 * 根目录：stoken 必须先换到手。
                 *
                 * 之前这里直接拿 `viewModel.shareStoken()` 的返回值去请求，
                 * 但新点的资源缓存里根本没有 stoken —— 空串发给服务端，
                 * 就是那句 `guest missing pwd_id or stoken` 的来源。
                 *
                 * resolveShare 内部会先调 /share/sharepage/token 换 stoken，
                 * 再列根目录，返回的 DirListing 自带 stoken，一并缓存，
                 * 之后进子目录才有凭据可用。
                 */
                val cached = viewModel.shareStoken(hit.shareUrl)
                val listing = if (cached.isEmpty()) {
                    quark.resolveShare(store.cookie, hit.shareUrl)
                } else {
                    quark.listShareDir(store.cookie, hit.shareId, cached, "0")
                }
                viewModel.putShare(hit.shareUrl, listing, listing.stoken)
                LayerState.Ready(listing)
            } else {
                /**
                 * 子目录：走到这里说明根目录已经加载过，stoken 必然在缓存里。
                 * 万一没有（比如缓存被清），明确提示重新登录，别再发空 token。
                 */
                val cached = viewModel.shareStoken(hit.shareUrl)
                if (cached.isEmpty()) {
                    LayerState.Failed("登录态已失效，请退出后重新登录")
                } else {
                    val listing = quark.listShareDir(store.cookie, hit.shareId, cached, currentFid)
                    LayerState.Ready(listing)
                }
            }
        } catch (e: Exception) {
            LayerState.Failed(e.message ?: "读取失败")
        }
    }

    /** 转存一个条目。耗时可能几十秒，所以放在协程里且显示进度。 */
    fun save(listing: DirListing, entry: DriveEntry, toPdirFid: String = "0") {
        scope.launch {
            viewModel.savingText = "正在转存「${entry.name.take(18)}」…"
            try {
                quark.saveToDrive(store.cookie, listing, entry, toPdirFid)
                viewModel.markSaved(entry.name)
            } catch (e: Exception) {
                viewModel.reportError(e.message ?: "转存失败")
            }
        }
    }

    /*
     * 待转存的条目 —— 非空时弹出文件夹选择器。
     *
     * ## 为什么先弹选择器再转存
     *
     * 原先固定往根目录存，转几部剧根目录就成垃圾堆。
     * 现在点转存先问「存哪」，选完才开始。
     *
     * 用单个可空状态而不是「每个条目一个 bool」：同一时刻只可能
     * 有一个转存在选择位置，多选没有语义。
     */
    var pendingSave by remember {
        mutableStateOf<Pair<DirListing, DriveEntry>?>(null)
    }

    /*
     * 最外层必须是 Box 而不是 Column。
     *
     * ## 踩过的坑
     *
     * 一开始把 FolderPickerSheet 直接放在 Column 的末尾。它内部是
     * `Box(Modifier.fillMaxSize())` —— 在 Column 里，前面那个
     * `LazyColumn(fillMaxSize)` 已经把所有空间吃光了，剩下的高度是 0，
     * 于是选择器被渲染成一条 0 像素的线。
     *
     * 表现就是「点转存没反应」：其实状态变了、Composable 也执行了，
     * 只是什么都看不见。
     *
     * 放进 Box 之后它能盖在内容之上，这才是弹层该有的位置。
     */
    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(FpBg)
                /*
                 * 让开系统状态栏。
                 *
                 * 和 DrivePage 同一个理由：`enableEdgeToEdge()` 全局开着，
                 * 不退避的话顶栏「返回 + 标题」会被状态栏压住。
                 */
                .statusBarsPadding(),
        ) {
            // 顶栏：返回 + 标题 + 转存全部
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        if (crumbs.isEmpty()) onBack() else viewModel.onBackPressed()
                    },
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        tint = FpTextMain,
                    )
                }
                Text(
                    text = crumbs.lastOrNull()?.second ?: hit.title,
                    color = FpTextMain,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            // 面包屑
            if (crumbs.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = { viewModel.exitToRoot() }) {
                        Text("根目录", color = FpAccent, fontSize = 11.sp)
                    }
                    Text("/", color = FpTextDim, fontSize = 11.sp)
                    Text(
                        crumbs.last().second,
                        color = FpTextDim,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            when (val current = state) {
                is LayerState.Loading -> CenterBox {
                    CircularProgressIndicator(color = FpAccent)
                    Spacer(Modifier.height(12.dp))
                    Text("正在读取分享内容…", color = FpTextDim, fontSize = 12.sp)
                }

                is LayerState.Failed -> CenterBox {
                    Text(current.message, color = FpDanger, fontSize = 13.sp)
                }

                is LayerState.Ready -> {
                    val entries = current.listing.entries
                    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "${entries.count { it.isDir }} 个文件夹 · ${entries.count { !it.isDir }} 个文件",
                            color = FpTextDim,
                            fontSize = 11.sp,
                        )
                        Spacer(Modifier.height(10.dp))

                        if (entries.isEmpty()) {
                            CenterBox { Text("这个文件夹是空的", color = FpTextDim, fontSize = 13.sp) }
                        } else {
                            LazyColumn(
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                items(entries, key = { it.fid }) { entry ->
                                    EntryRow(
                                        entry = entry,
                                        isSaved = viewModel.savedNames.contains(entry.name),
                                        onOpenDir = { viewModel.enterDir(entry.fid, entry.name) },
                                        onSave = { pendingSave = current.listing to entry },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

    /*
     * 转存位置选择器。
     *
     * 在 Box 里、Column 之后 —— 盖在内容之上。
     * `pendingSave` 非空才渲染，选完或取消就置空。
     */
    pendingSave?.let { (listing, entry) ->
        FolderPickerSheet(
            quark = quark,
            cookie = store.cookie,
            entryName = entry.name,
            onPick = { fid, _ ->
                pendingSave = null
                save(listing, entry, toPdirFid = fid)
            },
            onDismiss = { pendingSave = null },
        )
    }
    }
}

@Composable
private fun EntryRow(
    entry: DriveEntry,
    isSaved: Boolean,
    onOpenDir: () -> Unit,
    onSave: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(FpCard, RoundedCornerShape(8.dp))
            .clickable { if (entry.isDir) onOpenDir() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (entry.isDir) Icons.Default.Folder else Icons.Default.Movie,
            contentDescription = null,
            tint = if (entry.isDir) FpFolder else FpTextDim,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                entry.name,
                color = FpTextMain,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (entry.readableSize.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(entry.readableSize, color = FpTextDim, fontSize = 10.sp)
            }
        }
        Spacer(Modifier.width(8.dp))

        if (isSaved) {
            Text("已转存", color = FpOk, fontSize = 11.sp)
        } else {
            Box(
                modifier = Modifier
                    .background(FpAccent, RoundedCornerShape(6.dp))
                    .clickable(onClick = onSave)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text("转存", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun CenterBox(content: @Composable () -> Unit) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) { content() }
    }
}
