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

    /** 拉流时用的 UA —— 和播放器保持一致，否则 CDN 可能拒。 */
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    /**
     * 给内嵌字幕提取用的区间读取器。
     *
     * 直接打上游 CDN（和播放同源），带 cookie 过校验、带 Range 只取需要的那几段。
     * 不经过本地代理：提取可能在起播前就跑，那时代理还没起来。
     */
    /**
     * 复用一个 OkHttpClient。
     *
     * ## 为什么这行关键
     *
     * 早先每次 Range 都 `OkHttpClient.Builder().build()` —— 一个 6GB 片源
     * 有几千个 Cluster，就是几千次全新 client：连接池、TLS 会话全部丢弃，
     * 每次都要重新握手。真机实测提取慢得离谱，主要开销在这里，不在网络带宽。
     */
    private val httpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
            /* 提取是小块密集请求，连接池放大一点 */
            .connectionPool(okhttp3.ConnectionPool(8, 5, java.util.concurrent.TimeUnit.MINUTES))
            .build()
    }

    fun rangeReader(session: PlaySession): Mp4SubtitleExtractor.Reader =
        Mp4SubtitleExtractor.Reader { start, end ->
            val req = okhttp3.Request.Builder()
                .url(session.mediaUrl)
                .header("Range", "bytes=$start-$end")
                .header("User-Agent", UA)
                .header("Referer", "https://pan.quark.cn/")
                .apply { if (session.cookie.isNotBlank()) header("Cookie", session.cookie) }
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    throw IllegalStateException("HTTP ${resp.code}")
                }
                resp.body?.bytes() ?: ByteArray(0)
            }
        }

    /**
     * 把内嵌字幕提取成临时 VTT 文件，返回路径。
     *
     * ## 先判容器
     *
     * 夸克对**普通片源**转码成 MP4（字幕留在里面），对 **4K / 杜比视界**
     * 直接直出原始 `.mkv`。这是实测出来的：真机播放 DV 剧集时，
     * 流头部魔数是 `1A45DFA3`（EBML），拿 MP4 的 box 解析去读必然失败。
     *
     * 所以先看魔数分流，两种容器各有对应的解析器。
     */
    suspend fun extractEmbedded(
        session: PlaySession,
        cacheDir: File,
        wantIndex: Int = 0,
        onStage: ((String) -> Unit)? = null,
    ): Result<Pair<String, Mp4SubtitleExtractor.Outcome>> = withContext(Dispatchers.IO) {
        /*
         * 已经有提取好的 VTT 就直接用 —— 同一集重播不该再跑一遍网络提取。
         * 文件名里带 fid，天然按片源隔离。
         */
        val cached = File(cacheDir, "embedded-${session.fid.ifBlank { "video" }}.vtt")
        if (cached.isFile && cached.length() > 16) {
            onStage?.invoke("复用已提取的字幕")
            return@withContext Result.success(
                cached.absolutePath to Mp4SubtitleExtractor.Outcome(ok = true),
            )
        }

        onStage?.invoke("读取文件头…")
        val reader = rangeReader(session)
        val magic = runCatching { reader.read(0, 3) }.getOrElse {
            return@withContext Result.failure(
                IllegalStateException("读取文件头失败：${it.message ?: "网络错误"}"),
            )
        }
        val isEbml = magic.size >= 4 &&
            (magic[0].toInt() and 0xFF) == 0x1A &&
            (magic[1].toInt() and 0xFF) == 0x45 &&
            (magic[2].toInt() and 0xFF) == 0xDF &&
            (magic[3].toInt() and 0xFF) == 0xA3

        if (isEbml) {
            /* MKV：走 Cues 跳读，逐个 Cluster 捞这条轨的字幕 Block */
            val mkvReader = MkvSubtitleExtractor.Reader { start, end -> reader.read(start, end) }
            val outcome = MkvSubtitleExtractor.extract(
                reader = mkvReader,
                wantTrackNumber = wantIndex,
                fileSizeHint = session.totalBytes,
                onStage = onStage,
            )
            if (!outcome.ok) {
                return@withContext Result.failure(IllegalStateException(outcome.error))
            }
            cacheDir.mkdirs()
            val out = File(cacheDir, "embedded-${session.fid.ifBlank { "video" }}.vtt")
            runCatching { out.writeText(outcome.vtt) }.getOrElse {
                return@withContext Result.failure(IllegalStateException("写不了提取结果"))
            }
            /* 复用 MP4 的结果结构，上层不用区分容器 */
            return@withContext Result.success(
                out.absolutePath to Mp4SubtitleExtractor.Outcome(
                    ok = true,
                    cueCount = outcome.cueCount,
                ),
            )
        }

        val outcome = Mp4SubtitleExtractor.extract(
            reader = reader,
            wantIndex = wantIndex,
            /* 已知总长时告诉它，跳读不会越界空转 */
            fileSizeHint = session.totalBytes,
        )
        if (!outcome.ok) {
            return@withContext Result.failure(IllegalStateException(outcome.error))
        }
        cacheDir.mkdirs()
        val out = File(cacheDir, "embedded-${session.fid.ifBlank { "video" }}.vtt")
        runCatching { out.writeText(outcome.vtt) }.getOrElse {
            return@withContext Result.failure(IllegalStateException("写不了提取结果"))
        }
        Result.success(out.absolutePath to outcome)
    }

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
        /**
         * 产物文件名主干（不含 .ai.vtt）。
         *
         * 传 `ai-<fid>` 之类**跟片源绑定**的名字，下次重播同一集就能直接
         * 找到上次的成品，不用重新提取 + 优化。
         */
        outputStem: String? = null,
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
        val outName = if (!outputStem.isNullOrBlank()) {
            "$outputStem.ai.vtt"
        } else {
            file.nameWithoutExtension + ".ai.vtt"
        }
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
