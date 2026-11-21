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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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

/**
 * 选集面板：选某个资源版本里的哪一集播。
 *
 * ## 为什么需要它（设计被纠正过）
 *
 * 最初 `playSource` 的实现是「自动播目录里排序后的第一个文件」。
 * Master 指出：**播放来源应该可选，而不是强制指定**。
 *
 * 那个做法的问题：
 *   · 用户点「播放」，结果放了第 1 集 —— 但他是想看第 5 集
 *   · 排序规则（按文件名）在真实命名下经常不准
 *     （`第10集` 会排在 `第2集` 前面）
 *   · 剧集目录里可能有 60 个文件，直接开播等于替用户猜
 *
 * 现在改成：点资源 → 弹出这一版的集列表 → 用户自己选。
 *
 * ## 只显示音视频
 *
 * 字幕、图片、nfo 都过滤掉 —— 它们不能播，列出来只会让人误点。
 */
@Composable
fun EpisodePickerSheet(
    source: MediaLibrary.Source,
    loadEntries: suspend (String) -> List<DriveEntry>,
    onPick: (DriveEntry, List<DriveEntry>) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalAppColors.current

    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf<List<DriveEntry>>(emptyList()) }
    /** 当前展示的是哪一层目录（下面可能还有子目录）。 */
    var currentFid by remember { mutableStateOf(source.dirFid) }
    var currentLabel by remember { mutableStateOf(source.dirName) }
    /** 是否还能返回上一层。 */
    var canGoUp by remember { mutableStateOf(false) }

    LaunchedEffect(currentFid) {
        loading = true
        error = null
        try {
            entries = loadEntries(currentFid)
        } catch (e: Exception) {
            error = e.message ?: "读取失败"
            entries = emptyList()
        }
        loading = false
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xCC000000))
            .clickable(
                indication = null,
                interactionSource = remember {
                    androidx.compose.foundation.interaction.MutableInteractionSource()
                },
            ) { onDismiss() },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                /*
                 * 面板本身要吃掉点击，否则点面板内部会穿透到背景的
                 * 关闭手势上 —— 表现为「几乎点不中」。
                 */
                .clickable(
                    indication = null,
                    interactionSource = remember {
                        androidx.compose.foundation.interaction.MutableInteractionSource()
                    },
                ) {}
                .background(colors.surface, RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            // -------------------------------------------- 标题
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (canGoUp) {
                    Text(
                        "‹ ",
                        color = colors.accent,
                        fontSize = 18.sp,
                        modifier = Modifier
                            .clickable {
                                /*
                                 * 返回上一层。
                                 *
                                 * 只有一层可退 —— 面板最多钻一层。
                                 * 更深的结构（剧名/季/集）在网盘页里浏览更合适，
                                 * 面板做太深反而难用。
                                 */
                                currentFid = source.dirFid
                                currentLabel = source.dirName
                                canGoUp = false
                            }
                            .padding(end = 4.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = currentLabel.ifBlank { "选择要播放的内容" },
                        color = colors.textMain,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val mediaCount = entries.count { it.isMedia }
                    if (mediaCount > 0) {
                        Text(
                            "$mediaCount 个可播放",
                            color = colors.textDim,
                            fontSize = 10.sp,
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            when {
                loading -> Box(
                    modifier = Modifier.fillMaxWidth().height(120.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = colors.accent)
                }

                error != null -> Box(
                    modifier = Modifier.fillMaxWidth().height(100.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(error!!, color = colors.danger, fontSize = 12.sp)
                }

                entries.isEmpty() -> Box(
                    modifier = Modifier.fillMaxWidth().height(100.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("这个目录是空的", color = colors.textDim, fontSize = 12.sp)
                }

                else -> {
                    /*
                     * 子目录和文件混排，子目录在前。
                     *
                     * 真实结构里 `剧名/` 下面全是子目录（`4K HDR/`、
                     * `4K SDR/`），必须能钻进去才能选到具体文件。
                     */
                    val dirs = entries.filter { it.isDir }.sortedBy { it.name }
                    val media = entries.filter { it.isMedia }.sortedBy { it.name }

                    LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        items(dirs, key = { "d_${it.fid}" }) { dir ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        currentFid = dir.fid
                                        currentLabel = dir.name
                                        canGoUp = true
                                    }
                                    .padding(horizontal = 4.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "📁",
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(end = 8.dp),
                                )
                                Text(
                                    text = dir.name,
                                    color = colors.textMain,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text("›", color = colors.textDim, fontSize = 16.sp)
                            }
                        }

                        items(media, key = { "f_${it.fid}" }) { file ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPick(file, entries) }
                                    .padding(horizontal = 4.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = file.name,
                                    color = colors.textMain,
                                    fontSize = 13.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = file.readableSize,
                                    color = colors.textDim,
                                    fontSize = 10.sp,
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
