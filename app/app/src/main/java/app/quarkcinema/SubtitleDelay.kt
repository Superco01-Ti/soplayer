package app.quarkcinema

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Consumer
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser

/**
 * 字幕延迟微调：在**解析层**平移时间戳。
 *
 * ## 为什么这样做能成
 *
 * 外挂字幕对不上是常事（压制组切点不同、片源版本不同）。
 * 用户需要「字幕整体提前/延后几秒」的能力。
 *
 * Media3 没有内置这个功能。但它把解析和渲染分得很干净：
 *
 * ```
 * SubtitleParser.parse(bytes) → CuesWithTiming { cues, startTimeUs, durationUs }
 *                                          ↓
 *                                    渲染层只认这个时间窗口
 * ```
 *
 * 我们在 parse 之后、交给渲染之前，把 `startTimeUs` 加上偏移量，
 * 渲染层完全无感知。**一次改动，SRT / ASS / VTT 全部生效**，
 * 也不需要碰 PlayerView 或 SubtitleView 的样式。
 *
 * ## 和 NextPlayer 的差别
 *
 * 它用 nextlib 的 `subtitleDelayMilliseconds`（GPL-3.0，
 * 封装在 native 渲染器里）。我们用官方 Apache-2.0 的 SubtitleParser
 * 扩展点，能力等价，许可证干净。
 *
 * ## 为什么延迟是全局单例的
 *
 * 偏移量作用于整个播放会话，不区分字幕轨 —— 用户调的是
 * 「这个片的字幕早了 2 秒」，不是「这条轨早了 2 秒」。
 * 所以用一个 object 持有，比穿透 5 层参数简单得多。
 */
@UnstableApi
object SubtitleDelay {

    /**
     * 当前偏移量，单位毫秒。
     *
     * 正数 = 字幕延后出现（字幕比声音早，需要往后推）
     * 负数 = 字幕提前出现（字幕比声音晚，需要往前拉）
     */
    @Volatile
    var delayMs: Long = 0L

    /** 允许的调节范围，防止用户误操作调到离谱的值。 */
    const val MIN_DELAY_MS = -60_000L
    const val MAX_DELAY_MS = 60_000L

    /** 单次调节步长。0.5 秒是大多数播放器的粒度。 */
    const val STEP_MS = 500L

    /** 调整并夹到合法范围，返回调整后的值。 */
    fun adjust(deltaMs: Long): Long {
        delayMs = (delayMs + deltaMs).coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        return delayMs
    }

    fun reset() {
        delayMs = 0L
    }

    // ---------------------------------------------------------------- 持久化

    /**
     * 按 fid 记住每部片调过的延迟。
     *
     * ## 为什么不全局存一个值
     *
     * 不同片源的切点差异是独立的：A 片字幕早 1 秒，不代表 B 片也早。
     * 全局共享会导致"看下一部时字幕莫名其妙偏 1 秒"，
     * 用户根本不会想到是上一部留下的。
     *
     * ## 为什么用 fid 而不是片名
     *
     * 同 PlaybackProgress：片名会重复（不同清晰度、不同季集），
     * fid 是服务端主键，稳定且唯一。
     */
    private const val PREFS = "subtitle_delay"

    fun load(context: android.content.Context, fid: String): Long {
        if (fid.isEmpty()) return 0L
        return try {
            val saved = context
                .getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .getLong(fid, 0L)
            delayMs = saved
            saved
        } catch (e: Exception) {
            0L
        }
    }

    fun save(context: android.content.Context, fid: String, value: Long) {
        if (fid.isEmpty()) return
        try {
            context
                .getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .edit()
                .putLong(fid, value)
                .apply()
        } catch (e: Exception) {
            // 存不上不影响本次播放
        }
    }

    /** 把偏移量格式化成 `+1.5s` / `-0.5s` / `0` 这种好读的形式。 */
    fun formatDelay(ms: Long): String {
        if (ms == 0L) return "0"
        val sign = if (ms > 0) "+" else "-"
        val abs = kotlin.math.abs(ms)
        return if (abs % 1000L == 0L) {
            "$sign${abs / 1000}s"
        } else {
            "$sign%.1fs".format(abs / 1000.0)
        }
    }
}

/**
 * 套一层延迟的解析器工厂。
 *
 * 只做转发 + 包装，不改任何格式支持判断 —— 原来能解析什么，
 * 现在还是能解析什么，只是时间戳变了。
 */
@UnstableApi
class DelayedSubtitleParserFactory(
    private val delegate: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
) : SubtitleParser.Factory {

    override fun supportsFormat(format: Format): Boolean = delegate.supportsFormat(format)

    override fun getCueReplacementBehavior(format: Format): Int =
        delegate.getCueReplacementBehavior(format)

    override fun create(format: Format): SubtitleParser =
        DelayedSubtitleParser(delegate.create(format))
}

/**
 * 套一层延迟的解析器。
 *
 * ## 为什么只平移 startTimeUs，不动 durationUs
 *
 * 字幕的持续时间应该保持原样 —— 用户要的是「整段字幕往后挪 2 秒」，
 * 不是「把每条字幕拉长 2 秒」。改 duration 会让字幕在屏幕上停留更久，
 * 视觉上是拖尾，不是位移。
 *
 * ## 为什么 clamp 到 0
 *
 * 负偏移可能让 startTimeUs 变成负数。Media3 对负时间戳的行为没有明确
 * 保证，夹到 0 最安全。代价是极早期的字幕会被挤在开头，
 * 但那是用户把延迟调到 -60s 这种极端值才会遇到的情况。
 */
@UnstableApi
private class DelayedSubtitleParser(
    private val delegate: SubtitleParser,
) : SubtitleParser {

    override fun getCueReplacementBehavior(): Int = delegate.getCueReplacementBehavior()

    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        val delayUs = SubtitleDelay.delayMs * 1000L

        delegate.parse(
            data,
            offset,
            length,
            outputOptions,
        ) { cues ->
            if (delayUs == 0L) {
                // 没设延迟就原样透传，零开销
                output.accept(cues)
                return@parse
            }

            /*
             * 注意 outputOptions.startTimeUs 不参与平移 ——
             * 那是「从哪开始解析」的输入参数，不是输出时间。
             * 改它会让解析器跳过或重复解析内容。
             */
            val shifted = cues.startTimeUs + delayUs
            // 夹到 0，避免负时间戳
            val newStart = shifted.coerceAtLeast(0L)

            output.accept(
                CuesWithTiming(
                    cues.cues,
                    newStart,
                    cues.durationUs,
                )
            )
        }
    }

    override fun reset() = delegate.reset()
}
