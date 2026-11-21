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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext

/**
 * 设置页。
 *
 * ## 结构
 *
 * 分「外观」和「播放」两组，每组一个标题 + 若干设置项。
 * 加新设置只需往对应的 `Column` 里塞一个 `SettingItem`。
 */
@Composable
fun SettingsPage(
    cacheBytes: Long,
    cacheCapacity: Long,
    onClearCache: () -> Unit,
) {
    val colors = LocalAppColors.current
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(12.dp))
            Text(
                "设置",
                color = colors.textMain,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(18.dp))
        }

        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // ------------------------------------------------ 外观
            SectionTitle("外观")

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface, RoundedCornerShape(12.dp))
                    .padding(vertical = 4.dp),
            ) {
                ThemeMode.entries.forEach { mode ->
                    ThemeOption(
                        mode = mode,
                        selected = AppTheme.mode == mode,
                        onClick = { AppTheme.set(context, mode) },
                    )
                }
            }

            // ------------------------------------------------ 播放
            Spacer(Modifier.height(6.dp))
            SectionTitle("播放")

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "播放缓存",
                        color = colors.textMain,
                        fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = if (cacheBytes > 0) {
                            "已用 ${PlayCache.formatSize(cacheBytes)} · 上限 " +
                                PlayCache.formatSize(cacheCapacity)
                        } else {
                            "看过的片段会缓存到本地，重看秒开"
                        },
                        color = colors.textDim,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "清空",
                    color = colors.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable(onClick = onClearCache)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    val colors = LocalAppColors.current
    Text(
        text = text,
        color = colors.textDim,
        fontSize = 11.sp,
        modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
    )
}

/**
 * 一个主题选项。
 *
 * ## 为什么是单选列表而不是开关
 *
 * 「跟随系统」这个值不是一个布尔能表达的 —— 用开关只能做
 * 「深色/浅色」二选一，丢了第三种状态。列表天然支持 N 选一。
 */
@Composable
private fun ThemeOption(
    mode: ThemeMode,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalAppColors.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                mode.label,
                color = colors.textMain,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                mode.description,
                color = colors.textDim,
                fontSize = 10.sp,
            )
        }
        // 选中指示：实心圆点 vs 空心圈
        Box(
            modifier = Modifier
                .size(18.dp)
                .background(
                    if (selected) colors.accent else colors.surfaceHigh,
                    RoundedCornerShape(9.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(colors.bg, RoundedCornerShape(4.dp)),
                )
            }
        }
    }
}
