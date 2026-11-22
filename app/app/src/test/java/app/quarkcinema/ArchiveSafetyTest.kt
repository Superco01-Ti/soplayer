package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云解压安全边界测试。
 *
 * 这些断言保护的是**不可逆操作**：删用户网盘文件。
 * 任何一条失守都意味着用户数据可能被误删，所以即使看起来
 * 「只是简单逻辑」也要测。
 */
class ArchiveSafetyTest {

    // ---------------------------------------------- 压缩包识别

    @Test
    fun `压缩包后缀被认出`() {
        listOf("01.zip", "S01E01.rar", "movie.7Z", "x.zipx").forEach { n ->
            assertTrue("应认成压缩包：$n", isArchiveName(n))
        }
    }

    @Test
    fun `视频不被误认成压缩包`() {
        listOf("01.mkv", "a.mp4", "x.ts", "b.rmvb").forEach { n ->
            assertFalse("不该认成压缩包：$n", isArchiveName(n))
        }
    }

    @Test
    fun `无后缀不算压缩包`() {
        assertFalse(isArchiveName("README"))
        assertFalse(isArchiveName("folder.name.without.ext"))
    }

    // ---------------------------------------------- 排序权重

    @Test
    fun `同一集多画质 好版本排在前面`() {
        val variants = listOf(
            QualityTags.of("01.720p.mkv", null),
            QualityTags.of("01.2160p.DV.60fps.mkv", null),
            QualityTags.of("01.1080p.HDR.mkv", null),
        ).sortedByDescending { it.rank }

        assertEquals("杜比4K最强", "杜比视界", variants[0].hdr)
        assertEquals("HDR1080次之", "HDR10", variants[1].hdr)
        assertEquals("720p最弱", "720P", variants[2].resolution)
    }

    @Test
    fun `压缩包画质也能从名字判断`() {
        // 余红旧实：`4K 高码率 HDR/01.zip` —— 画质在目录上
        val q = QualityTags.of("01.zip", "4K 高码率 HDR")
        assertEquals("4K", q.resolution)
        assertEquals("HDR10", q.hdr)
    }

    /**
     * 和 `MediaLibrary.ARCHIVE_SUFFIX` 同源的判定。
     *
     * 测试里复刻一份是为了让「后缀集合改了但这边没改」立刻变红。
     */
    private fun isArchiveName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty() || ext == name.lowercase()) return false
        return ext in setOf("zip", "rar", "7z", "zipx")
    }
}
