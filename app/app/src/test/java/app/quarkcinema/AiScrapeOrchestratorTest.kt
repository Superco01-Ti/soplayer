package app.quarkcinema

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
        // tmdbId 不是数字
        assertTrue(parse("GROUP 某剧 | abc | 3 | d1").isEmpty())
        // 成员为空
        assertTrue(parse("GROUP 某剧 | 100 | 3 | ").isEmpty())
        // 字段不够
        assertTrue(parse("GROUP 某剧 | 100").isEmpty())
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
}
