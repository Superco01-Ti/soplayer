package app.quarkcinema

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 增量同步测试。
 *
 * 核心断言：**没变就不列目录**。这是整个方案存在的理由 ——
 * 一旦这里退化成「每次都列」，方案就白做了。
 */
class IncrementalSyncTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** 造一个可控的假网盘。 */
    private class FakeDrive {
        /** fid → 子项列表 */
        val dirs = HashMap<String, MutableList<DriveEntry>>()
        /** path → fid（给 pathList 用） */
        val pathToFid = HashMap<String, String>()
        /** fid → (updatedAt, items) */
        val fp = HashMap<String, Pair<Long, Int>>()

        var listCalls = 0
        var pathListCalls = 0
        /** 每次 list(fid) 都记一笔，用来断言「列了哪些目录」。 */
        val listLog = ArrayList<String>()

        fun addDir(fid: String, parent: String, name: String, updatedAt: Long, items: Int) {
            dirs.getOrPut(parent) { ArrayList() }.add(
                DriveEntry(
                    fid = fid, fidToken = "", name = name, size = 0L, isDir = true,
                    updatedAt = updatedAt, itemCount = items,
                )
            )
            fp[fid] = updatedAt to items
        }

        fun addFile(fid: String, parent: String, name: String) {
            dirs.getOrPut(parent) { ArrayList() }.add(
                DriveEntry(fid = fid, fidToken = "", name = name, size = 100L, isDir = false)
            )
        }

        suspend fun list(fid: String): List<DriveEntry> {
            listCalls++
            listLog.add(fid)
            return dirs[fid] ?: emptyList()
        }

        suspend fun pathList(paths: List<String>): Map<String, DriveEntry> {
            pathListCalls++
            val out = HashMap<String, DriveEntry>()
            for (p in paths) {
                val fid = pathToFid[p] ?: continue
                val (u, n) = fp[fid] ?: continue
                out[p] = DriveEntry(
                    fid = fid, fidToken = "", name = p.substringAfterLast('/'),
                    size = 0L, isDir = true, updatedAt = u, itemCount = n,
                )
            }
            return out
        }
    }

    private fun indexOf(drive: FakeDrive): DriveIndex {
        val idx = DriveIndex(temp.newFolder())
        // 首轮：把假网盘灌进索引
        for ((parent, kids) in drive.dirs) {
            idx.putReal(parent, kids, 1000L)
        }
        // 补上路径映射
        for (d in idx.allDirs()) {
            drive.pathToFid[idx.pathOf(d.fid)] = d.fid
        }
        return idx
    }

    @Test
    fun `什么都没变时 只重列根目录`() = runBlocking {
        val drive = FakeDrive().apply {
            addDir("d1", "0", "剧A", 1000L, 1)
            addFile("f1", "d1", "01.mkv")
        }
        val idx = indexOf(drive)
        drive.listCalls = 0
        drive.pathListCalls = 0

        val sync = IncrementalSync(drive::pathList, drive::list, idx, log = {})
        val r = sync.run()

        /*
         * 根目录无条件重列（见 IncrementalSync.run 的「③·五」）。
         *
         * 索引里没有 `fid="0"` 这条节点，`allDirs()` 收不到「根」这一层；
         * 不显式重列它，用户删掉根下的文件夹后索引永远不知道 ——
         * 媒体库作品还在、点进去一个可播放文件都没有（真机踩到）。
         *
         * 别的目录照旧：指纹没变就不列。
         */
        assertEquals("只该重列根目录", 1, drive.listCalls)
        assertTrue("应该是 noop", r.isNoop)
        assertTrue("不该有变动", r.changes.isEmpty())
        assertTrue("应该问过指纹", drive.pathListCalls > 0)
    }

    @Test
    fun `updatedAt 变了 只列那个目录`() = runBlocking {
        val drive = FakeDrive().apply {
            addDir("d1", "0", "剧A", 1000L, 1)
            addDir("d2", "0", "剧B", 1000L, 1)
            addFile("f1", "d1", "01.mkv")
            addFile("f2", "d2", "01.mkv")
        }
        val idx = indexOf(drive)
        drive.listCalls = 0

        // d1 新增了一集
        drive.addFile("f1b", "d1", "02.mkv")
        drive.fp["d1"] = 2000L to 2

        val sync = IncrementalSync(drive::pathList, drive::list, idx, log = {})
        val r = sync.run()

        /*
         * 根目录每轮固定重列一次（见 IncrementalSync.run 的「③·五」），
         * 所以这里数的是「除根之外」的列目录次数。
         */
        val nonRoot = drive.listLog.filter { it != IncrementalSync.ROOT_FID }
        assertEquals("除根之外只该列变了的 d1", listOf("d1"), nonRoot)
        assertTrue("根目录必须每次都重列", drive.listLog.contains(IncrementalSync.ROOT_FID))
        assertTrue("应报出新增", r.changes.any { it is DriveIndex.Change.Create })
    }

    @Test
    fun `itemCount 变了也算脏 即使 updatedAt 没动`() = runBlocking {
        /*
         * 删除/移出时 updatedAt 不刷新，只有 items −1。
         * 只看 updatedAt 会漏掉删除 —— 这是必须两个字段一起看的原因。
         */
        val drive = FakeDrive().apply {
            addDir("d1", "0", "剧A", 1000L, 2)
            addFile("f1", "d1", "01.mkv")
            addFile("f2", "d1", "02.mkv")
        }
        val idx = indexOf(drive)
        drive.listCalls = 0

        // 删掉一集：updatedAt 不变，items 减 1
        drive.dirs["d1"]!!.removeAll { it.fid == "f2" }
        drive.fp["d1"] = 1000L to 1

        val sync = IncrementalSync(drive::pathList, drive::list, idx, log = {})
        val r = sync.run()

        val nonRoot = drive.listLog.filter { it != IncrementalSync.ROOT_FID }
        assertEquals("除根之外只该列 items 变了的 d1", listOf("d1"), nonRoot)
        assertTrue("应报出删除", r.changes.any { it is DriveIndex.Change.Remove })
    }

    @Test
    fun `指纹没回来的目录也会重列`() = runBlocking {
        /*
         * 目录被删或被改名时，path_list 不回它。
         * 这时必须列父目录确认，不能当「没变」。
         */
        val drive = FakeDrive().apply {
            addDir("d1", "0", "剧A", 1000L, 1)
            addFile("f1", "d1", "01.mkv")
        }
        val idx = indexOf(drive)
        drive.listCalls = 0
        drive.pathToFid.clear()   // 模拟「路径查不到」

        val sync = IncrementalSync(drive::pathList, drive::list, idx, log = {})
        val r = sync.run()

        assertTrue("指纹没回来必须重列，实际列了 ${drive.listCalls} 次", drive.listCalls >= 1)
    }

    @Test
    fun `recheck 里的目录无条件重列`() = runBlocking {
        /*
         * 5.5 秒节流的兜底：上轮刚变过的目录，本轮即使指纹看起来
         * 没变也要再看一次，因为改名可能被节流吞掉了。
         */
        val drive = FakeDrive().apply {
            addDir("d1", "0", "剧A", 1000L, 1)
            addFile("f1", "d1", "01.mkv")
        }
        val idx = indexOf(drive)
        drive.listCalls = 0
        val p1 = idx.pathOf("d1")

        val sync = IncrementalSync(drive::pathList, drive::list, idx, log = {})
        sync.run(recheck = setOf(p1))

        assertTrue("recheck 里的必须重列", drive.listCalls >= 1)
    }

    @Test
    fun `列目录失败不当空目录`() = runBlocking {
        /*
         * 这是「会不会误删用户绑定」的分界线：
         * 列失败若返回空列表，上层会以为子项全没了。
         */
        val drive = FakeDrive().apply {
            addDir("d1", "0", "剧A", 1000L, 1)
            addFile("f1", "d1", "01.mkv")
        }
        val idx = indexOf(drive)
        drive.fp["d1"] = 2000L to 1   // 让 d1 变脏

        var failed = false
        val sync = IncrementalSync(
            pathList = drive::pathList,
            listDir = { fid ->
                if (fid == "d1" && !failed) {
                    failed = true
                    throw java.io.IOException("模拟网络失败")
                }
                drive.list(fid)
            },
            index = idx,
            log = {},
        )
        val r = sync.run()

        // 失败后不该把 d1 的子项清空
        val kids = idx.children("d1")
        assertTrue("列失败不该清空子项，实际 ${kids.size} 个", kids.isNotEmpty())
        /*
         * 断言 d1 没被当成「空目录」处理。
         *
         * 不能再用 `r.relisted == 0` —— 根目录现在每轮固定重列一次
         * （见 IncrementalSync.run 的「③·五」）。
         */
        assertTrue(
            "失败的目录不该计入重列成功",
            r.relistedFids.none { it == "d1" },
        )
    }

    @Test
    fun `跑完会标记 recheck 供下一轮`() = runBlocking {
        val drive = FakeDrive().apply {
            addDir("d1", "0", "剧A", 1000L, 1)
            addFile("f1", "d1", "01.mkv")
        }
        val idx = indexOf(drive)
        drive.fp["d1"] = 2000L to 1

        val sync = IncrementalSync(drive::pathList, drive::list, idx, log = {})
        sync.run()

        assertTrue("重列过的目录要记进 recheck", sync.lastRecheck.isNotEmpty())
    }

    @Test
    fun `声明有子项但索引为空的新目录会被重列`() = runBlocking {
        /*
         * ## 真机缺口（真新增的目录要等下一轮才有内容）
         *
         * 全量同步 putReal 只把新目录本身写进索引、不递归拉子项。
         * 而增量判脏靠指纹：新目录指纹和网盘一致 → 判「没变」→ 不重列
         * → 子项永远空着，媒体库里显示成空壳。
         *
         * 用户刚转存进来的新文件夹，这就是「刷新不彻底」。
         * 判据补上后，空壳目录每轮都会被列，直到子项补齐。
         */
        val drive = FakeDrive()
        val idx = DriveIndex(temp.newFolder())

        // 索引里：d1 声明 2 个子项，但一个都没写进去（典型 putReal 结果）
        idx.putReal(
            "0",
            listOf(
                DriveEntry(
                    fid = "d1", fidToken = "", name = "刚转存的新文件夹",
                    size = 0L, isDir = true, updatedAt = 1000L, itemCount = 2,
                )
            ),
            1000L,
        )
        assertTrue("前置条件：索引里 d1 确实没有子项", idx.children("d1").isEmpty())

        // 假网盘里 d1 有 2 个真实文件；指纹和索引一致（不能靠指纹判脏）
        drive.pathToFid[idx.pathOf("d1")] = "d1"
        drive.fp["d1"] = 1000L to 2
        /* 根目录每轮固定重列 —— 它的entries里必须有 d1，否则会被 replaceChildren 删掉 */
        drive.dirs["0"] = mutableListOf(
            DriveEntry(
                fid = "d1", fidToken = "", name = "刚转存的新文件夹",
                size = 0L, isDir = true, updatedAt = 1000L, itemCount = 2,
            )
        )
        drive.dirs["d1"] = mutableListOf(
            DriveEntry(fid = "f1", fidToken = "", name = "01.mkv", size = 100L, isDir = false),
            DriveEntry(fid = "f2", fidToken = "", name = "02.mkv", size = 100L, isDir = false),
        )

        val sync = IncrementalSync(drive::pathList, drive::list, idx, log = {})
        sync.run()

        val nonRoot = drive.listLog.filter { it != IncrementalSync.ROOT_FID }
        assertTrue("空壳的 d1 必须被重列，实际列了 $nonRoot", nonRoot.contains("d1"))
        assertEquals("重列后子项应补齐", 2, idx.children("d1").size)
    }
}
