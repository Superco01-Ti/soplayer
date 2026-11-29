package app.quarkcinema

/**
 * MP4 容器 box 解析（移植自 DSH 追剧插件的 `mp4-subs.js`）。
 *
 * ## 为什么需要它
 *
 * 夸克把 MKV 转码成 MP4 给客户端时，**内嵌字幕没丢** —— 实测一部 DV 剧集
 * 里有 5 条轨（英文、英文 SDH、繁中、港中、简体）。VLC 能渲染它们，
 * 但**没有导出文本的接口**，所以 AI 优化用不上。
 *
 * 自己解析 MP4 就能拿到每条字幕的字节：
 *
 * ```
 * moov › trak(字幕) › mdia › minf › stbl
 *   stsz  每条样本多少字节
 *   stts  每条样本多长（时间）
 *   stsc  样本与 chunk 的对应关系
 *   stco  每个 chunk 在文件里的偏移
 * ```
 *
 * 有了这些就能算出每条字幕的 (偏移, 长度)，只去 CDN 取那几十字节 ——
 * 上千条加起来通常几十 KB，比下载整个文件省太多。
 */
object Mp4Box {

    /**
     * 一个 box：类型、自身起点、头部长度、正文起点、结束位置。
     *
     * 位置都是**相对本次读取缓冲区的偏移**；跨多次 Range 读时，
     * 调用方自己加基准（见 [Mp4SubtitleExtractor]）。
     */
    data class Box(
        val type: String,
        val off: Int,
        val size: Int,
        /** 正文起点（off + 头部长度） */
        val body: Int,
        val end: Int,
    )

    /** 需要展开的容器 box。 */
    private val CONTAINER = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf")

    /**
     * 递归读出一段缓冲区里的所有 box。
     *
     * 遇到未知的 box 就跳过（不递归），这样解析器不会被新标准搞崩。
     */
    fun readBoxes(buf: ByteArray, start: Int = 0, end: Int = buf.size): List<Box> {
        val out = mutableListOf<Box>()
        readInto(buf, start, end, out)
        return out
    }

    private fun readInto(buf: ByteArray, start: Int, end: Int, out: MutableList<Box>) {
        var offset = start
        while (offset + 8 <= end) {
            var size = readUInt32(buf, offset).toLong()
            val type = String(buf, offset + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                /* 大 box：size 之后跟 64 位真实长度 */
                if (offset + 16 > end) break
                size = readUInt64(buf, offset + 8)
                header = 16
            } else if (size == 0L) {
                /* size=0 表示「一直到文件尾」—— 在分段读取里只能取到本段末 */
                size = (end - offset).toLong()
            }
            /* 越界的声明直接停：比继续读垃圾数据安全 */
            if (size < header) break
            /*
             * box 超出本段缓冲区 = 被截断（moov 常见）。
             *
             * 此时**仍要把 box 加进去**，只是 end 夹到段末 ——
             * 调用方靠 `size > buf.size` 判断「还得再取一大段」。
             * 早先这里直接 break，结果 moov 根本不在结果里，
             * 上层永远等不到重取的机会。
             */
            val truncated = offset + size > end
            val clamped = if (truncated) end else (offset + size).toInt()
            val node = Box(
                type = type,
                off = offset,
                size = (size.coerceAtMost(Int.MAX_VALUE.toLong())).toInt(),
                body = offset + header,
                end = clamped,
            )
            out.add(node)
            if (truncated) break
            if (type in CONTAINER) {
                readInto(buf, node.body, minOf(node.end, end), out)
            }
            offset += (clamped - offset).coerceAtLeast(1)
        }
    }

    /** 在父 box 范围内找指定类型的直接或间接子 box。 */
    fun childOf(boxes: List<Box>, parent: Box, type: String): Box? =
        boxes.firstOrNull { it.type == type && it.off > parent.off && it.end <= parent.end }

    /** stsz：每条样本的字节数。 */
    fun parseStsz(buf: ByteArray, box: Box): IntArray {
        val constant = readUInt32(buf, box.body + 4)
        val count = readUInt32(buf, box.body + 8)
        if (count <= 0) return IntArray(0)
        val sizes = IntArray(count)
        if (constant != 0) {
            java.util.Arrays.fill(sizes, constant)
            return sizes
        }
        for (i in 0 until count) {
            sizes[i] = readUInt32(buf, box.body + 12 + i * 4)
        }
        return sizes
    }

    /** stts：每条样本的时长（timescale 单位）。 */
    fun parseStts(buf: ByteArray, box: Box): IntArray {
        val count = readUInt32(buf, box.body + 4)
        val deltas = ArrayList<Int>(count)
        for (i in 0 until count) {
            val at = box.body + 8 + i * 8
            val repeat = readUInt32(buf, at)
            val delta = readUInt32(buf, at + 4)
            repeat(deltas, repeat, delta)
        }
        return deltas.toIntArray()
    }

