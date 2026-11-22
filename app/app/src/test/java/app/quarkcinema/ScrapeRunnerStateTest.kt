package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 刮削执行器的状态机测试。
 *
 * ## 测什么
 *
 * [ScrapeRunner] 的引入是为了解决「刮削依赖前台」这个真机问题。
 * 核心是**状态与 UI 解耦** —— 状态活在 runner 里，UI 只是订阅者。
 *
 * 这里测状态相关的纯逻辑部分（不需要真网盘、真网络的部分）。
 * 真正的端到端验证靠真机。
 */
class ScrapeRunnerStateTest {

    // ============================================================ 状态语义

    @Test
    fun `空闲态不显示任何进度`() {
        val s: ScrapeRunner.State = ScrapeRunner.State.Idle

        // UI 的推导逻辑（与 MediaLibraryPage 里一致）
        val scanning = (s as? ScrapeRunner.State.Scanning)?.progress
        val syncing = (s as? ScrapeRunner.State.Syncing)?.progress
        val thinking = s is ScrapeRunner.State.Thinking

        assertTrue("空闲时不该有扫描进度", scanning == null)
        assertTrue("空闲时不该有同步进度", syncing == null)
        assertTrue("空闲时不该在思考", !thinking)
    }

    @Test
    fun `同步态只有同步进度`() {
        val s = ScrapeRunner.State.Syncing(
            DriveSync.Progress(3, 10, 50, "某目录")
        )

        assertTrue("应该有同步进度", (s as? ScrapeRunner.State.Syncing)?.progress != null)
        assertTrue("不该有扫描进度", (s as? ScrapeRunner.State.Scanning)?.progress == null)
    }

    @Test
    fun `扫描态只有扫描进度`() {
        val s = ScrapeRunner.State.Scanning(
            LibraryScanner.Progress(5, 100, "某目录", 2)
        )

        val p = (s as? ScrapeRunner.State.Scanning)?.progress
        assertEquals(5, p?.scanned)
        assertEquals(100, p?.total)
        assertEquals(2, p?.matched)
    }

    @Test
    fun `思考态带采纳数量`() {
        val s = ScrapeRunner.State.Thinking(done = 3, total = 8, note = "第 3/8 批", nativeCount = 9)

        val p = (s as? ScrapeRunner.State.Thinking)?.let { it.done to it.total }
        assertEquals(3 to 8, p)
        assertEquals("原生识别数要保留", 9, (s as ScrapeRunner.State.Thinking).nativeCount)
    }

    @Test
    fun `提议态带提议列表`() {
        val proposals = listOf(
            ScrapeTools.GroupProposal("剧A", listOf("d1"), 100, 3, "", 0.9f),
            ScrapeTools.GroupProposal("剧B", listOf("d2"), 200, 3, "", 0.8f),
        )
        val s: ScrapeRunner.State = ScrapeRunner.State.Proposing(proposals, nativeCount = 5)

        val got = (s as? ScrapeRunner.State.Proposing)?.proposals
        assertEquals(2, got?.size)
        assertEquals("剧A", got?.get(0)?.groupName)
    }

    @Test
    fun `完成态带结果`() {
        val s = ScrapeRunner.State.Done(
            mode = ScrapeMode.NATIVE,
            dirs = 195,
            works = 9,
            message = "扫描完成：195 个目录，识别出 9 部",
        )

        assertEquals(195, s.dirs)
        assertEquals(9, s.works)
        assertTrue("文案要说明结果", s.message.contains("9 部"))
    }

    @Test
    fun `失败态带原因`() {
        val s = ScrapeRunner.State.Failed("还没配置 AI，去设置里填一下")

        assertTrue(s.message.contains("设置"))
    }

    // ============================================================ 状态互斥

