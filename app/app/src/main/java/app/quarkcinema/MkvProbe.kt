package app.quarkcinema

/**
 * Matroska（MKV）元数据探测。
 *
 * ## 为什么需要它（真实踩坑）
 *
 * 之前只有 `Mp4Probe`（解析 MP4 的 box 链）。但网盘里 **4K 片源几乎全是 MKV**：
 *
 * ```
 * VisionQuest.2026.S01.2160p.DSNP.WEB-DL...DV.H.265.mkv
 * 2026.2160p.AMZN.WEB-DL.DDP5.1.H.265.mkv
 * 夸克云解压/ 下的剧集（5~7GB/集）全是 mkv
 * ```
 *
 * 结果就是 HDR 识别**从来没工作过** —— 真机日志里一直是：
 *
 * ```
 * Mp4Probe: 找不到 moov box（fileSize=11799318147）
 * VlcPlayer: MP4 探测：视频=null 音轨=0 条
 * ```
 *
 * MP4 把色彩信息放在 `colr` box 里，MKV 放在 `Colour` 元素里，
 * 两套完全不同的结构，必须各写一份解析器。
 *
 * ## Matroska 结构速查
 *
 * 和 MP4 的 box 类似，但用 **EBML**（变长整数）编码：
 *
 * ```
 * Segment (0x18538067)
 *  ├─ Info (0x1549A966)
 *  │   └─ TimestampScale, Duration
 *  ├─ Tracks (0x1654AE6B)
 *  │   └─ TrackEntry (0xAE)  ← 每轨一项
 *  │       ├─ TrackType (0x83)      1=视频 2=音频 17=字幕
 *  │       ├─ CodecID (0x86)        "V_MPEGH/ISO/HEVC" 等
 *  │       ├─ Video (0xE0)
 *  │       │   ├─ PixelWidth (0xB0)
 *  │       │   ├─ PixelHeight (0xBA)
 *  │       │   └─ Colour (0x55B0)   ← HDR 信息在这里
 *  │       │       ├─ TransferCharacteristics (0x55BA)
 *  │       │       ├─ Primaries (0x55BB)
 *  │       │       ├─ MatrixCoefficients (0x55BC)
 *  │       │       ├─ MasteringMetadata (0x55D0)
 *  │       │       └─ MaxCLL (0x55BC) / MaxFALL
 *  │       └─ Audio (0xE1)
 *  │           ├─ SamplingFrequency
 *  │           └─ Channels (0x9F)
 *  └─ Cluster (0x1F43B675)  ← 音视频数据，扫描时要跳过
 * ```
 *
 * ## EBML 变长整数（VINT）
 *
 * 每个元素的 ID 和 size 都是变长的，第一个字节的高位决定长度：
 *
 * ```
 * 0b1xxxxxxx  → 1 字节（ID 含标记位，size 去掉标记位）
 * 0b01xxxxxx  → 2 字节
 * 0b001xxxxx  → 3 字节
 * 0b0001xxxx  → 4 字节
 * ```
 *
 * 注意：**ID 保留标记位，size 去掉标记位** —— 这是最容易写错的地方。
 */
object MkvProbe {

    private const val TAG = "MkvProbe"

    /** 一次最多读这么多字节找 Tracks（Tracks 通常在文件头）。 */
    private const val HEAD_BYTES = 2 * 1024 * 1024

    /** 分块大小。慢节点上一次读太大会超时。 */
    private const val CHUNK = 256 * 1024

    /** 最多扫描多少个顶层元素（防止畸形文件死循环）。 */
    private const val MAX_TOP_ELEMENTS = 64

