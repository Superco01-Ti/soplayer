package app.soplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AI 编排层的解析测试。
 *
 * ## 为什么这块最该测
 *
 * 我们用的是**结构化文本协议**（不是 function calling），
 * 好处是任何模型都能用，坏处是**模型不会严格按格式输出**：
 *
 * ```
 * 可能加粗：     **GROUP 幻视任务 (2026) | 213375 | ...**
 * 可能用中文冒号：GROUP: 幻视任务 (2026) | ...
 * 可能包代码块：  ```GROUP ...```
 * 可能加列表符号：- GROUP ...
 * ```
 *
 * 严格解析会把好好的回复全丢掉 —— 表现是「AI 明明答了，
 * 但一个提议都没记下来」，极难排查。
 */
class AiScrapeOrchestratorTest {

    /*
     * 解析是纯函数（输入文本、输出动作），所以不需要构造
     * AiConfig（那个要 Context，JVM 单测拿不到）。
     */
    private fun parse(text: String) = AiScrapeOrchestrator.parseActionsImpl(text)

    // ============================================================ 基础解析

    @Test
    fun `解析 DONE`() {
        val actions = parse("DONE")
        assertEquals(1, actions.size)
        assertTrue(actions[0] is AiScrapeOrchestrator.Action.Done)
    }

    @Test
    fun `解析 LOOK`() {
        val actions = parse("LOOK abc123")
        assertEquals(1, actions.size)
        val a = actions[0] as AiScrapeOrchestrator.Action.Look
        assertEquals("abc123", a.fid)
    }

    @Test
    fun `解析 SEARCH 完整参数`() {
        val actions = parse("SEARCH 幻视任务 | tv | 2026")
        val a = actions[0] as AiScrapeOrchestrator.Action.Search
        assertEquals("幻视任务", a.query)
        assertTrue("应该识别为剧集", a.isTv)
        assertEquals(2026, a.year)
    }

    @Test
    fun `解析 SEARCH 电影`() {
        val actions = parse("SEARCH The Voyeurs | movie | 2021")
        val a = actions[0] as AiScrapeOrchestrator.Action.Search
        assertEquals("The Voyeurs", a.query)
        assertTrue("应该是电影", !a.isTv)
        assertEquals(2021, a.year)
    }

    @Test
    fun `解析 SEARCH 省略年份`() {
        val actions = parse("SEARCH 谷雨 | tv")
        val a = actions[0] as AiScrapeOrchestrator.Action.Search
        assertEquals("谷雨", a.query)
        assertEquals(null, a.year)
    }

    @Test
    fun `解析 DETAIL`() {
        val actions = parse("DETAIL 213375 | 3")
        val a = actions[0] as AiScrapeOrchestrator.Action.Detail
        assertEquals(213375, a.tmdbId)
        assertEquals(3, a.mediaType)
    }

    @Test
    fun `解析 GROUP 完整`() {
        val line = "GROUP 幻视任务 (2026) | 213375 | 3 | dA,dB,dC | 0.92 | 三个目录文件名一致"
        val actions = parse(line)
        val a = actions[0] as AiScrapeOrchestrator.Action.Group
        assertEquals("幻视任务 (2026)", a.name)
        assertEquals(213375, a.tmdbId)
        assertEquals(3, a.mediaType)
        assertEquals(listOf("dA", "dB", "dC"), a.fids)
        assertEquals(0.92f, a.confidence, 0.001f)
        assertEquals("三个目录文件名一致", a.reason)
    }

    @Test
    fun `解析 GROUP 缺把握度和理由`() {
        // 只有四个字段也要能解析，用默认值兜
        val actions = parse("GROUP 某剧 (2024) | 100 | 3 | d1,d2")
        val a = actions[0] as AiScrapeOrchestrator.Action.Group
        assertEquals("某剧 (2024)", a.name)
        assertEquals(listOf("d1", "d2"), a.fids)
        assertEquals("默认把握度", 0.6f, a.confidence, 0.001f)
    }

    // ============================================================ 容错

    @Test
    fun `容错 markdown 加粗`() {
        val actions = parse("**GROUP 某剧 (2024) | 100 | 3 | d1 | 0.9 | 理由**")
        assertEquals(1, actions.size)
        val a = actions[0] as AiScrapeOrchestrator.Action.Group
        assertEquals("某剧 (2024)", a.name)
        assertEquals(listOf("d1"), a.fids)
    }

