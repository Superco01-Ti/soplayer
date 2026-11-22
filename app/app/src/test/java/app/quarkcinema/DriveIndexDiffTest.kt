package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 快照 diff 测试。
 *
 * 这是增量扫描的核心：**只靠 diff 结果决定要不要重刮**。
 * 判错了要么漏掉变动（用户看不到新资源），要么每次都全量（白干）。
 *
 * 全部纯内存，不碰网络和磁盘 —— 两边都是构造出来的 DriveIndex。
 */
class DriveIndexDiffTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun idx() = DriveIndex(temp.newFolder())

    /** 往索引里塞一批条目，模拟「某一轮列到的目录内容」。 */
    private fun DriveIndex.put(
        parent: String,
        vararg entries: Triple<String, String, Boolean>,
    ) {
        putReal(
            parentFid = parent,
            entries = entries.map { (fid, name, isDir) ->
                DriveEntry(
                    fid = fid, fidToken = "", name = name, size = 0L, isDir = isDir,
                    updatedAt = 1000L, itemCount = if (isDir) 1 else 0,
                )
            },
            syncedAt = 1000L,
        )
    }

    // ---------------------------------------------- 基本三种变动

    @Test
    fun `新增目录被识别为 Create`() {
        val old = idx().apply { put("0", Triple("d1", "剧A", true)) }
        val new = idx().apply {
            put("0", Triple("d1", "剧A", true), Triple("d2", "剧B", true))
        }

        val changes = new.diffAgainst(old)
        assertEquals(1, changes.size)
        val c = changes.single()
        assertTrue("应该是 Create，实际 ${c::class.simpleName}", c is DriveIndex.Change.Create)
        assertEquals("d2", c.fid)
        assertTrue((c as DriveIndex.Change.Create).isDir)
    }

    @Test
    fun `删除目录被识别为 Remove`() {
        val old = idx().apply {
            put("0", Triple("d1", "剧A", true), Triple("d2", "剧B", true))
        }
        val new = idx().apply { put("0", Triple("d1", "剧A", true)) }

        val changes = new.diffAgainst(old)
        assertEquals(1, changes.size)
        val c = changes.single()
        assertTrue("应该是 Remove，实际 ${c::class.simpleName}", c is DriveIndex.Change.Remove)
        assertEquals("d2", c.fid)
        // 用旧路径，用户要靠它找「哪个绑定失效了」
        assertTrue("路径应含剧B：${c.path}", c.path.contains("剧B"))
    }

    @Test
    fun `改名被识别为 Rename 而不是 删+建`() {
        /*
         * 关键：fid 没变、名字变了 —— 必须报 Rename。
         * 如果误报成 Remove+Create，绑定会被作废再重建，
         * 用户的刮削成果（手工修正过的）就丢了。
         */
        val old = idx().apply { put("0", Triple("d1", "剧A旧名", true)) }
        val new = idx().apply { put("0", Triple("d1", "剧A新名", true)) }

        val changes = new.diffAgainst(old)
        assertEquals("改名不该拆成删+建", 1, changes.size)
        val c = changes.single()
        assertTrue("应该是 Rename，实际 ${c::class.simpleName}", c is DriveIndex.Change.Rename)
        c as DriveIndex.Change.Rename
        assertEquals("剧A旧名", c.oldName)
        assertEquals("剧A新名", c.newName)
    }

    @Test
    fun `移动目录被识别为 Rename`() {
        val old = idx().apply {
            put("0", Triple("p1", "父A", true), Triple("p2", "父B", true))
            put("p1", Triple("d1", "剧", true))
        }
        val new = idx().apply {
            put("0", Triple("p1", "父A", true), Triple("p2", "父B", true))
            put("p2", Triple("d1", "剧", true))
        }

        val changes = new.diffAgainst(old)
        val c = changes.single()
        assertTrue("移动也是 Rename（父变了）", c is DriveIndex.Change.Rename)
    }

    // ---------------------------------------------- 无变化

    @Test
    fun `完全没变时 diff 为空`() {
        fun build() = idx().apply {
            put("0", Triple("d1", "剧A", true), Triple("f1", "电影.mp4", false))
        }
        val changes = build().diffAgainst(build())
        assertTrue("没变就不该有任何变动，实际 ${changes.size} 条", changes.isEmpty())
    }

    // ---------------------------------------------- 虚拟分组不参与

    @Test
    fun `虚拟分组不产生假变动`() {
        /*
         * Group 是我们自己算出来的派生数据。如果参与 diff，
         * 每次都会报一堆「新增分组」「删除分组」的噪音。
         */
        val old = idx().apply {
            put("0", Triple("d1", "剧A", true))
            rebuildGroups(mapOf("剧A" to listOf("d1")), 1000L)
        }
        val new = idx().apply {
            put("0", Triple("d1", "剧A", true))
            // 这一轮没有重建分组
        }

        val changes = new.diffAgainst(old)
        assertTrue(
            "分组是派生数据，不该进 diff，实际 ${changes.map { it::class.simpleName }}",
            changes.isEmpty(),
        )
    }

    // ---------------------------------------------- 文件级

    @Test
    fun `文件新增也被识别`() {
        val old = idx().apply { put("d1", Triple("f1", "01.mkv", false)) }
        val new = idx().apply {
            put("d1", Triple("f1", "01.mkv", false), Triple("f2", "02.mkv", false))
        }
        val changes = new.diffAgainst(old)
        assertEquals(1, changes.size)
        assertEquals("f2", changes.single().fid)
        assertTrue("是文件不是目录", !(changes.single() as DriveIndex.Change.Create).isDir)
    }

    // ---------------------------------------------- 排序

    @Test
    fun `变动按 删除 改名 新增 排序`() {
        /*
         * 顺序有意义：调用方按这个顺序处理时，
         * 先删后建不会撞名，改名也能在旧路径上找到东西。
         */
        val old = idx().apply {
            put("0",
                Triple("d1", "将被删", true),
                Triple("d2", "将改名", true),
            )
        }
        val new = idx().apply {
            put("0",
                Triple("d2", "改过名", true),
                Triple("d3", "新来的", true),
            )
        }

        val kinds = new.diffAgainst(old).map { it::class.simpleName }
        assertEquals(listOf("Remove", "Rename", "Create"), kinds)
    }

    // ---------------------------------------------- 候选集来自快照

    @Test
    fun `含媒体的目录从快照取 不依赖本轮遍历`() {
        /*
         * 增量模式下大部分目录这一轮没列。候选集必须来自快照，
         * 否则刮削会以为它们消失了。
         */
        val i = idx().apply {
            put("0", Triple("d1", "有视频的剧", true), Triple("d2", "空目录", true))
            put("d1", Triple("f1", "01.mkv", false))
        }

        val dirs = i.dirsWithMedia().map { it.fid }
        assertTrue("d1 有媒体文件，应进候选", "d1" in dirs)
        assertTrue("d2 没媒体文件，不该进候选", "d2" !in dirs)
    }
}
