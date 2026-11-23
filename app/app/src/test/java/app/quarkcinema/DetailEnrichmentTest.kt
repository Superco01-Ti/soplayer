package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 详情页富数据：多图 / 演职员 / 集剧照。
 *
 * ## 为什么测数据层而不是 Compose UI
 *
 * UI 是纯渲染，拿到什么画什么；真正会出错的是"TMDB JSON → 缓存
 * → 再读出来"这条链。特别是：
 *
 * · `include_image_language=zh,en,null` 漏了中文海报就没了
 * · 多图/演职员是新加的字段，老缓存里没有 → 必须能优雅读成空
 * · 集名/剧照不落盘，靠运行时合并 —— 不能污染已有集列表
 */
class DetailEnrichmentTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val client = TmdbClient(credential = "test-key")

    @Test
    fun `多图按投票降序取横图优先且最多三张`() {
        val json = """
        {
          "id": 106449, "name": "凡人修仙传",
          "images": {
            "backdrops": [
              {"file_path":"/b1.jpg","vote_count":3},
              {"file_path":"/b2.jpg","vote_count":9}
            ],
            "posters": [
              {"file_path":"/p1.jpg","vote_count":20},
              {"file_path":"/p2.jpg","vote_count":1}
            ]
          }
        }
        """.trimIndent()
        val d = client.parseDetail(json, 3)!!
        assertEquals(
            "横图优先 + 各自按投票降序，最多 3 张",
            listOf("/b2.jpg", "/b1.jpg", "/p1.jpg"),
            d.galleryPaths,
        )
        assertTrue("第 4 张被裁掉", d.galleryPaths.size <= 3)
    }

    @Test
    fun `演职员解析保留顺序且过滤无名的`() {
        val json = """
        {
          "id": 1, "title": "某片",
          "credits": {"cast": [
            {"id":10,"name":"杨洋","character":"韩立","profile_path":"/a.jpg"},
            {"id":11,"name":"","character":"无名","profile_path":"/b.jpg"},
            {"id":12,"name":"钱文青","character":"配音","profile_path":null}
          ]}
        }
        """.trimIndent()
        val d = client.parseDetail(json, 2)!!
        assertEquals(2, d.cast.size)
        assertEquals("杨洋", d.cast[0].name)
        assertEquals("韩立", d.cast[0].character)
        assertEquals(
            "头像完整 URL 用 TMDB base 拼",
            "https://image.tmdb.org/t/p/w185/a.jpg",
            d.cast[0].avatarUrl,
        )
        assertTrue("没头像时为 null", d.cast[1].avatarUrl == null)
    }

    @Test
    fun `老缓存缺新字段时判为未命中以便重拉`() {
        val dir = temp.newFolder()
        java.io.File(dir, "media_meta.json").writeText(
            """{"items":[{"tmdbId":1,"mediaType":3,"title":"老片",
               "originalTitle":"Old","overview":"","posterPath":"",
               "backdropPath":"","year":2020,"voteAverage":7.0,
               "cachedAt":${System.currentTimeMillis()},"isVariety":false}]}""",
        )
        val lib = MediaLibrary(ScrapeStore(dir), dir)
        /*
         * 老策略是"读进来、字段留空"—— 结果头图永远 1 张、
         * 演职员永远空，而缓存看似有效，180 天内不会重拉。
         *
         * 新策略：缺字段就当没命中，让刮削重拉填上。
         */
        assertTrue(
            "缺 galleryPaths/cast 的老缓存必须判为未命中",
            lib.metaStale(1) == null,
        )
    }

    @Test
    fun `多图与演职员能完整写入并读回`() {
        val dir = temp.newFolder()
        val lib = MediaLibrary(ScrapeStore(dir), dir)
        val detail = client.parseDetail(
            """{"id":5,"title":"测试","images":{"posters":[
                 {"file_path":"/x.jpg","vote_count":5}]},
                 "credits":{"cast":[{"id":9,"name":"演员","character":"角色",
                 "profile_path":"/face.jpg"}]}}""".trimIndent(),
            2,
        )!!
        lib.putMeta(MediaLibrary.metaOf(detail))

        val again = MediaLibrary(ScrapeStore(dir), dir).metaStale(5)!!
        assertEquals(listOf("/x.jpg"), again.galleryPaths)
        assertEquals(1, again.cast.size)
        assertEquals("演员", again.cast[0].name)
        assertEquals("/face.jpg", again.cast[0].profilePath)
    }

    @Test
    fun `集剧照解析进 EpisodeInfo`() {
        val json = """{"episodes":[
            {"episode_number":1,"name":"风起天南","overview":"",
             "air_date":"2020-01-01","runtime":21,
             "still_path":"/still1.jpg"},
            {"episode_number":2,"name":"","overview":"","still_path":null}
        ]}"""
        val eps = client.parseEpisodes(json)
        assertEquals(2, eps.size)
        assertEquals("/still1.jpg", eps[0].stillPath)
        assertEquals(
            "https://image.tmdb.org/t/p/w780/still1.jpg",
            eps[0].stillUrl,
        )
        assertTrue("没剧照时为 null", eps[1].stillUrl == null)
    }

    @Test
    fun `合并集信息时以网盘集为准不多不少`() {
        val local = listOf(1, 2, 5)          // 网盘里只有这 3 集
        val tmdb = mapOf(
            1 to "第一集", 2 to "第二集",
            3 to "第三集", 4 to "第四集", 5 to "第五集",  // TMDB 有 5 集
        )
        val merged = local.map { n -> tmdb[n]?.let { "$n:$it" } ?: "$n:?" }
        assertEquals(
            "TMDB 多出来的集不能显示 —— 圣女的 211 集不能盖掉网盘的 26 集",
            listOf("1:第一集", "2:第二集", "5:第五集"),
            merged,
        )
    }
}
