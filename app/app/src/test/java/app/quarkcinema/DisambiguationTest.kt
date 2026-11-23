package app.quarkcinema

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 同名候选的集数消歧测试。
 *
 * 用真机《凡人修仙传》的数据：动画版 210 集 vs 真人剧 30 集，
 * 两条名字完全相同，靠热度/分差分不出来 —— 必须用文件里的集号选。
 */
class DisambiguationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun cand(id: Int, name: String, year: Int, pop: Double) =
        TmdbClient.Candidate(
            id = id, localizedName = name, originalName = name,
            mediaType = 3, year = year, popularity = pop,
        )

    private fun file(name: String) = ScrapeService.FileInput(
        fid = name, name = name, dirHint = "",
    )

    /** 造一个只有集数有用的 Detail（其它字段随便填）。 */
    private fun detailWithEpisodes(id: Int, episodes: Int) = TmdbClient.Detail(
        id = id, mediaType = 3, title = "", originalTitle = "",
        year = null, overview = "", posterPath = null, backdropPath = null,
        voteAverage = 0.0, runtime = null,
        episodeCount = episodes, seasonCount = 1,
    )

    @Test
    fun `177集的文件选中210集的动画版而非30集真人剧`() = runBlocking {
        /*
         * 真机场景：
         *   id=106449 凡人修仙传(2020) 210集 动画  pop 45
         *   id=243224 凡人修仙传(2025) 30集  真人  pop 10
         *
         * 按名字排序动画版在前，但两条名字一样分差 <15，
         * 原本判 LOW 丢弃。集数消歧应选 210 集那部。
         */
        val ranked = listOf(
            cand(106449, "凡人修仙传", 2020, 45.0),
            cand(243224, "凡人修仙传", 2025, 10.0),
        )
        val files = (177..180).map { file("S01E$it.2160p.WEB-DL.mkv") }

        // 用完整路径验证：search 返回两个同名候选，集数消歧应选动画版
        val svc = ScrapeService(
            search = { _, _, _ -> ranked },
            store = ScrapeStore(temp.newFolder()),
            detailOf = { id, _ ->
                when (id) {
                    106449 -> detailWithEpisodes(106449, 210)
                    243224 -> detailWithEpisodes(243224, 30)
                    else -> null
                }
            },
        )
        val outcome = svc.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "dir", name = "凡人修仙传", files = files, sourceId = "quark",
            )
        )
        assertTrue("应该识别出作品，实际 $outcome", outcome is ScrapeService.Outcome.Matched)
        assertEquals(
            "应选 210 集的动画版（106449）",
            106449,
            (outcome as ScrapeService.Outcome.Matched).tmdbId,
        )
    }

    @Test
    fun `集数都装不下时不强行选`() = runBlocking {
        /*
         * 安全闸门：如果文件集号超过所有候选的集数（比如 S01E999），
         * 不能为了「认出来」硬选一个错的版本。
         */
        val ranked = listOf(
            cand(106449, "凡人修仙传", 2020, 45.0),
            cand(243224, "凡人修仙传", 2025, 10.0),
        )
        val files = listOf(file("S01E999.mkv"))

        val svc = ScrapeService(
            search = { _, _, _ -> ranked },
            store = ScrapeStore(temp.newFolder()),
            detailOf = { id, _ ->
                when (id) {
                    106449 -> detailWithEpisodes(106449, 210)
                    else -> detailWithEpisodes(243224, 30)
                }
            },
        )
        val outcome = svc.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "dir", name = "凡人修仙传", files = files, sourceId = "quark",
            )
        )
        assertTrue(
            "集号超出所有候选时不该硬选，实际 $outcome",
            outcome !is ScrapeService.Outcome.Matched,
        )
    }

    @Test
    fun `没有详情能力时退回原判定`() = runBlocking {
        /*
         * detailOf 为 null（没配详情接口）时，消歧不发生，
         * 行为回到原来 —— 不能因为加了新功能就崩溃。
         */
        val ranked = listOf(
            cand(106449, "凡人修仙传", 2020, 45.0),
            cand(243224, "凡人修仙传", 2025, 10.0),
        )
        val files = (177..180).map { file("S01E$it.mkv") }

        val svc = ScrapeService(
            search = { _, _, _ -> ranked },
            store = ScrapeStore(temp.newFolder()),
            // 不传 detailOf
        )
        val outcome = svc.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "dir", name = "凡人修仙传", files = files, sourceId = "quark",
            )
        )
        // 不该崩溃；判 LOW 就跳过，结果不是 Matched
        assertTrue("无详情能力时不该硬选，实际 $outcome", outcome !is ScrapeService.Outcome.Matched)
    }
}
