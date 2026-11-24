package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
 * 转存目标文件夹选择器。
 *
 * ## 为什么需要它
 *
 * 原先转存固定 `to_pdir_fid = "0"`，所有东西全丢根目录。
 * 用户存了三部剧之后根目录就变成垃圾堆，还得手动去挪。
 *
 * ## 交互
 *
 * 从根目录开始，只列**文件夹**（文件不能作为转存目标），
 * 点一层进一层，底部「转存到当前文件夹」确认。
 *
 * ```
 * 转存到…
 * ─────────────────────────
 * ← 我的网盘
 *   📁 来自：分享
 *   📁 我的备份
 * ─────────────────────────
 * 当前：我的网盘 / 来自：分享
 *        [ 转存到当前文件夹 ]
 * ```
 *
 * ## 为什么不做成「先选再存」的两步
 *
 * 本来就是一回事：选完点确认就直接开始转存。分两步会让用户
 * 在选完文件夹后不知道下一步该干嘛。
 */
@Composable
fun FolderPickerSheet(
    quark: QuarkApi,
    cookie: String,
    entryName: String,
    onPick: (fid: String, pathLabel: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalAppColors.current

    /*
     * 目录栈：(fid, 显示名)。根目录是 ("0", "我的网盘")。
     *
     * 单独一个栈而不是复用 ViewModel 里那两个 —— 这是**选择器自己的**
     * 浏览位置，跟网盘页的浏览位置无关。混用会导致选完文件夹后
     * 网盘页的目录被改掉。
     */
    val crumbs = remember { mutableStateListOf("0" to "我的网盘") }
    val currentFid = crumbs.last().first

    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var dirs by remember { mutableStateOf<List<DriveEntry>>(emptyList()) }

    LaunchedEffect(currentFid) {
        loading = true
        error = null
        try {
            val all = quark.listAll(cookie, currentFid)
            // 只能选文件夹
            dirs = all.filter { it.isDir }.sortedBy { it.name.lowercase() }
        } catch (e: Exception) {
            error = e.message ?: "读取失败"
            dirs = emptyList()
        }
        loading = false
    }

    val pathLabel = crumbs.joinToString(" / ") { it.second }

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
                .fillMaxHeight(0.72f)
                .background(
                    colors.bg,
                    RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                )
                .clickable(
                    indication = null,
                    interactionSource = remember {
                        androidx.compose.foundation.interaction.MutableInteractionSource()
                    },
                ) { },
        ) {
            // ------------------------------------------------ 标题
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                Spacer(Modifier.height(14.dp))
                Text(
                    "选择转存位置",
                    color = colors.textMain,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    "把「${entryName.take(24)}」存到",
                    color = colors.textDim,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(10.dp))
            }

            // ------------------------------------------------ 当前路径 + 返回上级
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceHigh, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
                    .then(
                        if (crumbs.size > 1) {
                            Modifier.clickable { crumbs.removeAt(crumbs.lastIndex) }
                        } else {
                            Modifier
                        },
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (crumbs.size > 1) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "上一级",
                        tint = colors.accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = if (crumbs.size > 1) pathLabel else "我的网盘（根目录）",
                    color = if (crumbs.size > 1) colors.accent else colors.textDim,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(Modifier.height(8.dp))

            // ------------------------------------------------ 子文件夹列表
            Box(modifier = Modifier.weight(1f).padding(horizontal = 16.dp)) {
                when {
                    loading -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = colors.accent)
                    }

                    error != null -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(error!!, color = colors.danger, fontSize = 12.sp)
                    }

                    dirs.isEmpty() -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "这里没有子文件夹",
                            color = colors.textDim,
                            fontSize = 12.sp,
                        )
                    }

                    else -> LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(dirs, key = { it.fid }) { dir ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(colors.surface, RoundedCornerShape(8.dp))
                                    .clickable { crumbs.add(dir.fid to dir.name) }
                                    .padding(horizontal = 12.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Default.Folder,
                                    contentDescription = null,
                                    tint = colors.warning,
                                    modifier = Modifier.size(17.dp),
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    dir.name,
                                    color = colors.textMain,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text("›", color = colors.textDim, fontSize = 17.sp)
                            }
                        }
                    }
                }
            }

            // ------------------------------------------------ 确认
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .background(colors.surfaceHigh, RoundedCornerShape(10.dp))
                        .clickable(onClick = onDismiss)
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("取消", color = colors.textDim, fontSize = 13.sp)
                }
                Box(
                    modifier = Modifier
                        .weight(2f)
                        .background(colors.accentSolid, RoundedCornerShape(10.dp))
                        .clickable(enabled = !loading && error == null) {
                            onPick(currentFid, pathLabel)
                        }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "转存到这里",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // 让开系统导航条
            Spacer(Modifier.height(4.dp))
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}
