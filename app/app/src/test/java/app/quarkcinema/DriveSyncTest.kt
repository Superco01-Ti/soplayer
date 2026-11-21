package app.quarkcinema

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 网盘同步的测试。
 *
 * ## 重点测什么
 *
 * 预算分配。早先的写法有个很隐蔽的 bug：**第 2 层一次吃光全部预算**，
 * 深层目录一个都轮不到。
 *
 * 真机表现：映射表里「来自：云收藏」有节点但**零子项**，
 * 它下面 58 个视频一个都没拉下来。
 *
 * 这种 bug 不会报错，只是数据悄悄缺一块 —— 所以必须有测试守。
 */
class DriveSyncTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun index(): DriveIndex = DriveIndex(temp.newFolder())

    private fun dirEntry(fid: String, name: String) = DriveEntry(
        fid = fid, fidToken = "", name = name, size = 0, isDir = true,
    )

    private fun fileEntry(fid: String, name: String) = DriveEntry(
        fid = fid, fidToken = "", name = name, size = 100, isDir = false,
    )

    // ============================================================ 基础同步

    @Test
    fun `同步 能把整棵树拉下来`() = runBlocking {
        val idx = index()
        val tree = mapOf(
            "0" to listOf(dirEntry("d1", "来源")),
            "d1" to listOf(dirEntry("d2", "剧名")),
            "d2" to listOf(fileEntry("f1", "01.mkv")),
        )
        val sync = DriveSync(listDir = { fid -> tree[fid] ?: emptyList() }, index = idx)

        val r = sync.sync()

        assertEquals(3, r.dirs)
        assertEquals("01.mkv", idx.children("d2")[0].name)
    }

    @Test
    fun `同步 统计音视频数量`() = runBlocking {
        val idx = index()
        val tree = mapOf(
            "0" to listOf(
                fileEntry("v1", "电影.mp4"),
                fileEntry("v2", "剧集.mkv"),
                fileEntry("t1", "字幕.srt"),
            ),
        )
        val sync = DriveSync(listDir = { fid -> tree[fid] ?: emptyList() }, index = idx)

        val r = sync.sync()
        assertEquals("只算音视频", 2, r.files)
    }

    @Test
    fun `同步 单个目录失败不中断`() = runBlocking {
        /*
         * 注意：这个测试**会**走到 `android.util.Log.w`，
         * 而 JVM 单测里那个方法是空桩，会抛
         * `Method w in android.util.Log not mocked`。
         *
         * 所以测试配置里开了 `unitTests.isReturnDefaultValues = true`
         * （见 build.gradle.kts）。没有那个开关这条测试会失败 ——
         * 但失败原因和「目录失败不中断」这个行为无关。
         */
        val idx = index()
        val sync = DriveSync(
            listDir = { fid ->
                if (fid == "bad") throw RuntimeException("权限不足")
                when (fid) {
                    "0" -> listOf(dirEntry("bad", "坏目录"), dirEntry("good", "好目录"))
                    "good" -> listOf(fileEntry("f1", "电影.mp4"))
                    else -> emptyList()
                }
            },
            index = idx,
            // 测试里不真打 Android 日志（JVM 单测里那是空桩会抛异常）
            log = {},
        )

        val r = sync.sync()

        // 坏目录被跳过，好目录正常拉取
        assertTrue("好目录应该在", idx.node("good") != null)
        assertEquals("电影.mp4", idx.children("good")[0].name)
        assertEquals(1, r.files)
    }

    // ============================================================ 预算分配（回归）

    @Test
    fun `同步 深层目录不会被浅层吃光预算`() = runBlocking {
        /*
         * ## 这是那个真机 bug 的复现
         *
         * 构造一个形状：根下 20 个目录，每个下面再挂 20 个，
         * 最深处有视频。
         *
         * 早先 `level.take(budget)` 会在第 2 层把预算吃光，
         * 第 3 层的视频永远拉不到。
         *
         * 现在按层切配额（每层最多吃剩余的一半），
         * 保证深层还有机会。
         */
        val idx = index()
        val rootDirs = (1..20).map { dirEntry("r$it", "根目录$it") }
        val tree = HashMap<String, List<DriveEntry>>()
        tree["0"] = rootDirs
        // 每个根目录下挂 20 个子目录
        for (i in 1..20) {
            tree["r$i"] = (1..20).map { dirEntry("r${i}_$it", "子$it") }
        }
        // 只有第一个根目录的第一个子目录里有视频
        tree["r1_1"] = listOf(fileEntry("deep", "深处电影.mp4"))

        val sync = DriveSync(listDir = { fid -> tree[fid] ?: emptyList() }, index = idx)
        val r = sync.sync()

        assertTrue(
            "深层目录应该被拉取到（预算没被浅层吃光）",
            idx.node("r1_1") != null,
        )
        assertTrue(
            "深处的视频应该被发现",
            idx.allMediaFiles().any { it.name == "深处电影.mp4" },
        )
    }

    @Test
    fun `同步 深度够到五层`() = runBlocking {
        /*
         * 真实网盘常见 `来源/分类/剧名/季/集` 五层。
         * 早先 MAX_DEPTH=4 时最里层拉不到。
         */
        val idx = index()
        val tree = mapOf(
            "0" to listOf(dirEntry("l1", "来源")),
            "l1" to listOf(dirEntry("l2", "分类")),
            "l2" to listOf(dirEntry("l3", "剧名")),
            "l3" to listOf(dirEntry("l4", "季")),
            "l4" to listOf(fileEntry("f", "01.mkv")),
        )
        val sync = DriveSync(listDir = { fid -> tree[fid] ?: emptyList() }, index = idx)

        sync.sync()

        assertTrue("第五层要能拉到", idx.node("l4") != null)
        assertEquals("01.mkv", idx.children("l4")[0].name)
    }

    // ============================================================ 进度

    @Test
    fun `同步 进度回调递增`() = runBlocking {
        val idx = index()
        val tree = mapOf(
            "0" to listOf(dirEntry("d1", "A"), dirEntry("d2", "B")),
            "d1" to emptyList<DriveEntry>(),
            "d2" to emptyList<DriveEntry>(),
        )
        val sync = DriveSync(listDir = { fid -> tree[fid] ?: emptyList() }, index = idx)

        val seen = ArrayList<Int>()
        sync.sync { p -> seen.add(p.dirsDone) }

        assertTrue("应该有进度回调", seen.isNotEmpty())
        assertTrue("目录计数应递增", seen.last() >= seen.first())
    }

    @Test
    fun `同步 完成后落盘`() = runBlocking {
        val dir = temp.newFolder()
        val idx = DriveIndex(dir)
        val tree = mapOf("0" to listOf(fileEntry("f1", "电影.mp4")))
        DriveSync(listDir = { fid -> tree[fid] ?: emptyList() }, index = idx).sync()

        // 新实例能读回来
        val idx2 = DriveIndex(dir)
        assertTrue("应该落盘了", idx2.node("f1") != null)
    }
}
