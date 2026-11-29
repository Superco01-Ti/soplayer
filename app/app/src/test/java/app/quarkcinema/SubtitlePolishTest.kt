package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * AI 字幕优化的算法测试。
 *
 * 三条不可动摇的约束各有一组用例：
 * 1. 时间轴原样保留
 * 2. 行数不符整批回退（绝不错行）
 * 3. SDH 行整条删除、不留空 cue
 */
class SubtitlePolishTest {

    // ---------------------------------------------------------- 格式转换

    @Test
    fun `vtt 解析与回写保持时间轴`() {
        val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\n你好\n\n00:00:04.000 --> 00:00:06.000\n世界\n"
        val cues = SubtitleFormat.splitVtt(vtt)
        assertEquals(2, cues.size)
        assertEquals("00:00:01.000 --> 00:00:03.000", cues[0].timing)
        assertEquals("你好", cues[0].text)
        assertEquals("00:00:04.000 --> 00:00:06.000", cues[1].timing)

        val back = SubtitleFormat.joinVtt(cues)
        assertTrue(back.startsWith("WEBVTT"))
        assertTrue(back.contains("00:00:01.000 --> 00:00:03.000\n你好"))
        assertTrue(back.contains("00:00:04.000 --> 00:00:06.000\n世界"))
    }

    @Test
    fun `srt 转 vtt 把逗号换成点`() {
        val srt = "1\n00:00:01,500 --> 00:00:03,000\nHello\n\n2\n00:00:04,000 --> 00:00:05,000\nWorld\n"
        val vtt = SubtitleFormat.srtToVtt(srt)
        assertTrue(vtt.startsWith("WEBVTT"))
        assertTrue(vtt.contains("00:00:01.500 --> 00:00:03.000"))
        assertFalse(vtt.contains("00:00:01,500"))
        assertEquals(2, SubtitleFormat.splitVtt(vtt).size)
    }

    @Test
    fun `ass 转 vtt 去特效标签并保留逗号文本`() {
        val ass = """
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\an8}你好，世界
        """.trimIndent()
        val vtt = SubtitleFormat.assToVtt(ass)
        val cues = SubtitleFormat.splitVtt(vtt)
        assertEquals(1, cues.size)
        assertEquals("00:00:01.000 --> 00:00:03.000", cues[0].timing)
        /* 文本里的中文逗号必须留着 —— 切字段只能切前 9 个 */
        assertEquals("你好，世界", cues[0].text)
        assertFalse(cues[0].text.contains("an8"))
    }

    @Test
    fun `二级时间戳补零到毫秒`() {
        val ass = """
            Dialogue: 0,0:01:02.5,0:01:04.30,Default,,0,0,0,,测试
        """.trimIndent()
        val cues = SubtitleFormat.splitVtt(SubtitleFormat.assToVtt(ass))
        assertEquals(1, cues.size)
        assertEquals("00:01:02.500 --> 00:01:04.300", cues[0].timing)
    }

    // ---------------------------------------------------------- 输出解析

    @Test
    fun `解析会剥掉编号与代码块包裹`() {
        val reply = "```\n1. 这主意不错\n2. 你根本不懂\n```"
        val lines = SubtitlePolish.parseReply(reply, 2)
        assertNotNull(lines)
        assertEquals(listOf("这主意不错", "你根本不懂"), lines)
    }

    @Test
    fun `解析会丢掉解释性前缀`() {
        val reply = "以下是校对结果\n1. 甲\n2. 乙"
        val lines = SubtitlePolish.parseReply(reply, 2)
        assertNotNull(lines)
        assertEquals(listOf("甲", "乙"), lines)
    }

    @Test
    fun `行数不符返回 null 而不是硬凑`() {
        /* 少一行 */
        assertNull(SubtitlePolish.parseReply("1. 甲\n2. 乙", 3))
        /* 多一行 */
        assertNull(SubtitlePolish.parseReply("1. 甲\n2. 乙\n3. 丙", 2))
    }

    @Test
    fun `台词以注意开头时不能被当成解释句删掉`() {
        /*
         * 真机 bug 回归：优化报「全部批次失败」。
         *
         * 早先 parseReply 逐行过滤以「以下是 / 注意 / 输出 / 示例」开头的行，
         * 可这些本来就是常见台词开头 —— 一删就少一行，行数对不上，
         * 整批回退，用户看到的就是「全部批次失败」。
         *
         * 现在只在行数**超出**时才丢首行解释句。
         */
        val reply = "注意！他来了\n输出功率不足\n示例代码"
        val lines = SubtitlePolish.parseReply(reply, 3)
        assertNotNull("三行台词不应被当成解释句删掉", lines)
        assertEquals(listOf("注意！他来了", "输出功率不足", "示例代码"), lines)
    }

    @Test
    fun `行数超出时才丢掉首行解释句`() {
        val reply = "以下是校对结果\n注意！他来了\n输出功率不足"
        val lines = SubtitlePolish.parseReply(reply, 2)
        assertNotNull(lines)
        assertEquals(listOf("注意！他来了", "输出功率不足"), lines)
    }

    // ---------------------------------------------------------- 主流程

    private fun cues(vararg texts: String): List<SubtitleFormat.Cue> =
        texts.mapIndexed { i, t ->
            val s = i * 3
            SubtitleFormat.Cue(
                timing = String.format("00:00:%02d.000 --> 00:00:%02d.000", s, s + 2),
                text = t,
            )
        }