    /** Matroska 文件头魔数（EBML header 的前 4 字节）。 */
    private val EBML_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())

    /**
     * 探测一个 MKV 文件的视频/音频信息。
     *
     * @param read 读文件回调：(offset, length) → 字节
     * @param fileSize 文件总长
     * @return 解析结果；不是 MKV 或解析失败时返回 null
     */
    fun probe(
        fileSize: Long,
        read: (offset: Long, length: Int) -> ByteArray,
    ): Mp4Probe.Result? {
        return try {
            probeInternal(fileSize, read)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "MKV 探测失败：${e.message}")
            null
        }
    }

    private fun probeInternal(
        fileSize: Long,
        read: (offset: Long, length: Int) -> ByteArray,
    ): Mp4Probe.Result? {
        // ---- ① 校验魔数 ----
        val head0 = read(0, 4)
        if (head0.size < 4 || !head0.contentEquals(EBML_MAGIC)) {
            android.util.Log.i(TAG, "不是 MKV（魔数不符）")
            return null
        }

        /*
         * ---- ② 读文件头 ----
         *
         * Tracks 元素通常紧跟 Segment 头，位置在文件很靠前的地方。
         * 但 Segment 的 size 常常是「未知长度」（全 1），所以要
         * 逐元素扫，遇到 Cluster 就停 —— Tracks 一定在它之前。
         */
        val head = readChunked(read, 0, minOf(HEAD_BYTES.toLong(), fileSize).toInt())
        android.util.Log.i(TAG, "MKV 头部读到 ${head.size} 字节")

        var pos = 0

        // ---- ③ 跳过 EBML header ----
        val ebml = readElementHeader(head, pos) ?: return null
        pos = ebml.dataStart + ebml.size.toInt()

        // ---- ④ 找 Segment ----
        /*
         * ## 为什么要循环找（真机踩坑）
         *
         * 标准布局是 EBML header 后紧跟 Segment。但实测这个文件
         * 跳完 EBML header 后直接读到的是 `SeekHead`（0x114D9B74）
         * —— 说明 Segment 头被多跳了一步。
         *
         * 根因：Segment 的 size 常写成「未知长度」（全 1 的 VINT），
         * `readElementHeader` 把它解析成 -1，`dataStart` 已经指向
         * Segment 内容。若再用 `dataStart` 当起点找 Segment，
         * 就永远找不到。
         *
         * 稳妥做法：**往前扫，直到遇到 Segment**。EBML header 最多
         * 几十字节，扫几百字节足够。
         */
        var segPos = pos
        var seg: Header? = null
        var tries = 0
        while (segPos < head.size - 4 && tries < 8) {
            val el = readElementHeader(head, segPos) ?: break
            if (el.id == SEGMENT) {
                seg = el
                break
            }
            // 不是 Segment：可能是 EBML header 还没跳完，继续前进
            if (el.size <= 0) {
                segPos++
            } else {
                segPos = el.dataStart + el.size.toInt()
            }
            tries++
        }

        if (seg == null) {
            android.util.Log.w(TAG, "没找到 Segment")
            return null
        }
        // Segment 的 size 可能是未知，不依赖它 —— 直接从 dataStart 往下扫
        pos = seg.dataStart

        // ---- ⑤ 在 Segment 里找 Tracks ----
        var scanned = 0
        while (pos < head.size - 4 && scanned < MAX_TOP_ELEMENTS) {
            val el = readElementHeader(head, pos) ?: break

            if (el.id == TRACKS) {
                val end = minOf(el.dataStart + el.size.toInt(), head.size)
                android.util.Log.i(TAG, "找到 Tracks @${el.dataStart} 大小 ${el.size}")
                return parseTracks(head, el.dataStart, end)
            }

            /*
             * 遇到 Cluster 就停 —— Tracks 一定在第一个 Cluster 之前。
             * 继续扫下去没有意义，而且 Cluster 很大。
             */
            if (el.id == CLUSTER) {
                android.util.Log.w(TAG, "扫到 Cluster 仍没找到 Tracks")
                return null
            }

            // size 未知或超界 → 停止
            if (el.size <= 0 || el.size > head.size) {
                android.util.Log.w(
                    TAG,
                    "元素 0x${el.id.toString(16)} size=${el.size} 异常，停止扫描",
                )
                break
            }

            pos = el.dataStart + el.size.toInt()
            scanned++
        }

        android.util.Log.w(TAG, "扫了 $scanned 个顶层元素没找到 Tracks")
        return null
    }

    // ---------------------------------------------------------- Tracks 解析

    private fun parseTracks(
        data: ByteArray,
        start: Int,
        end: Int,
    ): Mp4Probe.Result {
        var video: Mp4Probe.VideoInfo? = null
        val audio = ArrayList<Mp4Probe.AudioInfo>()
        var audioIndex = 0

        var pos = start
        while (pos < end - 2) {
            val el = readElementHeader(data, pos) ?: break

            if (el.id == TRACK_ENTRY) {
                val entryEnd = minOf(el.dataStart + el.size.toInt(), end)
                val parsed = parseTrackEntry(data, el.dataStart, entryEnd)

                when {
                    parsed.isVideo && video == null -> video = parsed.video
                    parsed.isAudio -> {
                        audio.add(
                            Mp4Probe.AudioInfo(
                                index = audioIndex++,
                                codec = parsed.codec,
                                channels = parsed.channels,
                                language = parsed.language,
                                bitrate = 0,
                            )
                        )
                    }
                }
                pos = entryEnd
            } else {
                if (el.size <= 0) break
                pos = el.dataStart + el.size.toInt()
            }
        }

        android.util.Log.i(
            TAG,
            "MKV 解析：视频=${video?.let { "${it.width}x${it.height} ${it.codec} ${it.hdr.label}" }} " +
                "音轨=${audio.size}",
        )
        return Mp4Probe.Result(video = video, audio = audio)
    }

    /** 单条轨道的解析结果。 */
    private class Entry {
        var isVideo = false
        var isAudio = false
        var codec = ""
        var language = ""
        var channels = 0
        var codecPrivate: ByteArray? = null
        var video = Mp4Probe.VideoInfo(0, 0, "", 0, Mp4Probe.HdrType.SDR)

        /** 从 BlockAdditionMapping 读到的 DV profile；0 = 不是杜比视界。 */
        var doviProfile = 0

        /** 帧率；0 = 未知。 */
        var frameRate = 0.0
    }

    private fun parseTrackEntry(data: ByteArray, start: Int, end: Int): Entry {
        val e = Entry()
        var pos = start
        while (pos < end - 2) {
            val el = readElementHeader(data, pos) ?: break
            when (el.id) {
                TRACK_TYPE -> {
                    val t = readUInt(data, el.dataStart, el.size)
                    e.isVideo = t == 1L
                    e.isAudio = t == 2L
                }

                CODEC_ID -> e.codec = readString(data, el.dataStart, el.size.toInt())

                /*
                 * 帧率：MKV 直接给「帧间隔（纳秒）」，
                 * `fps = 1e9 / DefaultDuration`。
                 *
                 * 恒定帧率（CFR）才有这个元素；VFR 的片子没有，
                 * 保持 0 表示未知 —— 不硬猜。
                 */
                DEFAULT_DURATION -> {
                    val ns = readUInt(data, el.dataStart, el.size)
                    if (ns in 1..1_000_000_000L) {
                        e.frameRate = 1_000_000_000.0 / ns.toDouble()
                    }
                }

                LANGUAGE -> e.language = readString(data, el.dataStart, el.size.toInt())

                CODEC_PRIVATE -> {
                    /*
                     * CodecPrivate 里是编码器的初始化数据。
                     *
                     * 对 HEVC 来说就是 hvcC 结构（和 MP4 里的一样），
                     * 色深藏在其中 —— 这是判断 10bit 的关键。
                     */
                    val len = minOf(el.size.toInt(), 2048)
                    if (len > 0) {
                        e.codecPrivate = data.copyOfRange(
                            el.dataStart,
                            minOf(el.dataStart + len, data.size),
                        )
                    }
                }

                VIDEO -> {
                    val sub = parseVideo(data, el.dataStart, minOf(el.dataStart + el.size.toInt(), end))
                    e.video = sub
                }

                /*
                 * 杜比视界：BlockAdditionMapping 是**容器**，
                 * BlockAddIDValue / BlockAddIDType 都在它里面，
                 * 必须递归进去读。
                 *
                 * 实测结构（VisionQuest S01E01，4K DV P5 的 MKV）：
                 *
                 * ```
                 * @4357 BlockAdditionMapping size=63
                 * @4360   BlockAddIDName      size=26  "Dolby Vision Configuration"
                 * @4389   BlockAddIDValue     size=4   "dvcC"
                 * @4396   BlockAddIDType      size=24  ← DV record 本体
                 * @4423 CodecPrivate          size=134 ← 只有 hvcC
                 * ```
                 *
                 * 之前把 BLOCK_ADD_ID_VALUE / BLOCK_ADD_ID_TYPE 的分支
                 * 直接写在 TrackEntry 的 when 里，永远命中不了 ——
                 * TrackEntry 的直接子元素只有 BlockAdditionMapping 这一层。
                 */
                BLOCK_ADDITION_MAPPING -> {
                    parseBlockAdditionMapping(
                        data,
                        el.dataStart,
                        minOf(el.dataStart + el.size.toInt(), end),
                        e,
                    )
                }

                AUDIO -> {
                    var ap = el.dataStart
                    val aEnd = minOf(el.dataStart + el.size.toInt(), end)
                    while (ap < aEnd - 2) {
                        val a = readElementHeader(data, ap) ?: break
                        if (a.id == CHANNELS) {
                            e.channels = readUInt(data, a.dataStart, a.size).toInt()
                        }
                        if (a.size <= 0) break
                        ap = a.dataStart + a.size.toInt()
                    }
                }
            }
            if (el.size <= 0) break
            pos = el.dataStart + el.size.toInt()
        }

        /*
         * 补齐 codec 和色深。
         *
         * ## codec 必须补（真机 regression）
         *
         * `VideoInfo.codec` 原本保持空串，结果 `canHardwareDecode(caps, "")`
         * 判断失败，**整条链回落到软解** —— 用户能明显感觉到变卡。
         *
         * 之前 MP4 探测失败时 `video = null`，`isHardware` 会走
         * `caps.hasHardwareDecoder` 兜底；现在返回了一个 codec 为空的
         * video，反而把兜底路径堵死了。
         *
         * MKV 的 CodecID 形如 `V_MPEGH/ISO/HEVC`、`V_MPEG4/ISO/AVC`，
         * 要映射成 MP4 那套 FourCC（hvc1/avc1…），因为
         * `DisplayCapabilities.mimeOf()` 是按 FourCC 查的。
         */
        if (e.isVideo) {
            var v = e.video
            if (v.codec.isBlank() && e.codec.isNotBlank()) {
                v = v.copy(codec = fourCcOf(e.codec))
            }
            if (v.bitDepth == 0) {
                val bd = hevcBitDepth(e.codecPrivate)
                if (bd > 0) v = v.copy(bitDepth = bd)
            }
            /*
             * 杜比视界判定。
             *
             * 两个来源，按可靠性排序：
             *
             * 1. `BlockAdditionMapping`（`e.doviProfile`）—— 实测的 DV MKV
             *    都走这里，包括本机 VisionQuest 这种把 DV record 挂在
             *    BlockAddIDType 上的非标准写法。
             * 2. CodecPrivate 里直接拼了 `dvcC`/`dvvC` box 的封装 —— 兜底，
             *    真有这种容器。
             *
             * 两条都没有才算 SDR。
             */
            val dovi = if (e.doviProfile != 0) {
                e.doviProfile
            } else {
                doviProfile(e.codecPrivate)
            }
            if (dovi != 0) {
                v = v.copy(hdr = Mp4Probe.HdrType.DOLBY_VISION)
                android.util.Log.i(
                    TAG,
                    "杜比视界：profile=${if (dovi > 0) dovi.toString() else "未知（有标记）"}",
                )
            }

            /*
             * 容器没写 `Colour` 时，退到 SPS 的 VUI 里找色彩元数据。
             *
             * ## 这不是"要不要"的问题，是网盘片源的现实
             *
             * 实测 `deaa7386...`（3840×1600、Main10）：
             *
             * - Matroska 里**没有** `Colour` 元素
             * - 但 ffprobe 读同一份数据得到
             *   `color_transfer=smpte2084` / `color_primaries=bt2020`
             *
             * 也就是说元数据只在 SPS 的 VUI 里。只读容器永远判 SDR ——
             * 连 VLC 自己都没读到（真机日志 `color-transfer=0`）。
             *
             * SPS 解析同时能兜住色深：容器没给 `bit_depth_luma` 时
             * 用 SPS 里的值，比猜准。
             */
            if (v.hdr == Mp4Probe.HdrType.SDR) {
                val sps = HevcSps.fromHvcC(e.codecPrivate)
                if (sps != null) {
                    val t = sps.toHdrType()
                    if (t != Mp4Probe.HdrType.SDR) {
                        v = v.copy(hdr = t)
                        android.util.Log.i(
                            TAG,
                            "SPS 判定 ${t.label}：transfer=${sps.transfer} " +
                                "primaries=${sps.primaries} matrix=${sps.matrix}",
                        )
                    }
                    if (v.bitDepth == 0 && sps.bitDepth in 8..12) {
                        v = v.copy(bitDepth = sps.bitDepth)
                    }
                }
            }

            if (v.frameRate <= 0.0 && e.frameRate > 0.0) {
                v = v.copy(frameRate = e.frameRate)
            }
            e.video = v
        }
        return e
    }

    /**
     * 解析 `BlockAdditionMapping`（0x41E4）容器，捞出杜比视界标记。
     *
     * 兼容两种封装习惯：
     *
     * 1. `BlockAddIDValue` 写 FourCC 字符串 `"dvcC"` / `"dvvC"`
     *    —— 只凭这个就能断定是 DV（profile 再往下读）。
     * 2. `BlockAddIDType` 里直接躺 24 字节的 DV configuration record
     *    —— 结构是 `[ver_major][ver_minor][profile(7) | level(6) | flags(3)]`，
     *    所以 `profile = data[+2] shr 1`。
     *
     * 标准写法里 BlockAddIDType 是个 4 字节 uint（4 表示 DV config），
     * 那样读出来的 profile 会是 0 或越界值，被 `in 1..20` 挡掉，
     * 不会误判。
     */
    private fun parseBlockAdditionMapping(
        data: ByteArray,
        start: Int,
        end: Int,
        e: Entry,
    ) {
        var pos = start
        var sawDvcc = false
        while (pos < end - 2) {
            val el = readElementHeader(data, pos) ?: break
            when (el.id) {
                BLOCK_ADD_ID_VALUE -> {
                    if (el.size == 4L && el.dataStart + 4 <= data.size) {
                        val s = String(data, el.dataStart, 4, Charsets.US_ASCII)
                        if (s == "dvcC" || s == "dvvC") sawDvcc = true
                    }
                }

                BLOCK_ADD_ID_TYPE -> {
                    if (el.size >= 3L) {
                        val off = el.dataStart + 2
                        if (off < data.size) {
                            val p = (data[off].toInt() and 0xFF) ushr 1
                            if (p in 1..20) e.doviProfile = p
                        }
                    }
                }
            }
            if (el.size <= 0) break
            pos = el.dataStart + el.size.toInt()
        }
        // 有 "dvcC" 标记但 profile 没读出来（-1 表示「是 DV，profile 未知」）
        if (e.doviProfile == 0 && sawDvcc) e.doviProfile = -1
    }

    /**
     * 从 CodecPrivate 里解析杜比视界的 profile。
     *
     * ## 返回值的语义
     *
     * | 返回 | 含义 |
     * |---|---|
     * | `0`  | 没有 dvcC/dvvC box，不是杜比视界 |
     * | `>0` | 是杜比视界，值为 profile（5 / 8 / 7 …） |
     * | `-1` | 找到 box 但读不出合法 profile，仍然按 DV 处理 |
     *
     * ## box 结构
     *
     * ```
     * offset  size  field
     *  +0      4    box size
     *  +4      4    type：'dvcC'（DV Config）或 'dvvC'（DV Video Config）
     *  +8      1    dv_version_major
     *  +9      1    dv_version_minor
     *  +10     1    dv_profile(7 bits) | dv_level 的最高 1 位
     *  +11     1    dv_level 剩余 5 位 | rpu/el/bl_present_flag(各 1 位)
     * ```
     *
     * 所以 `profile = byte[+10] shr 1`。
     *
     * ## 为什么用扫字节而不是严格按 EBML 走
     *
     * CodecPrivate 对 HEVC 就是 hvcC 那一坨，DV 的 box 直接拼在后面，
     * 没有额外的层级标记。按 4 字节滑窗找 `dvcC`/`dvvC` 是最稳的，
     * 也正好避开 hvcC 里那些可能碰巧相同的字节（四字节全等概率极低）。
     */
    private fun doviProfile(priv: ByteArray?): Int {
        if (priv == null || priv.size < 12) return 0

        val dv = 'd'.code.toByte()
        val vv = 'v'.code.toByte()
        val cC = 'c'.code.toByte()
        val vC = 'v'.code.toByte()
        val bigC = 'C'.code.toByte()

        for (i in 0..priv.size - 12) {
            if (priv[i] != dv || priv[i + 1] != vv) continue
            val isDvcC = priv[i + 2] == cC && priv[i + 3] == bigC
            val isDvvC = priv[i + 2] == vC && priv[i + 3] == bigC
            if (!isDvcC && !isDvvC) continue

            val profile = (priv[i + 10].toInt() and 0xFF) ushr 1
            // 合法 profile 目前见过 4/5/7/8/9，放宽到 1..20
            return if (profile in 1..20) profile else -1
        }
        return 0
    }

    /**
     * Matroska CodecID → MP4 风格的 FourCC。
     *
     * 为什么要转换：`DisplayCapabilities.canHardwareDecode` 是按
     * `avc1` / `hvc1` / `av01` 这套 FourCC 判断硬解能力的
     * （见 `DisplayCapabilities.mimeOf`）。MKV 用的是另一套命名
     * （`V_MPEGH/ISO/HEVC`），必须映射过去。
     *
     * 未知编码返回空串 —— 调用方会退回「设备有硬解器就用」的粗判。
     */
    private fun fourCcOf(codecId: String): String = when {
        codecId.contains("HEVC", ignoreCase = true) ||
            codecId.contains("H.265", ignoreCase = true) -> "hvc1"

        codecId.contains("AVC", ignoreCase = true) ||
            codecId.contains("H.264", ignoreCase = true) -> "avc1"

        codecId.contains("AV1", ignoreCase = true) -> "av01"

        codecId.contains("VP9", ignoreCase = true) -> "vp09"

        codecId.contains("VP8", ignoreCase = true) -> "vp08"

        /* 杜比视界的 MKV CodecID 形如 V_MPEGH/ISO/HEVC（不带 DV 标记），
         * DV 信息在 Colour/MasteringMetadata 里，这里按 HEVC 处理。 */
        else -> ""
    }

    /** 解析 Video 元素：宽高 + Colour（HDR）。 */
    private fun parseVideo(data: ByteArray, start: Int, end: Int): Mp4Probe.VideoInfo {
        var w = 0
        var h = 0
        var transfer = 0
        var hasMastering = false
        var hdr: Mp4Probe.HdrType = Mp4Probe.HdrType.SDR

        var pos = start
        while (pos < end - 2) {
            val el = readElementHeader(data, pos) ?: break
            when (el.id) {
                PIXEL_WIDTH -> w = readUInt(data, el.dataStart, el.size).toInt()
                PIXEL_HEIGHT -> h = readUInt(data, el.dataStart, el.size).toInt()

                COLOUR -> {
                    val r = parseColour(data, el.dataStart, minOf(el.dataStart + el.size.toInt(), end))
                    transfer = r.first
                    hasMastering = r.second
                }
            }
            if (el.size <= 0) break
            pos = el.dataStart + el.size.toInt()
        }

        /*
         * 判定 HDR 类型。
         *
         * TransferCharacteristics：
         *   16 = PQ（HDR10 / HDR10+ / 杜比视界的底层）
         *   18 = HLG
         *
         * 有 MasteringMetadata 基本就是 HDR10；
         * HDR10+ 和 DV 需要看更细的元数据，MKV 里不一定有，
         * 所以这里保守判 HDR10（不谎报 HDR10+ / DV）。
         */
        if (transfer == 16) {
            hdr = Mp4Probe.HdrType.HDR10
        } else if (transfer == 18) {
            hdr = Mp4Probe.HdrType.HLG
        } else if (hasMastering) {
            hdr = Mp4Probe.HdrType.HDR10
        }

        return Mp4Probe.VideoInfo(w, h, "", 0, hdr)
    }

    /** 解析 Colour 元素，返回 (transfer, 是否有 mastering 元数据)。 */
    private fun parseColour(data: ByteArray, start: Int, end: Int): Pair<Int, Boolean> {
        var transfer = 0
        var hasMastering = false

        var pos = start
        while (pos < end - 2) {
            val el = readElementHeader(data, pos) ?: break
            when (el.id) {
                TRANSFER_CHARACTERISTICS -> {
                    transfer = readUInt(data, el.dataStart, el.size).toInt()
                }
                MASTERING_METADATA -> hasMastering = true
            }
            if (el.size <= 0) break
            pos = el.dataStart + el.size.toInt()
        }
        return transfer to hasMastering
    }

    /**
     * 从 hvcC 里读色深。
     *
     * HEVCDecoderConfigurationRecord 的 bitDepthLumaMinus8 在偏移 21，
     * 低 3 位有效，加 8 就是实际色深。
     */
    private fun hevcBitDepth(priv: ByteArray?): Int {
        /*
         * ## hvcC 里 bitDepth 的准确偏移
         *
         * 字段布局（ISO 14496-15）：
         *
         * ```
         * off  size  field
         *  0    1    configurationVersion
         *  1    1    profile_space(2) | tier(1) | profile_idc(5)
         *  2    4    general_profile_compatibility_flags
         *  6    6    general_constraint_indicator_flags
         * 12    1    general_level_idc
         * 13    2    reserved(4) | min_spatial_segmentation_idc(12)
         * 15    1    reserved(6) | parallelismType(2)
         * 16    1    reserved(6) | chromaFormat(2)
         * 17    1    reserved(5) | bitDepthLumaMinus8(3)    ← 就是这个
         * 18    1    reserved(5) | bitDepthChromaMinus8(3)
         * 19    2    reserved(6) | avgFrameRate(16)
         * 21    1    constantFrameRate(2) | numTemporalLayers(3)
         *            | temporalIdNested(1) | lengthSizeMinusOne(2)
         * ```
         *
         * 之前读的是 **21**，那一位是 `lengthSizeMinusOne` 等标志的
         * 低 3 位。10bit 片源会算成 `7 + 8 = 15bit` —— 真机日志里
         * 那句「hvc1 15bit」就是这么来的。15 位不存在，一眼假。
         */
        if (priv == null || priv.size < 18) return 0
        return try {
            (priv[17].toInt() and 0x07) + 8
        } catch (e: Exception) {
            0
        }
    }

    // ---------------------------------------------------------- EBML 基础

    /** 一个元素的头信息。 */
    private class Header(
        /** 元素 ID（**保留**标记位，和原文件一致）。 */
        val id: Long,
        /** 数据区大小（已去掉标记位）。 */
        val size: Long,
        /** 数据区起始偏移。 */
        val dataStart: Int,
    )

    /**
     * 读一个元素的头。
     *
     * ## 为什么 ID 和 size 的处理方式不同
     *
     * EBML 规范：**ID 保留标记位**（因为它本身就是编码的一部分），
     * **size 去掉标记位**（标记位只用来表达长度）。
     *
     * 写成一样会导致所有 ID 匹配失败 —— 这是最常见的坑。
     */
    private fun readElementHeader(data: ByteArray, offset: Int): Header? {
        if (offset >= data.size) return null

        // ---- ID：保留标记位 ----
        val idLen = vintLength(data[offset].toInt() and 0xFF)
        if (idLen == 0 || offset + idLen > data.size) return null
        var id = 0L
        for (i in 0 until idLen) {
            id = (id shl 8) or (data[offset + i].toLong() and 0xFF)
        }

        // ---- size：去掉标记位 ----
        val sizePos = offset + idLen
        if (sizePos >= data.size) return null
        val sizeLen = vintLength(data[sizePos].toInt() and 0xFF)
        if (sizeLen == 0 || sizePos + sizeLen > data.size) return null

        /*
         * 先取首字节的**有效位**，再逐字节累加。
         *
         * ## 为什么不能直接 `first and vintMask(len)`（真机 bug）
         *
         * 8 字节 VINT 的首字节是 `0x01`，掩码 `0x00FFFFFFFFFFFFFF`
         * 和 `0x01` 做 AND 得 `0x01` —— **标记位没被去掉**。
         *
         * 对 8 字节 VINT，首字节只有最低位是标记，有效数据位是 **0**；
         * 掩码 `0x00FF...` 是给「高 8 位归零」用的，对这个场景无效。
         *
         * 真机症状：Segment 的 size 被算成 72057605837246001
         * （真实值 0x2BF4B4E31 ≈ 11.8GB），于是位置全乱。
         *
         * 正确算法：首字节的有效位数 = 7 - (sizeLen - 1)；
         * sizeLen=8 时为 0。
         */
        val firstByte = data[sizePos].toInt() and 0xFF
        val firstValidBits = 7 - (sizeLen - 1)
        var size = if (firstValidBits > 0) {
            (firstByte and ((1 shl firstValidBits) - 1)).toLong()
        } else {
            0L
        }
        for (i in 1 until sizeLen) {
            size = (size shl 8) or (data[sizePos + i].toLong() and 0xFF)
        }

        /*
         * 全 1 表示「未知长度」（常见于 Segment / Cluster）。
         *
         * `1L shl 56` 在 Long 里是合法的（不溢出），
         * 但 sizeLen=8 时 7*8=56，减去 1 正好是 56 位全 1。
         * 用无符号比较避免负数干扰。
         */
        if (sizeLen <= 8) {
            val bits = 7 * sizeLen
            val allOnes = if (bits >= 63) Long.MAX_VALUE else (1L shl bits) - 1
            if (size == allOnes) size = -1
        }

        return Header(id, size, sizePos + sizeLen)
    }

    /** VINT 的字节长度（看第一个字节的高位）。 */
    private fun vintLength(first: Int): Int {
        if (first == 0) return 0
        var len = 1
        var mask = 0x80
        while (len <= 8) {
            if (first and mask != 0) return len
            mask = mask shr 1
            len++
        }
        return 0
    }

    /** 按长度取标记位掩码（size 用）。 */
    private fun vintMask(len: Int): Long {
        return when (len) {
            1 -> 0x7F
            2 -> 0x3FFF
            3 -> 0x1FFFFF
            4 -> 0x0FFFFFFF
            5 -> 0x07FFFFFFFFL
            6 -> 0x03FFFFFFFFFFL
            7 -> 0x01FFFFFFFFFFFFL
            else -> 0x00FFFFFFFFFFFFFFL
        }
    }

    /** 读无符号整数（大端，1~8 字节）。 */
    private fun readUInt(data: ByteArray, offset: Int, len: Long): Long {
        if (len <= 0 || len > 8) return 0
        var v = 0L
        for (i in 0 until len.toInt()) {
            val idx = offset + i
            if (idx >= data.size) break
            v = (v shl 8) or (data[idx].toLong() and 0xFF)
        }
        return v
    }

    /** 读字符串（UTF-8）。 */
    private fun readString(data: ByteArray, offset: Int, len: Int): String {
        if (len <= 0) return ""
        val end = minOf(offset + len, data.size)
        if (end <= offset) return ""
        return try {
            String(data, offset, end - offset, Charsets.UTF_8).trimEnd('\u0000')
        } catch (ex: Exception) {
            ""
        }
    }

    /** 分块读，避免慢节点上单次大读超时。 */
    private fun readChunked(
        read: (Long, Int) -> ByteArray,
        offset: Long,
        length: Int,
    ): ByteArray {
        if (length <= CHUNK) return read(offset, length)

        val out = java.io.ByteArrayOutputStream(length)
        var done = 0
        while (done < length) {
            val want = minOf(CHUNK, length - done)
            val chunk = read(offset + done, want)
            if (chunk.isEmpty()) break
            out.write(chunk)
            done += chunk.size
            if (chunk.size < want) break
        }
        return out.toByteArray()
    }

    // ---------------------------------------------------------- 元素 ID

    private const val EBML_HEADER = 0x1A45DFA3L
    private const val SEGMENT = 0x18538067L
    private const val TRACKS = 0x1654AE6BL
    private const val TRACK_ENTRY = 0xAEL
    private const val CLUSTER = 0x1F43B675L

    private const val TRACK_TYPE = 0x83L
    private const val CODEC_ID = 0x86L
    private const val CODEC_PRIVATE = 0x63A2L
    private const val LANGUAGE = 0x22B59CL

    private const val VIDEO = 0xE0L
    private const val PIXEL_WIDTH = 0xB0L
    private const val PIXEL_HEIGHT = 0xBAL
    private const val COLOUR = 0x55B0L

    private const val AUDIO = 0xE1L
    private const val CHANNELS = 0x9FL

    private const val TRANSFER_CHARACTERISTICS = 0x55BAL
    private const val MASTERING_METADATA = 0x55D0L

    /*
     * 杜比视界：DV 信息不在 Colour 里，而在 TrackEntry 的
     * BlockAdditionMapping（0x41E4）下面。
     *
     * 真机抓包（VisionQuest S01E01，一个 4K DV P5 的 MKV）实测结构：
     *
     * ```
     * @4357 BlockAdditionMapping size=63
     * @4360   BlockAddIDName      size=26  "Dolby Vision Configuration"
     * @4389   BlockAddIDValue     size=4   "dvcC"（把 FourCC 当 uint 写）
     * @4396   BlockAddIDType      size=24  ← DV configuration record 本体
     * @4423 CodecPrivate          size=134 ← 只有 hvcC，没有 dvcC
     * ```
     *
     * 也就是说：**这个封装没把 dvcC 拼进 CodecPrivate**，
     * 而是挂在了 BlockAddIDType 上（不是标准写法，但确实是它）。
     * 只搜 CodecPrivate 永远读不到 —— 之前就是这样一直判成 SDR。
     */
    private const val BLOCK_ADDITION_MAPPING = 0x41E4L

    /** 帧间隔（纳秒）。fps = 1e9 / value。 */
    private const val DEFAULT_DURATION = 0x23E383L

    private const val BLOCK_ADD_ID_VALUE = 0x41E7L
    private const val BLOCK_ADD_ID_TYPE = 0x41EDL
}








