package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TmdbClient 的纯逻辑测试。
 *
 * ## 不打网络
 *
 * 只测 `parseSearch` / `score` / `rank` —— 这三个决定了「匹配得准不准」。
 * 真正发请求的部分（URL 拼接、错误处理）靠真机验证，不在单测里做，
 * 避免每次跑测试都打 TMDB 的接口。
 *
 * JSON 样本按 TMDB 真实响应结构手写。
 */
class TmdbClientTest {

    /** 造一个不联网的客户端，只用来跑纯逻辑。 */
    private fun client() = TmdbClient(credential = "test-key")

    // ============================================================ 解析

    @Test
    fun `解析剧集搜索结果 - 剧集用 name 和 first_air_date`() {
        val json = """
            {
              "page": 1,
              "results": [
                {
                  "id": 12345,
                  "name": "幻影任务",
                  "original_name": "VisionQuest",
                  "first_air_date": "2026-03-15",
                  "popularity": 88.5
                }
              ],
              "total_results": 1
            }
        """.trimIndent()

        val list = client().parseSearch(json, mediaType = 3)
        assertEquals(1, list.size)

        val c = list[0]
        assertEquals(12345, c.id)
        assertEquals("幻影任务", c.localizedName)
        assertEquals("VisionQuest", c.originalName)
        assertEquals(2026, c.year)
        assertEquals(3, c.mediaType)
        assertTrue(c.isTv)
    }

    @Test
    fun `解析电影搜索结果 - 电影用 title 和 release_date`() {
        val json = """
            {
              "results": [
                {
                  "id": 550,
                  "title": "搏击俱乐部",
                  "original_title": "Fight Club",
                  "release_date": "1999-10-15",
                  "popularity": 60.0
                }
              ]
            }
        """.trimIndent()

        val list = client().parseSearch(json, mediaType = 2)
        assertEquals(1, list.size)
        assertEquals("搏击俱乐部", list[0].localizedName)
        assertEquals("Fight Club", list[0].originalName)
        assertEquals(1999, list[0].year)
        assertEquals(2, list[0].mediaType)
    }

    @Test
    fun `original_name 缺失时回落到本地化名`() {
        /*
         * TMDB 对某些冷门条目可能不给 original_name。
         * 这时必须回落，否则候选会被当成空名丢掉 —— 那条结果就白拿了。
         */
        val json = """
            {"results":[{"id":1,"name":"某剧","first_air_date":"2020-01-01"}]}
        """.trimIndent()

        val list = client().parseSearch(json, mediaType = 3)
        assertEquals(1, list.size)
        assertEquals("某剧", list[0].originalName)
    }

    @Test
    fun `空结果不崩`() {
        assertEquals(0, client().parseSearch("""{"results":[]}""", 3).size)
        assertEquals(0, client().parseSearch("{}", 3).size)
        assertEquals(0, client().parseSearch("not json", 3).size)
        assertEquals(0, client().parseSearch("", 3).size)
    }

    @Test
    fun `日期不完整时年份为 null`() {
        val json = """{"results":[{"id":1,"name":"X","first_air_date":""}]}"""
        val list = client().parseSearch(json, 3)
        assertEquals(1, list.size)
        assertNull(list[0].year)
    }

    @Test
    fun `id 为 0 的条目被跳过`() {
        val json = """{"results":[{"id":0,"name":"bad"},{"id":5,"name":"good"}]}"""
        val list = client().parseSearch(json, 3)
        assertEquals(1, list.size)
        assertEquals(5, list[0].id)
    }

    // ============================================================ 打分

    @Test
    fun `原文名完全匹配得最高分`() {
        val c = client()
        val cand = TmdbClient.Candidate(
            id = 1,
            localizedName = "幻影任务",
            originalName = "VisionQuest",
            mediaType = 3,
            year = 2026,
            popularity = 10.0,
        )
        // 用英文名查：原文名精确命中
        val s = c.score("VisionQuest", 2026, cand)
        assertTrue("精确匹配 + 年份命中应该很高，实际 $s", s >= 140)
    }

    @Test
    fun `本地化名匹配也拿高分`() {
        val c = client()
        val cand = TmdbClient.Candidate(
            id = 1,
            localizedName = "幻影任务",
            originalName = "VisionQuest",
            mediaType = 3,
            year = 2026,
            popularity = 10.0,
        )
        // 用中文名查：原文名对不上，靠本地化名
        val s = c.score("幻影任务", 2026, cand)
        assertTrue("本地化名匹配也应该高分，实际 $s", s >= 130)
    }

    @Test
    fun `语言感知 - 英文查询不该因本地化名不同而落选`() {
        /*
         * 这是整个客户端最关键的一条。
         *
         * 场景：用户文件名是 `VisionQuest`，用 language=zh-CN 搜，
         * 返回 localizedName=幻影任务、originalName=VisionQuest。
         *
         * 如果比对只看 localizedName，分数会很低 → 误判成没搜到。
         * 必须靠 originalName 命中。
         */
        val c = client()
        val cand = TmdbClient.Candidate(
            id = 1,
            localizedName = "幻影任务",   // 和查询串完全无关
            originalName = "VisionQuest", // 真正对得上的
            mediaType = 3,
            year = 2026,
            popularity = 5.0,
        )
        val s = c.score("VisionQuest", null, cand)
        assertTrue("原文名匹配必须给高分（实际 $s）", s >= 100)
    }

