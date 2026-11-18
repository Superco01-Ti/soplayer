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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private val DpBg = Color(0xFF0B0E14)
private val DpCard = Color(0xFF161B26)
private val DpAccent = Color(0xFF5B6EF5)
private val DpTextMain = Color(0xFFE8EDF7)
private val DpTextDim = Color(0xFF8A93A6)
private val DpDanger = Color(0xFFFF6B6B)
private val DpFolder = Color(0xFFFFB020)
private val DpPlay = Color(0xFF3DD68C)

private sealed interface DriveState {
    data object Loading : DriveState
    data class Ready(val entries: List<DriveEntry>) : DriveState
    data class Failed(val message: String) : DriveState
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

    val currentFid = crumbs.lastOrNull()?.first ?: "0"

    LaunchedEffect(currentFid, reloadTick) {
        if (!store.hasCookie) {
            state = DriveState.Failed("请先登录夸克网盘")
            return@LaunchedEffect
        }
        state = DriveState.Loading
        state = try {
            DriveState.Ready(quark.listDrive(store.cookie, currentFid))
        } catch (e: Exception) {
            DriveState.Failed(e.message ?: "读取网盘失败")
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(DpBg)) {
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
                        Text(
                            "${current.entries.count { it.isDir }} 个文件夹 · " +
                                "${current.entries.count { it.isVideo }} 个视频",
                            color = DpTextDim,
                            fontSize = 11.sp,
                        )
                        Spacer(Modifier.height(10.dp))

                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(current.entries, key = { it.fid }) { entry ->
                                DriveEntryRow(
                                    entry = entry,
                                    onOpenDir = { viewModel.enterDir(entry.fid, entry.name) },
                                    onPlay = { onPlay(entry, current.entries) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DriveEntryRow(
    entry: DriveEntry,
    onOpenDir: () -> Unit,
    onPlay: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(DpCard, RoundedCornerShape(8.dp))
            .clickable { if (entry.isDir) onOpenDir() else if (entry.isVideo) onPlay() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (entry.isDir) Icons.Default.Folder else Icons.Default.Movie,
            contentDescription = null,
            tint = if (entry.isDir) DpFolder else DpTextDim,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                entry.name,
                color = DpTextMain,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (entry.readableSize.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(entry.readableSize, color = DpTextDim, fontSize = 10.sp)
            }
        }
        Spacer(Modifier.width(8.dp))

        when {
            entry.isDir -> Text("›", color = DpTextDim, fontSize = 18.sp)
            entry.isVideo -> Box(
                modifier = Modifier
                    .background(DpPlay, RoundedCornerShape(6.dp))
                    .clickable(onClick = onPlay)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Text("播放", color = Color(0xFF06281A), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
            else -> Text("无法播放", color = DpTextDim, fontSize = 10.sp)
        }
    }
}
