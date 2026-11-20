package app.quarkcinema

/**
 * MP4 元数据探测。
 *
 * ## 为什么需要它（VLC 拿不到的关键信息）
 *
 * 真机实测 VLC 的 Java 层能给的：
 *
 * ```
 * 视频轨 1920x1080 codec=H264 - MPEG-4 AVC (part 10)
 *        profile=-1 level=-1 bitrate=5948900 desc=null
 * 音轨   2 条: -1=Disable, 1=Track 1        ← 没有语言、没有编码
 * ```
 *
 * 也就是说：
 *   · **拿不到** HDR / 杜比视界标记（`profile=-1`、`desc=null`）
 *   · **拿不到** 音轨的语言和编码（只有 "Track 1" 这种占位名）
 *
 * 但这两个正是产品要展示的：画质抽屉要区分「杜比视界 / HDR10 / 普通」，
 * 音轨菜单要显示「国语 / 粤语 / 英语」。
 *
 * 所以自己解析 MP4 的 box 结构 —— 这些信息都在 `moov` 里，
 * 我们的本地代理本来就能按 Range 取任意字节。
 *
 * ## 只解析必要的东西
 *
 * 不做完整 MP4 解析（那是几千行的事），只沿
 * `moov → trak → mdia → …` 走一遍，取出：
 *   · 视频：编码、色深、HDR 类型、分辨率
 *   · 音频：轨道数、各自编码/声道/语言
 */
object Mp4Probe {

    private const val TAG = "Mp4Probe"

    /** 一次探测的完整结果。 */
    data class Result(
        val video: VideoInfo? = null,
        val audio: List<AudioInfo> = emptyList(),
    ) {
        val hasHdr: Boolean
            get() = video?.hdr != null && video.hdr != HdrType.SDR
    }

    /** 视频轨信息。 */
    data class VideoInfo(
        val width: Int,
        val height: Int,
        /** 编码名：`avc1` / `hvc1` / `hev1` / `dvh1` / `av01` … */
        val codec: String,
        /** 色深：8 / 10 / 12。0 表示未知。 */
        val bitDepth: Int,
        val hdr: HdrType,
        /**
         * 帧率。0 表示未知。
         *
         * MKV 取自 `DefaultDuration`（帧间隔，纳秒），`fps = 1e9 / duration`。
         * MP4 取自 `stts` 的 sample delta 与 `mdhd` 的 timescale。
         *
         * 只用于展示，**不参与任何解码决策** —— 帧率填错最多是显示不准，
         * 绝不能让它影响硬解选择或播放参数。
         */
        val frameRate: Double = 0.0,
    )

    /** 音频轨信息。 */
    data class AudioInfo(
        val index: Int,
        val codec: String,
        val channels: Int,
        /** ISO-639-2 三字母语言码，如 `chi` / `eng`；空串表示未标注。 */
        val language: String,
        val bitrate: Int = 0,
    )

    /** 动态范围类型。 */
    enum class HdrType(val label: String) {
        SDR("SDR"),

        /** 杜比视界。 */
        DOLBY_VISION("杜比视界"),

        /** HDR10（PQ + 静态元数据）。 */
        HDR10("HDR10"),

        /** HDR10+（PQ + 动态元数据）。 */
        HDR10_PLUS("HDR10+"),

        /** HLG（广播级 HDR）。 */
        HLG("HLG"),
    }

