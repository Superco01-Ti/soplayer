package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * 内嵌字幕提取的解析层测试。
 *
 * 网络那一层（Range 读取）用假的 Reader 注入，所以这里跑的是纯逻辑。
 */
class Mp4SubtitleExtractorTest {

    /* ---------------------------------------------------------- 工具 */

    /** 组一个 box：4 字节长度 + 4 字节类型 + 正文。 */
    private fun box(type: String, body: ByteArray): ByteArray {
        val size = 8 + body.size
        val out = ByteArray(size)
        out[0] = ((size shr 24) and 0xFF).toByte()
        out[1] = ((size shr 16) and 0xFF).toByte()
        out[2] = ((size shr 8) and 0xFF).toByte()
        out[3] = (size and 0xFF).toByte()
        for (i in 0 until 4) out[4 + i] = type[i].code.toByte()
        System.arraycopy(body, 0, out, 8, body.size)
        return out
    }

    private fun u32(v: Int): ByteArray = byteArrayOf(
        ((v shr 24) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )

    private fun cat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var at = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, at, p.size)
            at += p.size
        }
        return out
    }

    /* ---------------------------------------------------------- box 解析 */

    @Test
    fun `读出顶层 box 的边界`() {
        val ftyp = box("ftyp", "isom".toByteArray())
        val mdat = box("mdat", ByteArray(16))
        val data = cat(ftyp, mdat)

        val boxes = Mp4Box.readBoxes(data)
        assertEquals(2, boxes.size)
        assertEquals("ftyp", boxes[0].type)
        assertEquals(0, boxes[0].off)
        assertEquals(ftyp.size, boxes[0].size)
        assertEquals("mdat", boxes[1].type)
        assertEquals(ftyp.size, boxes[1].off)
    }

    @Test
    fun `容器 box 会被递归展开`() {
        val trak = box("trak", ByteArray(8))
        val moov = box("moov", trak)

        val boxes = Mp4Box.readBoxes(moov)
        assertEquals(2, boxes.count { it.type == "moov" || it.type == "trak" })
        val trakBox = boxes.first { it.type == "trak" }
        val moovBox = boxes.first { it.type == "moov" }
        assertTrue(trakBox.off > moovBox.off)
        assertTrue(trakBox.end <= moovBox.end)
    }

    @Test
    fun `被截断的 moov 仍会返回 box 对象`() {
        /* 声明 1000 字节，实际只给 20 字节 —— 模拟头部读取不足 */
        val full = ByteArray(1000)
        full[0] = 0
        full[1] = 0
        full[2] = 0x03.toByte()
        full[3] = 0xE8.toByte()
        for (i in 0 until 4) full[4 + i] = "moov"[i].code.toByte()
        val head = full.copyOfRange(0, 20)

        val boxes = Mp4Box.readBoxes(head)
        val moov = boxes.firstOrNull { it.type == "moov" }
        assertNotNull("截断的 moov 必须留在结果里，上层才知道要重取", moov)
        assertEquals(1000, moov!!.size)
        assertTrue("end 应夹到缓冲区末尾", moov.end <= head.size)
    }

    /* ---------------------------------------------------------- 样本表 */

    @Test
    fun `stsz 定长与变长两种都读得出`() {
        /* 定长：version/flags(4) + sample_size(4) + count(4) */
        val fixed = box("stsz", cat(ByteArray(4), u32(7), u32(3)))
        val sizes1 = Mp4Box.parseStsz(fixed, Mp4Box.readBoxes(fixed).first())
        assertEquals(listOf(7, 7, 7), sizes1.toList())

        /* 变长：sample_size=0，逐条给 */
        val variable = box("stsz", cat(ByteArray(4), u32(0), u32(2), u32(10), u32(20)))
        val sizes2 = Mp4Box.parseStsz(variable, Mp4Box.readBoxes(variable).first())
        assertEquals(listOf(10, 20), sizes2.toList())
    }

    @Test
    fun `stts 按重复次数展开`() {
        /* count=2: (repeat=3, delta=100), (repeat=2, delta=50) */
        val stts = box("stts", cat(ByteArray(4), u32(2), u32(3), u32(100), u32(2), u32(50)))
        val deltas = Mp4Box.parseStts(stts, Mp4Box.readBoxes(stts).first())
        assertEquals(listOf(100, 100, 100, 50, 50), deltas.toList())
    }

    @Test
    fun `toTime 产出 VTT 时间戳`() {
        assertEquals("00:00:01.500", Mp4Box.toTime(1500, 1000))
        assertEquals("01:02:03.004", Mp4Box.toTime((1 * 3600 + 2 * 60 + 3) * 1000L + 4, 1000))
        /* timescale 不是 1000 时要换算 */
        assertEquals("00:00:01.000", Mp4Box.toTime(90000, 90000))
    }

    /* ---------------------------------------------------------- 区间合并 */

    @Test
    fun `相邻样本合并成一次请求`() {
        val samples = listOf(
            Mp4Box.Sample(offset = 0, size = 10, startTick = 0, endTick = 100),
            Mp4Box.Sample(offset = 20, size = 10, startTick = 100, endTick = 200),
        )
        val ranges = Mp4Box.planRanges(samples)
        assertEquals(1, ranges.size)
        assertEquals(0L, ranges[0].start)
        assertEquals(29L, ranges[0].end)
    }

    @Test
    fun `间隔过大就分成两段`() {
        val samples = listOf(
            Mp4Box.Sample(offset = 0, size = 10, startTick = 0, endTick = 100),
            /* 间隔 200KB 超过默认合并阈值 64KB */
            Mp4Box.Sample(offset = 200_000, size = 10, startTick = 100, endTick = 200),
        )
        val ranges = Mp4Box.planRanges(samples)
        assertEquals(2, ranges.size)
    }

    /* ---------------------------------------------------------- tx3g */

    @Test
    fun `tx3g 样本按前两字节长度取文本`() {
        val text = "你好，世界"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val sample = ByteArray(2 + bytes.size + 4)
        sample[0] = ((bytes.size shr 8) and 0xFF).toByte()
        sample[1] = (bytes.size and 0xFF).toByte()
        System.arraycopy(bytes, 0, sample, 2, bytes.size)
        /* 后面 4 字节样式数据应被忽略 */

        assertEquals(text, Mp4SubtitleExtractor.parseTx3gSample(sample))
    }

    @Test
    fun `tx3g 长度声明超出实际字节时不越界`() {
        val sample = byteArrayOf(0x00, 0xFF.toByte(), 'A'.code.toByte())
        assertEquals("A", Mp4SubtitleExtractor.parseTx3gSample(sample))
    }

    @Test
    fun `没有 moov 时报错而不是崩`() = runBlocking {
        val ftyp = box("ftyp", "isom".toByteArray())
        val mdat = box("mdat", ByteArray(8))
        val data = cat(ftyp, mdat)
        val r = Mp4SubtitleExtractor.extract(
            reader = { start, end ->
                val from = start.toInt().coerceIn(0, data.size)
                val to = (end.toInt() + 1).coerceIn(from, data.size)
                data.copyOfRange(from, to)
            },
        )
        assertTrue(!r.ok)
        assertTrue(r.error.contains("moov"))
    }

    @Test
    fun `有字幕轨但没有样本时报出轨道列表`() = runBlocking {
        /* 构造：moov › trak › hdlr(sbtl)，没有 stbl 下的样本表 */
        val hdlrBody = cat(ByteArray(8), "sbtl".toByteArray(), ByteArray(13))
        val hdlr = box("hdlr", hdlrBody)
        val trak = box("trak", hdlr)
        val moov = box("moov", trak)
        val data = cat(box("ftyp", "isom".toByteArray()), moov)

        val r = Mp4SubtitleExtractor.extract(
            reader = { start, end ->
                val from = start.toInt().coerceIn(0, data.size)
                val to = (end.toInt() + 1).coerceIn(from, data.size)
                data.copyOfRange(from, to)
            },
        )
        assertTrue(!r.ok)
        assertEquals(1, r.tracks.size)
        assertEquals("sbtl", r.tracks[0].handler)
    }

    @Test
    fun `没有字幕轨时给明确提示`() = runBlocking {
        /* trak 的 hdlr 是 vide —— 视频轨，不是字幕 */
        val hdlr = box("hdlr", cat(ByteArray(8), "vide".toByteArray(), ByteArray(13)))
        val trak = box("trak", hdlr)
        val moov = box("moov", trak)
        val data = cat(box("ftyp", "isom".toByteArray()), moov)

        val r = Mp4SubtitleExtractor.extract(
            reader = { start, end ->
                val from = start.toInt().coerceIn(0, data.size)
                val to = (end.toInt() + 1).coerceIn(from, data.size)
                data.copyOfRange(from, to)
            },
        )
        assertTrue(!r.ok)
        assertTrue(r.error.contains("没有内嵌字幕"))
        assertNull(r.track)
    }
}
