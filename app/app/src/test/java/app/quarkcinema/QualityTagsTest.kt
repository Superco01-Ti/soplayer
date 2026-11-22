package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 画质标签解析测试。
 *
 * 用真实网盘里的文件名做样本 —— 这是多版本聚合的区分依据，
 * 解析错了用户就选不明白该播哪个。
 */
class QualityTagsTest {

    @Test
    fun `杜比视界 4K 60帧 全识别`() {
        val q = QualityTags.of(
            "S01E01.2026.2160p.EDR.60fps.WEB-DL.H265.10bit.DDP5.1-xinghanWEB.mp4",
        )
        assertEquals("4K", q.resolution)
        assertEquals(60, q.fps)
        assertEquals(10, q.bitDepth)
        assertEquals("H.265", q.codec)
    }

    @Test
    fun `DV 标识优先级高于普通 HDR`() {
        // DDP5.1.Atmos.DV.H.265 —— DV 是杜比，不能被当成普通 HDR
        val q = QualityTags.of("VisionQuest.S01E01.2160p.DSNP.WEB-DL.DDP5.1.Atmos.DV.H.265-SmartWeb.mkv")
        assertEquals("杜比视界", q.hdr)
        assertEquals("4K", q.resolution)
    }

    @Test
    fun `HDR10 与 HDR10+ 区分`() {
        assertEquals("HDR10+", QualityTags.of("Movie.2024.HDR10+.2160p.mkv").hdr)
        assertEquals("HDR10", QualityTags.of("Movie.2024.HDR.2160p.mkv").hdr)
    }

    @Test
    fun `1080P 与 720P`() {
        assertEquals("1080P", QualityTags.of("Show.S01E01.1080p.WEB-DL.mkv").resolution)
        assertEquals("720P", QualityTags.of("Show.S01E01.720p.mkv").resolution)
    }

    @Test
    fun `目录名里的画质也算`() {
        // 标签常写在目录上：`余红旧事（2026）/4K EDR60fps 10bit（中码率）/01.mkv`
        val q = QualityTags.of("01.mkv", "4K EDR60fps 10bit（中码率）")
        assertEquals("4K", q.resolution)
        assertEquals(60, q.fps)
        assertEquals(10, q.bitDepth)
    }

    @Test
    fun `无标签时全为 null 不误报`() {
        val q = QualityTags.of("谷雨.S01E03.mkv")
        assertNull(q.resolution)
        assertNull(q.hdr)
        assertNull(q.fps)
        assertEquals("未知画质", q.summary)
    }

    @Test
    fun `排序 好画质排在前`() {
        val dv4k = QualityTags.of("x.2160p.DV.60fps.mkv")
        val hdr1080 = QualityTags.of("x.1080p.HDR.mkv")
        val sdr1080 = QualityTags.of("x.1080p.mkv")
        assertTrue("杜比4K 应排在 HDR1080 前", dv4k.rank > hdr1080.rank)
        assertTrue("HDR1080 应排在 SDR1080 前", hdr1080.rank > sdr1080.rank)
    }

    @Test
    fun `summary 是可读的短标签串`() {
        val q = QualityTags.of("x.2160p.DV.60fps.10bit.mkv")
        val s = q.summary
        assertTrue("应含杜比视界：$s", s.contains("杜比视界"))
        assertTrue("应含 4K：$s", s.contains("4K"))
        assertTrue("应含 60帧：$s", s.contains("60帧"))
    }
}
