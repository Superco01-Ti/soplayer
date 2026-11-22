package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 刮削绑定的 sourceId 持久化测试。
 *
 * 外部源（WebDAV/SMB）识别出的绑定必须记住来源，否则媒体库
 * 海报墙点播放时会错误地走夸克链路。
 */
class ScrapeSourceIdTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newStore() = ScrapeStore(File(tmp.root, "scrape"))

    @Test
    fun `目录级绑定的 sourceId 能持久化并读回`() {
        val store = newStore()
        store.saveSeries(
            ScrapeStore.SeriesBinding(
                dirFid = "夸克/谷雨",
                dirName = "谷雨",
                mediaType = 3,
                tmdbId = 279155,
                tmdbName = "谷雨",
                season = null,
                confidence = 0.6f,
                manual = false,
                updatedAt = 1L,
                sourceId = "webdav:1",
            )
        )

        // 新建一个 store 实例，模拟重启后从磁盘读
        val reloaded = newStore()
        assertEquals("webdav:1", reloaded.loadSeries("夸克/谷雨")!!.sourceId)
    }

    @Test
    fun `单集级绑定的 sourceId 能持久化并读回`() {
        val store = newStore()
        store.saveFile(
            ScrapeStore.FileBinding(
                fileFid = "夸克/片.mkv",
                fileName = "片.mkv",
                mediaType = 2,
                tmdbId = 645710,
                tmdbName = "偷窥者",
                season = 1,
                episode = 0,
                confidence = 0.6f,
                manual = false,
                updatedAt = 1L,
                sourceId = "smb:1",
            )
        )
        val reloaded = newStore()
        assertEquals("smb:1", reloaded.loadFile("夸克/片.mkv")!!.sourceId)
    }

    @Test
    fun `旧绑定没有 sourceId 时默认 quark`() {
        // 模拟旧格式 JSON（无 sourceId 字段）
        val dir = File(tmp.root, "scrape")
        dir.mkdirs()
        File(dir, "scrape_bindings.json").writeText("""
            {"series":[{"dirFid":"old123","dirName":"旧片","mediaType":2,"tmdbId":123,
              "tmdbName":"旧片","season":null,"confidence":1.0,"manual":false,"updatedAt":1}],
             "files":[]}
        """.trimIndent())
        val store = ScrapeStore(dir)
        assertEquals(SourceRegistry.QUARK_ID, store.loadSeries("old123")!!.sourceId)
    }

    @Test
    fun `mediaLibrary 聚合时把绑定的 sourceId 填进 Source provider`() {
        val store = newStore()
        store.saveFile(
            ScrapeStore.FileBinding(
                fileFid = "夸克/片.mkv", fileName = "片.mkv", mediaType = 2,
                tmdbId = 645710, tmdbName = "偷窥者", season = 1, episode = 0,
                confidence = 0.6f, manual = false, updatedAt = 1L,
                sourceId = "webdav:1",
            )
        )
        // 用 org.json 直接给 meta，避免触发 TMDB 网络请求
        val lib = MediaLibrary(store, File(tmp.root, "library"))
        // putMeta 会持久化但不发网络
        lib.putMeta(MediaLibrary.Meta(
            tmdbId = 645710, mediaType = 2, title = "偷窥者", originalTitle = "The Voyeurs",
            overview = "", posterPath = null, backdropPath = null, year = 2021,
            voteAverage = 6.8, episodeCount = null, seasonCount = null, cachedAt = 1L,
        ))
        val catalog = lib.buildCatalog(emptyList(), store.allFiles())
        assertEquals(1, catalog.total)
        assertEquals("webdav:1", catalog.movies.first().sources.first().provider)
    }
}
