package app.quarkcinema

/**
 * MKV（Matroska）内嵌字幕轨探测与文本提取。
 *
 * ## 为什么需要它（而不是 MP4 那套）
 *
 * 追剧插件的 `mp4-subs.js` 处理的是**夸克转码后**的 MP4。但我们播
 * 4K/杜比视界片源时夸克**不转码**，直出原始 `.mkv` —— 真机实测头部
 * 魔数是 `1A45DFA3`（EBML），不是 `ftyp`。拿 MP4 的 box 解析去读它，
 * 必然报「没有 moov」。
 *
 * ## MKV 的字幕轨分两类
 *
 * | CodecID | 类型 | 能否提取文本 |
 * |---|---|---|
 * | `S_TEXT/UTF8` | 纯文本（SRT 风格） | ✅ |
 * | `S_TEXT/ASS` / `S_SSA` | ASS/SSA（带特效标签） | ✅ 剥标签 |
 * | `S_HDMV/PGS` / `S_VOBSUB` | **位图** | ❌ 只能由播放器渲染 |
 *
 * 所以先探测 CodecID：是位图就明确告诉用户「这条轨提取不出文字」，
 * 别让它白跑一趟 AI。
 */
object MkvSubtitleExtractor {

    /** 一条字幕轨。 */
    data class Track(
        val number: Int,
        val codecId: String,
        val language: String,
        val name: String,
    ) {
        /** 是不是能取出文字的轨。 */
        val isText: Boolean
            get() = codecId.startsWith("S_TEXT/", true) || codecId.equals("S_SSA", true)

        /** 给界面看的类型说明。 */
        val kindLabel: String
            get() = when {
                codecId.contains("PGS", true) || codecId.contains("VOBSUB", true) -> "图形字幕"
                codecId.contains("ASS", true) || codecId.equals("S_SSA", true) -> "ASS 字幕"
                isText -> "文本字幕"
                else -> codecId
            }
    }

    /** 探测结果。 */
    data class Probe(
        val ok: Boolean,
        val tracks: List<Track> = emptyList(),
        val error: String = "",
    ) {
        val textTracks: List<Track> get() = tracks.filter { it.isText }
    }

    /**
     * 区间读取器（同 MP4 那套：网盘走 Range）。
     */
    fun interface Reader {
        suspend fun read(start: Long, endInclusive: Long): ByteArray
    }

    /* ------------------------------------------------------------ EBML 基础 */

    /** 读一个 EBML 元素 ID（含长度标记位，1~4 字节）。 */
    private fun readElementId(buf: ByteArray, at: Int): Pair<Long, Int>? {
        if (at >= buf.size) return null
        val first = buf[at].toInt() and 0xFF
        if (first == 0) return null
        val len = when {
            first and 0x80 != 0 -> 1
            first and 0x40 != 0 -> 2
            first and 0x20 != 0 -> 3
            first and 0x10 != 0 -> 4
            else -> return null
        }
        if (at + len > buf.size) return null
        var id = 0L
        for (i in 0 until len) id = (id shl 8) or (buf[at + i].toLong() and 0xFF)
        return id to len
    }

    /** 读一个 EBML 变长整数（长度字段）：返回值 + 字节数。 */
    private fun readVint(buf: ByteArray, at: Int): Pair<Long, Int>? {
        if (at >= buf.size) return null
        val first = buf[at].toInt() and 0xFF
        if (first == 0) return null
        var mask = 0x80
        var len = 1
        while (len <= 8 && (first and mask) == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 8 || at + len > buf.size) return null
        var value = (first and (mask - 1)).toLong()
        for (i in 1 until len) {
            value = (value shl 8) or (buf[at + i].toLong() and 0xFF)
        }
        /* 全 1 表示「未知长度」 */
        val allOnes = ((1L shl (7 * len)) - 1)
        if (value == allOnes) return -1L to len
        return value to len
    }

    /* 常用元素 ID */
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_TRACK_NUMBER = 0xD7L
    private const val ID_CODEC_ID = 0x86L
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_NAME = 0x536EL

