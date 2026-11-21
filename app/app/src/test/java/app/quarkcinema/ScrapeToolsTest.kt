package app.quarkcinema

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AI 工具集的测试。
 *
 * ## 测什么
 *
 * AI 能调的工具是有边界的，边界必须由代码保证 ——
 * 不能靠提示词让 AI「自己克制」。
 *
 * 最重要的三条：
 *   1. **预算硬闸门**：用完就拒绝，不能无限搜
 *   2. **提议只写内存**：不能偷偷改用户的网盘
 *   3. **没凭证时明确报错**：不能静默返回空
 */
class ScrapeToolsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun index(): DriveIndex {
        val dir = temp.newFolder()
        return DriveIndex(dir)
    }

    private fun dirEntry(fid: String, name: String) = DriveEntry(
        fid = fid, fidToken = "", name = name, size = 0, isDir = true,
    )

    private fun fileEntry(fid: String, name: String) = DriveEntry(
        fid = fid, fidToken = "", name = name, size = 100, isDir = false,
    )

    // ============================================================ 预算

    @Test
    fun `预算 搜索次数用完就拒绝`() = runBlocking {
        /*
         * ## 为什么这是最重要的一条
         *
         * AI 会重试。一个目录搜不到，它可能换三种关键词、
         * 再试中英文各一次。195 个目录这么搞就是上千次请求，
         * TMDB 免费额度瞬间打光。
         *
         * 必须由代码硬拦，不能靠提示词说「请节约」。
         */
        val idx = index()
        val tools = ScrapeTools(idx, tmdb = null)
            .withBudget(ScrapeTools.Budget(searchesLeft = 2, detailsLeft = 0))

        // 没有 tmdb 时会先报「没凭证」，所以这里只测预算本身的计数
        val b = ScrapeTools.Budget(searchesLeft = 2, detailsLeft = 0)
        assertTrue(b.useSearch())
        assertTrue(b.useSearch())
        assertTrue("第三次该被拒绝", !b.useSearch())
    }

    @Test
    fun `预算 详情次数独立计算`() {
        val b = ScrapeTools.Budget(searchesLeft = 0, detailsLeft = 1)
        assertTrue("搜索没了", !b.useSearch())
        assertTrue("详情还有", b.useDetail())
        assertTrue("详情用完了", !b.useDetail())
    }

    @Test
    fun `预算 exhausted 判定`() {
        assertTrue(!ScrapeTools.Budget(1, 1).exhausted)
        assertTrue(ScrapeTools.Budget(0, 0).exhausted)
        assertTrue("只要还有一种没用完就不算枯竭", !ScrapeTools.Budget(0, 5).exhausted)
    }

    @Test
    fun `没有 TMDB 凭证时明确报错`() = runBlocking {
        /*
         * 不能静默返回空列表 —— 那会让 AI 以为「搜了但没结果」，
         * 于是反复换关键词重试，把预算烧光。
         */
        val idx = index()
        val tools = ScrapeTools(idx, tmdb = null)
            .withBudget(ScrapeTools.Budget())

        val r = tools.searchTmdb("某剧", isTv = true)
        assertTrue("应该是失败", !r.isOk)
        assertTrue(
            "错误信息要说明原因",
            r.error!!.contains("TMDB"),
        )
    }

    // ============================================================ 看网盘

    @Test
    fun `列目录 从映射表读`() {
        val idx = index()
        idx.putReal(
            "0",
            listOf(dirEntry("d1", "来自：分享"), fileEntry("f1", "电影.mp4")),
            1L,
        )
        val tools = ScrapeTools(idx, tmdb = null)

        val r = tools.listDir("0")
        assertTrue(r.isOk)
        @Suppress("UNCHECKED_CAST")
        val list = r.data as List<Map<String, Any>>
        assertEquals(2, list.size)
        assertEquals("来自：分享", list[0]["name"])
    }

    @Test
    fun `列目录 空目录给出原因`() {
        val idx = index()
        val tools = ScrapeTools(idx, tmdb = null)

        val r = tools.listDir("不存在")
        assertTrue(!r.isOk)
        assertTrue(
            "要说清是没同步还是真的空",
            r.error!!.contains("同步"),
        )
    }

    @Test
    fun `全部音视频 只返回媒体文件`() {
        val idx = index()
        idx.putReal(
            "0",
            listOf(
                fileEntry("v1", "电影A.mp4"),
                fileEntry("v2", "剧集B.mkv"),
                fileEntry("t1", "字幕.srt"),
            ),
            1L,
        )
        val tools = ScrapeTools(idx, tmdb = null)

        val r = tools.allMedia()
        @Suppress("UNCHECKED_CAST")
        val list = r.data as List<Map<String, Any>>
        assertEquals(2, list.size)
    }

    // ============================================================ 提议

    @Test
    fun `提议 只写内存不落盘`() {
        /*
         * ## 最关键的约束
         *
         * AI 提议「把这些目录聚成一部剧」时，绝不能直接改网盘。
         *
         * 这个测试验证：提议只进内存，`DriveIndex` 完全没变。
         */
        val idx = index()
        idx.putReal("0", listOf(dirEntry("dA", "A"), dirEntry("dB", "B")), 1L)
        val before = idx.count()

        val tools = ScrapeTools(idx, tmdb = null)
        tools.proposeGroup(
            ScrapeTools.GroupProposal(
                groupName = "某剧 (2024)",
                memberFids = listOf("dA", "dB"),
                tmdbId = 100,
                mediaType = 3,
                reason = "两个目录文件名一致",
                confidence = 0.9f,
            )
        )

        assertEquals("映射表不该被改", before, idx.count())
        assertTrue("真实节点还在", idx.node("dA") != null)
        assertEquals("提议记下来了", 1, tools.proposals().size)
    }

    @Test
    fun `提议 空成员被拒绝`() {
        val tools = ScrapeTools(index(), tmdb = null)
        val r = tools.proposeGroup(
            ScrapeTools.GroupProposal("X", emptyList(), 1, 3, "理由", 0.9f)
        )
        assertTrue(!r.isOk)
    }

    @Test
    fun `提议 空名字被拒绝`() {
        val tools = ScrapeTools(index(), tmdb = null)
        val r = tools.proposeGroup(
            ScrapeTools.GroupProposal("", listOf("dA"), 1, 3, "理由", 0.9f)
        )
        assertTrue(!r.isOk)
    }

    @Test
    fun `提议 同一 fid 不能进两个分组`() {
        /*
         * AI 可能先提议「幻视任务」收了 dA，后面又提议
         * 「VisionQuest」也收 dA —— 冲突。
         *
         * 后到的覆盖先到的：AI 通常越往后判断越准，
         * 因为它已经查过更多信息。
         */
        val tools = ScrapeTools(index(), tmdb = null)

        tools.proposeGroup(
            ScrapeTools.GroupProposal("幻视任务 (2026)", listOf("dA"), 1, 3, "第一次", 0.7f)
        )
        tools.proposeGroup(
            ScrapeTools.GroupProposal("VisionQuest (2026)", listOf("dA"), 1, 3, "第二次", 0.95f)
        )

        val ps = tools.proposals()
        assertEquals("旧提议该被替换", 1, ps.size)
        assertEquals("VisionQuest (2026)", ps[0].groupName)
        assertEquals("用新的置信度", 0.95f, ps[0].confidence, 0.01f)
    }

    @Test
    fun `提议 不冲突的可以共存`() {
        val tools = ScrapeTools(index(), tmdb = null)

        tools.proposeGroup(ScrapeTools.GroupProposal("剧A", listOf("d1"), 1, 3, "", 0.9f))
        tools.proposeGroup(ScrapeTools.GroupProposal("剧B", listOf("d2"), 2, 3, "", 0.9f))

        assertEquals(2, tools.proposals().size)
    }

    @Test
    fun `提议 可以清空`() {
        val tools = ScrapeTools(index(), tmdb = null)
        tools.proposeGroup(ScrapeTools.GroupProposal("X", listOf("d1"), 1, 3, "", 0.9f))
        tools.clearProposals()
        assertTrue(tools.proposals().isEmpty())
    }

    // ============================================================ 提议 → 映射表

    @Test
    fun `提议应用后映射表出现分组`() {
        /*
         * 用户确认提议后，才把分组写进映射表。
         *
         * 注意：仍然只是改**本地映射表**，网盘不动。
         */
        val idx = index()
        idx.putReal("0", listOf(dirEntry("dA", "A"), dirEntry("dB", "B")), 1L)

        val tools = ScrapeTools(idx, tmdb = null)
        tools.proposeGroup(
            ScrapeTools.GroupProposal("某剧 (2024)", listOf("dA", "dB"), 100, 3, "", 0.9f)
        )

        // 用户点了「确认」
        idx.rebuildGroups(
            tools.proposals().associate { it.groupName to it.memberFids },
            syncedAt = 2L,
        )

        val group = idx.children("0").firstOrNull { it.kind == DriveIndex.NodeKind.Group }
        assertTrue("分组该出现", group != null)
        assertEquals("某剧 (2024)", group!!.name)
        assertEquals(2, idx.membersOf(group.fid).size)

        // 真实节点依然在原地
        assertTrue(idx.node("dA") != null)
        assertEquals("0", idx.node("dA")!!.parentFid)
    }
}
