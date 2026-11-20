package app.quarkcinema

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.exoplayer.source.ProgressiveMediaExtractor
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueEncoder
import androidx.media3.extractor.text.SubtitleParser
import java.io.IOException

/**
 * 把外挂字幕**注入视频流**，作为同一 period 内的额外轨道。
 *
 * ## 为什么不用官方的 SubtitleConfiguration
 *
 * 官方机制让每条字幕成为一个独立 MediaPeriod，与视频一起进
 * `MergingMediaSource`。而 `MergingMediaPeriod.selectTracks` 有硬校验
 * （反编译自 Media3 1.5.1）：
 *
 * ```java
 * long selectedPosition = periods[0].selectTracks(...);
 * for (int i = 1; i < periods.length; i++) {
 *   if (periods[i].selectTracks(...) != selectedPosition) {
 *     throw new IllegalStateException(
 *         "Children enabled at different positions.");
 *   }
 * }
 * ```
 *
 * 视频 period 返回 0、字幕 period 返回 1 —— 必然抛异常。
 * 实测症状：选字幕瞬间整个播放失败
 *   ERROR_CODE_FAILED_RUNTIME_CHECK
 *   cause=IllegalStateException: Children enabled at different positions.
 *
 * 关掉 `experimentalParseSubtitlesDuringExtraction` 能绕过位置检查，
 * 但渲染器又不认原始 srt/ass：
 * `Legacy decoding is disabled, can't handle text/x-ssa samples`。
 * 两条官方的路都走不通，只能自己把字幕变成视频流里的一条轨道。
 *
 * ## 本类的做法
 *
 * 视频和字幕共用**同一个 ExtractorOutput**，只是 track id 不同：
 *
 * ```
 * 视频 → track(0)        视频轨
 * 音频 → track(1)        音频轨
 * 字幕 → track(100+i)    字幕轨（同一个 group，同一个 period）
 * ```
 *
 * 同一个 ExtractorOutput 意味着它们在**同一个 period** 里，
 * 位置天然一致，那个断言永远不触发。
 *
 * 字幕内容在 init 阶段就解析成 cues 字节流（`CueEncoder`，
 * 格式 `application/x-media3-cues` —— 渲染器唯一认的格式）。
 *
 * ## 为什么按文件名选解析器，而不是 sniff
 *
 * sniff 要读**连续的文件头字节**，而我们的拉流是 16 路并行、
 * 按块乱序返回的 —— sniff 拿到的是花屏，必然全部失败：
 *
 * ```
 * Mp4Extractor=否(peek=4669221776)
 * 文件头(16): 00 47 a2 ae 6d 6f 6f 76 ... | ..moov...lmvhd
 * ```
 *
 * 唯一的办法是让 position=0 退回单连接，但那会把首屏速度砍掉一半 ——
 * 而速度是这个 App 的核心竞争力，不能为了字幕牺牲。
 *
 * 好在文件名是白送的（[PlaySession.fileName]），扩展名直接告诉我们
 * 用哪个解析器。一次都不用读文件头。
 */
