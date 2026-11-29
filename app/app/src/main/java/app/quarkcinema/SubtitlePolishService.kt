package app.quarkcinema

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * AI 字幕优化的服务层：读字幕 → 优化 → 落盘。
 *
 * ## 产物放哪
 *
 * 写到 App 自己的 cache 目录，文件名 `<原子幕主干>.ai.vtt`。
 * 不覆盖原字幕 —— 用户随时能删了重跑，原片不受影响。
 *
 * ## 为什么用 VTT 输出
 *
 * 时间轴逐字保留（见 [SubtitlePolish]），VLC 的 `addSlave` 直接能读。
 * 转回 ASS 反而要多做一层特效丢失的取舍，没必要。
 */
object SubtitlePolishService {

    /** 优化结果。 */
    data class Outcome(
        val ok: Boolean,
        val vttPath: String = "",
        val total: Int = 0,
        val changed: Int = 0,
        val skipped: Int = 0,
        val failedBatches: Int = 0,
        val error: String = "",
    )

    /**
     * 优化一份字幕文件。
     *
     * @param rawPath 源字幕的本地路径（`file://` 或裸路径）
     * @param ai AI 配置（必须已就绪）
     * @param cacheDir 产物目录
     * @param onProgress (已处理, 总数)
     * @param onBatch 每批回调（给前端看进展）
     * @param shouldStop 取消检查
     */
    suspend fun polish(
        context: Context,
        rawPath: String,
        ai: AiConfig,
        cacheDir: File,
        onProgress: ((Int, Int) -> Unit)? = null,
        onBatch: ((SubtitlePolish.BatchInfo) -> Unit)? = null,
        shouldStop: (() -> Boolean)? = null,
    ): Outcome = withContext(Dispatchers.IO) {
        /* ---- 1. 读源字幕 ---- */
        val path = rawPath.removePrefix("file://")
        val file = File(path)
        if (!file.isFile) return@withContext Outcome(ok = false, error = "找不到字幕文件")
        val raw = runCatching { file.readText() }.getOrElse {
            return@withContext Outcome(ok = false, error = "读不了字幕文件（可能是二进制字幕）")
        }
        if (!SubtitleFormat.looksText(raw)) {
            return@withContext Outcome(ok = false, error = "这是图形字幕（PGS 之类），无法用 AI 优化")
        }

        /* ---- 2. 解析成 cue ---- */
        val kind = SubtitleFormat.kindOf(file.name)
        val cues = SubtitleFormat.parse(raw, kind)
        if (cues.isEmpty()) {
            return@withContext Outcome(ok = false, error = "没解析出字幕行（格式不认识）")
        }

        /* ---- 3. 调 AI 逐批优化 ---- */
        val client = AiClient(ai)
        val llm = SubtitlePolish.LlmCall { prompt, maxTokens ->
            val r = client.complete(
                messages = listOf(
                    AiClient.Message(AiClient.Message.Role.USER, prompt),
                ),
                maxTokens = maxTokens,
                /* 译字幕要稳定：同一句别两次翻出两个样 */
                temperature = 0.3,
            )
            r.text
        }

        val result = SubtitlePolish.polish(
            llm = llm,
            cues = cues,
            onProgress = onProgress,
            onBatch = onBatch,
            shouldStop = shouldStop,
        )

        /* ---- 4. 落盘 ---- */
        if (result.changed == 0 && result.skipped == 0 && result.failedBatches > 0) {
            /* 一条都没改成且全部失败：别产出垃圾文件 */
            return@withContext Outcome(
                ok = false,
                total = result.total,
                failedBatches = result.failedBatches,
                error = result.firstError.ifBlank { "全部批次失败" },
            )
        }

        cacheDir.mkdirs()
        val outName = file.nameWithoutExtension + ".ai.vtt"
        val out = File(cacheDir, outName)
        runCatching { out.writeText(result.toVtt()) }.getOrElse {
            return@withContext Outcome(ok = false, error = "写不了结果文件")
        }

        Outcome(
            ok = true,
            vttPath = out.absolutePath,
            total = result.total,
            changed = result.changed,
            skipped = result.skipped,
            failedBatches = result.failedBatches,
            error = if (result.cancelled) "已取消" else result.firstError,
        )
    }
}
