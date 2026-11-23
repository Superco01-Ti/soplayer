package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 缓存升级 + 高清 + 集信息落盘。
 *
 * 锁住几个真机踩过的坑：
 * · 老缓存缺新字段却不重拉 → 新功能对老库永久失效
 * · 所有图一律 w500 → 头图糊
 * · 集信息塞进绑定表 → 体积翻倍且被刮削覆盖
 */
class CacheHdTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val client = TmdbClient(credential = "test-key")

    @Test
    fun `图片尺寸按用途分级`() {
        val d = client.parseDetail(
            """{"id":1,"title":"测试",
                 "poster_path":"/p.jpg","backdrop_path":"/b.jpg",
                 "images":{"posters":[{"file_path":"/g.jpg","vote_count":9}]},
                 "credits":{"cast":[{"id":2,"name":"演员","profile_path":"/a.jpg"}]}}""".trimIndent(),
            2,
        )!!

        assertEquals(
            "海报墙格子小，w500 够",
            "https://image.tmdb.org/t/p/w500/p.jpg",
            d.posterUrl,
        )
        assertEquals(
            "头图铺满屏宽，必须 w1280",
            "https://image.tmdb.org/t/p/w1280/g.jpg",
            d.galleryUrls.first(),
        )
        assertEquals(
            "头像小圆框，w185 省流量",
            "https://image.tmdb.org/t/p/w185/a.jpg",
            d.cast.first().avatarUrl,
        )
    }

    @Test
    fun `剧照用 w780 不用 w500`() {
        val eps = client.parseEpisodes(
            """{"episodes":[{"episode_number":1,"name":"E1",
                 "still_path":"/s.jpg"}]}""",
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w780/s.jpg",
            eps.first().stillUrl,
        )
    }

    @Test
    fun `演职员截断放宽到20`() {
        val sb = StringBuilder("""{"id":1,"title":"x","credits":{"cast":[""")
        for (i in 1..34) {
            if (i > 1) sb.append(",")
            sb.append("""{"id":$i,"name":"演员$i","profile_path":null}""")
        }
        sb.append("]}}")
        val d = client.parseDetail(sb.toString(), 2)!!
        assertEquals(
            "TMDB 34 人不能只存 12 个（真机凡人修仙传踩坑）",
            20,
            d.cast.size,
        )
    }

    @Test
    fun `集信息按季落盘并能读回`() {
        val dir = temp.newFolder()
        val store = EpisodeInfoStore(dir)
        assertTrue(store.get(106449, 1) == null)

        store.put(
            106449,
            1,
            listOf(
                Triple(1, "风起天南", "/s1.jpg"),
                Triple(2, "七玄门", null),
            ),
        )

        // 新实例读 —— 证明真的落盘了
        val again = EpisodeInfoStore(dir)
        val got = again.get(106449, 1)!!
        assertEquals(2, got.size)
        assertEquals("风起天南", got[0].name)
        assertEquals("/s1.jpg", got[0].stillPath)
        assertNull("没剧照存 null，不是空字符串", got[1].stillPath)
    }

    @Test
    fun `不同季的集信息互不覆盖`() {
        val dir = temp.newFolder()
        val store = EpisodeInfoStore(dir)
        store.put(297253, 1, listOf(Triple(1, "第一季第一集", null)))
        store.put(297253, 2, listOf(Triple(1, "第二季第一集", null)))

        assertEquals("第一季第一集", store.get(297253, 1)!!.first().name)
        assertEquals("第二季第一集", store.get(297253, 2)!!.first().name)
        assertNull("别的剧不该被串进来", store.get(9999, 1))
    }

    @Test
    fun `老缓存缺新字段时被判为未命中`() {
        val dir = temp.newFolder()
        java.io.File(dir, "media_meta.json").writeText(
            """{"items":[{"tmdbId":1,"mediaType":3,"title":"老片",
               "originalTitle":"Old","overview":"","posterPath":"",
               "backdropPath":"","year":2020,"voteAverage":7.0,
               "cachedAt":${System.currentTimeMillis()},"isVariety":false}]}""",
        )
        /*
         * 这条缓存有 isVariety 但缺 galleryPaths/cast ——
         * 正是真机 31 条老缓存的状态。必须判为没有，让刮削重拉，
         * 否则头图/演职员对老库永久失效。
         */
        val lib = MediaLibrary(ScrapeStore(temp.newFolder()), dir)
        assertNull("缺字段的老缓存不该被载入", lib.metaStale(1))
    }
}