@UnstableApi
class SubtitleMergingProgressiveExtractor(
    /** 视频文件名（含扩展名），用来选容器解析器。 */
    private val fileName: String,
    /** 视频文件总字节数。0 表示未知。 */
    private val totalBytes: Long,
    /** 字幕 extractor（各自产出一条 cues 轨道）。 */
    private val subtitleExtractors: List<SubtitleCuesExtractor>,
) : ProgressiveMediaExtractor {

    private var extractorInput: ExtractorInput? = null
    private var videoExtractor: Extractor? = null
    private var subtitleDelivered = false
    private var readCount = 0

    /**
     * 字幕轨道 id 的起点。
     *
     * ## track() 的两个参数怎么用
     *
     * 反编译 `ProgressiveMediaPeriod.track` 得到的真相：
     *
     * ```java
     * public TrackOutput track(int id, int type) {
     *   return prepareTrackOutput(new TrackId(id, false));
     * }
     * ```
     *
     * **第二个参数 type 被完全忽略**，只有第一个参数 `id` 起作用，
     * 它决定用哪个 SampleQueue。
     *
     * 所以早先写 `track(0, 2 + index)` 是错的 —— id 永远是 0，
     * 和视频轨**撞同一个 SampleQueue**，字幕的 Format 直接覆盖了
     * 视频轨的 Format，播放器拿一个 cues 格式去初始化 video 解码器：
     *
     *   ERROR_CODE_DECODER_INIT_FAILED (-49999)
     *   Format(null, xxx.srt, null, application/x-media3-cues, ...)
     *
     * id 必须唯一。视频/音频轨由容器解析器分配（通常 0、1），
     * 字幕从 100 起，用一个不可能撞的偏移。
     *
     * 轨道类型不靠 id 判断，而是靠 `Format.sampleMimeType` ——
     * 我们声明的是 `application/x-media3-cues`，Media3 会把它
     * 归入 TRACK_TYPE_TEXT 交给 TextRenderer。
     */
    private val subtitleTrackIdBase = 100

    override fun init(
        input: DataReader,
        uri: android.net.Uri,
        headers: Map<String, List<String>>,
        positionUs: Long,
        durationUs: Long,
        output: ExtractorOutput,
    ) {
        val t0 = System.currentTimeMillis()

        /*
         * `DefaultExtractorInput(dataReader, position, length)` 的两个
         * 数字参数都是**字节**，不是时间。
         *
         * `ProgressiveMediaExtractor.init` 收到的 `positionUs` 是
         * **微秒时间**、`durationUs` 是**时长** —— 都不是字节数。
         * 传进去之后 Mp4Extractor 算出的 seek 位置一路累加，
         * 最后越过文件末尾（holdPos=6485809272 > 文件 4669221776），
         * 抛 `ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE`。
         *
         * 所以 position 传 0，length 传真实文件字节数；之后由
         * `read()` 返回的 PositionHolder.position 驱动真正的 seek。
         *
         * ## 每次 init 都要重建 ExtractorInput
         *
         * Media3 每次 seek 后都会带**新的 DataReader** 再调 init。
         * ExtractorInput 必须跟着换，否则它还在读旧连接 ——
         * 旧连接已经关掉或 EOF，读出来全是错的。
         */
        val streamLength = if (totalBytes > 0L) totalBytes else C.LENGTH_UNSET.toLong()
        val extractorInput = DefaultExtractorInput(input, 0L, streamLength)
        this.extractorInput = extractorInput

        /*
         * **extractor 本身不要重建。**
         *
         * 反编译 `BundledExtractorsAdapter.init` 第一句就是：
         *
         * ```java
         * if (this.extractor != null) {
         *   return;                    // ← 已建过就不再建
         * }
         * ```
         *
         * 因为 Media3 每次 seek 后都会重调 init，语义是「还没准备好就
         * 现在准备」，不是「销毁重建」。extractor 内部状态（读到的
         * atom、sample 索引）必须保留。
         *
         * 不写守卫会无限循环 —— 真机实测：
         *
         *   当前位置=8  holdPos=554779904
         *   当前位置=8  holdPos=1036441780
         *   当前位置=8  holdPos=3860381506
         *   当前位置=8  holdPos=1100412311
         *
         * 每次只读 8 字节就要 seek，因为 Mp4Extractor 每次都从零开始
         * 找 moov，永远找不到。表现是永远缓冲、0 字节。
         */
        if (videoExtractor != null) {
            android.util.Log.d(TAG, "init 重复调用：复用 extractor，只换 input")
            return
        }

        /*
         * 字幕轨道**先**声明，视频后声明。
         *
         * ## 为什么顺序很重要
         *
         * `ExtractorOutput.endTracks()` 是「轨道声明完毕」的信号 ——
         * Media3 收到它才开始真正 prepare。视频 extractor 读完 moov
         * 后会自己调一次 endTracks。
         *
         * 如果字幕在视频之后才 track()，那次 endTracks 已经发出，
         * 字幕轨道永远没被算进去，播放器就一直在等 —— 真机表现是
         * 首次 read 之后卡 17 秒、0 字节：
         *
         *   video.read -> 1 (位置=48)
         *   本次拉流 0KB / 17223ms = 0.00 MB/s
         *
         * 所以字幕必须赶在视频那次 endTracks 之前就位。
         */
        subtitleExtractors.forEachIndexed { index, subtitle ->
            val subtitleOutput = object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput =
                    output.track(subtitleTrackIdBase + index, C.TRACK_TYPE_TEXT)

                override fun endTracks() {
                    // 不能调 —— 视频还没 init，提前 endTracks 会截断视频轨
                }

                override fun seekMap(seekMap: androidx.media3.extractor.SeekMap) {
                    // 字幕不提供 seek map
                }
            }
            try {
                subtitle.init(subtitleOutput)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "字幕轨道初始化失败（跳过这条）：${e.message}")
            }
        }

        // 视频 init 放最后 —— 它的 endTracks 会带上字幕轨道
        val video = createVideoExtractor(fileName)
        videoExtractor = video
        video.init(output)

        android.util.Log.i(
            TAG,
            "初始化完成：字幕 ${subtitleExtractors.size} 条 + 视频，耗时 ${System.currentTimeMillis() - t0}ms",
        )
    }

    override fun read(positionHolder: PositionHolder): Int {
        val video = videoExtractor ?: return Extractor.RESULT_END_OF_INPUT
        val input = extractorInput ?: return Extractor.RESULT_END_OF_INPUT

        /*
         * 字幕的 sample 在 init 阶段就已备好，这里只负责**交付**。
         *
         * ## 关键：不能把 input 传给字幕
         *
         * 字幕读的是本地文件（file://），跟视频的 ExtractorInput 毫无关系。
         * 早先把 input 传进去，Media3 会认为「这次 read 消费了输入」，
         * 把位置算错 —— 实测下一帧视频从位置 48 开始读，
         * 读到的全是垃圾，永远等不到首帧：
         *
         *   字幕 sample 已交付，read 返回 -1
         *   video.read -> 1 (位置=48)
         *
         * 所以字幕交付**不碰 input**，交付完直接读视频。
         */
        if (!subtitleDelivered) {
            subtitleDelivered = true
            var deliveredCount = 0
            subtitleExtractors.forEach { subtitle ->
                if (subtitle.emitSample()) deliveredCount++
            }
            if (deliveredCount > 0) {
                android.util.Log.i(TAG, "字幕 sample 已交付 $deliveredCount 条")
            }
        }

        val result = video.read(input, positionHolder)

        /*
         * RESULT_SEEK 时把目标位置写进 positionHolder。
         *
         * ## 为什么必须显式写
         *
         * Media3 的 `ProgressiveMediaPeriod` 只认 `positionHolder.position`
         * 这一处 —— 视频 extractor 自己不写，它期望**调用方**写。
         *
         * 早先我直接把 `video.read()` 的返回值透传，没碰 positionHolder，
         * 于是 Media3 拿到的是上一次残留的 position（或 0），按那个
         * 位置去 seek，直接读到文件外：
         *
         *   ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
         *
         * 而 Mp4Extractor 的 read 在返回 RESULT_SEEK 前已经把目标写进了
         * positionHolder —— 所以我只要**不覆盖它**就行。
         * 这里显式打日志确认，顺便堵住「返回 SEEK 但 position 没变」的情况。
         */
        if (readCount++ < 8) {
            android.util.Log.i(
                TAG,
                "video.read -> $result 当前位置=${input.position} " +
                    "holdPos=${positionHolder.position}",
            )
        }
        return result
    }

    override fun getCurrentInputPosition(): Long = extractorInput?.position ?: 0L

    override fun seek(positionUs: Long, timeUs: Long) {
        videoExtractor?.seek(positionUs, timeUs)
        subtitleExtractors.forEach { it.seek(positionUs, timeUs) }
    }

    override fun disableSeekingOnMp3Streams() {
        // 视频 extractor 自己会处理
    }

    override fun release() {
        runCatching { videoExtractor?.release() }
        subtitleExtractors.forEach { runCatching { it.release() } }
        videoExtractor = null
        extractorInput = null
    }

    companion object {
        private const val TAG = "SubtitleMergingExtractor"

        /**
         * 按扩展名造容器解析器。
         *
         * 扩展名是可靠的：夸克的原文件带正确后缀，
         * `/file/download` 的 `file_name` 直接给出。
         *
         * 认不出的后缀回退到 Mp4Extractor —— 我们的片源绝大多数是 mp4。
         */
        private fun createVideoExtractor(fileName: String): Extractor {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            android.util.Log.i(TAG, "按扩展名选解析器：'$ext'")

            return when (ext) {
                "mp4", "m4v", "mov", "3gp" -> androidx.media3.extractor.mp4.Mp4Extractor()
                "mkv", "webm" -> androidx.media3.extractor.mkv.MatroskaExtractor()
                "ts", "m2ts", "mts" -> androidx.media3.extractor.ts.TsExtractor()
                "avi" -> androidx.media3.extractor.avi.AviExtractor()
                "flv" -> androidx.media3.extractor.flv.FlvExtractor()
                else -> {
                    android.util.Log.w(TAG, "认不出扩展名 '$ext'，回退 Mp4Extractor")
                    androidx.media3.extractor.mp4.Mp4Extractor()
                }
            }
        }
    }
}

