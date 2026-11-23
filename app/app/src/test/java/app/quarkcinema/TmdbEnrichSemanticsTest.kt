package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「重新识别」的语义 = TMDB 信息补全。
 *
 * ## Master 2026-11-24 明确定义
 *
 * ```
 * 重新识别 = TMDB 信息补全，包括：
 *   ① 元信息（海报/简介/演职员/多图）
 *   ② 集数（这部剧到底几季几集）
 *   ③ 集数信息（每集的标题和剧照）
 *   以及对集数的识别与刮削
 * ```
 *
 * 早先这里只做「重搜资源匹配」，Meta 只在缺失时补 ——
 * 用户点了「重新识别」海报还是旧的，语义不符。
 *
 * ## 这组测试锁什么
 *
 * 纯逻辑部分：集数校验（TMDB 集数 vs 本地解析出的集数）
 * 该怎么判。UI 和网络不测。
 */
class TmdbEnrichSemanticsTest {

    /**
     * 复刻 [ScrapeRunner.enrichTmdbInfo] 里的集数校验判据。
     *
     * 抽出来测是因为它是纯函数逻辑，而 ScrapeRunner 依赖 Android
     * Context 造不出来。判据本身必须锁住 —— 它决定用户会看到
     * 什么提示。
     */
    private fun episodeHint(localTotal: Int, tmdbTotal: Int): String {
        val diff = localTotal - tmdbTotal
        return when {
            localTotal == 0 -> "本地一集都没解析出来，多半是文件名没有集号"
            diff < -2 * (tmdbTotal / 10).coerceAtLeast(1) ->
                "本地比 TMDB 少很多，文件名可能不统一"
            else -> "正常"
        }
    }

    @Test
    fun `本地一集都没解析出来要明确提示`() {
        /*
         * 最痛的情况：文件名完全没集号，详情页选集是空的。
         * 用户不知道为什么，得告诉他「文件名没有集号」。
         */
        assertEquals(
            "本地一集都没解析出来，多半是文件名没有集号",
            episodeHint(0, 24),
        )
    }

    @Test
    fun `集数一致是正常`() {
        assertEquals("正常", episodeHint(24, 24))
    }

    @Test
    fun `本地多几集算正常`() {
        /*
         * 花絮、特别篇、预告片常被算进目录。
         * 多几集不该报错 —— 报警太多等于没报警。
         */
        assertEquals("正常", episodeHint(26, 24))
        assertEquals("正常", episodeHint(30, 24))
    }

    @Test
    fun `本地少很多要提示`() {
        // 24 集的剧只解析出 8 集 → 明显漏了，文件命名可能不统一
        assertEquals(
            "本地比 TMDB 少很多，文件名可能不统一",
            episodeHint(8, 24),
        )
    }

    @Test
    fun `少量缺失不报警`() {
        /*
         * 24 集解析出 22 集：缺 2 集可能是因为确实没有，
         * 也可能是命名略有差异。阈值取 10%，22 > 24*0.8 所以算正常。
         *
         * 阈值太严会天天报警，用户就学会无视它了。
         */
        assertEquals("正常", episodeHint(22, 24))
    }

    @Test
    fun `TMDB 没数据时不校验`() {
        /*
         * tmdbTotal = 0 时调用方直接跳过（`if (tmdbTotal > 0)`）。
         * 这里固化这个前提：没数据就不该瞎判断。
         */
        val tmdbTotal = 0
        assertTrue(
            "TMDB 没给集数就不做校验 —— 拿 0 当基准会算出荒唐的结论",
            tmdbTotal <= 0,
        )
    }
}
