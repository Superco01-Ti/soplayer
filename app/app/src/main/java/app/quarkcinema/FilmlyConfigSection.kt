package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 网易爆米花刮削源配置区。
 *
 * ## 定位：实验性
 *
 * 这是"借力"方案 —— 用爆米花的刮削结果补我们识别不出的片子。
 * 需要 root 读它的数据库，且它一升级就可能失效。所以明确标
 * 实验性，默认关闭。
 *
 * ## 手动刷新
 *
 * 用户在爆米花里同步完网盘、刮出新片后，点"立即同步"
 * 重新读库 + 重新匹配。不做自动轮询 —— 那会一直读私有库，
 * 既费电又可能触发爆米花的检测。
 */
@Composable
fun FilmlyConfigSection(
    viewModel: AppViewModel,
    colors: AppColors,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    val prefs = remember {
        context.getSharedPreferences("filmly_source", android.content.Context.MODE_PRIVATE)
    }
    var enabled by remember { mutableStateOf(prefs.getBoolean("enabled", false)) }
    var syncing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val source = remember {
        FilmlySource(context, viewModel.scrape.driveIndex, viewModel.scrape.store)
    }
    var lastSync by remember { mutableStateOf(source.lastSyncAt) }

    val timeText = if (lastSync > 0) {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(lastSync))
    } else "从未"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 13.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("网易爆米花源", color = colors.textMain, fontSize = 14.sp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "实验性",
                        color = colors.warning,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .background(
                                colors.warning.copy(alpha = 0.12f),
                                RoundedCornerShape(4.dp),
                            )
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    "借爆米花的刮削结果补齐识别 · 需 root",
                    color = colors.textDim,
                    fontSize = 10.sp,
                )
            }
            // 开关
            Text(
                text = if (enabled) "已开启" else "关闭",
                color = if (enabled) colors.accent else colors.textDim,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .background(
                        if (enabled) colors.accent.copy(alpha = 0.12f) else colors.surfaceHigh,
                        RoundedCornerShape(8.dp),
                    )
                    .clickable {
                        enabled = !enabled
                        prefs.edit().putBoolean("enabled", enabled).apply()
                        message = if (enabled) "已开启，点「立即同步」读取爆米花的刮削结果" else null
                    }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }

        Spacer(Modifier.height(10.dp))
        Text(
            "读取本机爆米花的刮削结果，按片名匹配网盘文件并写入媒体库。" +
                "匹配到的资源可以直接播放。上次同步：$timeText",
            color = colors.textDim.copy(alpha = 0.8f),
            fontSize = 9.sp,
            lineHeight = 14.sp,
        )

        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (syncing) "同步中…" else "立即同步",
                color = if (syncing) colors.textDim else colors.accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .background(colors.surfaceHigh, RoundedCornerShape(8.dp))
                    .clickable(enabled = !syncing && enabled) {
                        syncing = true
                        message = null
                        scope.launch {
                            val r = source.sync()
                            syncing = false
                            message = r.message
                            if (r.success) lastSync = r.syncedAt
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
            if (!enabled) {
                Spacer(Modifier.width(8.dp))
                Text("先开启此功能", color = colors.textDim, fontSize = 9.sp)
            }
        }

        message?.let { msg ->
            Spacer(Modifier.height(8.dp))
            Text(
                text = msg,
                color = colors.textDim,
                fontSize = 10.sp,
                lineHeight = 15.sp,
            )
        }
    }
}
