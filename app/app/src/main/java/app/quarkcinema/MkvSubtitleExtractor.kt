package app.quarkcinema

import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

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

    /* ------------------------------------------------------------ 文本提取 */

    /** 提取结果。 */
    data class Outcome(
        val ok: Boolean,
        val vtt: String = "",
        val track: Track? = null,
        val cueCount: Int = 0,
        val error: String = "",
    )

    /**
     * 从 MKV 里抽出某条**文本**字幕轨，转成 VTT。
     *
     * ## 为什么要靠 Cues 跳读
     *
     * 6GB 的 4K 片源不可能整份读下来（流量和时间都不允许）。
     * MKV 的 Cues 表给出每个 Cluster（一段 1~5 秒的数据块）在文件里的位置，
     * 逐个跳过去只读那几 MB，就能把整集的字幕捞全 —— 字幕本身总共才几十 KB。
     *
     * Cues 表通常在文件**末尾**，所以先读尾部找它。
     *
     * @param wantTrackNumber 目标轨号（[Track.number]）；0 = 自动挑第一条文本轨
     */
    suspend fun extract(
        reader: Reader,
        wantTrackNumber: Int = 0,
        headBytes: Int = 8 * 1024 * 1024,
        tailBytes: Int = 8 * 1024 * 1024,
        fileSizeHint: Long = 0,
        /** 阶段回调：界面据此实时显示「现在在干什么」 */
        onStage: ((String) -> Unit)? = null,
    ): Outcome {
        onStage?.invoke("读取文件索引…")
        /* ---- 1. 头部：EBML 头 + Tracks + Segment 起点 ---- */
        val head = runCatching { reader.read(0, headBytes.toLong() - 1) }.getOrElse {
            return Outcome(ok = false, error = "读取文件头失败：${it.message ?: "网络错误"}")
        }
        val segment = findSegment(head) ?: return Outcome(ok = false, error = "找不到 MKV 的 Segment")
        val tracks = mutableListOf<Track>()
        findTracks(head, segment.bodyStart, head.size, tracks)
        if (tracks.isEmpty()) {
            return Outcome(ok = false, error = "读不到 Tracks（文件头可能太大）")
        }
        val textTracks = tracks.filter { it.isText }
        if (textTracks.isEmpty()) {
            val kinds = tracks.joinToString("、") { "${it.language.ifBlank { "?" }}(${it.kindLabel})" }
            return Outcome(
                ok = false,
                error = "字幕轨都是图形字幕（$kinds），提取不出文字",
            )
        }
        val target = textTracks.firstOrNull { it.number == wantTrackNumber } ?: textTracks.first()
        onStage?.invoke("定位字幕轨 " + target.language.ifBlank { "?" } + " …")

        /* ---- 2. Cues：给出各 Cluster 的位置，可能还带 Block 的相对偏移 ---- */
        val cueIndexes = readCues(reader, segment, tailBytes, fileSizeHint, head)
        if (cueIndexes.isEmpty()) {
            return Outcome(
                ok = false,
                track = target,
                error = "这个 MKV 没有 Cues 索引，无法定位字幕块",
            )
        }
        /*
         * 有 CueRelativePosition 的索引指向**具体的 Block**，只读那一小段就够 ——
         * 这是唯一能把「为了字幕读完整部片」变成「只读几十 KB」的机会。
         * 没有就退回整段读（Cues 只索引视频关键帧时是常态）。
         */
        val precise = cueIndexes.filter { it.track == target.number && it.relPos >= 0 }
        android.util.Log.i(
            "MkvSubtitle",
            "Cues 索引 " + cueIndexes.size + " 条，字幕轨 " + target.number +
                " 精确索引 " + precise.size + " 条 -> " +
                (if (precise.isNotEmpty()) "精准读" else "整段读"),
        )
        if (precise.isNotEmpty()) {
            return extractByRelativePositions(reader, segment, precise, target)
        }

        val clusterPositions = cueIndexes.map { segment.bodyStart + it.clusterPos }

        /* ---- 3. 并发捞各 Cluster 里这条轨的字幕 Block ---- */
        /*
         * ## 为什么必须并发
         *
         * 一个 6GB 的剧集有几千个 Cluster，串行读就是几千次往返回叠加。
         * 真机实测（Master 反馈）：4879 个块一个一个跑，肉眼可见地慢。
         *
         * 并发 6 路：既能把往返重叠掉，又不至于把 CDN 打出限流。
         * 配合 Service 层复用 OkHttpClient（连接池），这才是真正的加速来源。
         */
        val lines = java.util.Collections.synchronizedList(
            mutableListOf<Triple<Long, Long, String>>(),
        )
        val sorted = clusterPositions.sorted()
        val finished = java.util.concurrent.atomic.AtomicInteger(0)
        val gate = Semaphore(6)
        kotlinx.coroutines.coroutineScope {
            /*
             * 先把相邻 Cluster 合并成「一段读取」，再并发去取。
             *
             * ## 为什么要合并
             *
             * 4K 片源的 Cluster 密到每 0.5 秒一个，一集近 5000 个 ——
             * 一个 Cluster 一次 Range，就是近 5000 次请求。合并成
             * 每段约 MERGE_BYTES 之后，请求数降到几百次，
             * 总传输量不变（本来也是整段读），但往返开销大降。
             *
             * collectCues 已经支持一段里有多个连续 Cluster。
             */
            val batches = groupRanges(sorted, MERGE_BYTES, fileSizeHint)
            batches.forEachIndexed { i, batch ->
                launch(kotlinx.coroutines.Dispatchers.IO) {
                    gate.withPermit {
                        val from = batch.first
                        val to = minOf(batch.second, from + MAX_SPAN - 1)
                        val block = runCatching { reader.read(from, to) }.getOrNull()
                        if (block != null) {
                            collectCues(block, target.number) { startMs, endMs, text ->
                                lines.add(Triple(startMs, endMs, text))
                            }
                        }
                        val n = finished.incrementAndGet()
                        if (n % 20 == 0 || n == batches.size) {
                            onStage?.invoke("提取数据段 " + n + "/" + batches.size)
                        }
                    }
                }
            }
        }
        android.util.Log.i(
            "MkvSubtitle",
            "整段读完成：读 " + sorted.size + " 个位置，取到 " + lines.size + " 条字幕",
        )
        if (lines.isEmpty()) {
            /*
             * 空结果要说清楚为什么，别只留一句「没读到」。
             *
             * 常见原因：这条「字幕轨」其实是图形字幕（PGS）被误判成文本、
             * 或 Block 的轨号与 Tracks 里声明的不一致、或字幕数据被
             * ContentEncoding 压缩过。把已知信息都带上，用户一看就知道往哪查。
             */
            val sample = sorted.take(3).joinToString(",") { it.toString() }
            return Outcome(
                ok = false,
                track = target,
                error = "没读到这条轨的字幕内容（轨号=${target.number}，" +
                    "编码=${target.codecId}，扫了 ${sorted.size} 个块，" +
                    "前几个位置=$sample）",
            )
        }
        onStage?.invoke("提取完成，共 " + lines.size + " 条")

        /* ---- 4. 拼 VTT（时间轴按顺序排）---- */
        val sb = StringBuilder("WEBVTT\n\n")
        lines.sortedBy { it.first }.forEach { (start, end, text) ->
            sb.append(msToVtt(start)).append(" --> ").append(msToVtt(end))
                .append('\n').append(text).append("\n\n")
        }
        return Outcome(ok = true, vtt = sb.toString(), track = target, cueCount = lines.size)
    }

    /** 合并读取的目标段大小。 */
    private const val MERGE_BYTES = 4L * 1024 * 1024L

    /** 单次读取上限（防止一段过大把内存顶爆）。 */
    private const val MAX_SPAN = 12L * 1024 * 1024L

    /**
     * 把连续的 Cluster 位置合并成若干 (from, toInclusive) 段。
     *
     * 目标：每段接近 [MERGE_BYTES]，但不超过 [MAX_SPAN]。
     * 返回的是闭区间终点，直接喂给 Reader。
     */
    private fun groupRanges(sorted: List<Long>, targetBytes: Long, fileSize: Long = 0): List<Pair<Long, Long>> {
        if (sorted.isEmpty()) return emptyList()
        val out = mutableListOf<Pair<Long, Long>>()
        var start = sorted[0]
        var lastEnd = start
        for (i in 1 until sorted.size) {
            val pos = sorted[i]
            /* 下一段起点就是下一个 Cluster；段长按「到该 Cluster 之前」算 */
            if (pos - start >= targetBytes) {
                out.add(start to (pos - 1))
                start = pos
            }
            lastEnd = pos
        }
        /* 最后一段：Cues 可能不含最后一个 Cluster，往后多读一点，但不越过文件尾 */
        val tailEnd = if (fileSize > 0) {
            (fileSize - 1).coerceAtLeast(lastEnd)
        } else {
            lastEnd + MAX_SPAN - 1
        }
        out.add(start to tailEnd)
        return out
    }

    /**
     * 按 `CueRelativePosition` 精准取字幕 —— 只读每条字幕所在的几十字节。
     *
     * 这是最快的路径：不用把 Cluster 整段拖下来。范围给了一定的前后余量，
     * 因为 Block 的确切起点依赖于 Cluster 头的长度，读宽一点再让
     * [collectCues] 自己扫，比算死一个偏移稳。
     */
    private suspend fun extractByRelativePositions(
        reader: Reader,
        segment: Segment,
        indexes: List<CueIndex>,
        target: Track,
    ): Outcome {
        val lines = java.util.Collections.synchronizedList(
            mutableListOf<Triple<Long, Long, String>>(),
        )
        val gate = kotlinx.coroutines.sync.Semaphore(8)
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        kotlinx.coroutines.coroutineScope {
            indexes.forEach { idx ->
                launch(kotlinx.coroutines.Dispatchers.IO) {
                    gate.withPermit {
                            val clusterAt = segment.bodyStart + idx.clusterPos
                        /*
                         * **必须从 Cluster 起点开始读。**
                         *
                         * 早先图省事，从 `clusterAt + relPos - 64` 开始读 ——
                         * 结果拿到的是一段没有 Cluster 头的碎片，而
                         * collectCues 是按「Cluster 元素 → 进 body → 找 Block」
                         * 解析的，于是一条都认不出来。
                         *
                         * 真机表现：日志显示「精确索引 716 条 -> 精准读」，
                         * 但提取结果只有 2 条字幕。
                         *
                         * 正确做法：从 Cluster 起点读到 relPos 之后一点，
                         * 让 collectCues 正常走它那套遍历。
                         */
                        val from = clusterAt
                        val to = clusterAt + idx.relPos + 4096
                        val buf = runCatching { reader.read(from, to) }.getOrNull()
                        if (buf != null) {
                            collectCues(buf, target.number) { s0, e0, t0 ->
                                lines.add(Triple(s0, e0, t0))
                            }
                        }
                        done.incrementAndGet()
                    }
                }
            }
        }
        android.util.Log.i(
            "MkvSubtitle",
            "精准读完成：索引 " + indexes.size + " 个，取到 " + lines.size + " 条字幕",
        )
        if (lines.isEmpty()) {
            return Outcome(ok = false, track = target, error = "精准索引读不到字幕内容")
        }
        val sb = StringBuilder("WEBVTT\n\n")
        lines.sortedBy { it.first }.forEach { (s0, e0, t0) ->
            sb.append(msToVtt(s0)).append(" --> ").append(msToVtt(e0)).append('\n').append(t0).append("\n\n")
        }
        return Outcome(ok = true, vtt = sb.toString(), track = target, cueCount = lines.size)
    }

    /** Segment 元素：body 起点（CueClusterPosition 就是相对它的偏移）。 */
    private data class Segment(val bodyStart: Int)

    private fun findSegment(buf: ByteArray): Segment? {
        var at = 0
        while (at < buf.size) {
            val (id, idLen) = readElementId(buf, at) ?: return null
            val (size, sizeLen) = readVint(buf, at + idLen) ?: return null
            val bodyAt = at + idLen + sizeLen
            if (id == ID_SEGMENT) return Segment(bodyStart = bodyAt)
            if (size < 0) {
                at = bodyAt
                continue
            }
            at = (bodyAt + size).coerceAtMost(buf.size.toLong()).toInt()
            if (at <= 0) return null
        }
        return null
    }

    /**
     * 找 Cues，返回各 Cluster 的绝对文件偏移。
     *
     * ## 为什么必须先走 SeekHead
     *
     * 最初的实现是「读文件尾部 8MB 找 Cues」，结果真机报「没有 Cues 索引」。
     * 原因是 EBML 是**嵌套**结构：从尾部任意偏移开始遍历，读到的其实是
     * 某个 Cluster 的内部数据，根本不是顶层元素 —— 永远碰不到 Cues。
     *
     * 正确路径是 Segment 开头的 SeekHead：它明确写着 Cues 相对 Segment
     * 起点的偏移（SeekPosition）。头部 8MB 一定覆盖得到。
     */
    private suspend fun readCues(
        reader: Reader,
        segment: Segment,
        tailBytes: Int,
        fileSizeHint: Long,
        head: ByteArray,
    ): List<CueIndex> {
        /* ---- 路线 1：SeekHead（正路） ---- */
        val cuesRel = findCuesViaSeekHead(head, segment.bodyStart)
        if (cuesRel != null) {
            val at = segment.bodyStart + cuesRel
            val buf = runCatching { reader.read(at.toLong(), at + 4L * 1024 * 1024) }.getOrElse { ByteArray(0) }
            if (buf.isNotEmpty()) {
                val found = mutableListOf<CueIndex>()
                parseWholeElement(buf, ID_CUES) { body, end -> found.addAll(parseCues(buf, body, end)) }
                if (found.isNotEmpty()) return found
            }
        }

        /* ---- 路线 2：尾部兜底（只在能对齐到顶层元素时有效） ---- */
        if (fileSizeHint <= 0) return emptyList()
        val tailFrom = (fileSizeHint - tailBytes).coerceAtLeast(0)
        val tail = runCatching { reader.read(tailFrom, fileSizeHint - 1) }.getOrElse { return emptyList() }
        val tailFound = mutableListOf<CueIndex>()
        parseWholeElement(tail, ID_CUES) { body, end -> tailFound.addAll(parseCues(tail, body, end)) }
        return tailFound
    }

    /** 在缓冲区里逐个顶层元素找指定 ID，命中就回调它的 (bodyStart, bodyEnd)。 */
    private inline fun parseWholeElement(
        buf: ByteArray,
        wantId: Long,
        onFound: (bodyStart: Int, bodyEnd: Int) -> Unit,
    ) {
        var at = 0
        while (at < buf.size) {
            val (id, idLen) = readElementId(buf, at) ?: return
            val (len, lenLen) = readVint(buf, at + idLen) ?: return
            val bodyAt = at + idLen + lenLen
            val bodyEnd = if (len < 0) buf.size else (bodyAt + len).coerceAtMost(buf.size.toLong()).toInt()
            if (id == wantId) onFound(bodyAt, bodyEnd)
            if (bodyEnd <= at) return
            at = bodyEnd
        }
    }

    /**
     * 在 SeekHead 里找 Cues 的相对位置。
     *
     * 结构：SeekHead › Seek(0x4DBB) › { SeekID(0x53AB), SeekPosition(0x53AC) }
     */
    private fun findCuesViaSeekHead(buf: ByteArray, from: Int): Long? {
        var result: Long? = null
        var at = from
        while (at < buf.size) {
            val (id, idLen) = readElementId(buf, at) ?: return result
            val (len, lenLen) = readVint(buf, at + idLen) ?: return result
            val bodyAt = at + idLen + lenLen
            val bodyEnd = if (len < 0) return result else (bodyAt + len).coerceAtMost(buf.size.toLong()).toInt()
            if (id == ID_SEEK_HEAD) {
                /* 遍历里面的 Seek 条目 */
                var inner = bodyAt
                while (inner < bodyEnd) {
                    val (sid, sidLen) = readElementId(buf, inner) ?: break
                    val (slen, slenLen) = readVint(buf, inner + sidLen) ?: break
                    val sBodyAt = inner + sidLen + slenLen
                    val sBodyEnd = if (slen < 0) bodyEnd else (sBodyAt + slen).coerceAtMost(bodyEnd.toLong()).toInt()
                    if (sid == ID_SEEK) {
                        var seekId: Long = -1
                        var seekPos: Long = -1
                        var deep = sBodyAt
                        while (deep < sBodyEnd) {
                            val (did, didLen) = readElementId(buf, deep) ?: break
                            val (dlen, dlenLen) = readVint(buf, deep + didLen) ?: break
                            val dBodyAt = deep + didLen + dlenLen
                            val dBodyEnd = if (dlen < 0) sBodyEnd else (dBodyAt + dlen).coerceAtMost(sBodyEnd.toLong()).toInt()
                            when (did) {
                                ID_SEEK_ID -> {
                                    var v = 0L
                                    for (k in dBodyAt until dBodyEnd) {
                                        if (k >= buf.size) break
                                        v = (v shl 8) or (buf[k].toLong() and 0xFF)
                                    }
                                    seekId = v
                                }
                                ID_SEEK_POSITION -> seekPos = readUnsigned(buf, dBodyAt, dBodyEnd)
                            }
                            if (dBodyEnd <= deep) break
                            deep = dBodyEnd
                        }
                        if (seekId == ID_CUES && seekPos >= 0) result = seekPos
                    }
                    if (sBodyEnd <= inner) break
                    inner = sBodyEnd
                }
                if (result != null) return result
            }
            if (bodyEnd <= at) return result
            at = bodyEnd
        }
        return result
    }

    private const val ID_CUES = 0x1C53BB6BL
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_CUE_POINT = 0xBBL
    private const val ID_CUE_TRACK_POSITIONS = 0xB7L
    private const val ID_CUE_CLUSTER_POSITION = 0xF1L
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_TIMECODE = 0xE7L
    private const val ID_SIMPLE_BLOCK = 0xA3L
    private const val ID_BLOCK_GROUP = 0xA0L
    private const val ID_BLOCK = 0xA1L

    /**
     * Cues 里的一条索引点。
     *
     * @param track CueTrack（轨号）；0 = 没写
     * @param clusterPos CueClusterPosition（相对 Segment body）
     * @param relPos CueRelativePosition —— **Block 在 Cluster 内的偏移**。
     *        有它就能只读那几十字节，不用把整个 Cluster 拖下来。
     */
    private data class CueIndex(
        val track: Int,
        val clusterPos: Long,
        val relPos: Long,
    )

    /** Cues → 索引点列表。 */
    private fun parseCues(buf: ByteArray, from: Int, to: Int): List<CueIndex> {
        val out = mutableListOf<CueIndex>()
        var at = from
        while (at < to) {
            val (id, idLen) = readElementId(buf, at) ?: return out
            val (len, lenLen) = readVint(buf, at + idLen) ?: return out
            val bodyAt = at + idLen + lenLen
            val bodyEnd = if (len < 0) to else (bodyAt + len).coerceAtMost(to.toLong()).toInt()
            if (id == ID_CUE_POINT) {
                var inner = bodyAt
                while (inner < bodyEnd) {
                    val (iid, iidLen) = readElementId(buf, inner) ?: break
                    val (ilen, ilenLen) = readVint(buf, inner + iidLen) ?: break
                    val ibodyAt = inner + iidLen + ilenLen
                    val ibodyEnd = if (ilen < 0) bodyEnd else (ibodyAt + ilen).coerceAtMost(bodyEnd.toLong()).toInt()
                    if (iid == ID_CUE_TRACK_POSITIONS) {
                        var track = 0
                        var clusterPos = -1L
                        var relPos = -1L
                        var deep = ibodyAt
                        while (deep < ibodyEnd) {
                            val (did, didLen) = readElementId(buf, deep) ?: break
                            val (dlen, dlenLen) = readVint(buf, deep + didLen) ?: break
                            val dbodyAt = deep + didLen + dlenLen
                            val dbodyEnd = if (dlen < 0) ibodyEnd else (dbodyAt + dlen).coerceAtMost(ibodyEnd.toLong()).toInt()
                            when (did) {
                                ID_CUE_CLUSTER_POSITION -> clusterPos = readUnsigned(buf, dbodyAt, dbodyEnd)
                                ID_CUE_TRACK -> track = readUnsigned(buf, dbodyAt, dbodyEnd).toInt()
                                ID_CUE_RELATIVE_POSITION -> relPos = readUnsigned(buf, dbodyAt, dbodyEnd)
                            }
                            if (dbodyEnd <= deep) break
                            deep = dbodyEnd
                        }
                        if (clusterPos >= 0) out.add(CueIndex(track, clusterPos, relPos))
                    }
                    if (ibodyEnd <= inner) break
                    inner = ibodyEnd
                }
            }
            if (bodyEnd <= at) return out
            at = bodyEnd
        }
        return out
    }

    private const val ID_CUE_TRACK = 0xF7L
    private const val ID_CUE_RELATIVE_POSITION = 0xF0L

    /**
     * 从一个 Cluster 的字节里捞出目标轨的字幕。
     *
     * Block 的时间 = Cluster 的 Timecode + Block 自带的相对 timecode（毫秒）。
     */
    internal fun collectCues(
        buf: ByteArray,
        trackNumber: Int,
        /** 顺手记录这次扫到的所有轨号 —— 提取为空时用来诊断 */
        seenTracks: MutableSet<Int>? = null,
        onCue: (startMs: Long, endMs: Long, text: String) -> Unit,
    ) {
        var clusterTime = 0L
        /*
         * ## 一个块里可能有**多个**连续 Cluster
         *
         * 传进来的块从 Cluster 元素起点开始。如果循环把 `at` 直接跳到
         * Cluster 末尾，里面的 Timecode 和 Block 一个都遍历不到 ——
         * 真机就是这么报「没读到这条轨的字幕内容」的。
         *
         * 所以遇到 ID_CLUSTER 时**进入它的 body** 继续遍历，而不是跳过。
         * 这样既处理单 Cluster，也处理合并读取后的多个连续 Cluster。
         */
        var at = 0
        while (at < buf.size) {
            val (id, idLen) = readElementId(buf, at) ?: return
            val (len, lenLen) = readVint(buf, at + idLen) ?: return
            val bodyAt = at + idLen + lenLen
            val bodyEnd = if (len < 0) buf.size else (bodyAt + len).coerceAtMost(buf.size.toLong()).toInt()
            when (id) {
                ID_CLUSTER -> {
                    /* 进到 Cluster 内部继续找 Timecode / Block */
                    at = bodyAt
                    continue
                }
                ID_TIMECODE -> clusterTime = readUnsigned(buf, bodyAt, bodyEnd)
                ID_SIMPLE_BLOCK, ID_BLOCK -> {
                    readBlock(buf, bodyAt, bodyEnd, trackNumber, clusterTime, onCue)
                }
                ID_BLOCK_GROUP -> {
                    /* BlockGroup 里嵌 Block；再往里找 */
                    var inner = bodyAt
                    while (inner < bodyEnd) {
                        val (iid, iidLen) = readElementId(buf, inner) ?: break
                        val (ilen, ilenLen) = readVint(buf, inner + iidLen) ?: break
                        val ibodyAt = inner + iidLen + ilenLen
                        val ibodyEnd = if (ilen < 0) bodyEnd else (ibodyAt + ilen).coerceAtMost(bodyEnd.toLong()).toInt()
                        if (iid == ID_BLOCK) {
                            readBlock(buf, ibodyAt, ibodyEnd, trackNumber, clusterTime, onCue)
                        }
                        if (ibodyEnd <= inner) break
                        inner = ibodyEnd
                    }
                }
            }
            if (bodyEnd <= at) return
            at = bodyEnd
        }
    }

    /** 解析一个 Block：轨号(VINT) + 相对时间(int16) + flags + 正文。 */
    private fun readBlock(
        buf: ByteArray,
        from: Int,
        to: Int,
        trackNumber: Int,
        clusterTime: Long,
        onCue: (Long, Long, String) -> Unit,
    ) {
        val (track, trackLen) = readVint(buf, from) ?: return
        if (track != trackNumber.toLong()) return
        val timeAt = from + trackLen
        if (timeAt + 2 > to) return
        val rel = (((buf[timeAt].toInt() and 0xFF) shl 8) or (buf[timeAt + 1].toInt() and 0xFF)).toShort()
        val textAt = timeAt + 3   // 跳过 2 字节时间 + 1 字节 flags
        if (textAt >= to) return
        val raw = String(buf, textAt, to - textAt, Charsets.UTF_8)
        val text = cleanSubtitleText(raw)
        if (text.isBlank()) return
        val startMs = clusterTime + rel
        /* Block 不含时长：给一个短显示窗口，字幕衔接靠下一条的开头 */
        onCue(startMs, startMs + DEFAULT_CUE_MS, text)
    }

    /** 默认显示时长（Block 不带 duration）。 */
    private const val DEFAULT_CUE_MS = 2000L

    /**
     * 清洗字幕文本。
     *
     * MKV 的文本字幕有两类payload：
     *   · `S_TEXT/UTF8` —— 纯文本，可能带 `{\an8}` 这类残留标签
     *   · `S_TEXT/ASS`  —— `ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text`
     *     前 8 个字段是样式，第 9 段才是正文（正文里可能有逗号）
     */
    private fun cleanSubtitleText(raw: String): String {
        var s = raw.trimEnd('\u0000', '\n', '\r')
        /* ASS 行：前面 8 个逗号字段 */
        if (s.count { it == ',' } >= 8 && s.substringBefore(',').trim().toIntOrNull() != null) {
            var from = 0
            for (i in 0 until 8) {
                val next = s.indexOf(',', from)
                if (next < 0) break
                from = next + 1
            }
            if (from < s.length) s = s.substring(from)
        }
        /*
         * 剥 {\...} 覆盖标签、换掉 ASS 的反斜杠 N。
         *
         * 正则里那个 `}` 必须转义成 `\}`：JVM 的 Pattern 容忍裸 `}`，
         * 但 **Android 的 ICU 正则不容忍** —— 真机直接抛
         * PatternSyntaxException 把进程带走，而单测跑在 JVM 上抓不到。
         */
        s = s.replace(Regex("""\{[^}]*\}"""), "")
        s = s.replace("\\N", "\n").replace("\\n", "\n")
        return s.trim()
    }

    private fun readUnsigned(buf: ByteArray, from: Int, to: Int): Long {
        var v = 0L
        for (i in from until to) {
            if (i >= buf.size) break
            v = (v shl 8) or (buf[i].toLong() and 0xFF)
        }
        return v
    }

    private fun msToVtt(ms: Long): String {
        val t = ms.coerceAtLeast(0)
        return String.format(
            "%02d:%02d:%02d.%03d",
            t / 3_600_000, (t % 3_600_000) / 60_000, (t % 60_000) / 1000, t % 1000,
        )
    }
}