    @Test
    fun `年份差一年仍可接受`() {
        val c = client()
        val cand = TmdbClient.Candidate(1, "X", "X", 2, 2020, 0.0)
        val same = c.score("X", 2020, cand)
        val off1 = c.score("X", 2021, cand)
        val off3 = c.score("X", 2023, cand)

        assertTrue("同年分最高", same > off1)
        assertTrue("差一年仍高于差三年", off1 > off3)
        assertTrue("差三年应该被扣分", off3 < same)
    }

    @Test
    fun `热度不能压倒年份`() {
        /*
         * 搜「Crash」的经典场景：
         *   · 1996 版，热度低
         *   · 2004 版，热度高
         *
         * 用户文件名写了 1996，就该选 1996 版。
         * 热度只在其他信号相同时打破平局，不能反超。
         */
        val c = client()
        val hot2004 = TmdbClient.Candidate(1, "Crash", "Crash", 2, 2004, 500.0)
        val cold1996 = TmdbClient.Candidate(2, "Crash", "Crash", 2, 1996, 5.0)

        val ranked = c.rank("Crash", 1996, listOf(hot2004, cold1996))
        assertEquals("1996 版应该排第一", 2, ranked[0].id)
    }

    @Test
    fun `没有年份时靠热度打破平局`() {
        val c = client()
        val hot = TmdbClient.Candidate(1, "X", "X", 2, 2020, 900.0)
        val cold = TmdbClient.Candidate(2, "X", "X", 2, 2020, 1.0)

        val ranked = c.rank("X", null, listOf(cold, hot))
        assertEquals("热度高的排前", 1, ranked[0].id)
    }

    @Test
    fun `互相包含给中等分`() {
        val c = client()
        val longer = TmdbClient.Candidate(1, "让子弹飞一会儿", "让子弹飞一会儿", 2, 2010, 0.0)
        val exact = TmdbClient.Candidate(2, "让子弹飞", "让子弹飞", 2, 2010, 0.0)

        val ranked = c.rank("让子弹飞", 2010, listOf(longer, exact))
        assertEquals("精确的应该压过包含的", 2, ranked[0].id)
    }

    @Test
    fun `大小写和空格不影响匹配`() {
        val c = client()
        val cand = TmdbClient.Candidate(1, "Fight Club", "Fight Club", 2, 1999, 0.0)
        val a = c.score("fight club", null, cand)
        val b = c.score("FIGHTCLUB", null, cand)
        val d = c.score("Fight.Club", null, cand)

        assertTrue(a >= 100)
        assertTrue(b >= 100)
        assertTrue(d >= 100)
    }

    @Test
    fun `中文标点不影响匹配`() {
        val c = client()
        val cand = TmdbClient.Candidate(1, "让子弹飞", "让子弹飞", 2, 2010, 0.0)
        val s = c.score("让子弹飞！", null, cand)
        assertTrue("中文感叹号应被忽略（实际 $s）", s >= 100)
    }

    // ============================================================ 季信息

    @Test
    fun `解析季列表`() {
        val json = """
            {
              "id": 1399,
              "name": "某某剧",
              "seasons": [
                {"season_number": 1, "episode_count": 10, "name": "第 1 季"},
                {"season_number": 2, "episode_count": 10, "name": "第 2 季"},
                {"season_number": 0, "episode_count": 3, "name": "特别篇"}
              ]
            }
        """.trimIndent()

        val list = client().parseSeasons(json)
        assertEquals(3, list.size)
        assertEquals(1, list[0].number)
        assertEquals(10, list[0].episodeCount)
        // 第 0 季是特别篇，TMDB 的惯例，不该被过滤掉（可能真有用）
        assertEquals(0, list[2].number)
    }

    @Test
    fun `季列表解析空值不崩`() {
        assertEquals(0, client().parseSeasons("{}").size)
        assertEquals(0, client().parseSeasons("bad").size)
        assertEquals(0, client().parseSeasons("""{"seasons":[]}""").size)
    }

    // ============================================================ 署名

    @Test
    fun `署名声明必须存在且非空`() {
        /*
         * TMDB 条款第 3 条是硬要求，不是「最好有」。
         * 这条测试防止有人把它删了或者改成空串。
         */
        assertNotNull(TmdbClient.ATTRIBUTION)
        assertTrue(TmdbClient.ATTRIBUTION.isNotEmpty())
        assertTrue(
            "声明里要提到 TMDB",
            TmdbClient.ATTRIBUTION.contains("TMDB"),
        )
    }

    // ============================================================ 主机降级

    @Test
    fun `主机 首选是无代理可达的那个`() {
        /*
         * ## 真机实测（2026-11，手机关掉代理）
         *
         * | 域名 | 结果 |
         * |---|---|
         * | api.tmdb.org | 200，1.1 秒 |
         * | api.themoviedb.org | 超时 15 秒 |
         *
         * 早先硬编码后者 —— 关掉代理后整个刮削不可用，
         * 真机上表现为「所有搜索都失败，但网络是好的」。
         */
        assertEquals(
            "首选必须是 api.tmdb.org（无代理可达）",
            "api.tmdb.org",
            TmdbClient.DEFAULT_HOSTS.first(),
        )
    }

    @Test
    fun `主机 备选里保留 themoviedb`() {
        // 有代理的环境下两者都通，保留它做兜底
        assertTrue(
            "备选里要有 api.themoviedb.org",
            TmdbClient.DEFAULT_HOSTS.contains("api.themoviedb.org"),
        )
    }

    @Test
    fun `主机 列表不重复且都是域名`() {
        val hosts = TmdbClient.DEFAULT_HOSTS
        assertEquals("不该有重复", hosts.size, hosts.distinct().size)
        hosts.forEach {
            assertTrue("「$it」不该带协议头", !it.startsWith("http"))
            assertTrue("「$it」不该带路径", !it.contains("/"))
        }
    }
}
