package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 集分配测试 —— 详情页「季 → 集」全靠它。
 *
 * 用真机结构做样本：网盘里一部剧常按画质分目录，
 * 每个目录里都是 `01.mkv 02.mkv ...`，同一集因此有多个版本。
 */
class AssignEpisodesTest {

    @get:Rule
    val temp = org.junit.rules.TemporaryFolder()

    /**
     * `assignEpisodes` 是纯逻辑（只解析文件名 + 序列判断），
     * 不碰网络也不读写存储，所以依赖给空壳即可。
     */
    private val svc by lazy {
        ScrapeService(
            search = { _, _, _ -> emptyList() },
            store = ScrapeStore(temp.newFolder()),
        )
    }

    private fun f(name: String, dir: String = "") =
        ScrapeService.FileInput(fid = "$dir/$name", name = name, dirHint = dir)

    @Test
    fun `纯数字文件名 按序列当集号`() {
        val files = (1..10).map { f("${it.toString().padStart(2, '0')}.mkv", "4K SDR") }
        val eps = svc.assignEpisodes(files, 1)
        assertEquals("10 个文件应解析出 10 集", 10, eps.size)
        assertTrue("应有第 1 集", eps.any { it.episode == 1 })
        assertTrue("应有第 10 集", eps.any { it.episode == 10 })
    }

    @Test
    fun `多画质目录 同一集归到同一个集号`() {
        // 两个画质目录，各有 01~05
        val files = listOf("4K SDR", "4K HDR").flatMap { dir ->
            (1..5).map { f("${it.toString().padStart(2, '0')}.mkv", dir) }
        }
        val eps = svc.assignEpisodes(files, 1)
        assertEquals("10 个文件都该有归属", 10, eps.size)

        val byEp = eps.groupBy { it.episode }
        assertEquals("应有 5 个集号", 5, byEp.size)
        assertTrue("每集应有 2 个版本（两个画质目录）", byEp.values.all { it.size == 2 })
        // dirHint 要带上，画质靠它区分
        assertTrue("dirHint 必须保留", eps.all { it.dirHint.isNotBlank() })
    }

    @Test
    fun `S01E01 标记优先于纯数字`() {
        val files = listOf(
            f("Show.S01E01.1080p.mkv", "S1"),
            f("Show.S01E02.1080p.mkv", "S1"),
        )
        val eps = svc.assignEpisodes(files, 1)
        assertEquals(2, eps.size)
        assertEquals(listOf(1, 2), eps.map { it.episode }.sorted())
        assertTrue("集号应来自 S01E0x", eps.all { it.season == 1 })
    }

    @Test
    fun `压缩包也参与集分配`() {
        // 余红旧事：4K 高码率 HDR/01.zip ... 13.zip
        val files = (1..13).map { f("${it.toString().padStart(2, '0')}.zip", "4K 高码率 HDR") }
        val eps = svc.assignEpisodes(files, 1)
        assertEquals("13 个压缩包应解析出 13 集", 13, eps.size)
    }

    @Test
    fun `跳号且带副本后缀的真实结构 也要能解析`() {
        /*
         * 真机结构（伟大的长征/4K SDR）：
         * 02.mkv 03.mkv 05(4).mkv 09(4).mkv 26(3).mkv 39(5).mkv 42.mkv
         *
         * 特点：① 跳号严重（2,3,5,9,26,39,42）② 部分带 (N) 副本后缀。
         * 早先要求「相邻差值 ≤ 3」，这种结构直接判成「不是集号」，
         * 结果整部剧一集都解析不出来。
         */
        val names = listOf(
            "02.mkv", "03.mkv", "05(4).mkv", "09(4).mkv",
            "26(3).mkv", "39(5).mkv", "42.mkv",
        )
        val files = names.map { f(it, "4K SDR") }
        val eps = svc.assignEpisodes(files, 1)
        assertEquals("7 个文件都该解析出集号", 7, eps.size)
        assertEquals(
            "集号应是 2,3,5,9,26,39,42",
            listOf(2, 3, 5, 9, 26, 39, 42),
            eps.map { it.episode }.sorted(),
        )
    }

    @Test
    fun `分辨率数字不被误当集号`() {
        // 1920x1080 这种不该被当成第 1920 集
        val files = listOf(f("1920x1080.mkv", ""), f("1280x720.mkv", ""))
        val eps = svc.assignEpisodes(files, 1)
        assertTrue("超范围数字不该成集号", eps.isEmpty())
    }
}