    @Test
    fun `正常改写并保持时间轴不变`() = runBlocking {
        val input = cues("I think this is a good idea", "You have no idea")
        val llm = SubtitlePolish.LlmCall { _, _ -> "1. 这主意不错\n2. 你根本不懂" }
        val r = SubtitlePolish.polish(llm, input)

        assertEquals(2, r.total)
        assertEquals(2, r.changed)
        assertEquals(0, r.skipped)
        assertEquals(0, r.failedBatches)
        assertEquals("这主意不错", r.cues[0].text)
        /* 时间轴必须与输入逐字相同 */
        assertEquals(input[0].timing, r.cues[0].timing)
        assertEquals(input[1].timing, r.cues[1].timing)
    }

    @Test
    fun `SKIP 标记的行整条删除且不产生空 cue`() = runBlocking {
        val input = cues("[door slams]", "Get down!", "[music playing]")
        val llm = SubtitlePolish.LlmCall { _, _ -> "1. [SKIP]\n2. 趴下！\n3. [skip]" }
        val r = SubtitlePolish.polish(llm, input)

        assertEquals(2, r.skipped)
        assertEquals(1, r.changed)
        /* 原 3 条，删掉 2 条只剩 1 条，且没有空文本 cue */
        assertEquals(1, r.cues.count { !it.removed })
        val vtt = r.toVtt()
        assertFalse(vtt.contains("[SKIP]"))
        assertFalse(vtt.contains("\n\n\n"))   // 不留空块
        assertTrue(vtt.contains("趴下！"))
    }

    @Test
    fun `模型报错时整批保留原文并记下首个错误`() = runBlocking {
        val input = cues("甲", "乙")
        val llm = SubtitlePolish.LlmCall { _, _ -> throw IllegalStateException("HTTP 401") }
        val r = SubtitlePolish.polish(llm, input)

        assertEquals(1, r.failedBatches)
        assertEquals("HTTP 401", r.firstError)
        /* 原文一字未改 */
        assertEquals(listOf("甲", "乙"), r.cues.map { it.text })
    }

    @Test
    fun `行数不符时整批回退 不让字幕错位`() = runBlocking {
        val input = cues("甲", "乙", "丙")
        /* 只回两行 —— 若硬凑就会让「乙」吃到「丙」的内容 */
        val llm = SubtitlePolish.LlmCall { _, _ -> "1. 改甲\n2. 改乙" }
        val r = SubtitlePolish.polish(llm, input)

        assertEquals(1, r.failedBatches)
        assertEquals(listOf("甲", "乙", "丙"), r.cues.map { it.text })
    }

    @Test
    fun `超过一批会被拆开并逐批回调`() = runBlocking {
        val n = SubtitlePolish.BATCH_SIZE + 5
        val input = cues(*Array(n) { "line $it" })
        var calls = 0
        val seen = mutableListOf<SubtitlePolish.BatchInfo>()
        val llm = SubtitlePolish.LlmCall { prompt, _ ->
            calls++
            /* 按提示词里的编号数量回同样多的行 */
            val count = Regex("""^(\d+)\. """, RegexOption.MULTILINE)
                .findAll(prompt).count { true }
            (1..count).joinToString("\n") { "改 $it" }
        }
        val r = SubtitlePolish.polish(llm, input, onBatch = { seen.add(it) })

        assertEquals(2, calls)
        assertEquals(n, r.total)
        assertEquals(2, seen.size)
        assertEquals(1, seen[0].index)
        assertEquals(2, seen[1].index)
    }

    @Test
    fun `取消后不再跑后续批次`() = runBlocking {
        val n = SubtitlePolish.BATCH_SIZE * 3
        val input = cues(*Array(n) { "line $it" })
        var calls = 0
        val llm = SubtitlePolish.LlmCall { prompt, _ ->
            calls++
            val count = Regex("""^(\d+)\. """, RegexOption.MULTILINE).findAll(prompt).count { true }
            (1..count).joinToString("\n") { "改 $it" }
        }
        var done = 0
        val r = SubtitlePolish.polish(
            llm, input,
            onBatch = { done++ },
            /* 第一批之后就叫停 */
            shouldStop = { calls >= 1 },
        )

        assertTrue(r.cancelled)
        assertEquals(1, calls)
        assertEquals(1, done)
    }

    @Test
    fun `提示词包含编号与删除标记约定`() {
        val batch = cues("hello", "bye")
        val prompt = SubtitlePolish.buildPrompt(batch, emptyList(), emptyList())
        assertTrue(prompt.contains("1. hello"))
        assertTrue(prompt.contains("2. bye"))
        assertTrue(prompt.contains(SubtitlePolish.SKIP_MARKER))
        assertTrue(prompt.contains("输出 2 行"))
        /* 规则必须在正文之前（模型对末尾更敏感） */
        assertTrue(prompt.indexOf("你是资深影视字幕译者") < prompt.indexOf("1. hello"))
    }

    @Test
    fun `上下文只作参考 不计入处理条数`() {
        val before = cues("上文一", "上文二")
        val batch = cues("要处理")
        val after = cues("下文一")
        val prompt = SubtitlePolish.buildPrompt(batch, before, after)
        assertTrue(prompt.contains("(上文) 上文一"))
        assertTrue(prompt.contains("(下文) 下文一"))
        assertTrue(prompt.contains("输出 1 行"))
    }

    @Test
    fun `二进制字幕不当作文本处理`() {
        /* PGS 这类二进制字幕含 NUL，不能送进 AI */
        assertFalse(SubtitleFormat.looksText("abc\u0000def"))
        assertTrue(SubtitleFormat.looksText("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n你好"))
    }
}