    @Test
    fun `任意时刻只有一个阶段`() {
        /*
         * 这是用密封类而不是一堆散字段的核心收益。
         *
         * 早先有 `scanProgress` / `syncProgress` / `aiRunning` /
         * `aiMessage` / `aiProposals` 五个独立状态，可以出现
         * 「aiRunning=true 但两个进度都是 null」这种自相矛盾的组合。
         *
         * 密封类从类型上就排除了那种情况 —— 每个 State 只携带
         * 自己那个阶段的字段。
         */
        val all: List<ScrapeRunner.State> = listOf(
            ScrapeRunner.State.Idle,
            ScrapeRunner.State.Syncing(DriveSync.Progress(0, 0, 0, "")),
            ScrapeRunner.State.Scanning(LibraryScanner.Progress(0, 0, "", 0)),
            ScrapeRunner.State.Thinking(0, 0, "", 0),
            ScrapeRunner.State.Proposing(emptyList(), 0),
            ScrapeRunner.State.Done(ScrapeMode.NATIVE, 0, 0, ""),
            ScrapeRunner.State.Failed(""),
            ScrapeRunner.State.Cancelled,
        )

        // 每个状态都能被 when 穷举，且只匹配一个分支
        for (s in all) {
            var hits = 0
            when (s) {
                is ScrapeRunner.State.Idle -> hits++
                is ScrapeRunner.State.Syncing -> hits++
                is ScrapeRunner.State.Scanning -> hits++
                is ScrapeRunner.State.Thinking -> hits++
                is ScrapeRunner.State.Proposing -> hits++
                is ScrapeRunner.State.Done -> hits++
                is ScrapeRunner.State.Failed -> hits++
                is ScrapeRunner.State.Cancelled -> hits++
            }
            assertEquals("每个状态只该命中一个分支", 1, hits)
        }
    }

    @Test
    fun `运行中的状态集合`() {
        /*
         * 「运行中」= 用户该看到 spinner 且按钮显示「停止」。
         *
         * Syncing / Scanning / Thinking 三个算 —— 它们都是
         * 刮削流程的一部分。
         *
         * 注意 Syncing 也必须算：早先只看 scanProgress，
         * 同步阶段按钮还是「刮削」，点下去会重复启动。
         */
        fun isRunning(s: ScrapeRunner.State): Boolean = when (s) {
            is ScrapeRunner.State.Syncing,
            is ScrapeRunner.State.Scanning,
            is ScrapeRunner.State.Thinking,
            -> true
            else -> false
        }

        assertTrue(isRunning(ScrapeRunner.State.Syncing(DriveSync.Progress(0, 0, 0, ""))))
        assertTrue(isRunning(ScrapeRunner.State.Scanning(LibraryScanner.Progress(0, 0, "", 0))))
        assertTrue(isRunning(ScrapeRunner.State.Thinking(0, 0, "", 0)))

        assertTrue("空闲不算运行中", !isRunning(ScrapeRunner.State.Idle))
        assertTrue("完成不算运行中", !isRunning(ScrapeRunner.State.Done(ScrapeMode.NATIVE, 0, 0, "")))
        assertTrue("失败不算运行中", !isRunning(ScrapeRunner.State.Failed("")))
        assertTrue("取消不算运行中", !isRunning(ScrapeRunner.State.Cancelled))
        assertTrue("等确认不算运行中（AI 已跑完）", !isRunning(ScrapeRunner.State.Proposing(emptyList(), 0)))
    }

    // ============================================================ 文案推导

    @Test
    fun `同步态文案明确指出阶段`() {
        // UI 里 `aiMessage` 的推导逻辑
        fun messageOf(s: ScrapeRunner.State): String? = when (s) {
            is ScrapeRunner.State.Syncing -> "正在同步网盘结构…"
            is ScrapeRunner.State.Thinking ->
                if (s.total > 0) "第二步：AI 分析 ${s.done}/${s.total} 批" else "第二步：${s.note}"
            is ScrapeRunner.State.Done -> s.message
            is ScrapeRunner.State.Failed -> s.message
            is ScrapeRunner.State.Cancelled -> "已取消"
            else -> null
        }

        assertEquals(
            "正在同步网盘结构…",
            messageOf(ScrapeRunner.State.Syncing(DriveSync.Progress(0, 0, 0, ""))),
        )
        assertEquals(
            "第二步：AI 分析 3/8 批",
            messageOf(ScrapeRunner.State.Thinking(3, 8, "第 3/8 批", 9)),
        )
        assertEquals("已取消", messageOf(ScrapeRunner.State.Cancelled))
    }

    @Test
    fun `扫描态不重复显示文案`() {
        /*
         * 扫描阶段的进度由专门的进度条组件显示（带目录数、已识别数）。
         * 如果 `aiMessage` 也对 Scanning 返回文字，会出现两句重复。
         */
        fun messageOf(s: ScrapeRunner.State): String? = when (s) {
            is ScrapeRunner.State.Syncing -> "正在同步网盘结构…"
            is ScrapeRunner.State.Thinking -> "思考中"
            is ScrapeRunner.State.Done -> s.message
            is ScrapeRunner.State.Failed -> s.message
            is ScrapeRunner.State.Cancelled -> "已取消"
            else -> null
        }

        assertEquals(
            "扫描态不该由 aiMessage 出文案",
            null,
            messageOf(ScrapeRunner.State.Scanning(LibraryScanner.Progress(0, 0, "", 0))),
        )
    }
}
