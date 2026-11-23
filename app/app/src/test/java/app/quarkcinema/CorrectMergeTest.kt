package app.quarkcinema

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 纠错后的合并语义。
 *
 * ## 真机场景（Master 报的）
 *
 * ```
 * 伟大的长征  → tmdb 297253，两个目录级绑定，336 集
 * 伟大的秀    → tmdb 92453，几百条文件级绑定（01.mkv / 02.mkv…）
 * ```
 *
 * 用户把「伟大的秀」纠错成「伟大的长征」，期望**集数合并**。
 *
 * 实现上没有单独的合并动作 —— `buildCatalog` 按 tmdbId 分组，
 * 把文件级绑定的 tmdbId 改成 297253 之后，两份资源就自动同组。
 * 这组测试锁住这个性质：将来谁改了 buildCatalog 的分组键，
 * 这里会红。
 */
class CorrectMergeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun store() = ScrapeStore(temp.newFolder())

    private fun fileBinding(
        fid: String,
        name: String,
        tmdbId: Int,
        episode: Int,
    ) = ScrapeStore.FileBinding(
        fileFid = fid,
        fileName = name,
        mediaType = 3,
        tmdbId = tmdbId,
        tmdbName = "伟大的秀",
        season = 1,
        episode = episode,
        confidence = 0.6f,
        manual = false,
        updatedAt = 0L,
        sourceId = SourceRegistry.QUARK_ID,
    )

    private fun seriesBinding(dirFid: String, tmdbId: Int, episodes: Int) =
        ScrapeStore.SeriesBinding(
            dirFid = dirFid,
            dirName = "伟大的长征",
            mediaType = 3,
            tmdbId = tmdbId,
            tmdbName = "伟大的长征",
            season = null,
            confidence = 1f,
            manual = false,
            updatedAt = 0L,
            sourceId = SourceRegistry.QUARK_ID,
            episodes = (1..episodes).map {
                ScrapeStore.SeriesBinding.EpisodeAssignment(
                    fileFid = "e$it", fileName = "$it.mkv",
                    season = 1, episode = it, dirHint = "",
                )
            },
        )

    @Test
    fun `文件级纠错后与目录级自动并成同一部作品`() = runBlocking {
        val s = store()
        // 伟大的长征：目录级，3 集
        s.saveSeries(seriesBinding("dirA", 297253, 3))
        // 伟大的秀：两个散装文件，归属错的 tmdb
        s.saveFile(fileBinding("f1", "01.mkv", 92453, 1))
        s.saveFile(fileBinding("f2", "02.mkv", 92453, 2))

        val lib = MediaLibrary(s, temp.newFolder())
        val before = lib.buildCatalog(bindings = s.allSeries(), files = s.allFiles())
        assertEquals("纠错前应是两部作品", 2, before.total)

        // 用户纠错：两个文件都改成 297253
        assertTrue(s.correctFile("f1", 297253, "伟大的长征", 3))
        assertTrue(s.correctFile("f2", 297253, "伟大的长征", 3))

        val after = lib.buildCatalog(bindings = s.allSeries(), files = s.allFiles())
        assertEquals("纠错后应合并成一部", 1, after.total)
        assertEquals("原 tmdb 92453 应消失", 0, after.tvShows.count { it.tmdbId == 92453 })
        assertEquals(
            "合并后该作品有 3 份资源（1 目录 + 2 文件）",
            3,
            after.tvShows.first { it.tmdbId == 297253 }.sources.size,
        )
    }

    @Test
    fun `correctFile 对不存在或类型不符的 fid 返回 false`() = runBlocking {
        val s = store()
        // 目录级绑定，用 correctFile 去改应该是失败 —— 它在 series 表不在 files 表
        s.saveSeries(seriesBinding("dirA", 297253, 1))
        assertTrue(
            "目录绑定不能用 correctFile 改",
            !s.correctFile("dirA", 1, "x", 3),
        )
        assertTrue("完全不存在的 fid 也返回 false", !s.correctFile("nope", 1, "x", 3))
        // 反过来同理
        s.saveFile(fileBinding("f1", "01.mkv", 92453, 1))
        assertTrue(
            "文件绑定不能用 correctSeries 改",
            !s.correctSeries("f1", 1, "x", 3),
        )
    }

    @Test
    fun `纠错标记 manual 防止下次刮削被覆盖`() = runBlocking {
        val s = store()
        s.saveFile(fileBinding("f1", "01.mkv", 92453, 1))
        s.correctFile("f1", 297253, "伟大的长征", 3)
        val b = s.allFiles().first { it.fileFid == "f1" }
        assertTrue("纠错后必须标记 manual", b.manual)
        assertEquals("置信度置满", 1f, b.confidence)
    }
}
