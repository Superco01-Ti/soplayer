package app.quarkcinema

/**
 * 从 MP4 流里提取内嵌字幕（移植自 DSH 追剧插件的 `mp4-subs.js`）。
 *
 * ## 为什么能做到
 *
 * 夸克把 MKV 转码成 MP4 给客户端时字幕没丢 —— 真机实测一部 DV 剧集
 * 有 5 条轨（英文、英文 SDH、繁中、港中、简体）。VLC 能渲染它们，
 * 但没有导出文本的接口，所以 AI 优化拿不到内容。
 *
 * 自己按 MP4 的样本表去取那几十 KB，就能把字幕变成文本文档。
 *
 * ## 读取策略
 *
 * 只读需要的区间：
 *   1. 头部（为了 moov，通常 faststart 在前 8MB 内）
 *   2. moov 完整大小不够就整段重取
 *   3. 字幕样本按偏移合并成尽量少的区间（[Mp4Box.planRanges]）
 *
 * 网络读入用 [Reader] 注入 —— 这样解析逻辑能脱离网络单测。
 */
object Mp4SubtitleExtractor {

    /** 首次读取的头部大小。 */
    private const val INITIAL_HEAD = 8 * 1024 * 1024

    /** 一条字幕轨的元信息。 */
    data class Track(
        /** VLC 用的轨 id（trak 顺序，1 起） */
        val index: Int,
        /** 名称：能拿到的语言标签，如 `chi` */
        val language: String,
        val handler: String,
    )

    /** 提取结果。 */
    data class Outcome(
        val ok: Boolean,
        val vtt: String = "",
        /** 命中的轨道信息 */
        val track: Track? = null,
        val cueCount: Int = 0,
        /** 所有发现的字幕轨（给 UI 让用户选） */
        val tracks: List<Track> = emptyList(),
        val error: String = "",
    )

    /**
     * 区间读取器：`read(start, endInclusive)` 返回那段字节。
     *
     * 由调用方提供（网盘走 Range 请求、本地文件走随机读）。
     */
    fun interface Reader {
        suspend fun read(start: Long, endInclusive: Long): ByteArray
    }

    /**
     * 提取字幕。
     *
     * @param wantIndex 想取的轨 id（[Track.index]）；0 = 自动挑第一条
     * @param fileSizeHint 文件总字节数（已知时传，用于判断跳读是否越界）
     */
    suspend fun extract(
        reader: Reader,
        wantIndex: Int = 0,
        fileSizeHint: Long = 0,
    ): Outcome {
        /* ---- 1. 拿 moov ---- */
        var head = runCatching { reader.read(0, INITIAL_HEAD.toLong() - 1) }.getOrElse {
            return Outcome(ok = false, error = "读取文件头失败：${it.message ?: "网络错误"}")
        }
        var boxes = Mp4Box.readBoxes(head)
        var moov = boxes.firstOrNull { it.type == "moov" }

        /*
         * moov 不在开头（没做 faststart）：按 mdat 的**声明大小**跳到它后面再找。
         *
         * 注意用 `off + size` 而不是 `end` —— `end` 是「落在本次缓冲区里」
         * 的位置，mdat 声明 900MB 时它会被夹到 8MB，照它跳就永远在原地打转。
         * 真机就是栽在这里：报「这个文件里没有 moov」。
         */
        var tries = 0
        while (moov == null && tries < 2) {
            val mdat = boxes.firstOrNull { it.type == "mdat" } ?: break
            val from = mdat.off + mdat.size.toLong()
            if (from >= fileSizeHint && fileSizeHint > 0) break
            head = runCatching { reader.read(from, from + INITIAL_HEAD - 1) }.getOrElse { break }
            boxes = Mp4Box.readBoxes(head)
            moov = boxes.firstOrNull { it.type == "moov" }
            tries++
        }
        if (moov == null) {
            /* 把实际读到的东西说清楚，别让用户只看到一句「没有 moov」 */
            val magic = head.take(8).joinToString("") { "%02X".format(it) }
            val ascii = String(head.take(8).toByteArray(), Charsets.ISO_8859_1)
                .map { if (it.code in 32..126) it else '.' }
                .joinToString("")
            return Outcome(
                ok = false,
                error = "这个文件里没有 moov（不是标准 MP4）。头部 ${head.size} 字节：[$ascii] 魔数=$magic",
            )
        }

        /* moov 被截断：按它声明的完整大小重取 */
        if (moov.size > head.size) {
            head = runCatching { reader.read(0, moov.size.toLong() - 1) }.getOrElse {
                return Outcome(ok = false, error = "moov 太大，读取失败")
            }
            boxes = Mp4Box.readBoxes(head)
            moov = boxes.firstOrNull { it.type == "moov" }
                ?: return Outcome(ok = false, error = "moov 解析失败")
        }

        /* ---- 2. 找所有字幕轨 ---- */
        val traks = boxes.filter { it.type == "trak" }
        val found = mutableListOf<Pair<Mp4Box.Box, Track>>()
        traks.forEachIndexed { i, trak ->
            val hdlr = Mp4Box.childOf(boxes, trak, "hdlr") ?: return@forEachIndexed
            /* hdlr 正文第 8..12 字节是 handler 类型 */
            if (hdlr.body + 12 > head.size) return@forEachIndexed
            val handler = String(head, hdlr.body + 8, 4, Charsets.ISO_8859_1)
            if (handler == "sbtl" || handler == "subt" || handler == "text") {
                found.add(trak to Track(index = i + 1, language = readLang(boxes, trak, head), handler = handler))
            }
        }
        if (found.isEmpty()) {
            return Outcome(ok = false, error = "这条流里没有内嵌字幕")
        }

        val chosen = found.firstOrNull { it.second.index == wantIndex } ?: found.first()
        val (trak, track) = chosen

        /* ---- 3. 读样本表 ---- */
        val stsz = Mp4Box.childOf(boxes, trak, "stsz")
        val stts = Mp4Box.childOf(boxes, trak, "stts")
        val stsc = Mp4Box.childOf(boxes, trak, "stsc")
        if (stsz == null || stts == null || stsc == null) {
            return Outcome(ok = false, tracks = found.map { it.second }, error = "字幕轨缺少样本表")
        }

        val sizes = Mp4Box.parseStsz(head, stsz)
        val deltas = Mp4Box.parseStts(head, stts)
        val chunkOffsets = Mp4Box.parseChunks(head, boxes, trak)
        val stscEntries = Mp4Box.parseStsc(head, stsc)
        val timescale = Mp4Box.parseTimescale(head, boxes, trak)
        if (sizes.isEmpty() || chunkOffsets.isEmpty()) {
            return Outcome(ok = false, tracks = found.map { it.second }, error = "字幕轨没有样本")
        }

        /* ---- 4. 把样本铺到 chunk 上，算出每条的偏移 ---- */
        val samples = mutableListOf<Mp4Box.Sample>()
        var sampleIndex = 0
        var tick = 0L
        for (entryIdx in stscEntries.indices) {
            val entry = stscEntries[entryIdx]
            val nextFirst = stscEntries.getOrNull(entryIdx + 1)?.firstChunk ?: (chunkOffsets.size + 1)
            for (chunk in entry.firstChunk until nextFirst) {
                var offset = chunkOffsets.getOrNull(chunk - 1) ?: break
                for (i in 0 until entry.samplesPerChunk) {
                    if (sampleIndex >= sizes.size) break
                    val size = sizes[sampleIndex]
                    val delta = deltas.getOrNull(sampleIndex) ?: 0
                    samples.add(
                        Mp4Box.Sample(
                            offset = offset,
                            size = size,
                            startTick = tick,
                            endTick = tick + delta,
                        ),
                    )
                    offset += size
                    tick += delta
                    sampleIndex++
                }
            }
        }
        if (samples.isEmpty()) {
            return Outcome(ok = false, tracks = found.map { it.second }, error = "没算出字幕样本位置")
        }

        /* ---- 5. 只取需要的区间 ---- */
        val ranges = Mp4Box.planRanges(samples)
        val chunks = mutableMapOf<Long, ByteArray>()   // 区间起点 → 字节
        for (r in ranges) {
            val bytes = runCatching { reader.read(r.start, r.end) }.getOrElse { continue }
            chunks[r.start] = bytes
        }

        /* ---- 6. 拼 VTT ---- */
        val sb = StringBuilder("WEBVTT\n\n")
        var cues = 0
        for (s in samples) {
            val bytes = chunkAt(chunks, s.offset, s.size) ?: continue
            val text = parseTx3gSample(bytes)
            if (text.isBlank()) continue
            sb.append(Mp4Box.toTime(s.startTick, timescale))
                .append(" --> ")
                .append(Mp4Box.toTime(s.endTick, timescale))
                .append('\n')
                .append(text)
                .append("\n\n")
            cues++
        }
        if (cues == 0) {
            return Outcome(ok = false, tracks = found.map { it.second }, error = "字幕样本解析不出文本")
        }

        return Outcome(
            ok = true,
            vtt = sb.toString(),
            track = track,
            cueCount = cues,
            tracks = found.map { it.second },
        )
    }