    /**
     * 解析一个 MP4 文件的元数据。
     *
     * @param read 读文件的回调：(offset, length) → 字节。
     *             由调用方接本地代理或直接读缓存文件。
     * @param fileSize 文件总长，用于判断 moov 在头还是尾。
     */
    fun probe(
        fileSize: Long,
        read: (offset: Long, length: Int) -> ByteArray,
    ): Result {
        return try {
            val moov = locateMoov(fileSize, read) ?: run {
                android.util.Log.w(TAG, "找不到 moov box（fileSize=$fileSize）")
                return Result()
            }
            android.util.Log.i(TAG, "moov 位于 ${moov.first}，长度 ${moov.second}")

            /*
             * **分块读 moov**（真机踩出来的）。
             *
             * moov 可能有 4.5MB（我们的测试片就是 4694702 字节）。
             * 一次性读 4.5MB 在慢节点（0.14MB/s）上要 32 秒，
             * 直接撞穿 30 秒的读超时，拿回来是空数组。
             *
             * 拆成 512KB 一块，每块单独建连接，既不会超时，
             * 也能在慢节点上靠多连接摊薄时间。
             */
            val data = readChunked(read, moov.first, moov.second.toInt())
            android.util.Log.i(TAG, "moov 实读 ${data.size} / ${moov.second} 字节")
            if (data.size < 64) return Result()

            parseMoov(data)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "解析失败: ${e.javaClass.simpleName} ${e.message}")
            Result()
        }
    }

    private const val READ_CHUNK = 512 * 1024

    /** 分块读，避免单次大请求超时。 */
    private fun readChunked(
        read: (Long, Int) -> ByteArray,
        offset: Long,
        length: Int,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(length, 8 * 1024 * 1024))
        var p = 0
        var attempts = 0

        while (p < length && attempts < 64) {
            attempts++
            val want = minOf(READ_CHUNK, length - p)
            val part = read(offset + p, want)
            if (part.isEmpty()) {
                // 某块失败就停 —— 已有部分仍可用于解析前几个 trak
                android.util.Log.w(TAG, "读到 $p/$length 处失败，用已有 ${out.size()} 字节")
                break
            }
            out.write(part)
            p += part.size
            if (part.size < want) break
        }
        return out.toByteArray()
    }

    private const val MAX_MOOV = 32 * 1024 * 1024

    // ------------------------------------------------------------ 定位 moov

    /**
     * 找到 `moov` box 的位置和长度。
     *
     * ## 必须顺着 box 链走（真机踩出来的）
     *
     * 第一版的做法是「扫头部 1MB，找不到再从尾部 4MB 扫」，结果失败。
     * 实测这个文件的结构是：
     *
     * ```
     * box @0:            ftyp  size=32
     * box @32:           mdat  size=4664527042      ← 占满几乎所有空间
     * box @4665027472:   <乱码>                      ← 尾扫落进了 mdat 中间
     * ```
     *
     * `moov` 在 `mdat` **之后**（offset 4664527074）。从「文件尾 - 4MB」
     * 开始扫是错的 —— 那个位置在 mdat 肚子里，读出来全是垃圾。
     *
     * 正确做法：**从 offset 0 顺着 box 链跳**。每个 box 的头里有长度，
     * 按长度跳过 `mdat` 就行，不需要真的读那 4.6GB。
     *
     * 对 4.4GB 的文件，这条链只有 3 跳：ftyp → mdat → moov。
     */
    private fun locateMoov(
        fileSize: Long,
        read: (Long, Int) -> ByteArray,
    ): Pair<Long, Long>? {
        var p = 0L
        var hops = 0

        while (p + 8 <= fileSize && hops < 64) {
            hops++

            /*
             * 读这个 box 的头。
             *
             * 16 字节足够覆盖 32 位长度和 64 位长度两种形态。
             * 已经在 head 缓冲里的部分不重复请求 —— 但这里为了
             * 逻辑简单统一走 read，上层有缓存影响不大。
             */
            val hdr = read(p, 16)
            if (hdr.size < 8) return null

            var size = readU32(hdr, 0)
            val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
            var headerLen = 8L

            if (size == 1L) {
                if (hdr.size < 16) return null
                size = readU64(hdr, 8)
                headerLen = 16
            } else if (size == 0L) {
                size = fileSize - p
            }

            android.util.Log.d(TAG, "  box @$p: type=$type size=$size")

            if (size < headerLen) {
                android.util.Log.w(TAG, "box @$p 长度非法（$size），放弃")
                return null
            }

            if (type == "moov") {
                if (size > MAX_MOOV) {
                    android.util.Log.w(TAG, "moov 过大（$size），跳过")
                    return null
                }
                return p to size
            }

            p += size
        }

        android.util.Log.w(TAG, "走完 $hops 跳仍未找到 moov")
        return null
    }

    // ------------------------------------------------------------ 解析 moov

    private fun parseMoov(moov: ByteArray): Result {
        var video: VideoInfo? = null
        val audios = mutableListOf<AudioInfo>()

        /*
         * **跳过 moov 自己的 box 头**。
         *
         * `locateMoov` 返回的是 box 起点，所以 `read` 拿到的字节是：
         *
         * ```
         * [size:4][type="moov":4][ ...子 box... ]
         * ^offset 0                        ^offset 8
         * ```
         *
         * 第一版从 0 开始 `walkChildren`，第一个"子 box"读出来是
         * `moov` 自己 —— 它不是 trak，被跳过，里面的轨道一个都没遍历到。
         * 结果就是「moov 找到了、读到了、解析出来是空」。
         */
        var headerLen = 8
        if (moov.size >= 16 && readU32(moov, 0) == 1L) headerLen = 16

        walkChildren(moov, headerLen, moov.size) { type, payloadStart, payloadEnd ->
            if (type == "trak") {
                val track = parseTrak(moov, payloadStart, payloadEnd, audios.size)
                if (track != null) {
                    when (track) {
                        is ParsedTrack.Video -> if (video == null) video = track.info
                        is ParsedTrack.Audio -> audios.add(track.info)
                    }
                }
            }
        }

        return Result(video = video, audio = audios)
    }

    private sealed interface ParsedTrack {
        data class Video(val info: VideoInfo) : ParsedTrack
        data class Audio(val info: AudioInfo) : ParsedTrack
    }

    /**
     * 解析一条 `trak`。
     *
     * 走 `trak → mdia → (hdlr 判类型, mdhd 拿语言, minf/stbl/stsd 拿编码)`。
     */
    private fun parseTrak(
        buf: ByteArray,
        start: Int,
        end: Int,
        audioIndex: Int,
    ): ParsedTrack? {
        var handler = ""
        var language = ""
        var codec = ""
        var width = 0
        var height = 0
        var bitDepth = 0
        var channels = 0
        var hdr = HdrType.SDR

        walkChildren(buf, start, end) { type, ps, pe ->
            if (type != "mdia") return@walkChildren
            walkChildren(buf, ps, pe) { mtype, mps, mpe ->
                when (mtype) {
                    "hdlr" -> {
                        // hdlr: version/flags(4) + predefined(4) + handler_type(4)
                        if (mps + 12 <= mpe) {
                            handler = String(buf, mps + 8, 4, Charsets.ISO_8859_1)
                        }
                    }
                    "mdhd" -> {
                        language = readMdhdLanguage(buf, mps, mpe)
                    }
                    "minf" -> {
                        walkChildren(buf, mps, mpe) { stype, sps, spe ->
                            if (stype != "stbl") return@walkChildren
                            walkChildren(buf, sps, spe) { btype, bps, bpe ->
                                if (btype == "stsd") {
                                    // stsd: version/flags(4) + entry_count(4) + entries
                                    parseStsd(
                                        buf, bps + 8, bpe,
                                        onVideo = { w, h, c, bd, hr ->
                                            width = w; height = h
                                            codec = c; bitDepth = bd; hdr = hr
                                        },
                                        onAudio = { c, ch ->
                                            codec = c; channels = ch
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        return when (handler) {
            "vide" -> if (width > 0 && height > 0) {
                ParsedTrack.Video(
                    VideoInfo(width, height, codec, bitDepth, hdr)
                )
            } else {
                null
            }
            "soun" -> ParsedTrack.Audio(
                AudioInfo(audioIndex, codec, channels, language)
            )
            else -> null
        }
    }

    /** `mdhd` 里的语言是 15-bit 打包的三个 5-bit 字符。 */
    private fun readMdhdLanguage(buf: ByteArray, start: Int, end: Int): String {
        if (start + 4 > end) return ""
        val version = buf[start].toInt()
        // version 0: … + creation(4) modification(4) timescale(4) duration(4) language(2)
        // version 1: 时间字段是 8 字节
        val langOffset = if (version == 1) start + 4 + 16 + 8 else start + 4 + 8 + 8
        if (langOffset + 2 > end) return ""
        val packed = readU16(buf, langOffset)
        // 0 表示未标注
        if (packed == 0) return ""
        val c1 = ((packed shr 10) and 0x1F) + 0x60
        val c2 = ((packed shr 5) and 0x1F) + 0x60
        val c3 = (packed and 0x1F) + 0x60
        val s = "${c1.toChar()}${c2.toChar()}${c3.toChar()}"
        return if (s.all { it in 'a'..'z' }) s else ""
    }

    /**
     * 解析 `stsd` 里的样本条目。
     *
     * 视频条目（avc1/hvc1/dvh1…）后面紧跟子 box，其中：
     *   · `colr`  → 传输特性（16=PQ/HDR10, 18=HLG）
     *   · `dvcC` / `dvvC` → 杜比视界配置
     *   · `avcC` / `hvcC` → 位深
     *
     * 音频条目（mp4a…）在 28 字节后才开始子 box，但我们只要声道数。
     */
    private fun parseStsd(
        buf: ByteArray,
        start: Int,
        end: Int,
        onVideo: (Int, Int, String, Int, HdrType) -> Unit,
        onAudio: (String, Int) -> Unit,
    ) {
        var p = start
        if (p + 8 > end) return

        val entrySize = readU32(buf, p).toInt()
        val entryType = String(buf, p + 4, 4, Charsets.ISO_8859_1)
        if (entrySize <= 0 || p + entrySize > end) return

        val entryStart = p
        val entryEnd = p + entrySize

        when {
            // ---- 视频 ----
            entryType in VIDEO_CODECS -> {
                // VisualSampleEntry 固定 78 字节头，然后是子 box
                if (entryStart + 86 > entryEnd) return
                val w = readU16(buf, entryStart + 8 + 24)
                val h = readU16(buf, entryStart + 8 + 26)

                var bitDepth = 8
                var hdr = HdrType.SDR
                var hasDovi = false
                var transfer: Int = -1
                /* hvcC 解析出的 SPS 色彩信息，作为 colr/mdcv 缺失时的兜底 */
                var spsColor: HevcSps.ColorInfo? = null

                walkChildren(buf, entryStart + 86, entryEnd) { type, ps, pe ->
                    when (type) {
                        "colr" -> {
                            // colr: colour_type(4)
                            if (ps + 4 <= pe) {
                                val colourType = String(buf, ps, 4, Charsets.ISO_8859_1)
                                if (colourType == "nclx" && ps + 11 <= pe) {
                                    // primaries(2) transfer(2) matrix(2) fullrange(1)
                                    transfer = readU16(buf, ps + 6)
                                }
                            }
                        }
                        "dvcC", "dvvC", "dvvc", "dvhe", "dvh1" -> hasDovi = true
                        "hvcC" -> {
                            /*
                             * hvcC 的内容布局和 MKV 的 CodecPrivate 完全一致，
                             * 所以直接复用 HevcSps。
                             *
                             * 色深在 **byte 17**（bitDepthLumaMinus8 的低 3 位）。
                             * 这里原先读的是 byte 21 —— 那是
                             * constantFrameRate/numTemporalLayers/lengthSizeMinusOne
                             * 那一段，10bit 会被算成 15bit。
                             */
                            val hvcC = buf.copyOfRange(ps, pe)
                            if (hvcC.size > 18) {
                                val bd = (hvcC[17].toInt() and 0x07) + 8
                                if (bd in 8..12) bitDepth = bd
                            }
                            spsColor = HevcSps.fromHvcC(hvcC)
                        }
                        "avcC" -> {
                            // avcC: … offset 4 高 2 位是 profile，位深固定 8
                            bitDepth = 8
                        }
                        "mdcv", "clli" -> {
                            // HDR10 静态元数据 → 确认是 HDR10
                            if (hdr == HdrType.SDR) hdr = HdrType.HDR10
                        }
                    }
                }

                when {
                    hasDovi -> hdr = HdrType.DOLBY_VISION
                    transfer == 16 -> if (hdr != HdrType.HDR10_PLUS) hdr = HdrType.HDR10
                    transfer == 18 -> hdr = HdrType.HLG
                }

                /*
                 * 兜底：容器没写 `colr` / `mdcv` 时，从 SPS 的 VUI 里读。
                 *
                 * 和 MKV 那边同一个理由 —— 网盘片源经常只在 SPS 里
                 * 写色彩元数据，容器层一片空白。
                 */
                if (hdr == HdrType.SDR && spsColor != null) {
                    val t = spsColor!!.toHdrType()
                    if (t != HdrType.SDR) hdr = t
                }

                onVideo(w, h, entryType, bitDepth, hdr)
            }

            // ---- 音频 ----
            entryType in AUDIO_CODECS -> {
                // AudioSampleEntry 固定 28 字节头，channels 在 offset 16
                val ch = if (entryStart + 8 + 18 <= entryEnd) {
                    readU16(buf, entryStart + 8 + 16)
                } else {
                    0
                }
                onAudio(entryType, ch)
            }
        }
        p += entrySize
    }

    private val VIDEO_CODECS = setOf("avc1", "avc3", "hvc1", "hev1", "dvh1", "dvhe", "av01", "vp09")
    private val AUDIO_CODECS = setOf("mp4a", "ac-3", "ec-3", "Opus", "alac", "flac", "dtsc")

    // ------------------------------------------------------------ box 工具

    /** 遍历 [start, end) 里的子 box，对每个 box 回调 (type, payloadStart, payloadEnd)。 */
    private inline fun walkChildren(
        buf: ByteArray,
        start: Int,
        end: Int,
        action: (type: String, payloadStart: Int, payloadEnd: Int) -> Unit,
    ) {
        var p = start
        while (p + 8 <= end) {
            var size = readU32(buf, p).toInt()
            if (size < 8) return
            val type = String(buf, p + 4, 4, Charsets.ISO_8859_1)
            var headerLen = 8
            if (size == 1) {
                if (p + 16 > end) return
                size = readU64(buf, p + 8).toInt()
                headerLen = 16
            }
            if (size < headerLen || p + size > end) return

            action(type, p + headerLen, p + size)
            p += size
        }
    }

    private fun readU16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun readU32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or
            ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or
            (b[o + 3].toLong() and 0xFF)

    private fun readU64(b: ByteArray, o: Int): Long =
        (readU32(b, o) shl 32) or readU32(b, o + 4)
}