    /**
     * 探测文件里的字幕轨。
     *
     * 只读头部（Tracks 元素通常在文件很前面），不碰媒体数据。
     */
    suspend fun probe(reader: Reader, headBytes: Int = 8 * 1024 * 1024): Probe {
        val head = runCatching { reader.read(0, headBytes.toLong() - 1) }.getOrElse {
            return Probe(ok = false, error = "读取文件头失败：${it.message ?: "网络错误"}")
        }
        if (head.size < 4) return Probe(ok = false, error = "文件太小，读不到 EBML 头")
        val magic = ((head[0].toLong() and 0xFF) shl 24) or
            ((head[1].toLong() and 0xFF) shl 16) or
            ((head[2].toLong() and 0xFF) shl 8) or
            (head[3].toLong() and 0xFF)
        if (magic != 0x1A45DFA3L) {
            return Probe(ok = false, error = "不是 MKV（EBML 头魔数=0x%08X）".format(magic))
        }

        val tracks = mutableListOf<Track>()
        findTracks(head, 0, head.size, tracks)
        if (tracks.isEmpty()) {
            return Probe(ok = false, error = "这个 MKV 里没有 Tracks 元素（读到的头部不够）")
        }
        return Probe(ok = true, tracks = tracks)
    }

    /** 在给定范围内找 Tracks 元素并解析里面的 TrackEntry。 */
    private fun findTracks(buf: ByteArray, from: Int, to: Int, out: MutableList<Track>) {
        var at = from
        while (at < to) {
            val idPair = readElementId(buf, at) ?: return
            val (id, idLen) = idPair
            val sizePair = readVint(buf, at + idLen) ?: return
            val (size, sizeLen) = sizePair
            val bodyAt = at + idLen + sizeLen
            if (size < 0) {
                /* 未知长度元素（Segment 常见）：进去继续找 */
                if (id == ID_SEGMENT) findTracks(buf, bodyAt, to, out)
                at = bodyAt
                continue
            }
            val bodyEnd = (bodyAt + size).coerceAtMost(to.toLong()).toInt()
            when (id) {
                ID_SEGMENT -> findTracks(buf, bodyAt, bodyEnd, out)
                ID_TRACKS -> parseTracks(buf, bodyAt, bodyEnd, out)
                ID_TRACK_ENTRY -> out.add(parseTrackEntry(buf, bodyAt, bodyEnd))
            }
            if (bodyEnd <= at) return
            at = bodyEnd
        }
    }

    /** Tracks 里一串 TrackEntry。 */
    private fun parseTracks(buf: ByteArray, from: Int, to: Int, out: MutableList<Track>) {
        var at = from
        while (at < to) {
            val (id, idLen) = readElementId(buf, at) ?: return
            val (size, sizeLen) = readVint(buf, at + idLen) ?: return
            val bodyAt = at + idLen + sizeLen
            val bodyEnd = if (size < 0) to else (bodyAt + size).coerceAtMost(to.toLong()).toInt()
            if (id == ID_TRACK_ENTRY) out.add(parseTrackEntry(buf, bodyAt, bodyEnd))
            if (bodyEnd <= at) return
            at = bodyEnd
        }
    }

    /** 单个 TrackEntry：只要有 CodecID 的（= 字幕/音视频轨，视觉轨另判）。 */
    private fun parseTrackEntry(buf: ByteArray, from: Int, to: Int): Track {
        var number = 0
        var codec = ""
        var lang = ""
        var name = ""
        var at = from
        while (at < to) {
            val (id, idLen) = readElementId(buf, at) ?: break
            val (size, sizeLen) = readVint(buf, at + idLen) ?: break
            val bodyAt = at + idLen + sizeLen
            val bodyEnd = if (size < 0) to else (bodyAt + size).coerceAtMost(to.toLong()).toInt()
            if (bodyEnd < bodyAt) break
            when (id) {
                ID_TRACK_NUMBER -> number = readUInt(buf, bodyAt, bodyEnd)
                ID_CODEC_ID -> codec = String(buf, bodyAt, bodyEnd - bodyAt, Charsets.UTF_8).trimEnd('\u0000')
                ID_LANGUAGE -> lang = String(buf, bodyAt, bodyEnd - bodyAt, Charsets.UTF_8).trimEnd('\u0000')
                ID_NAME -> name = String(buf, bodyAt, bodyEnd - bodyAt, Charsets.UTF_8).trimEnd('\u0000')
            }
            if (bodyEnd <= at) break
            at = bodyEnd
        }
        return Track(number = number, codecId = codec, language = lang, name = name)
    }

    private fun readUInt(buf: ByteArray, from: Int, to: Int): Int {
        var v = 0
        for (i in from until to) {
            if (i >= buf.size) break
            v = (v shl 8) or (buf[i].toInt() and 0xFF)
        }
        return v
    }
}
