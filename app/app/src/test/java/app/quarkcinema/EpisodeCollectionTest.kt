package app.quarkcinema

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「这个目录是一部剧的多集，还是一堆不同片子」的判别。
 *
 * ## 背景（真机漏刮）
 *
 * `LibraryScanner` 的逐文件兜底早先只看「文件数 ≤ 12」一刀切，
 * 把两类完全不同的目录当成一回事：
 *
 * · **剧集目录**：`S01E01.mkv … S01E148.mkv` —— 一部剧的很多集，
 *   逐文件识别会把它们当成 148 部不同作品，结果本身就是错的
 * · **混放合集**：`《甜蜜蜜》…mp4`、`《偷窥者2021》…mp4` ——
 *   每部片子一个文件，逐文件识别才对
 *
 * 真实数据里「来自：云收藏」有 **133 个散装视频、0 个子目录**，
 * 里面确实躺着《甜蜜蜜》《偷窥者》这些片子 ——
 * 一刀切把这个目录整个跳过了，一部片都刮不出来。
 */
class EpisodeCollectionTest {

    @Test
    fun `标准剧集目录认作多集`() {
        val names = (1..20).map { "Show.S01E%02d.1080p.mkv".format(it) }
        assertTrue(
            "带 S01E01 这类标记的整目录是一部剧",
            LibraryScanner.isEpisodeCollection(names),
        )
    }

    @Test
    fun `中文集数标记也算`() {
        val names = (1..12).map { "某剧 第${it}集.mp4" }
        assertTrue(LibraryScanner.isEpisodeCollection(names))
    }

    @Test
    fun `云收藏那种混放合集不算多集`() {
        /*
         * 真实文件名，来自 device 上的「来自：云收藏」。
         */
        val names = listOf(
            "《甜蜜蜜》电影HD中字高清免费在线播放_龙腾影院.mp4",
            "甜蜜蜜 正片（蓝光粤语 / 汉语普通话）免费全集在线观看-中国香港电影-芒果TV.mp4",
            "《偷窥者2021》恐怖片HD中字免费版高清 - 天天影视.mp4",
            "100_MiU_Bubble_Gum_1080p.mp4 | Bunkr",
            "117_MiU_Bad_azz_sexy_dance_4K.mp4 | Bunkr",
        )
        assertFalse(
            "每部片子一个文件，不是一部剧的多集",
            LibraryScanner.isEpisodeCollection(names),
        )
    }

    @Test
    fun `空列表不算多集`() {
        assertFalse(LibraryScanner.isEpisodeCollection(emptyList()))
    }

    @Test
    fun `少量集数标记混着花絮仍判为多集`() {
        /*
         * 真实剧集目录常混着花絮、字幕、样本文件。
         * 要求「全部带标记」会把它们误判成混放合集。
         */
        val names = listOf(
            "Show.S01E01.mkv",
            "Show.S01E02.mkv",
            "Show.S01E03.mkv",
            "幕后花絮.mp4",
            "sample.mkv",
        )
        assertTrue(
            "过半带季集标记就算剧集目录",
            LibraryScanner.isEpisodeCollection(names),
        )
    }

    @Test
    fun `带年份但不带集号的电影合集不算多集`() {
        val names = listOf(
            "甜蜜蜜 1996 1080p BluRay.mkv",
            "偷窥者 2021 2160p WEB-DL.mkv",
            "无间道 2002 REMUX.mkv",
        )
        assertFalse(
            "年份和画质标记不是集号 —— 这是三部电影，不是一部剧的三集",
            LibraryScanner.isEpisodeCollection(names),
        )
    }
}