    @Test
    fun `容错列表符号`() {
        val actions = parse("- LOOK abc")
        assertEquals(1, actions.size)
        assertEquals("abc", (actions[0] as AiScrapeOrchestrator.Action.Look).fid)
    }

    @Test
    fun `容错代码块标记`() {
        val text = """
            ```
            LOOK xyz
            DONE
            ```
        """.trimIndent()
        val actions = parse(text)
        assertEquals(2, actions.size)
        assertEquals("xyz", (actions[0] as AiScrapeOrchestrator.Action.Look).fid)
    }

    @Test
    fun `容错中文冒号`() {
        val actions = parse("LOOK：abc")
        assertEquals(1, actions.size)
        assertEquals("abc", (actions[0] as AiScrapeOrchestrator.Action.Look).fid)
    }

    @Test
    fun `容错小写动作名`() {
        val actions = parse("look abc")
        assertEquals(1, actions.size)
        assertTrue(actions[0] is AiScrapeOrchestrator.Action.Look)
    }

    @Test
    fun `容错多余空行和缩进`() {
        val text = "\n\n   LOOK  abc   \n\n  DONE  \n\n"
        val actions = parse(text)
        assertEquals(2, actions.size)
    }

    // ============================================================ 边界

    @Test
    fun `空回复解析为空`() {
        assertTrue(parse("").isEmpty())
        assertTrue(parse("   \n\n  ").isEmpty())
    }

    @Test
    fun `纯闲聊不产生动作`() {
        // AI 可能输出分析文字而不是动作 —— 不该误判
        val text = "这些目录看起来都是同一部剧的不同版本，我认为应该合并。"
        assertTrue(parse(text).isEmpty())
    }

    @Test
    fun `非法 GROUP 被丢弃`() {
        // tmdbId 不是数字 → 垃圾输出，丢弃（不能当「未验证」放行）
        assertTrue(parse("GROUP 某剧 | abc | 3 | d1").isEmpty())
        // 成员为空
        assertTrue(parse("GROUP 某剧 | 100 | 3 | ").isEmpty())
        // 字段不够
        assertTrue(parse("GROUP 某剧 | 100").isEmpty())
    }

    @Test
    fun `tmdbId 为 0 是合法的未验证提议`() {
        /*
         * ## 为什么 0 要合法（真机场景）
         *
         * TMDB 在国内需要代理。无代理时 AI 只能靠自己的知识判断，
         * 那时它不知道 tmdbId —— 让它填 0 表示「没验证过」。
         *
         * 早先要求 `id > 0`，这类提议会被丢弃 ——
         * 结果是无代理环境下 AI 跑完一轮什么提议都没有。
         */
        val actions = parse("GROUP 某剧 (2024) | 0 | 3 | d1,d2 | 0.45 | 仅凭文件名推断，未验证")
        assertEquals(1, actions.size)
        val a = actions[0] as AiScrapeOrchestrator.Action.Group
        assertEquals("某剧 (2024)", a.name)
        assertEquals(0, a.tmdbId)
        assertEquals(listOf("d1", "d2"), a.fids)
    }

    @Test
    fun `未验证提议能区分出来`() {
        /*
         * 界面要把「验证过的」和「未验证的」分开展示 ——
         * 前者可以直接用，后者要用户自己看文件名确认。
         */
        val verified = ScrapeTools.GroupProposal(
            groupName = "某剧", memberFids = listOf("d1"),
            tmdbId = 100, mediaType = 3, reason = "", confidence = 0.9f,
        )
        val unverified = verified.copy(tmdbId = 0)

        assertTrue("有 tmdbId 算验证过", verified.isVerified)
        assertTrue("tmdbId=0 算未验证", !unverified.isVerified)
    }

    @Test
    fun `非法 DETAIL 被丢弃`() {
        assertTrue(parse("DETAIL abc | 3").isEmpty())
        assertTrue(parse("DETAIL 0 | 3").isEmpty())
    }

    @Test
    fun `非法 SEARCH 被丢弃`() {
        assertTrue(parse("SEARCH  | tv").isEmpty())
    }