    /** 从已取回的区间里切出某条样本。 */
    private fun chunkAt(chunks: Map<Long, ByteArray>, offset: Long, size: Int): ByteArray? {
        /* 区间起点是不超过 offset 的最大那个 */
        val start = chunks.keys.filter { it <= offset }.maxOrNull() ?: return null
        val buf = chunks[start] ?: return null
        val at = (offset - start).toInt()
        if (at < 0 || at + size > buf.size) return null
        return buf.copyOfRange(at, at + size)
    }

    /**
     * tx3g 样本：2 字节大端长度 + UTF-8 文本，后面可能跟样式，忽略。
     */
    fun parseTx3gSample(sample: ByteArray): String {
        if (sample.size < 2) return ""
        val length = ((sample[0].toInt() and 0xFF) shl 8) or (sample[1].toInt() and 0xFF)
        val end = minOf(2 + length, sample.size)
        if (end <= 2) return ""
        return String(sample, 2, end - 2, Charsets.UTF_8).replace("\r", "").trim()
    }

    /** 从 mdhd 里读语言标签（ISO 639-2/T 三字母，紧凑编码）。 */
    private fun readLang(boxes: List<Mp4Box.Box>, trak: Mp4Box.Box, head: ByteArray): String {
        val mdhd = Mp4Box.childOf(boxes, trak, "mdhd") ?: return ""
        val version = head.getOrNull(mdhd.body)?.toInt()?.and(0xFF) ?: return ""
        /* v0: creation(4)+mtime(4)+timescale(4)+duration(4)+language(2) → body+20
           v1: creation(8)+mtime(8)+timescale(4)+duration(8)+language(2) → body+32 */
        val at = if (version == 1) mdhd.body + 32 else mdhd.body + 20
        if (at + 2 > head.size) return ""
        val packed = ((head[at].toInt() and 0xFF) shl 8) or (head[at + 1].toInt() and 0xFF)
        /* 每 5 bit 一个字母，加 0x60 → 小写 ASCII */
        val chars = CharArray(3) { i -> (((packed shr (10 - i * 5)) and 0x1F) + 0x60).toChar() }
        return String(chars)
    }
}
