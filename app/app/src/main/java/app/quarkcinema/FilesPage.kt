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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Bg2 = Color(0xFF0B0E14)
private val Card2 = Color(0xFF161B26)
private val Accent2 = Color(0xFF5B6EF5)
private val TextMain2 = Color(0xFFE8EDF7)
private val TextDim2 = Color(0xFF8A93A6)
private val Danger2 = Color(0xFFFF6B6B)

/** 分享解析状态。 */
private sealed interface FilesState {
    data object Loading : FilesState
    data class Ready(val share: ResolvedShare) : FilesState
    data class Failed(val message: String) : FilesState
}

/**
 * 文件选择页：把一个分享解析成文件列表，用户点某个文件就转存并播放。
 *
 * 粒度控制放在这里 —— 用户自己选整包还是单集，符合夸克原生的使用习惯。
 */
@Composable
fun FilesPage(
    hit: SearchHit,
    quark: QuarkApi,
    store: CookieStore,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onPlay: (ResolvedShare, ShareFile) -> Unit,
) {
    // 先看缓存：从播放页返回时不该重新解析一遍（那要发 2 次 HTTP）
    var state by remember {
        mutableStateOf<FilesState>(
            viewModel.cachedShare(hit.shareUrl)
                ?.let { FilesState.Ready(it) }
                ?: FilesState.Loading
        )
    }

    LaunchedEffect(hit.shareUrl) {
        // 命中缓存就别再请求
        if (state is FilesState.Ready) return@LaunchedEffect

        if (!store.hasCookie) {
            state = FilesState.Failed("请先登录夸克网盘")
            return@LaunchedEffect
        }
        state = try {
            val share = quark.resolveShare(store.cookie, hit.shareUrl)
            viewModel.putShare(hit.shareUrl, share)
            FilesState.Ready(share)
        } catch (e: Exception) {
            FilesState.Failed(e.message ?: "解析分享失败")
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(Bg2)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, start = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = TextMain2)
            }
            Text(
                hit.title,
                color = TextMain2,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        when (val current = state) {
            is FilesState.Loading -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Accent2)
                    Spacer(Modifier.height(12.dp))
                    Text("正在解析分享内容…", color = TextDim2, fontSize = 12.sp)
                }
            }

            is FilesState.Failed -> Box(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(current.message, color = Danger2, fontSize = 13.sp)
            }

            is FilesState.Ready -> {
                val videos = current.share.videos
                Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "共 ${current.share.files.size} 个文件，其中 ${videos.size} 个视频",
                        color = TextDim2,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(10.dp))

                    if (videos.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("这个分享里没有视频文件", color = TextDim2, fontSize = 13.sp)
                        }
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(videos, key = { it.fid }) { file ->
                                FileRow(file) { onPlay(current.share, file) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileRow(file: ShareFile, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Card2, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                file.name,
                color = TextMain2,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (file.readableSize.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(file.readableSize, color = TextDim2, fontSize = 10.sp)
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .background(Accent2, RoundedCornerShape(6.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text("播放", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
