package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 批量提交的行为。
 *
 * ## 背景（真机 ANR）
 *
 * 纠错「伟大的秀」要把 336 条 files 绑定改成同一个 tmdbId。
 * 早先每个 `correctFile` 内部都 persist() 一次 = 336 次完整序列化
 * + 写盘，全在主线程：
 *
 * ```
 * ANR in app.quarkcinema
 *   ScrapeStore.persist -> JSONObject.put -> HashMap.putVal
 *   Input dispatching timed out (Waited XXms for MotionEvent)
 * ```
 *
 * 用户看到「点一下卡住然后闪退」。
 *
 * 这组测试锁住两件事：batch 内只落盘一次；异常时也要落盘。
 */
class ScrapeStoreBatchTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun fileBinding(fid: String, tmdbId: Int) = ScrapeStore.FileBinding(
        fileFid = fid,
        fileName = "$fid.mkv",
        mediaType = 3,
        tmdbId = tmdbId,
        tmdbName = "旧名",
        season = 1,
        episode = 1,
        confidence = 0.6f,
        manual = false,
        updatedAt = 0L,
        sourceId = SourceRegistry.QUARK_ID,
    )

    @Test
    fun `batch 内批量改绑定后数据完整落盘`() {
        val dir = temp.newFolder()
        val s = ScrapeStore(dir)
        val n = 200
        for (i in 1..n) s.saveFile(fileBinding("f$i", 92453))

        // 模拟纠错：全部改成同一个 tmdbId
        s.batch {
            for (i in 1..n) {
                assertTrue(s.correctFile("f$i", 297253, "伟大的长征", 3))
            }
        }

        /*
         * 重新从磁盘读一遍 —— 这才证明真的写进去了。
         * 只查内存里的 map 会被 batch 的「攒着」骗过。
         */
        val reloaded = ScrapeStore(dir)
        val all = reloaded.allFiles()
        assertEquals("落盘条数应保持 $n", n, all.size)
        assertEquals(
            "全部应改到 297253",
            n,
            all.count { it.tmdbId == 297253 },
        )
        assertEquals("旧 tmdb 应彻底消失", 0, all.count { it.tmdbId == 92453 })
    }

    @Test
    fun `batch 嵌套时只在最外层落盘`() {
        val dir = temp.newFolder()
        val s = ScrapeStore(dir)
        s.saveFile(fileBinding("f1", 1))

        s.batch {
            s.correctFile("f1", 2, "x", 3)
            s.batch {
                s.correctFile("f1", 3, "x", 3)
            }
            // 内层结束后还没到最外层，但内存值已经是最新的
            assertEquals(3, s.allFiles().first { it.fileFid == "f1" }.tmdbId)
        }

        val reloaded = ScrapeStore(dir)
        assertEquals(
            "最外层结束时必须已落盘",
            3,
            reloaded.allFiles().first { it.fileFid == "f1" }.tmdbId,
        )
    }

    @Test
    fun `batch 内抛异常也要落盘已做的修改`() {
        val dir = temp.newFolder()
        val s = ScrapeStore(dir)
        s.saveFile(fileBinding("f1", 1))

        runCatching {
            s.batch {
                s.correctFile("f1", 99, "x", 3)
                error("模拟中途失败")
            }
        }

        /*
         * 已经改掉的那条必须保住。
         *
         * 否则会出现「用户点了纠错、界面报错、数据半新半旧」——
         * 比直接失败更糟，因为用户不知道该信哪个。
         */
        val reloaded = ScrapeStore(dir)
        assertEquals(99, reloaded.allFiles().first { it.fileFid == "f1" }.tmdbId)
    }
}
