package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 网盘映射表的测试。
 *
 * ## 测的是什么
 *
 * 这层是「AI 辅助刮削」的地基：把整棵网盘树缓存到本地，
 * 之后所有判断都在本地做。
 *
 * 核心风险有两个：
 *   1. **虚拟分组破坏了真实节点** —— 用户网盘里的东西不能丢
 *   2. **重复同步产生重复节点** —— 扫两次变成两份
 */
class DriveIndexTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun index(): DriveIndex {
        val dir = temp.newFolder()
        return DriveIndex(dir)
    }

    private fun dirEntry(fid: String, name: String) = DriveEntry(
        fid = fid,
        fidToken = "",
        name = name,
        size = 0,
        isDir = true,
    )

    private fun fileEntry(fid: String, name: String, size: Long = 1000) = DriveEntry(
        fid = fid,
        fidToken = "",
        name = name,
        size = size,
        isDir = false,
    )

    // ============================================================ 基础

    @Test
    fun `写入真实节点后能读出来`() {
        val idx = index()
        idx.putReal(
            parentFid = "0",
            entries = listOf(
                dirEntry("d1", "来自：分享"),
                dirEntry("d2", "私货"),
                fileEntry("f1", "电影.mp4", size = 5_000_000),
            ),
            syncedAt = 1L,
        )

        val children = idx.children("0")
        assertEquals(3, children.size)
        // 目录在前
        assertTrue("目录应该排在前面", children[0].kind == DriveIndex.NodeKind.Dir)
        assertTrue("目录应该排在前面", children[1].kind == DriveIndex.NodeKind.Dir)
        assertTrue("文件在后", children[2].kind == DriveIndex.NodeKind.File)
        assertEquals("电影.mp4", children[2].name)
        assertEquals(5_000_000, children[2].size)
    }

    @Test
    fun `重复写入同一批节点不会重复`() {
        val idx = index()
        val entries = listOf(dirEntry("d1", "A"), dirEntry("d2", "B"))

        idx.putReal("0", entries, 1L)
        idx.putReal("0", entries, 2L)

        assertEquals("节点数不该翻倍", 2, idx.children("0").size)
        assertEquals(2, idx.count())
    }

    @Test
    fun `多层树能正确挂载`() {
        val idx = index()
        idx.putReal("0", listOf(dirEntry("d1", "来源")), 1L)
        idx.putReal("d1", listOf(dirEntry("d2", "剧名")), 1L)
        idx.putReal("d2", listOf(fileEntry("f1", "01.mkv")), 1L)

        assertEquals(1, idx.children("0").size)
        assertEquals("来源", idx.children("0")[0].name)
        assertEquals("剧名", idx.children("d1")[0].name)
        assertEquals("01.mkv", idx.children("d2")[0].name)
    }

    @Test
    fun `路径能正确拼出来`() {
        val idx = index()
        idx.putReal("0", listOf(dirEntry("d1", "来源")), 1L)
        idx.putReal("d1", listOf(dirEntry("d2", "剧名")), 1L)
        idx.putReal("d2", listOf(fileEntry("f1", "01.mkv")), 1L)

        assertEquals("/来源/剧名/01.mkv", idx.pathOf("f1"))
    }

    // ============================================================ 虚拟分组

    @Test
    fun `虚拟分组把散落的目录收拢`() {
        /*
         * ## 核心场景
         *
         * 「幻视任务」在网盘里有三份，分散在不同目录：
         *
         * ```
         * 来自：分享/VisionQuest.2026.S01.../
         * 来自：分享/幻 VisionQuest...H(1).265/
         * 私货/HDR & DV/
         * ```
         *
         * 分组后，映射表根下多一个「幻视任务 (2026)」虚拟目录，
         * 里面引用这三个真实目录。
         */
        val idx = index()
        idx.putReal("0", listOf(dirEntry("dA", "VisionQuest.2026"), dirEntry("dB", "HDR & DV")), 1L)

        idx.rebuildGroups(
            mapOf("幻视任务 (2026)" to listOf("dA", "dB")),
            syncedAt = 2L,
        )

        val rootChildren = idx.children("0")
        val group = rootChildren.firstOrNull { it.kind == DriveIndex.NodeKind.Group }
        assertNotNull("根下应该有虚拟分组", group)
        assertEquals("幻视任务 (2026)", group!!.name)

        val members = idx.membersOf(group.fid)
        assertEquals("分组里应该有两个成员", 2, members.size)
        assertEquals(setOf("dA", "dB"), members.map { it.fid }.toSet())
    }

    @Test
    fun `虚拟分组不影响真实节点`() {
        /*
         * ## 这是最关键的约束
         *
         * 用户网盘里的东西不能因为「我们建了个分组」而消失。
         *
         * 分组只是**另建一条索引**，真实节点必须留在原地 ——
         * 播放时要拿它的 fid 去网盘取地址，那个 fid 依赖真实的父目录。
         */
        val idx = index()
        idx.putReal("0", listOf(dirEntry("dA", "真实目录A"), dirEntry("dB", "真实目录B")), 1L)
        idx.putReal("dA", listOf(fileEntry("fA", "01.mkv")), 1L)

        idx.rebuildGroups(mapOf("某剧 (2024)" to listOf("dA", "dB")), 2L)

        // 真实节点还在
        assertNotNull("真实目录不该消失", idx.node("dA"))
        assertNotNull("真实目录不该消失", idx.node("dB"))
        assertNotNull("真实文件不该消失", idx.node("fA"))

        // 真实父子关系没变
        val aChildren = idx.children("dA")
        assertEquals("真实目录的子项不该变", 1, aChildren.size)
        assertEquals("fA", aChildren[0].fid)
        assertEquals("父节点不该变", "0", idx.node("dA")!!.parentFid)
    }

    @Test
    fun `重建分组会清掉旧分组`() {
        /*
         * 分组的依据（tmdbId）可能变 —— 用户改了识别结果。
         * 增量维护容易留孤儿，所以每次全量重建。
         */
        val idx = index()
        idx.putReal("0", listOf(dirEntry("dA", "A")), 1L)

        idx.rebuildGroups(mapOf("旧名字 (2020)" to listOf("dA")), 2L)
        assertEquals(1, idx.children("0").count { it.kind == DriveIndex.NodeKind.Group })

        idx.rebuildGroups(mapOf("新名字 (2024)" to listOf("dA")), 3L)

        val groups = idx.children("0").filter { it.kind == DriveIndex.NodeKind.Group }
        assertEquals("旧分组该被清掉", 1, groups.size)
        assertEquals("新名字 (2024)", groups[0].name)
    }

    @Test
    fun `空成员列表不建分组`() {
        val idx = index()
        idx.rebuildGroups(mapOf("空分组" to emptyList()), 1L)
        assertTrue(idx.children("0").none { it.kind == DriveIndex.NodeKind.Group })
    }

    @Test
    fun `分组成员指向不存在的节点时跳过`() {
        // 用户删了某个目录后，分组里可能残留旧 fid
        val idx = index()
        idx.putReal("0", listOf(dirEntry("dA", "A")), 1L)
        idx.rebuildGroups(mapOf("某剧" to listOf("dA", "已删除的fid")), 2L)

        val group = idx.children("0").first { it.kind == DriveIndex.NodeKind.Group }
        val members = idx.membersOf(group.fid)
        assertEquals("只返回存在的", 1, members.size)
        assertEquals("dA", members[0].fid)
    }

    // ============================================================ 持久化

    @Test
    fun `节点能持久化和重载`() {
        val dir = temp.newFolder()

        val idx1 = DriveIndex(dir)
        idx1.putReal("0", listOf(dirEntry("d1", "来源")), 1L)
        idx1.putReal("d1", listOf(fileEntry("f1", "电影.mp4", size = 999)), 1L)
        idx1.rebuildGroups(mapOf("某电影 (2024)" to listOf("d1")), 2L)
        idx1.save()

        // 模拟进程重启
        val idx2 = DriveIndex(dir)
        assertEquals("来源", idx2.node("d1")?.name)
        assertEquals("大小要保住", 999L, idx2.node("f1")?.size)
        val group = idx2.children("0").firstOrNull { it.kind == DriveIndex.NodeKind.Group }
        assertNotNull("分组也要能恢复", group)
        assertEquals("某电影 (2024)", group!!.name)
        assertEquals(listOf("d1"), group.members)
    }

    @Test
    fun `损坏的文件不崩溃`() {
        val dir = temp.newFolder()
        java.io.File(dir, "drive_index.json").writeText("{ 坏掉的 json")

        val idx = DriveIndex(dir)
        assertTrue("读失败就是空表", idx.isEmpty())
        // 还能正常写入
        idx.putReal("0", listOf(dirEntry("d1", "A")), 1L)
        assertEquals(1, idx.count())
    }

    @Test
    fun `clear 清空一切`() {
        val idx = index()
        idx.putReal("0", listOf(dirEntry("d1", "A")), 1L)
        idx.rebuildGroups(mapOf("G" to listOf("d1")), 2L)
        idx.clear()
        assertTrue(idx.isEmpty())
        assertNull(idx.node("d1"))
    }

    // ============================================================ 给 AI 的视图

    @Test
    fun `能取出全部音视频文件`() {
        /*
         * AI 需要「这个网盘里到底有哪些视频」这个全集，
         * 才能判断哪些是同一部片。
         */
        val idx = index()
        idx.putReal(
            "0",
            listOf(
                fileEntry("v1", "电影A.mp4"),
                fileEntry("v2", "电影B.mkv"),
                fileEntry("t1", "字幕.srt"),
                fileEntry("t2", "说明.txt"),
            ),
            1L,
        )

        val media = idx.allMediaFiles()
        assertEquals("只算音视频", 2, media.size)
        assertEquals(setOf("v1", "v2"), media.map { it.fid }.toSet())
    }

    @Test
    fun `目录不算音视频`() {
        val idx = index()
        idx.putReal("0", listOf(dirEntry("d1", "某目录.mp4")), 1L)
        assertTrue("目录即使名字像视频也不算", idx.allMediaFiles().isEmpty())
    }

    @Test
    fun `节点数统计包含分组`() {
        val idx = index()
        idx.putReal("0", listOf(dirEntry("d1", "A")), 1L)
        assertEquals(1, idx.count())
        idx.rebuildGroups(mapOf("G" to listOf("d1")), 2L)
        assertEquals("分组也是节点", 2, idx.count())
    }

    @Test
    fun `重列父目录时级联删掉整棵子树`() {
        /*
         * ## 真实踩到的坑
         *
         * 只删直接子项的话，孙辈会变成「孤儿」：`parentFid` 指向
         * 一个不存在的节点，但**仍在 nodes 里**。
         *
         * 后果：
         * · `allMediaFiles()` 照样把它们当活文件
         *   ——「其他」一栏显示网盘里早删掉的视频，点开就报错
         * · `pathOf()` 拼出残缺路径
         * · `diffAgainst` 也发现不了（两份快照里都有）
         *
         * 实测：网盘里删掉「庆余年」整个目录后，「其他」仍显示
         * 它下面的视频。
         */
        val idx = index()
        idx.putReal("0", listOf(dirEntry("d1", "庆余年")), 1L)
        idx.putReal(
            "d1",
            listOf(
                DriveEntry(fid = "v1", fidToken = "", name = "01.mkv", size = 10, isDir = false),
                DriveEntry(fid = "v2", fidToken = "", name = "02.mkv", size = 10, isDir = false),
            ),
            1L,
        )
        idx.putReal("v1x", listOf(), 1L)
        assertEquals(2, idx.allMediaFiles().size)

        /* 网盘里整个 d1 被删 → 根层重列只剩别的目录 */
        val removed = idx.replaceChildren("0", listOf(dirEntry("d2", "别的")), 2L)

        assertTrue("删掉的 fid 里应包含目录本身", removed.contains("d1"))
        assertTrue("也必须包含它的子视频", removed.contains("v1"))
        assertTrue("也必须包含它的子视频", removed.contains("v2"))
        assertNull("目录节点不该留在索引里", idx.node("d1"))
        assertNull("子视频不该留在索引里", idx.node("v1"))
        assertTrue(
            "孤儿会污染「其他」——现在必须一个都不剩",
            idx.allMediaFiles().isEmpty(),
        )
    }

    @Test
    fun `移到别处的节点不会被父目录重列误删`() {
        val idx = index()
        idx.putReal("0", listOf(dirEntry("d1", "A")), 1L)
        idx.putReal("d1", listOf(dirEntry("keep", "留着")), 1L)
        /* keep 被移到 d2 下 */
        idx.putReal("d2", listOf(dirEntry("keep", "留着")), 2L)

        /* 重列 d1，它现在空了 —— 但 keep 已经不属于 d1 */
        idx.replaceChildren("d1", listOf(), 3L)
        assertNotNull("已经搬到别处的节点不能跟着父目录一起删", idx.node("keep"))
    }
}
