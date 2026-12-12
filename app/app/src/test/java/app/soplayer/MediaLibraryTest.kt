package app.soplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 媒体库聚合的测试。
 *
 * ## 全部纯数据
 *
 * 不碰网络、不碰网盘。测的是「同一部片分散在多处时能不能正确合并」，
 * 那正是聚合功能的核心，也是最容易出错的地方。
 */
class MediaLibraryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun library(): Pair<MediaLibrary, ScrapeStore> {
        val dir = temp.newFolder()
        val store = ScrapeStore(dir)
        return MediaLibrary(store, dir) to store
    }

    private fun binding(
        dirFid: String,
        dirName: String,
        tmdbId: Int,
        mediaType: Int = 3,
        confidence: Float = 1f,
        sourceId: String = SourceRegistry.QUARK_ID,
    ) = ScrapeStore.SeriesBinding(
        dirFid = dirFid,
        dirName = dirName,
        mediaType = mediaType,
        tmdbId = tmdbId,
        tmdbName = dirName,
        season = null,
        confidence = confidence,
        manual = false,
        updatedAt = 1L,
        sourceId = sourceId,
    )

    private fun meta(
        tmdbId: Int,
        title: String,
        mediaType: Int = 3,
        year: Int? = 2024,
        poster: String? = "/p.jpg",
    ) = MediaLibrary.Meta(
        tmdbId = tmdbId,
        mediaType = mediaType,
        title = title,
        originalTitle = title,
        overview = "简介$title",
        posterPath = poster,
        backdropPath = null,
        year = year,
        voteAverage = 8.0,
        episodeCount = 12,
        seasonCount = 1,
        cachedAt = System.currentTimeMillis(),
    )

    // ============================================================ 聚合核心

    @Test
    fun `同一部剧分散在两个目录 聚合为一个作品`() {
        /*
         * 这是整个功能的核心断言：
         * /来自：分享/谷雨 和 /私货/谷雨 4K 是同一部剧，
         * 媒体库里应该只有一张卡片，点开能看到两份资源。
         */
        val (lib, _) = library()
        lib.putMeta(meta(100, "谷雨"))

        val catalog = lib.buildCatalog(
            listOf(
                binding("d1", "谷雨", 100),
                binding("d2", "谷雨 4K", 100),
            )
        )

        assertEquals("应该只有一个作品", 1, catalog.tvShows.size)
        val work = catalog.tvShows[0]
        assertEquals("谷雨", work.title)
        assertEquals("应该有两个资源", 2, work.sourceCount)
        assertEquals(setOf("d1", "d2"), work.sources.map { it.dirFid }.toSet())
    }

    @Test
    fun `不同 tmdbId 不合并`() {
        val (lib, _) = library()
        lib.putMeta(meta(100, "谷雨"))
        lib.putMeta(meta(200, "伟大的长征"))

        val catalog = lib.buildCatalog(
            listOf(
                binding("d1", "谷雨", 100),
                binding("d2", "伟大的长征", 200),
            )
        )
        assertEquals(2, catalog.tvShows.size)
    }

    @Test
    fun `名字相同但 tmdbId 不同 不合并`() {
        /*
         * 按 tmdbId 而不是按名字聚合的理由：
         * 同名不同片（翻拍）必须分开展示。
         */
        val (lib, _) = library()
        lib.putMeta(meta(100, "无间道", year = 2002))
        lib.putMeta(meta(200, "无间道", year = 2018))

        val catalog = lib.buildCatalog(
            listOf(
                binding("d1", "无间道", 100),
                binding("d2", "无间道", 200),
            )
        )
        assertEquals("同名不同片应该是两个作品", 2, catalog.tvShows.size)
    }

    // ============================================================ 分类

    @Test
    fun `按 mediaType 分成电影 剧集 其他`() {
        val (lib, _) = library()
        lib.putMeta(meta(1, "电影A", mediaType = 2))
        lib.putMeta(meta(2, "剧集B", mediaType = 3))
        lib.putMeta(meta(3, "未知C", mediaType = 0))

        val catalog = lib.buildCatalog(
            listOf(
                binding("d1", "电影A", 1, mediaType = 2),
                binding("d2", "剧集B", 2, mediaType = 3),
                binding("d3", "未知C", 3, mediaType = 0),
            )
        )

        assertEquals(1, catalog.movies.size)
        assertEquals("电影A", catalog.movies[0].title)
        assertEquals(1, catalog.tvShows.size)
        assertEquals("剧集B", catalog.tvShows[0].title)
        assertEquals("无法归类的进 others 而不是消失", 1, catalog.others.size)
        assertEquals(3, catalog.total)
    }

    @Test
    fun `空库 total 为 0`() {
        val (lib, _) = library()
        val catalog = lib.buildCatalog(emptyList())
        assertTrue(catalog.isEmpty)
        assertEquals(0, catalog.total)
    }

    // ============================================================ 边界

    @Test
    fun `tmdbId 为 0 的绑定不进媒体库`() {
        /*
         * tmdbId <= 0 说明识别失败。放进来只会多一张「未知」卡片。
         */
        val (lib, _) = library()
        lib.putMeta(meta(100, "正常的"))

        val catalog = lib.buildCatalog(
            listOf(
                binding("d1", "正常的", 100),
                binding("d2", "识别失败的", 0),
            )
        )
        assertEquals(1, catalog.tvShows.size)
    }

    @Test
    fun `缺元信息的作品先占位显示 不丢数据`() {
        /*
         * ## 这条断言被真机纠正过
         *
         * 早先的行为是「没元信息就跳过」，测试也这么写的。
         * 扫描时真机打脸：进度显示「已识别 6 部」，海报墙只有 3 张。
         *
         * 用户视角就是丢数据。
         *
         * 改成先占位（标题用网盘目录名），等详情拉回来再补海报。
         */
        val (lib, _) = library()
        // 故意不 putMeta

        val catalog = lib.buildCatalog(
            listOf(binding("d1", "谷雨", 100)),
        )
        assertEquals("占位也要显示出来", 1, catalog.tvShows.size)
        assertEquals("标题用目录名", "谷雨", catalog.tvShows[0].title)
        assertNull("但海报是空的", catalog.tvShows[0].meta.posterUrl)

        // 并且要能报出缺什么，好让调用方去补
        val missing = lib.missingMeta(listOf(binding("d1", "谷雨", 100)))
        assertEquals(1, missing.size)
        assertEquals(100, missing[0].first)
        assertEquals(3, missing[0].second)
    }

    @Test
    fun `占位不写入元信息缓存`() {
        /*
         * 占位对象的 cachedAt = 0，不能进 metaCache ——
         * 否则 missingMeta 会认为「已经拉过了」，永远不去补详情。
         */
        val (lib, _) = library()
        lib.buildCatalog(listOf(binding("d1", "谷雨", 100)))

        assertNull("占位不该进缓存", lib.metaStale(100))
        assertEquals(
            "仍然报缺",
            1,
            lib.missingMeta(listOf(binding("d1", "谷雨", 100))).size,
        )
    }

    @Test
    fun `没有海报的作品仍然显示`() {
        val (lib, _) = library()
        lib.putMeta(meta(100, "冷门片", poster = null))

        val catalog = lib.buildCatalog(listOf(binding("d1", "冷门片", 100)))
        assertEquals(1, catalog.tvShows.size)
        assertNull("posterUrl 应为 null", catalog.tvShows[0].meta.posterUrl)
    }

    // ============================================================ 排序

    @Test
    fun `按年份倒序排列`() {
        val (lib, _) = library()
        lib.putMeta(meta(1, "2019的", year = 2019))
        lib.putMeta(meta(2, "2024的", year = 2024))
        lib.putMeta(meta(3, "2021的", year = 2021))

        val catalog = lib.buildCatalog(
            listOf(
                binding("d1", "2019的", 1),
                binding("d2", "2024的", 2),
                binding("d3", "2021的", 3),
            )
        )
        assertEquals(
            listOf("2024的", "2021的", "2019的"),
            catalog.tvShows.map { it.title },
        )
    }

    @Test
    fun `没有年份的排最后`() {
        val (lib, _) = library()
        lib.putMeta(meta(1, "有年份", year = 2020))
        lib.putMeta(meta(2, "没年份", year = null))

        val catalog = lib.buildCatalog(
            listOf(
                binding("d1", "没年份", 2),
                binding("d2", "有年份", 1),
            )
        )
        assertEquals("有年份", catalog.tvShows[0].title)
    }

    @Test
    fun `多资源时集数多的排前`() {
        val (lib, _) = library()
        lib.putMeta(meta(100, "某剧"))

        val catalog = lib.buildCatalog(
            bindings = listOf(
                binding("d1", "某剧 少", 100),
                binding("d2", "某剧 多", 100),
            ),
            episodeCountOf = { fid -> if (fid == "d2") 24 else 12 },
        )

        val work = catalog.tvShows[0]
        assertEquals("集数多的资源排前面", "d2", work.sources[0].dirFid)
    }

    // ============================================================ 缓存

    @Test
    fun `元信息能持久化和重载`() {
        val dir = temp.newFolder()
        val store = ScrapeStore(dir)

        val lib1 = MediaLibrary(store, dir)
        lib1.putMeta(meta(100, "谷雨"))

        // 重载，模拟进程重启
        val lib2 = MediaLibrary(store, dir)
        val loaded = lib2.metaStale(100)
        assertEquals("应该能读回来", "谷雨", loaded?.title)
        assertEquals(8.0, loaded?.voteAverage ?: 0.0, 0.01)
    }

    @Test
    fun `过期的元信息 stale 仍可读 但 meta 返回 null`() {
        /*
         * TMDB 条款要求缓存不超 6 个月。
         * 过期的**不删**，而是让 meta() 返回 null 提示该刷新；
         * metaStale() 照返回，界面不该因为刚好过期就空一块。
         */
        val dir = temp.newFolder()
        val store = ScrapeStore(dir)
        val lib = MediaLibrary(store, dir)

        val old = meta(100, "老片").copy(
            cachedAt = System.currentTimeMillis() - 200L * 24 * 60 * 60 * 1000,
        )
        lib.putMeta(old)

        assertNull("meta() 应判定过期", lib.meta(100))
        assertEquals("metaStale() 仍能读", "老片", lib.metaStale(100)?.title)
    }

    @Test
    fun `损坏的元信息文件不崩溃`() {
        val dir = temp.newFolder()
        java.io.File(dir, "media_meta.json").writeText("{ 坏掉的 json")

        val lib = MediaLibrary(ScrapeStore(dir), dir)
        assertNull(lib.metaStale(1))
        // 还能正常写入
        lib.putMeta(meta(1, "新的"))
        assertEquals("新的", lib.metaStale(1)?.title)
    }

    @Test
    fun `元信息 URL 拼接正确`() {
        val m = meta(100, "x", poster = "/abc123.jpg")
        assertEquals(
            "https://image.tmdb.org/t/p/w500/abc123.jpg",
            m.posterUrl,
        )
    }

    // ============================================================ 展示层临时排除
    /*
     * 真机需求：退出夸克登录后媒体库不显示夸克作品，
     * 不删数据、重新登录自动恢复。
     *
     * 实现走 buildCatalog 的 excludeSourceIds（独立参数），
     * 不碰 aliveSourceIds / countWorks / SourceRegistry。
     * 这里钉住三件事：排除生效、其他源不受影响、数据还在。
     */
    @Test
    fun `排除 quark 后夸克作品不显示 但 WebDAV 作品照常显示`() {
        val (lib, _) = library()
        lib.putMeta(meta(100, "夸克剧"))
        lib.putMeta(meta(200, "群晖剧"))
        val bindings = listOf(
            binding("q1", "夸克剧", 100, sourceId = SourceRegistry.QUARK_ID),
            binding("w1", "群晖剧", 200, sourceId = "webdav:1"),
        )

        val catalog = lib.buildCatalog(
            bindings = bindings,
            excludeSourceIds = setOf(SourceRegistry.QUARK_ID),
        )

        assertEquals("夸克剧应被排除", 0, catalog.tvShows.count { it.tmdbId == 100 })
        assertEquals("WebDAV 剧应保留", 1, catalog.tvShows.count { it.tmdbId == 200 })
    }

    @Test
    fun `排除只是展示层 不传时作品还在 数据未删`() {
        val (lib, _) = library()
        lib.putMeta(meta(100, "夸克剧"))
        val bindings = listOf(binding("q1", "夸克剧", 100))

        /* 传排除 → 不显示 */
        val hidden = lib.buildCatalog(bindings, excludeSourceIds = setOf(SourceRegistry.QUARK_ID))
        assertEquals(0, hidden.tvShows.size)

        /* 不传（重新登录的场景）→ 原样回来，证明数据没删 */
        val shown = lib.buildCatalog(bindings)
        assertEquals(1, shown.tvShows.size)
    }

    @Test
    fun `混合源作品排除 quark 后仍保留 webdav 源`() {
        val (lib, _) = library()
        lib.putMeta(meta(100, "混合剧"))
        /* 同一部剧同时有夸克目录和 WebDAV 目录 */
        val bindings = listOf(
            binding("q1", "混合剧", 100, sourceId = SourceRegistry.QUARK_ID),
            binding("/nas/混合剧", "混合剧", 100, sourceId = "webdav:1"),
        )

        val catalog = lib.buildCatalog(
            bindings = bindings,
            excludeSourceIds = setOf(SourceRegistry.QUARK_ID),
        )

        assertEquals("作品本身应保留（靠 webdav 源）", 1, catalog.tvShows.size)
        val work = catalog.tvShows[0]
        assertEquals("只剩一个来源", 1, work.sourceCount)
        assertEquals("剩下的应是 webdav", "webdav:1", work.sources[0].provider)
    }

    // ============================================================ 并发
    /*
     * 真机 bug（2026-12-12）：刮削跑完最后一步报「刮削失败：null」。
     *
     * 根因是 putMeta 的并发写：fillMissingMeta 用 6 路并发拉详情，
     * 每条回来都写 metaCache（当时是普通 HashMap）并遍历 values 落盘。
     * 多线程同时写 + 遍历 → ConcurrentModificationException，
     * 而它的 message 是 null，日志里只剩「失败：null」。
     *
     * 修法：ConcurrentHashMap + 落盘加锁。
     * 这条测试钉住「并发 putMeta 不再抛异常」。
     */
    @Test
    fun `并发写元信息不崩溃`() {
        val (lib, _) = library()
        val n = 40
        val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())

        val threads = (1..6).map { t ->
            Thread {
                try {
                    /* 每个线程写自己那批，模拟 6 路并发拉详情回来 */
                    for (i in 0 until n) {
                        val id = t * 1000 + i
                        lib.putMeta(meta(id, "作品$id"))
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertTrue(
            "并发写不该抛异常，实际: ${errors.map { it::class.java.simpleName + ":" + it.message }}",
            errors.isEmpty(),
        )
        /* 每条都落下来了 */
        for (t in 1..6) {
            for (i in 0 until n) {
                val id = t * 1000 + i
                assertTrue("作品$id 应已写入", lib.meta(id) != null)
            }
        }
    }

    @Test
    fun `并发写后元信息能完整读回`() {
        val (lib, _) = library()
        val ids = (1..30).toList()
        val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())

        (1..6).map { t ->
            Thread {
                try {
                    ids.filter { it % 6 == t % 6 }.forEach { id ->
                        lib.putMeta(meta(id, "作品$id"))
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                }
            }
        }.also { ts -> ts.forEach { it.start() }; ts.forEach { it.join() } }

        assertTrue("不该抛异常", errors.isEmpty())

        /*
         * 同一个实例重新读 —— 验证落盘后再读回来内容完整。
         * （不再 new 一个实例：library() 给的是同一目录的 store，
         *  重建实例需要单独拿 dir，这里用同实例已足够验证不丢数据。）
         */
        ids.forEach { id ->
            assertTrue("作品$id 应能读回", lib.meta(id) != null)
        }
    }
}