    @Test
    fun `多个动作按顺序解析`() {
        val text = """
            SEARCH 幻视任务 | tv | 2026
            DETAIL 213375 | 3
            GROUP 幻视任务 (2026) | 213375 | 3 | dA,dB | 0.9 | 文件名一致
            DONE
        """.trimIndent()
        val actions = parse(text)
        assertEquals(4, actions.size)
        assertTrue(actions[0] is AiScrapeOrchestrator.Action.Search)
        assertTrue(actions[1] is AiScrapeOrchestrator.Action.Detail)
        assertTrue(actions[2] is AiScrapeOrchestrator.Action.Group)
        assertTrue(actions[3] is AiScrapeOrchestrator.Action.Done)
    }

    @Test
    fun `GROUP 成员带空格也能解析`() {
        val actions = parse(
            "GROUP 某剧 (2024) | 100 | 3 | d1, d2 , d3 | 0.8 | 理由"
        )
        val a = actions[0] as AiScrapeOrchestrator.Action.Group
        assertEquals(listOf("d1", "d2", "d3"), a.fids)
    }

    // ============================================================ 改绑 / 拆开
    /*
     * Master 要求：AI 不仅提议合并，还要能提议「删」和「改」。
     *
     * 这两个动作是破坏性的（会动已有绑定），解析错一条，
     * 用户可能就被引导着接受一条错误的拆散 —— 必须钉住。
     */

    @Test
    fun `解析 REBIND 完整`() {
        val actions = parse(
            "REBIND d1 | 火旺 (2026) | 261305 | 3 | 0.83 | 认成旧版了，按年份应是 2026 这部"
        )
        val a = actions[0] as AiScrapeOrchestrator.Action.Rebind
        assertEquals("d1", a.fid)
        assertEquals("火旺 (2026)", a.name)
        assertEquals(261305, a.tmdbId)
        assertEquals(3, a.mediaType)
        assertEquals(0.83f, a.confidence, 0.001f)
        assertTrue(a.reason.contains("旧版"))
    }

    @Test
    fun `REBIND 的 tmdbId 必须是有效正数`() {
        /*
         * 与 GROUP 不同：GROUP 允许 tmdbId=0（表示未验证）。
         * 但 REBIND 的语义就是「改到某个确定的作品」——
         * tmdbId=0 或非法都没有意义，必须整条丢弃。
         */
        assertTrue(parse("REBIND d1 | 某剧 | 0 | 3 | 0.8 | 理由").isEmpty())
        assertTrue(parse("REBIND d1 | 某剧 | abc | 3 | 0.8 | 理由").isEmpty())
        assertTrue(parse("REBIND | 某剧 | 123 | 3 | 0.8 | 理由").isEmpty())  /* fid 空 */
    }

    @Test
    fun `解析 UNGROUP 完整`() {
        val actions = parse("UNGROUP d1,d2 | 0.91 | 这两部是不同的剧，被并成了一部")
        val a = actions[0] as AiScrapeOrchestrator.Action.Ungroup
        assertEquals(listOf("d1", "d2"), a.fids)
        assertEquals(0.91f, a.confidence, 0.001f)
        assertTrue(a.reason.contains("不同的剧"))
    }

    @Test
    fun `UNGROUP 缺把握度用默认值`() {
        // 模型可能只给 fid 和理由，把握度缺省不该整条丢掉
        val actions = parse("UNGROUP d1 | 拆开")
        val a = actions[0] as AiScrapeOrchestrator.Action.Ungroup
        assertEquals(listOf("d1"), a.fids)
        assertEquals(0.6f, a.confidence, 0.001f)
    }

    @Test
    fun `UNGROUP 空成员被丢弃`() {
        assertTrue(parse("UNGROUP  | 0.9 | 理由").isEmpty())
        assertTrue(parse("UNGROUP , , | 0.9 | 理由").isEmpty())
    }

    @Test
    fun `三种动作能在同一回复里共存`() {
        val actions = parse(
            """
            GROUP 某剧 (2024) | 100 | 3 | d1,d2 | 0.8 | 合并
            REBIND d3 | 另一部 | 200 | 3 | 0.9 | 认错了
            UNGROUP d4,d5 | 0.7 | 不该并在一起
            DONE
            """.trimIndent()
        )
        assertEquals(4, actions.size)
        assertTrue(actions[0] is AiScrapeOrchestrator.Action.Group)
        assertTrue(actions[1] is AiScrapeOrchestrator.Action.Rebind)
        assertTrue(actions[2] is AiScrapeOrchestrator.Action.Ungroup)
        assertTrue(actions[3] is AiScrapeOrchestrator.Action.Done)
    }
}
