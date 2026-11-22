package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 作品数统计的测试。
 *
 * ## 守的是什么
 *
 * 真机出现过：「识别出 26 部」，但实际只有 13 部。
 *
 * 根因是统计口径 —— 数的是**绑定条目数**而不是**作品数**：
 *
 * | | 条目数 | 实际作品数 |
 * |---|---|---|
 * | 目录绑定 | 7 | 5 |
 * | 文件绑定 | 19 | 8 |
 * | 合计 | 26 | 13 |
 *
 * 同一部剧的多个版本/多集各算一条，数字直接虚高两倍。
 * 用户看到 26 会以为识别错乱了。
 */
class WorkCountTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun setup(): Triple<ScrapeStore, MediaLibrary, TempDir> {
        val dir = temp.newFolder()
        val store = ScrapeStore(dir)
        val library = MediaLibrary(store = store, dir = dir)
        return Triple(store, library, TempDir(dir))
    }

    private class TempDir(val file: java.io.File)

    /** 复刻 `ScrapeRunner.countWorks`。 */
    private fun countWorks(store: ScrapeStore, library: MediaLibrary): Int =
        library.buildCatalog(store.allSeries(), store.allFiles()).total

    /** 复刻那个错误的算法，用于对比。 */
    private fun countEntries(store: ScrapeStore): Int =
        store.allSeries().size + store.allFiles().size

    private fun series(fid: String, tmdbId: Int, name: String) = ScrapeStore.SeriesBinding(
        dirFid = fid, dirName = name, mediaType = 3, tmdbId = tmdbId,
        tmdbName = name, season = null, confidence = 0.9f, manual = false, updatedAt = 0L,
    )

    private fun file(fid: String, tmdbId: Int, name: String, ep: Int) = ScrapeStore.FileBinding(
        fileFid = fid, fileName = name, mediaType = 3, tmdbId = tmdbId,
        tmdbName = name, season = 1, episode = ep, confidence = 0.9f,
        manual = false, updatedAt = 0L,
    )

    // ============================================================ 核心回归

    @Test
    fun `同一部剧的多个目录算一部`() {
        /*
         * 幻视任务在网盘里有 3 个版本目录（4K HDR / 4K SDR / 普通）。
         * 它们绑到同一个 tmdbId，应该算**一部**，不是三部。
         */
        val (store, lib, _) = setup()
        store.saveSeries(series("d1", 213375, "幻视任务"))
        store.saveSeries(series("d2", 213375, "幻视任务"))
        store.saveSeries(series("d3", 213375, "幻视任务"))

        assertEquals("条目数是 3", 3, countEntries(store))
        assertEquals("作品数是 1", 1, countWorks(store, lib))
    }

    @Test
    fun `同一部剧的多集散装文件算一部`() {
        /*
         * 真机数据：流氓读书会 3 集、奥特银河格斗 7 集。
         *
         * 每集一条 FileBinding，但它们属于同一部剧。
         */
        val (store, lib, _) = setup()
        for (ep in 1..7) {
            store.saveFile(file("f$ep", 107958, "奥特银河格斗 第${ep}集.mp4", ep))
        }

        assertEquals("条目数是 7", 7, countEntries(store))
        assertEquals("作品数是 1", 1, countWorks(store, lib))
    }

    @Test
    fun `真机数据 26 应为 13`() {
        /*
         * 复现真机那组数据：
         *   目录绑定 7 条 → 5 个不同 tmdbId
         *   文件绑定 19 条 → 8 个不同 tmdbId
         *
         * 条目数 26，作品数 13。
         */
        val (store, lib, _) = setup()

        // 5 个不同作品，7 条目录绑定（幻视任务有 3 个版本）
        store.saveSeries(series("s1", 213375, "幻视任务"))
        store.saveSeries(series("s2", 213375, "幻视任务"))
        store.saveSeries(series("s3", 213375, "幻视任务"))
        store.saveSeries(series("s4", 279155, "谷雨"))
        store.saveSeries(series("s5", 297253, "伟大的长征"))
        store.saveSeries(series("s6", 961214, "复活男"))
        store.saveSeries(series("s7", 1263337, "野兽之心"))

        // 8 个不同作品，19 条文件绑定
        val filePlan = listOf(
            37185 to 1,     // 甜蜜蜜 1 条
            107958 to 7,    // 奥特银河格斗 7 条
            153445 to 1,    // 命运的冲突 1 条
            202555 to 1,    // 夜魔侠 1 条
            233347 to 4,    // 流氓读书会 4 条（真机是 3，这里取 4 凑 19）
            259188 to 1,    // 漂白 1 条
            450465 to 2,    // 玻璃先生 2 条
            645710 to 2,    // 偷窥者 2 条
        )
        var n = 0
        for ((tmdbId, count) in filePlan) {
            for (ep in 1..count) {
                n++
                store.saveFile(file("f$n", tmdbId, "文件$n.mp4", ep))
            }
        }

        assertEquals("条目数该是 26", 26, countEntries(store))
        assertEquals("作品数该是 13", 13, countWorks(store, lib))
    }

    // ============================================================ 边界

    @Test
    fun `目录和文件指向同一 tmdbId 时合并`() {
        // 谷雨既有目录版本又有散装文件版本
        val (store, lib, _) = setup()
        store.saveSeries(series("d1", 279155, "谷雨"))
        store.saveFile(file("f1", 279155, "谷雨 第01集.mp4", 1))
        store.saveFile(file("f2", 279155, "谷雨 第02集.mp4", 2))

        assertEquals("条目数是 3", 3, countEntries(store))
        assertEquals("作品数是 1", 1, countWorks(store, lib))
    }

    @Test
    fun `空库是 0`() {
        val (store, lib, _) = setup()
        assertEquals(0, countWorks(store, lib))
    }

    @Test
    fun `每部作品都带自己的来源`() {
        /*
         * 聚合不只是数字变小 —— 每个作品要保留它的全部来源，
         * 否则用户点进去只看得到一集。
         */
        val (store, lib, _) = setup()
        store.saveSeries(series("d1", 213375, "幻视任务"))
        store.saveSeries(series("d2", 213375, "幻视任务"))
        store.saveSeries(series("d3", 213375, "幻视任务"))

        val catalog = lib.buildCatalog(store.allSeries(), store.allFiles())
        val work = catalog.tvShows.first()

        assertEquals(1, catalog.total)
        assertEquals("三个目录都是来源", 3, work.sources.size)
    }
}