package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 清理「网盘里已经不存在」的绑定。
 *
 * ## 背景（真机 bug）
 *
 * 用户删了一批网盘文件后：
 *
 * · 索引跟着更新了（`DriveIndex.replaceChildren` 用完整列表替换子项）
 * · 但**绑定表从来没人清** —— 媒体库里那些作品还在，
 *   点进去一个可播放文件都没有
 *
 * 实测：「庆余年」仍显示 83 集，`variantCount == 0`，一集都播不了。
 *
 * 根因：`Change.Remove` 只有产生方，全项目没有消费方。
 */
class PruneMissingTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun seriesBinding(dirFid: String, sourceId: String = SourceRegistry.QUARK_ID) =
        ScrapeStore.SeriesBinding(
            dirFid = dirFid,
            dirName = dirFid,
            mediaType = 3,
            tmdbId = 100,
            tmdbName = "某剧",
            season = null,
            confidence = 1f,
            manual = false,
            updatedAt = 0L,
            sourceId = sourceId,
            episodes = listOf(
                ScrapeStore.SeriesBinding.EpisodeAssignment(
                    fileFid = "$dirFid-ep1",
                    fileName = "01.mkv",
                    season = 1,
                    episode = 1,
                )
            ),
        )

    private fun fileBinding(fileFid: String, sourceId: String = SourceRegistry.QUARK_ID) =
        ScrapeStore.FileBinding(
            fileFid = fileFid,
            fileName = "$fileFid.mkv",
            mediaType = 2,
            tmdbId = 200,
            tmdbName = "某电影",
            season = 1,
            episode = 1,
            confidence = 1f,
            manual = false,
            updatedAt = 0L,
            sourceId = sourceId,
        )

    @Test
    fun `索引里没有的绑定会被清掉`() {
        val store = ScrapeStore(temp.newFolder())
        store.saveSeries(seriesBinding("dir-alive"))
        store.saveSeries(seriesBinding("dir-gone"))
        store.saveFile(fileBinding("file-alive"))
        store.saveFile(fileBinding("file-gone"))

        val pruned = store.pruneMissing(setOf("dir-alive", "file-alive"))

        assertEquals("应清掉 dir-gone 与 file-gone 两条", 2, pruned)
        assertNotNull(store.loadSeries("dir-alive"))
        assertNull("网盘里没了的目录要解绑", store.loadSeries("dir-gone"))
        assertNotNull(store.loadFile("file-alive"))
        assertNull("网盘里没了的文件要解绑", store.loadFile("file-gone"))
    }

    @Test
    fun `索引为空时一条都不清`() {
        val store = ScrapeStore(temp.newFolder())
        store.saveSeries(seriesBinding("dir-a"))
        store.saveFile(fileBinding("file-a"))

        val pruned = store.pruneMissing(emptySet())

        /*
         * 「网盘真的空了」和「索引没同步成功」从数据上分不出来。
         * 前者概率极低，后者一旦误判就把用户所有绑定清光 —— 取小：不删。
         */
        assertEquals(0, pruned)
        assertNotNull(store.loadSeries("dir-a"))
        assertNotNull(store.loadFile("file-a"))
    }

    @Test
    fun `外部源的绑定不受索引影响`() {
        val store = ScrapeStore(temp.newFolder())
        store.saveSeries(seriesBinding("nas-dir", sourceId = "webdav:1"))
        store.saveFile(fileBinding("nas-file", sourceId = "webdav:1"))
        store.saveSeries(seriesBinding("quark-dir"))

        /* 索引只覆盖夸克 —— 传给它的存活集合里当然没有 NAS 的 fid */
        val pruned = store.pruneMissing(setOf("other-quark-fid"))

        assertEquals("只该清夸克那条，NAS 的两条要留着", 1, pruned)
        assertNotNull("外部源不在索引里，不能跟着清", store.loadSeries("nas-dir"))
        assertNotNull(store.loadFile("nas-file"))
        assertNull(store.loadSeries("quark-dir"))
    }

    @Test
    fun `全部存活时不动也不会重复持久化`() {
        val store = ScrapeStore(temp.newFolder())
        store.saveSeries(seriesBinding("d1"))
        store.saveFile(fileBinding("f1"))

        assertEquals(0, store.pruneMissing(setOf("d1", "f1", "unrelated-dir")))
        assertNotNull(store.loadSeries("d1"))
    }
}