    private fun repeat(target: MutableList<Int>, times: Int, value: Int) {
        for (r in 0 until times) target.add(value)
    }

    /** stco / co64：每个 chunk 在文件里的偏移（可能是大文件，用 Long）。 */
    fun parseChunks(buf: ByteArray, boxes: List<Box>, trak: Box): LongArray {
        val co64 = childOf(boxes, trak, "co64")
        if (co64 != null) {
            val count = readUInt32(buf, co64.body + 4)
            return LongArray(count) { readUInt64(buf, co64.body + 8 + it * 8) }
        }
        val stco = childOf(boxes, trak, "stco") ?: return LongArray(0)
        val count = readUInt32(buf, stco.body + 4)
        return LongArray(count) { readUInt32(buf, stco.body + 8 + it * 4).toLong() }
    }

    /** stsc：样本如何分布到 chunk。 */
    fun parseStsc(buf: ByteArray, box: Box): List<StscEntry> {
        val count = readUInt32(buf, box.body + 4)
        return (0 until count).map { i ->
            val at = box.body + 8 + i * 12
            StscEntry(
                firstChunk = readUInt32(buf, at),
                samplesPerChunk = readUInt32(buf, at + 4),
            )
        }
    }

    data class StscEntry(val firstChunk: Int, val samplesPerChunk: Int)

    /** 媒体时间刻度（mdhd）。 */
    fun parseTimescale(buf: ByteArray, boxes: List<Box>, trak: Box): Int {
        val mdhd = childOf(boxes, trak, "mdhd") ?: return 1000
        val version = buf[mdhd.body].toInt() and 0xFF
        /*
         * version 0: creation(4) mtime(4) timescale(4) duration(4)
         * version 1: creation(8) mtime(8) timescale(4) duration(8)
         */
        return if (version == 1) readUInt32(buf, mdhd.body + 20) else readUInt32(buf, mdhd.body + 12)
    }

    /* ---------------------------------------------------------------- 样本规划 */

    /** 一条样本在文件里的位置与时间。 */
    data class Sample(val offset: Long, val size: Int, val startTick: Long, val endTick: Long)

    /** 一段要取的字节区间（闭区间）。 */
    data class Range(val start: Long, val end: Long)

    /**
     * 把样本按偏移合并成尽量少的区间。
     *
     * 相邻字幕在文件里往往挨得很近，合并后一次请求就能取回一片 ——
     * 否则上千条字幕就是上千次 Range 请求。
     */
    fun planRanges(samples: List<Sample>, mergeGap: Long = 64 * 1024, maxSpan: Long = 4L * 1024 * 1024): List<Range> {
        if (samples.isEmpty()) return emptyList()
        val sorted = samples.sortedBy { it.offset }
        val out = mutableListOf<Range>()
        var start = sorted[0].offset
        var end = sorted[0].offset + sorted[0].size
        for (i in 1 until sorted.size) {
            val s = sorted[i]
            val gap = s.offset - end
            val span = s.offset + s.size - start
            if (gap <= mergeGap && span <= maxSpan) {
                end = maxOf(end, s.offset + s.size)
            } else {
                out.add(Range(start, end - 1))
                start = s.offset
                end = s.offset + s.size
            }
        }
        out.add(Range(start, end - 1))
        return out
    }

    /** tick → VTT 时间戳（`HH:MM:SS.mmm`）。 */
    fun toTime(tick: Long, timescale: Int): String {
        val totalMs = if (timescale > 0) Math.round(tick * 1000.0 / timescale) else tick
        val hour = totalMs / 3_600_000
        val minute = (totalMs % 3_600_000) / 60_000
        val second = (totalMs % 60_000) / 1000
        val milli = totalMs % 1000
        return String.format("%02d:%02d:%02d.%03d", hour, minute, second, milli)
    }

    /* ---------------------------------------------------------------- 字节读取 */

    fun readUInt32(buf: ByteArray, at: Int): Int {
        if (at + 4 > buf.size) return 0
        return ((buf[at].toInt() and 0xFF) shl 24) or
            ((buf[at + 1].toInt() and 0xFF) shl 16) or
            ((buf[at + 2].toInt() and 0xFF) shl 8) or
            (buf[at + 3].toInt() and 0xFF)
    }

    fun readUInt64(buf: ByteArray, at: Int): Long {
        if (at + 8 > buf.size) return 0
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (buf[at + i].toLong() and 0xFF)
        }
        return v
    }
}