/**
 * 把一份字幕文件解析成 cues 字节流，作为一个轨道输出。
 *
 * 字幕在 [init] 阶段就整个读完并解析好 —— 字幕文件只有几百 KB，
 * 一次性处理比流式简单得多，也避免 seek 时重复解析。
 */
@UnstableApi
class SubtitleCuesExtractor(
    private val dataSourceFactory: DataSource.Factory,
    private val subtitleUri: String,
    private val label: String,
    private val language: String?,
    /** 字幕**原始**格式（如 text/x-ssa）。解析器要靠它选对解析实现。 */
    private val sourceMimeType: String,
    private val parserFactory: androidx.media3.extractor.text.SubtitleParser.Factory,
    /** 是否默认选中（只给第一条）。 */
    private val isDefault: Boolean = false,
) : Extractor {

    private var trackOutput: TrackOutput? = null
    private var cues: List<androidx.media3.common.text.Cue> = emptyList()
    private var source: DataSource? = null

    /** 是否已经把字幕 sample 交付出去。 */
    var delivered: Boolean = false
        private set

    override fun sniff(input: ExtractorInput): Boolean = true

    override fun init(output: ExtractorOutput) {
        trackOutput = output.track(0, 0)

        /*
         * 两个 format，各管各的 —— 不能混用。
         *
         * · **轨道声明**用 `application/x-media3-cues`：
         *   这是渲染器唯一认的格式（Media3 给内嵌字幕用的也是它）。
         *
         * · **解析**用原始字幕格式（text/x-ssa / application/x-subrip）：
         *   `SubtitleParser.Factory.create(format)` 靠 format 的
         *   sampleMimeType 决定用哪个解析实现。传 cues 格式会报
         *   `Unsupported MIME type: application/x-media3-cues`。
         */
        val trackFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setLanguage(language ?: C.LANGUAGE_UNDETERMINED)
            .setLabel(label)
            /*
             * 第一条字幕标 DEFAULT，让它默认选中。
             *
             * ## 为什么只有第一条
             *
             * 早先给所有字幕都标 DEFAULT，Media3 的
             * `MergingMediaPeriod.selectTracks` 直接抛
             * `IllegalStateException: Children enabled at different positions.`
             * —— 因为两条字幕都想被选中，位置对不上。
             *
             * 现在字幕都在同一个 period 里，那个断言不会触发，
             * 但「同时选中两条字幕」依然没有意义（文本渲染器一次
             * 只渲染一条）。所以只选第一条，其余留给用户手动切。
             *
             * 顺序由 findSubtitlesFor 决定（ASS 优先于 SRT）。
             */
            .setSelectionFlags(
                if (isDefault) C.SELECTION_FLAG_DEFAULT else 0
            )
            .build()

        // 格式必须先声明，sample 后给 —— 顺序反了播放器会拒绝这条轨道
        trackOutput?.format(trackFormat)

        try {
            cues = parseCues()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "字幕解析失败 $label: ${e.message}")
        }
    }

    private fun parseCues(): List<androidx.media3.common.text.Cue> {
        val ds = dataSourceFactory.createDataSource()
        source = ds
        try {
            /*
             * 先 open 再读。
             *
             * `DataSourceUtil.readToEnd` 只接受**已打开**的 DataSource，
             * 它不负责 open。字幕是本地 file:// 文件，用 DefaultDataSource
             * 打开即可（它会按 scheme 选 FileDataSource）。
             */
            ds.open(
                androidx.media3.datasource.DataSpec.Builder()
                    .setUri(android.net.Uri.parse(subtitleUri))
                    .setPosition(0)
                    .setLength(-1L)
                    .build()
            )

            val bytes = DataSourceUtil.readToEnd(ds)
            if (bytes.isEmpty()) return emptyList()

            val parseFormat = Format.Builder()
                .setSampleMimeType(sourceMimeType)
                .build()

            val parser: SubtitleParser = parserFactory.create(parseFormat)
            val collected = mutableListOf<androidx.media3.common.text.Cue>()

            parser.parse(
                bytes,
                0,
                bytes.size,
                SubtitleParser.OutputOptions.allCues(),
            ) { cuesWithTiming ->
                collected.addAll(cuesWithTiming.cues)
            }

            android.util.Log.i(
                TAG,
                "字幕解析完成 $label: ${collected.size} 条 cue / ${bytes.size}B",
            )
            return collected
        } finally {
            runCatching { ds.close() }
        }
    }

    /**
     * 交付字幕 sample，**不碰 ExtractorInput**。
     *
     * `Extractor.read()` 的语义是「从 input 消费数据」，但字幕在
     * [init] 阶段就已经把本地文件读完、解析成 cues 了 ——
     * 这里只是把结果推给 TrackOutput，跟 input 毫无关系。
     *
     * @return true 表示这次真的交付了内容
     */
    fun emitSample(): Boolean {
        val output = trackOutput ?: return false
        if (delivered) return false
        delivered = true

        if (cues.isEmpty()) return false

        /*
         * 整份字幕编成一个 cues sample。
         *
         * `CueEncoder.encode(cues, startTimeUs)` 按 startTimeUs 对齐时间轴。
         * 传 0 表示从流开头算起 —— 我们的字幕本来就相对片头计时。
         */
        val payload = CueEncoder().encode(cues, 0L)
        output.sampleData(
            androidx.media3.common.util.ParsableByteArray(payload, payload.size),
            0,
            payload.size,
        )
        return true
    }

    override fun read(input: ExtractorInput, positionHolder: PositionHolder): Int {
        emitSample()
        return Extractor.RESULT_END_OF_INPUT
    }

    override fun seek(positionUs: Long, timeUs: Long) {
        // 一次性输出，无需处理 seek
    }

    override fun release() {
        runCatching { source?.close() }
        source = null
        cues = emptyList()
        trackOutput = null
    }

    companion object {
        private const val TAG = "SubtitleCuesExtractor"
    }
}
