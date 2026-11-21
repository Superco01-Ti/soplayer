package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 播放列表面板。
 *
 * ## 布局
 *
 * ```
 * 播放列表                3 个
 * ────────────────────────────
 * ▶ 第01集            ████░░░ 已看 42%
 *   第02集                   未看
 *   第03集            ███████ 已看完
 * ```
 *
 * ## 为什么每项都带进度条
 *
 * Master 明确要求「预览栏中记忆并显示播放进度」。
 * 追剧时最有用的信息就是「我上一集看到哪了」——
 * 只看文件名根本记不住。
 *
 * 三种状态用不同视觉区分：
 *   · 当前正在播 → 蓝色 ▶ 前缀 + 高亮
 *   · 看过没看完 → 进度条 + 百分比
 *   · 已看完     → 满进度条 + 灰掉（暗示可以跳到下一集）
 */
@Composable
fun PlaylistPanel(
    playlist: Playlist?,
    loading: Boolean,
    onPick: (Playlist.Item) -> Unit,
    onDismiss: () -> Unit,
    fullscreen: Boolean,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xE6000000))
            .clickable(
                indication = null,
                interactionSource = androidx.compose.foundation.interaction
                    .MutableInteractionSource(),
            ) { onDismiss() }
            .then(if (fullscreen) Modifier.padding(end = 20.dp) else Modifier),
        contentAlignment = if (fullscreen) Alignment.CenterEnd else Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 380.dp)
                .background(Color(0xA61A1A22), shape = RoundedCornerShape(12.dp))
                .padding(16.dp)
                .clickable(
                    indication = null,
                    interactionSource = androidx.compose.foundation.interaction
                        .MutableInteractionSource(),
                ) { },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("播放列表", color = Color.White, fontSize = 15.sp)
                Text(
                    text = when {
                        loading -> "加载中…"
                        playlist == null -> ""
                        playlist.isTrivial -> ""
                        else -> "${playlist.items.size} 个"
                    },
                    color = Color(0xFF8A94A6),
                    fontSize = 11.sp,
                )
            }

            Box(Modifier.padding(top = 8.dp))

            when {
                loading -> Text(
                    "正在读取同目录…",
                    color = Color(0xFF8A94A6),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 12.dp),
                )

                playlist == null || playlist.items.isEmpty() -> Text(
                    "没有可播放的内容",
                    color = Color(0xFF8A94A6),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 12.dp),
                )

                else -> Column(
                    /*
                     * 限高 + 滚动。
                     *
                     * 一季可能几十集，不设上限会把面板撑到满屏。
                     * 320dp 大约能显示 6~7 项，超出滚动 ——
                     * 这个高度在横屏下也不会盖住整个画面。
                     */
                    modifier = Modifier
                        .height(320.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    playlist.items.forEachIndexed { index, item ->
                        val isCurrent = index == playlist.currentIndex
                        PlaylistRow(
                            item = item,
                            isCurrent = isCurrent,
                            onClick = { onPick(item) },
                        )
                    }
                }
            }
        }
    }
}

/** 一行列表项。 */
@Composable
private fun PlaylistRow(
    item: Playlist.Item,
    isCurrent: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            /*
             * 前缀：当前项用 ▶，其他留空格。
             *
             * 用等宽的空格而不是不渲染 —— 否则当前项和其他项
             * 的文字起始位置会错开，看着很乱。
             */
            Text(
                text = if (isCurrent) "▶ " else "   ",
                color = Color(0xFF5B6EF5),
                fontSize = 12.sp,
            )
            Text(
                text = item.name,
                color = when {
                    isCurrent -> Color(0xFF5B6EF5)
                    item.isFinished -> Color(0xFF6B7280)   // 看完的灰掉
                    else -> Color(0xFFE8EDF7)
                },
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = when {
                    isCurrent -> "播放中"
                    item.isFinished -> "已看完"
                    /*
                     * 两位小数。
                     *
                     * 用 `Locale.US` 强制小数点 —— 中文/欧洲 locale 下
                     * `%.2f` 可能输出逗号，和「百分比」的认知不符。
                     *
                     * 取整会丢掉信息：45.6% 和 45.9% 的观感差别不小，
                     * 而两位数不占多少宽度。
                     */
                    item.isInProgress || item.progressFraction > 0f ->
                        String.format(
                            java.util.Locale.US,
                            "%.2f%%",
                            item.progressFraction * 100f,
                        )

                    else -> "未看"
                },
                color = Color(0xFF8A94A6),
                fontSize = 11.sp,
                modifier = Modifier.padding(start = 8.dp),
            )
        }

        /*
         * 进度条。
         *
         * 只给「看过」的项画 —— 未看的项画一条空槽是视觉噪音，
         * 反而看不清哪些有进度。
         *
         * 3dp 而不是 2dp：2dp 在 2.17:1 的长条界面上太细，
         * 加上列表底色本来就暗，实测几乎看不见。
         */
        if (item.progressFraction > 0f) {
            Box(
                modifier = Modifier
                    .padding(start = 16.dp, top = 4.dp, end = 4.dp)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color(0x33FFFFFF), shape = RoundedCornerShape(1.5.dp)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(item.progressFraction)
                        .height(3.dp)
                        .background(
                            when {
                                // 当前正在播：蓝色，最容易一眼定位
                                isCurrent -> Color(0xFF5B6EF5)
                                // 已看完：满格但压暗，暗示「可以跳下一集」
                                item.isFinished -> Color(0xFF4B5563)
                                // 看到一半：中性灰
                                else -> Color(0xFF8B95A8)
                            },
                            shape = RoundedCornerShape(1.5.dp),
                        ),
                )
            }
        }
    }
}
