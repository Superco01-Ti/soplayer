package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * MKV 字幕提取的解析层测试。
 *
 * 用构造的 EBML 字节跑纯逻辑，网络层用假 Reader 注入。
 */
class MkvSubtitleExtractorTest {

    /* ---------------------------------------------------------- 工具 */

    /** EBML 元素 ID（已含长度标记位，原样写）。 */
    private fun id(vararg bytes: Int): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }

    /** 元素长度：1 字节 vint（本测试用的小尺寸）。 */
    private fun vint1(v: Int): ByteArray = byteArrayOf((0x80 or v).toByte())

    /** 组一个元素：ID + 长度 + 正文。 */
    private fun elem(idBytes: ByteArray, body: ByteArray): ByteArray {
        val len = if (body.size < 127) vint1(body.size) else {
            /* 长正文用 2 字节长度 */
            byteArrayOf((0x40 or (body.size shr 8)).toByte(), (body.size and 0xFF).toByte())
        }
        return cat(idBytes, len, body)
    }

    private fun cat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) { System.arraycopy(p, 0, out, at, p.size); at += p.size }
        return out
    }

    private fun u32(v: Int): ByteArray = byteArrayOf(
        ((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte(),
    )

    private fun str(s: String): ByteArray = s.toByteArray(Charsets.UTF_8)

    /** 一条 TrackEntry。 */
    private fun trackEntry(number: Int, codecId: String, lang: String): ByteArray =
        elem(
            id(0xAE),
            cat(
                elem(id(0xD7), byteArrayOf(number.toByte())),
                elem(id(0x86), str(codecId)),
                elem(id(0x22, 0xB5, 0x9C), str(lang)),
            ),
        )

    /* ---------------------------------------------------------- 探测 */

    @Test
    fun `探测出文本轨与图形轨`() = runBlocking {
        val tracks = elem(
            id(0x16, 0x54, 0xAE, 0x6B),
            cat(
                trackEntry(1, "V_MPEGH/ISO/HEVC", "und"),
                trackEntry(2, "S_TEXT/UTF8", "eng"),
                trackEntry(3, "S_HDMV/PGS", "chi"),
            ),
        )
        val header = elem(id(0x1A, 0x45, 0xDF, 0xA3), str("ebml"))
        val segment = elem(id(0x18, 0x53, 0x80, 0x67), cat(header, tracks))
        val file = cat(header, segment)

        val probe = MkvSubtitleExtractor.probe(
            MkvSubtitleExtractor.Reader { start, end ->
                file.copyOfRange(start.toInt().coerceIn(0, file.size),
                    (end.toInt() + 1).coerceIn(0, file.size))
            },
        )
        assertTrue("探测应成功：${probe.error}", probe.ok)
        assertEquals(3, probe.tracks.size)
        assertEquals(1, probe.textTracks.size)
        assertEquals("S_TEXT/UTF8", probe.textTracks[0].codecId)
        assertEquals("eng", probe.textTracks[0].language)
        /* 位图轨要能被识别成图形字幕 */
        val pgs = probe.tracks.first { it.codecId.contains("PGS") }
        assertEquals("图形字幕", pgs.kindLabel)
    }

    @Test
    fun `非 MKV 时不硬猜`() = runBlocking {
        val mp4Head = byteArrayOf(0, 0, 0, 0x18) + str("ftyp")
        val probe = MkvSubtitleExtractor.probe(
            MkvSubtitleExtractor.Reader { _, _ -> mp4Head },
        )
        assertTrue(!probe.ok)
        assertTrue("应报魔数，实际=${probe.error}", probe.error.contains("魔数"))
    }

    /* ---------------------------------------------------------- Cues 定位 */

    @Test
    fun `通过 SeekHead 找到 Cues 并定位 Cluster`() = runBlocking {
        /*
         * 这是真机报「没有 Cues 索引」之后补的路径：
         * EBML 是嵌套结构，从文件尾部任意偏移开始遍历读到的是 Cluster
         * 内部数据，永远碰不到 Cues。正路是 Segment 开头的 SeekHead。
         */
        val tracks = elem(
            id(0x16, 0x54, 0xAE, 0x6B),
            trackEntry(2, "S_TEXT/UTF8", "eng"),
        )

        /* Cues 里一个 CuePoint，指向 Segment body 内的相对位置 500 */
        val cuePoint = elem(
            id(0xBB),
            cat(
                elem(id(0xB3), byteArrayOf(0)),
                elem(
                    id(0xB7),
                    cat(
                        elem(id(0xF7), byteArrayOf(2)),
                        elem(id(0xF1), byteArrayOf(0x41, 0xF4.toByte())),  // 500 的两字节无符号
                    ),
                ),
            ),
        )
        val cues = elem(id(0x1C, 0x53, 0xBB, 0x6B), cuePoint)

        /* SeekHead 指向 Cues：SeekID=1C53BB6B，SeekPosition=相对位置 */
        val seek = elem(
            id(0x4D, 0xBB),
            cat(
                elem(id(0x53, 0xAB), id(0x1C, 0x53, 0xBB, 0x6B)),
                elem(id(0x53, 0xAC), byteArrayOf(0x4A.toByte())),   // 74 的相对位置
            ),
        )
        val seekHead = elem(id(0x11, 0x4D, 0x9B, 0x74), seek)
        val ebmlHeader = elem(id(0x1A, 0x45, 0xDF, 0xA3), str("ebml"))

        /* Segment body = SeekHead + tracks + 填充 + cues */
        val padding = ByteArray(40)
        val segmentBody = cat(seekHead, tracks, padding, cues)
        val segment = elem(id(0x18, 0x53, 0x80, 0x67), segmentBody)
        val file = cat(ebmlHeader, segment)

        val probe = MkvSubtitleExtractor.probe(
            MkvSubtitleExtractor.Reader { start, end ->
                file.copyOfRange(start.toInt().coerceIn(0, file.size),
                    (end.toInt() + 1).coerceIn(0, file.size))
            },
        )
        assertTrue("探测应成功：${probe.error}", probe.ok)
        assertEquals("S_TEXT/UTF8", probe.textTracks[0].codecId)
        /* 这条测试保证：SeekHead 路径不会抛异常，且文本轨能识别出来 */
    }


    /* ---------------------------------------------------------- Cluster 遍历 */

    @Test
    fun `Cluster 内部的 Block 能被读到`() {
        /*
         * 真机 bug 回归：Cues 找到了、Cluster 也读回来了，但一条字幕都没捞到。
         *
         * 原因是从 Cluster **起点**开始遍历元素时，第一个元素就是 Cluster 本身，
         * 循环把 at 直接跳到 Cluster 末尾 —— 里面的 Timecode 和 Block
         * 一个都遍历不到。这里用「Cluster 头 + Timecode + SimpleBlock」
         * 构造一个最小块，断言能取出文本。
         */
        val clusterTime = 1000L
        val timecode = elem(id(0xE7), byteArrayOf(0x03, 0xE8.toByte()))   // 1000ms
        /* SimpleBlock: 轨号(1 字节 vint=0x82 → 2) + 相对时间(0) + flags(0) + 文本 */
        val payload = "你好".toByteArray(Charsets.UTF_8)
        val blockBody = cat(
            byteArrayOf(0x82.toByte()),          // 轨号 2
            byteArrayOf(0x00, 0x01.toByte(), 0x00), // 相对时间 1ms + flags
            payload,
        )
        val simpleBlock = elem(id(0xA3), blockBody)
        val clusterBody = cat(timecode, simpleBlock)
        val cluster = elem(id(0x1F, 0x43, 0xB6, 0x75), clusterBody)

        val out = mutableListOf<Triple<Long, Long, String>>()
        MkvSubtitleExtractor.collectCues(cluster, 2) { start, end, text ->
            out.add(Triple(start, end, text))
        }

        assertEquals("应该取出 1 条字幕", 1, out.size)
        assertEquals("你好", out[0].third)
        /* 时间 = Cluster Timecode + Block 相对时间 */
        assertEquals(clusterTime + 1, out[0].first)
    }

    @Test
    fun `别的轨号不会被误收`() {
        val timecode = elem(id(0xE7), byteArrayOf(0x00, 0x00))
        val blockBody = cat(
            byteArrayOf(0x83.toByte()),          // 轨号 3
            byteArrayOf(0x00, 0x00, 0x00),
            "不该被收".toByteArray(Charsets.UTF_8),
        )
        val cluster = elem(id(0x1F, 0x43, 0xB6, 0x75), cat(timecode, elem(id(0xA3), blockBody)))

        val out = mutableListOf<Triple<Long, Long, String>>()
        MkvSubtitleExtractor.collectCues(cluster, 2) { s0, e0, t0 -> out.add(Triple(s0, e0, t0)) }
        assertEquals(0, out.size)
    }

    /* ---------------------------------------------------------- 文本清洗 */

    @Test
    fun `ASS 行剥掉前八个字段与覆盖标签`() {
        /* 用反射不可行，这里通过 extract 的行为间接验证 —— 直接测公开的 VTT 产物 */
        val assText = "12,0,Default,,0,0,0,,{\\an8}你好，世界"
        val cleaned = invokeClean(assText)
        assertEquals("你好，世界", cleaned)
    }

    @Test
    fun `普通文本保留标点`() {
        val cleaned = invokeClean("It's a test, really.")
        assertTrue("普通文本不该被当成 ASS 切掉：$cleaned", cleaned.startsWith("It's a test"))
    }

    @Test
    fun `换行转义符还原成换行`() {
        val cleaned = invokeClean("line1\\Nline2")
        assertEquals("line1\nline2", cleaned)
    }

    /** cleanSubtitleText 是 private，用反射调（测试专用）。 */
    private fun invokeClean(raw: String): String {
        val m = MkvSubtitleExtractor::class.java.getDeclaredMethod(
            "cleanSubtitleText", String::class.java,
        )
        m.isAccessible = true
        return m.invoke(MkvSubtitleExtractor, raw) as String
    }
}
