package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「源 → 季 → 集」聚合测试。
 *
 * 锁住两条真机踩出来的不变量：
 * 1. 源条按**源**去重，同一源多个目录只出一个 tab
 * 2. 同一源的多个目录，集合并到一套季集里，同集多份成为「N 版本」
 */
class SeasonGroupsTest {

    private fun ep(fid: String, name: String, ep: Int, dir: String) =
        ScrapeStore.SeriesBinding.EpisodeAssignment(
            fileFid = fid, fileName = name, season = 1, episode = ep, dirHint = dir,
        )

    private fun src(dirFid: String, provider: String, eps: List<ScrapeStore.SeriesBinding.EpisodeAssignment>) =
        MediaLibrary.Source(
            dirFid = dirFid,
            dirName = dirFid,
            provider = provider,
            episodeCount = eps.size,
            confidence = 1f,
            episodes = eps,
        )

    private fun work(sources: List<MediaLibrary.Source>) = MediaLibrary.Work(
        meta = MediaLibrary.Meta(
            tmdbId = 1, mediaType = 3, title = "某剧", originalTitle = "",
            overview = "", posterPath = null, backdropPath = null,
            year = 2026, voteAverage = 0.0, episodeCount = null,
            seasonCount = null, cachedAt = 0L,
        ),
        sources = sources,
    )

    @Test
    fun `同一源多个目录 只出一个源条目`() {
        // 真机场景：幻视任务在夸克里有两份目录
        val w = work(
            listOf(
                src("dirA", "quark", listOf(ep("a1", "01.mkv", 1, "HDR & DV"))),
                src("dirB", "quark", listOf(ep("b1", "01.mkv", 1, "4K SDR"))),
                src("dirC", "webdav:1", listOf(ep("c1", "01.mkv", 1, "4K SDR"))),
            )
        )
        val groups = w.seasonGroups()
        assertEquals("两个源应该只出两条，不是三条", 2, groups.size)
        assertEquals(listOf("quark", "webdav:1"), groups.map { it.source.provider })
    }

    @Test
    fun `同一源多目录 同集合并成多版本`() {
        val w = work(
            listOf(
                src("dirA", "quark", listOf(ep("a1", "01.mkv", 1, "HDR & DV"))),
                src("dirB", "quark", listOf(ep("b1", "01.mkv", 1, "4K SDR"))),
            )
        )
        val g = w.seasonGroups().single()
        val ep1 = g.seasons.single().episodes.single()
        assertEquals("第 1 集应该只有一个条目", 1, ep1.episode)
        assertEquals("但它应有 2 个画质版本", 2, ep1.variants.size)
        assertTrue(ep1.hasVariants)
    }

    @Test
    fun `不同源的相同集号互不干扰`() {
        val w = work(
            listOf(
                src("dirA", "quark", listOf(ep("a1", "01.mkv", 1, "4K"))),
                src("dirB", "webdav:1", listOf(ep("b1", "01.mkv", 1, "4K"))),
            )
        )
        val groups = w.seasonGroups()
        assertEquals(2, groups.size)
        // 每个源各自 1 集、1 个版本（不能跨源合并）
        groups.forEach { g ->
            assertEquals(1, g.seasons.single().episodes.single().variants.size)
        }
    }

    @Test
    fun `合并后的集数统计正确`() {
        val w = work(
            listOf(
                src("dirA", "quark", (1..5).map { ep("a$it", "%02d.mkv".format(it), it, "4K SDR") }),
                src("dirB", "quark", (1..3).map { ep("b$it", "%02d.mkv".format(it), it, "HDR") }),
            )
        )
        val g = w.seasonGroups().single()
        // 1..5，不是 5+3=8
        assertEquals("合并后应有 5 个集号", 5, g.seasons.single().episodes.size)
        assertEquals("episodeCount 应是合并后的集数", 5, g.source.episodeCount)
    }

    @Test
    fun `重复收录的同一文件 只出现一次`() {
        // 某些结构下 walker 会把同一个 fid 收两遍
        val dup = ep("same", "01.mkv", 1, "4K SDR")
        val w = work(
            listOf(
                src("dirA", "quark", listOf(dup)),
                src("dirB", "quark", listOf(dup)),
            )
        )
        val g = w.seasonGroups().single()
        val ep1 = g.seasons.single().episodes.single()
        assertEquals("同一 fid 不该算两个版本", 1, ep1.variants.size)
    }
}
