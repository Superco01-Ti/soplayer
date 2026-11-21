package app.quarkcinema

import androidx.compose.foundation.background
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 目录识别结果卡片。
 *
 * ## 只显示「认出来了」和「认不出」两种
 *
 * `Failed`（网络失败）不显示 —— 那不是用户的错，也不该让他看到
 * 一堆技术错误。识别失败时界面就跟没开这个功能一样，照常播放。
 *
 * ## 为什么要把置信度露出来
 *
 * 「自动识别」最怕的是**错了还理直气壮**。用户看到「伟大的长征」
 * 这几个字，会默认系统认对了，然后不去检查。
 *
 * 中/低置信度给一句明确提示（「可能有误」），让用户知道该扫一眼。
 * 这是诚实，也是防错。
 */
@Composable
fun ScrapeCard(
    outcome: ScrapeService.Outcome,
    modifier: Modifier = Modifier,
) {
    val colors = LocalAppColors.current

    when (outcome) {
        is ScrapeService.Outcome.Matched -> {
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .background(colors.surface, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = outcome.tmdbName,
                            color = colors.textMain,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (outcome.season != null) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "第 ${outcome.season} 季",
                                color = colors.textDim,
                                fontSize = 11.sp,
                            )
                        }
                    }

                    Spacer(Modifier.height(3.dp))

                    Text(
                        text = buildString {
                            append(if (outcome.mediaType == 3) "剧集" else "电影")
                            append(" · TMDB ${outcome.tmdbId}")
                            if (outcome.episodes.isNotEmpty()) {
                                append(" · ${outcome.episodes.size} 集")
                            }
                        },
                        color = colors.textDim,
                        fontSize = 11.sp,
                    )
                }

                /*
                 * 置信度标签。
                 *
                 * 高置信度不显示 —— 一切正常时说一句「识别准确」
                 * 是废话，还占地方。只有中/低才提示。
                 */
                val hint: Pair<String, androidx.compose.ui.graphics.Color>? =
                    when (outcome.confidence) {
                        ScrapeService.Confidence.HIGH -> null
                        ScrapeService.Confidence.MEDIUM -> "可能有误" to colors.warning
                        ScrapeService.Confidence.LOW -> "确认一下" to colors.warning
                    }

                hint?.let { (text, color) ->
                    Text(
                        text = text,
                        color = color,
                        fontSize = 10.sp,
                        modifier = Modifier
                            .background(color.copy(alpha = 0.12f), RoundedCornerShape(5.dp))
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }
        }

        is ScrapeService.Outcome.NeedsRename -> {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .background(colors.surface, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    text = "没认出这是哪部片",
                    color = colors.textMain,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = outcome.reason,
                    color = colors.textDim,
                    fontSize = 11.sp,
                )
                if (outcome.suggestions.isNotEmpty()) {
                    Spacer(Modifier.height(5.dp))
                    Text(
                        text = "试试把文件夹改名为：" + outcome.suggestions.first(),
                        color = colors.accent,
                        fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    // 提示用户接下来怎么做 —— 光说「认不出」是抛出问题，
                    // 告诉他怎么解决才算完整
                    text = "长按文件夹改名后，刷新即可重新识别",
                    color = colors.textDim.copy(alpha = 0.7f),
                    fontSize = 10.sp,
                )
            }
        }

        /*
         * 识别失败：显示一句简短说明。
         *
         * ## 为什么不能彻底静默（改过一次）
         *
         * 最初的判断是「这不是用户的错，显示错误只会困扰他」，
         * 于是什么都不画。
         *
         * 真机验证时立刻发现这是错的：用户配了 key、进了目录、
         * 什么都没出现 —— 他无法区分「功能没做」「没配好」「网络挂了」。
         * 反复进目录也找不到原因。
         *
         * 所以给一句人话，不带技术细节（不显示 401、IOException 这类）。
         * 具体错误只在 logcat 里。
         */
        is ScrapeService.Outcome.Failed -> {
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .background(colors.surface, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "识别暂时不可用",
                    color = colors.textDim,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "检查网络或设置里的 TMDB 凭证",
                    color = colors.textDim.copy(alpha = 0.7f),
                    fontSize = 10.sp,
                )
            }
        }
    }
}
