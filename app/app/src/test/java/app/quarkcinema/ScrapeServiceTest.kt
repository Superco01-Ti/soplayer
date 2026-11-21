package app.quarkcinema

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ScrapeService 的降级链测试。
 *
 * ## 全部不碰网络
 *
 * 搜索函数是注入的 lambda，这里塞假实现。这样测试的是**决策逻辑**
 * ——集数分配、置信度、分级降级——而不是 TMDB 有没有响应。
 *
 * 那部分（JSON 解析、URL 拼接）在 `TmdbClientTest` 里已经覆盖了。
 */
class ScrapeServiceTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun store() = ScrapeStore(temp.newFolder())

    private fun svc(
        store: ScrapeStore = store(),
        search: suspend (String, Boolean, Int?) -> List<TmdbClient.Candidate>,
    ) = ScrapeService(search, store)

    /** 造一个候选。 */
    private fun cand(
        id: Int = 1,
        local: String = "某剧",
        orig: String = "某剧",
        tv: Boolean = true,
        year: Int? = 2024,
        pop: Double = 10.0,
    ) = TmdbClient.Candidate(
        id = id,
        localizedName = local,
        originalName = orig,
        mediaType = if (tv) 3 else 2,
        year = year,
        popularity = pop,
    )

    private fun file(name: String, fid: String = name) =
        ScrapeService.FileInput(fid = fid, name = name)

    // ============================================================ 第 1 级
    // 目录名锁定剧集 —— 主力路径

    @Test
    fun `第1级 目录有剧名 单集有完整标记`() = runBlocking {
        val s = store()
        val service = svc(s) { q, _, _ ->
            if (q == "谷雨") listOf(cand(id = 100, local = "谷雨", orig = "谷雨", year = 2024))
            else emptyList()
        }

        val out = service.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "dir1",
                name = "谷雨",
                files = listOf(
                    file("谷雨.S01E01.mkv"),
                    file("谷雨.S01E02.mkv"),
                    file("谷雨.S01E03.mkv"),
                ),
            )
        )

        assertTrue("应该识别成功（实际 $out）", out is ScrapeService.Outcome.Matched)
        out as ScrapeService.Outcome.Matched
        assertEquals(100, out.tmdbId)
        assertEquals(3, out.episodes.size)
        assertEquals(listOf(1, 2, 3), out.episodes.map { it.episode })
        assertTrue("集号全都解析出来了", out.episodes.all { it.season == 1 })
    }

    @Test
    fun `第1级 目录有剧名 单集只有纯数字序号`() = runBlocking {
        val s = store()
        val service = svc(s) { q, _, _ ->
            if (q == "伟大的长征") listOf(cand(id = 200, local = "伟大的长征", orig = "伟大的长征", year = 2024))
            else emptyList()
        }

        val out = service.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "dir2",
                name = "伟大的长征",
                files = listOf(
                    file("01.mkv"), file("02.mkv"), file("03.mkv"), file("04.mkv"),
                ),
            )
        )

        assertTrue(out is ScrapeService.Outcome.Matched)
        out as ScrapeService.Outcome.Matched
        assertEquals(4, out.episodes.size)
        // 纯数字连续 → 当集号
        assertEquals(listOf(1, 2, 3, 4), out.episodes.map { it.episode }.sorted())
    }

    @Test
    fun `第1级 一次目录匹配只发一次搜索请求`() = runBlocking {
        /*
         * 这是降级链最核心的收益：24 集只需 1 次 TMDB 请求，
         * 不是 24 次。这条测试守住它 —— 如果有人把实现改成
         * 「每集都搜一下」，这里会失败。
         */
        var calls = 0
        val service = svc { q, _, _ ->
            calls++
            if (q == "谷雨") listOf(cand(id = 100, local = "谷雨", orig = "谷雨", year = 2024))
            else emptyList()
        }

        service.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "dir",
                name = "谷雨",
                files = (1..24).map { file("谷雨.S01E%02d.mkv".format(it)) },
            )
        )

        assertEquals("24 集应该只搜 1 次（实际 $calls 次）", 1, calls)
    }

    // ============================================================ 第 2 级
    // 目录名不行，退回逐集

    @Test
    fun `第2级 目录名无意义时用单集文件名识别`() = runBlocking {
        val s = store()
        val service = svc(s) { q, _, _ ->
            if (q.contains("VisionQuest")) {
                listOf(cand(id = 300, local = "幻影任务", orig = "VisionQuest", year = 2026))
            } else emptyList()
        }

        val out = service.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "dir3",
                name = "新建文件夹",
                files = listOf(
                    file("VisionQuest.2026.S01E01.mkv"),
                    file("VisionQuest.2026.S01E02.mkv"),
                    file("VisionQuest.2026.S01E03.mkv"),
                ),
            )
        )

        assertTrue("应该靠单集文件名识别成功（实际 $out）", out is ScrapeService.Outcome.Matched)
        out as ScrapeService.Outcome.Matched
        assertEquals(300, out.tmdbId)
    }

    @Test
    fun `第2级 识别成功后回写目录级绑定`() = runBlocking {
        /*
         * 逐集识别成功后必须存目录级绑定，否则下次进来又要逐集搜一遍。
         * 这是「第 2 级补出第 1 级缺的信息」的落地。
         */
        val s = store()
        val service = svc(s) { q, _, _ ->
            if (q.contains("VisionQuest")) {
                listOf(cand(id = 300, local = "幻影任务", orig = "VisionQuest", year = 2026))
            } else emptyList()
        }

        val dir = ScrapeService.DirInput(
            fid = "dir3",
            name = "新建文件夹",
            files = listOf(
                file("VisionQuest.2026.S01E01.mkv"),
                file("VisionQuest.2026.S01E02.mkv"),
            ),
        )
        service.scrapeDirectory(dir)

        // 第二次应该是缓存命中
        val again = service.scrapeDirectory(dir)
        assertTrue(again is ScrapeService.Outcome.Matched)
        assertTrue("第二次应来自缓存", (again as ScrapeService.Outcome.Matched).fromCache)
    }

    @Test
    fun `第2级 几集指向不同条目时不强行合并`() = runBlocking {
        /*
         * 目录里混了不同剧，硬合并只会更错 —— 应该交给下一级让用户处理。
         */
        val service = svc { q, _, _ ->
            when {
                q.contains("AAA") -> listOf(cand(id = 1, local = "AAA", orig = "AAA"))
                q.contains("BBB") -> listOf(cand(id = 2, local = "BBB", orig = "BBB"))
                else -> emptyList()
            }
        }

        val out = service.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "mixed",
                name = "杂七杂八",
                files = listOf(
                    file("AAA.S01E01.mkv"),
                    file("BBB.S01E01.mkv"),
                    file("CCC.S01E01.mkv"),
                ),
            )
        )

        assertTrue("不该匹配成功（实际 $out）", out is ScrapeService.Outcome.NeedsRename)
    }

    // ============================================================ 第 3 级
    // 都不行 → 让用户改名

    @Test
    fun `第3级 完全识别不了时提示改名`() = runBlocking {
        val service = svc { _, _, _ -> emptyList() }

        val out = service.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "unknown",
                name = "a1b2c3d4",
                files = listOf(file("x9y8z7.mkv")),
            )
        )

        assertTrue(out is ScrapeService.Outcome.NeedsRename)
        out as ScrapeService.Outcome.NeedsRename
        assertTrue("应该有原因说明", out.reason.isNotBlank())
    }

    @Test
    fun `第3级 空目录也提示改名`() = runBlocking {
        val service = svc { _, _, _ -> emptyList() }
        val out = service.scrapeDirectory(
            ScrapeService.DirInput(fid = "empty", name = "空目录", files = emptyList())
        )
        assertTrue(out is ScrapeService.Outcome.NeedsRename)
    }

    // ============================================================ 缓存与改名

    @Test
    fun `缓存命中时不发网络请求`() = runBlocking {
        var calls = 0
        val s = store()
        val service = svc(s) { q, _, _ ->
            calls++
            if (q == "谷雨") listOf(cand(id = 100, local = "谷雨", orig = "谷雨", year = 2024))
            else emptyList()
        }

        val dir = ScrapeService.DirInput(
            fid = "d",
            name = "谷雨",
            files = listOf(file("谷雨.S01E01.mkv")),
        )
        service.scrapeDirectory(dir)
        val afterFirst = calls

        service.scrapeDirectory(dir)
        assertEquals("第二次不该再请求", afterFirst, calls)
    }

    @Test
    fun `改名后旧绑定作废并重新识别`() = runBlocking {
        /*
         * 这正是「改名后刷新可重刮」的实现点：
         * fid 不变但 name 变了 → 旧的识别结论不能再用。
         */
        val s = store()

        // 第一次：名字是「新建文件夹」，识别失败
        val failSvc = svc(s) { _, _, _ -> emptyList() }
        val before = failSvc.scrapeDirectory(
            ScrapeService.DirInput(fid = "d", name = "新建文件夹", files = listOf(file("01.mkv")))
        )
        assertTrue(before is ScrapeService.Outcome.NeedsRename)

        // 用户改名后再刮：同一个 fid，新名字
        val okSvc = svc(s) { q, _, _ ->
            if (q == "谷雨") listOf(cand(id = 100, local = "谷雨", orig = "谷雨", year = 2024))
            else emptyList()
        }
        val after = okSvc.scrapeDirectory(
            ScrapeService.DirInput(fid = "d", name = "谷雨", files = listOf(file("01.mkv")))
        )

        assertTrue("改名后应该识别成功（实际 $after）", after is ScrapeService.Outcome.Matched)
        assertEquals(100, (after as ScrapeService.Outcome.Matched).tmdbId)
    }

    @Test
    fun `同名缓存命中后改名会重新识别`() = runBlocking {
        val s = store()
        val service = svc(s) { q, _, _ ->
            when (q) {
                "旧名" -> listOf(cand(id = 1, local = "旧名", orig = "旧名", year = 2020))
                "新名" -> listOf(cand(id = 2, local = "新名", orig = "新名", year = 2020))
                else -> emptyList()
            }
        }

        val first = service.scrapeDirectory(
            ScrapeService.DirInput(fid = "d", name = "旧名", files = listOf(file("01.mkv")))
        )
        assertEquals(1, (first as ScrapeService.Outcome.Matched).tmdbId)

        // 改名为「新名」→ 旧缓存作废
        val second = service.scrapeDirectory(
            ScrapeService.DirInput(fid = "d", name = "新名", files = listOf(file("01.mkv")))
        )
        assertTrue(second is ScrapeService.Outcome.Matched)
        assertEquals("应该用新名字重新识别", 2, (second as ScrapeService.Outcome.Matched).tmdbId)
    }

    // ============================================================ 集数分配

    @Test
    fun `集数分配 SxxExx 形态`() {
        val service = svc { _, _, _ -> emptyList() }
        val list = service.assignEpisodes(
            listOf(file("a.S01E05.mkv"), file("a.S01E06.mkv")),
            defaultSeason = 1,
        )
        assertEquals(listOf(5, 6), list.map { it.episode })
        assertTrue(list.all { it.season == 1 })
    }

    @Test
    fun `集数分配 中文集号`() {
        val service = svc { _, _, _ -> emptyList() }
        val list = service.assignEpisodes(
            listOf(file("某剧 第03集.mkv"), file("某剧 第04集.mkv")),
            defaultSeason = 1,
        )
        assertEquals(listOf(3, 4), list.map { it.episode })
    }

    @Test
    fun `集数分配 纯数字连续序列`() {
        val service = svc { _, _, _ -> emptyList() }
        val list = service.assignEpisodes(
            listOf(file("01.mkv"), file("02.mkv"), file("03.mkv")),
            defaultSeason = 2,
        )
        assertEquals(listOf(1, 2, 3), list.map { it.episode })
        assertTrue("默认季应生效", list.all { it.season == 2 })
    }

    @Test
    fun `集数分配 纯数字不连续时不当作集号`() {
        /*
         * `1920` / `1080` 是分辨率，不是集号。这条防的是误判 ——
         * 一旦当成集号，界面会显示「第 1920 集」。
         */
        val service = svc { _, _, _ -> emptyList() }
        val list = service.assignEpisodes(
            listOf(file("1920.mp4"), file("1080.mp4")),
            defaultSeason = 1,
        )
        assertTrue("不该分配集号（实际 $list）", list.isEmpty())
    }

    @Test
    fun `集数分配 同一集不该出现两次`() {
        /*
         * 曾经的 bug：direct 和 bare 是两个独立 if，同一个文件
         * 可能被 add 两次。
         */
        val service = svc { _, _, _ -> emptyList() }
        val list = service.assignEpisodes(
            listOf(file("01.mkv"), file("02.mkv")),
            defaultSeason = 1,
        )
        val fids = list.map { it.fileFid }
        assertEquals("不该有重复（实际 $fids）", fids.size, fids.distinct().size)
    }

    @Test
    fun `集数分配 混合形态各自走对的路径`() {
        val service = svc { _, _, _ -> emptyList() }
        val list = service.assignEpisodes(
            listOf(
                file("某剧.S01E01.mkv"),
                file("02.mkv"),
                file("某剧 第03集.mkv"),
            ),
            defaultSeason = 1,
        )
        // 01 走 SxxExx，03 走中文，02 走纯数字
        assertEquals(3, list.size)
        assertEquals(listOf(1, 2, 3), list.map { it.episode }.sorted())
    }

    @Test
    fun `序列判断 单个数字在合理范围`() {
        val service = svc { _, _, _ -> emptyList() }
        assertTrue(service.looksLikeEpisodeSequence(listOf(5)))
        assertTrue(service.looksLikeEpisodeSequence(listOf(1)))
        assertTrue("超过 200 不认为是集号", !service.looksLikeEpisodeSequence(listOf(1920)))
    }

    @Test
    fun `序列判断 连续递增`() {
        val service = svc { _, _, _ -> emptyList() }
        assertTrue(service.looksLikeEpisodeSequence(listOf(1, 2, 3, 4, 5)))
        assertTrue("允许少量跳号（缺集）", service.looksLikeEpisodeSequence(listOf(1, 2, 4, 5, 6)))
        assertTrue("大跨度不算", !service.looksLikeEpisodeSequence(listOf(1, 50, 100)))
        assertTrue("空列表不算", !service.looksLikeEpisodeSequence(emptyList()))
    }

    // ============================================================ 置信度

    @Test
    fun `置信度 名字精确加年份命中为高`() {
        val service = svc { _, _, _ -> emptyList() }
        val ranked = listOf(cand(id = 1, local = "谷雨", orig = "谷雨", year = 2024))
        assertEquals(
            ScrapeService.Confidence.HIGH,
            service.decideConfidence("谷雨", 2024, ranked),
        )
    }

    @Test
    fun `置信度 第二名咬太近判为低`() {
        /*
         * 两个候选分数差不多 → 信号不足，猜错概率高。
         * 这种情况宁可交给用户，也不要自信地给个错的。
         */
        val service = svc { _, _, _ -> emptyList() }
        val ranked = listOf(
            cand(id = 1, local = "无双", orig = "无双", year = 2018, pop = 10.0),
            cand(id = 2, local = "无双", orig = "无双", year = 2019, pop = 10.0),
        )
        assertEquals(
            ScrapeService.Confidence.LOW,
            service.decideConfidence("无双", null, ranked),
        )
    }

    @Test
    fun `置信度 名字完全没匹配上是低`() {
        val service = svc { _, _, _ -> emptyList() }
        val ranked = listOf(cand(id = 1, local = "完全无关", orig = "完全无关", year = 2024))
        assertEquals(
            ScrapeService.Confidence.LOW,
            service.decideConfidence("谷雨", 2024, ranked),
        )
    }

    @Test
    fun `置信度 空列表是低`() {
        val service = svc { _, _, _ -> emptyList() }
        assertEquals(
            ScrapeService.Confidence.LOW,
            service.decideConfidence("x", null, emptyList()),
        )
    }

    @Test
    fun `置信度 语言感知 靠原文名命中`() {
        /*
         * 文件名是英文，zh-CN 下返回中文译名。
         * 必须靠 originalName 命中，不能因为 localizedName 不同就判低。
         */
        val service = svc { _, _, _ -> emptyList() }
        val ranked = listOf(
            cand(id = 1, local = "幻影任务", orig = "VisionQuest", year = 2026, pop = 5.0),
        )
        val conf = service.decideConfidence("VisionQuest", 2026, ranked)
        assertTrue("应该至少是 MEDIUM（实际 $conf）", conf != ScrapeService.Confidence.LOW)
    }

    // ============================================================ 存储

    @Test
    fun `绑定表能持久化和重载`() {
        val dir = temp.newFolder()
        val s1 = ScrapeStore(dir)
        s1.saveSeries(
            ScrapeStore.SeriesBinding(
                dirFid = "d1",
                dirName = "谷雨",
                mediaType = 3,
                tmdbId = 100,
                tmdbName = "谷雨",
                season = null,
                confidence = 1f,
                manual = false,
                updatedAt = 111L,
            )
        )

        // 重新构造，模拟进程重启
        val s2 = ScrapeStore(dir)
        val loaded = s2.loadSeries("d1")
        assertNotNull("应该能读回来", loaded)
        assertEquals(100, loaded!!.tmdbId)
        assertEquals("谷雨", loaded.dirName)
        assertNull(loaded.season)
    }

    @Test
    fun `保存目录级绑定会清掉该目录下的单集绑定`() {
        /*
         * 目录级确认后，之前逐集识别的零散结果就作废了 ——
         * 不清会同时存在两套结论，可能互相矛盾。
         */
        val s = store()
        s.saveFile(
            ScrapeStore.FileBinding(
                fileFid = "d1/f1", fileName = "01.mkv", mediaType = 3,
                tmdbId = 999, tmdbName = "错的", season = 1, episode = 1,
                confidence = 0.5f, manual = false, updatedAt = 1L,
            )
        )
        assertNotNull(s.loadFile("d1/f1"))

        s.saveSeries(
            ScrapeStore.SeriesBinding(
                dirFid = "d1", dirName = "谷雨", mediaType = 3, tmdbId = 100,
                tmdbName = "谷雨", season = null, confidence = 1f,
                manual = false, updatedAt = 2L,
            )
        )

        assertNull("单集绑定应被清掉", s.loadFile("d1/f1"))
    }

    @Test
    fun `损坏的绑定文件不导致崩溃`() {
        val dir = temp.newFolder()
        java.io.File(dir, "scrape_bindings.json").writeText("{ 这不是 json")

        // 不该抛异常
        val s = ScrapeStore(dir)
        assertNull(s.loadSeries("any"))
    }

    // ============================================================ 改名建议

    @Test
    fun `改名建议 录屏文件名碎片不该被当建议`() = runBlocking {
        /*
         * 真机反例：在「来自：分享」这种混装目录里，从某个录屏文件名
         * 解析出「能干什么」，界面就建议用户把文件夹改成这个名字。
         *
         * 这比不给建议更糟 —— 用户会真去改，然后还是认不出。
         */
        val service = svc { _, _, _ -> emptyList() }
        val out = service.scrapeDirectory(
            ScrapeService.DirInput(
                fid = "mixed",
                name = "来自：分享",
                files = listOf(
                    file("能干什么.mp4"),
                    file("Screenrecorder-2025-12-28-17-25-36-885L25016636.mp4"),
                ),
            )
        )
        assertTrue(out is ScrapeService.Outcome.NeedsRename)
        val suggestions = (out as ScrapeService.Outcome.NeedsRename).suggestions
        assertTrue(
            "不该建议「能干什么」（实际 $suggestions）",
            suggestions.none { it.contains("能干什么") },
        )
        assertTrue(
            "不该建议 Screenrecorder 开头（实际 $suggestions）",
            suggestions.none { it.startsWith("Screenrecorder") },
        )
    }

    @Test
    fun `标题可用性 太短的不算`() {
        val service = svc { _, _, _ -> emptyList() }
        assertTrue("单字母不算", !service.run { "S".isUsableAsTitle() })
        assertTrue("两个字母不算", !service.run { "AB".isUsableAsTitle() })
        assertTrue("中文两字可以", service.run { "谷雨".isUsableAsTitle() })
    }

    @Test
    fun `标题可用性 设备默认命名不算`() {
        val service = svc { _, _, _ -> emptyList() }
        listOf(
            "Screenrecorder-2025-12-28-17-25-36",
            "mmexport1769604527396L3124159",
            "未命名",
            "新建文件夹",
            "录屏123",
        ).forEach {
            assertTrue("「$it」不该当标题", !service.run { it.isUsableAsTitle() })
        }
    }

    @Test
    fun `标题可用性 正常片名可以`() {
        val service = svc { _, _, _ -> emptyList() }
        listOf("伟大的长征", "VisionQuest", "谷雨", "The Silent Storm").forEach {
            assertTrue("「$it」应该可以当标题", service.run { it.isUsableAsTitle() })
        }
    }

    @Test
    fun `标题可用性 纯数字不算`() {
        val service = svc { _, _, _ -> emptyList() }
        assertTrue(!service.run { "01".isUsableAsTitle() })
        assertTrue(!service.run { "1920".isUsableAsTitle() })
    }

    // ============================================================ 缓存不改结论

    @Test
    fun `缓存命中不改变置信度`() = runBlocking {
        /*
         * 真机 bug：VisionQuest 第一次识别是 HIGH（分数 141），
         * 第二次进来命中缓存变成 MEDIUM，界面多出「可能有误」标签。
         *
         * 用户看到的是同一部剧第一次认对了、再进来突然说可能有误 ——
         * 会以为系统不稳定。
         *
         * 根因是缓存返回时写死 `if (manual) HIGH else MEDIUM`，
         * 把当初判定的置信度抹掉了。
         */
        val s = store()
        val cand = cand(id = 300, local = "幻视任务", orig = "VisionQuest", year = 2026, pop = 150.0)
        val service = svc(s) { q, _, _ ->
            if (q.contains("VisionQuest")) listOf(cand) else emptyList()
        }

        val dir = ScrapeService.DirInput(
            fid = "vq",
            name = "VisionQuest.2026.S01.2160p.WEB-DL",
            files = listOf(file("VisionQuest.2026.S01E01.mkv")),
        )

        val first = service.scrapeDirectory(dir) as ScrapeService.Outcome.Matched
        assertEquals("首次应为 HIGH", ScrapeService.Confidence.HIGH, first.confidence)
        assertTrue("首次不来自缓存", !first.fromCache)

        val second = service.scrapeDirectory(dir) as ScrapeService.Outcome.Matched
        assertTrue("第二次应来自缓存", second.fromCache)
        assertEquals(
            "缓存不该把 HIGH 降成 MEDIUM",
            ScrapeService.Confidence.HIGH,
            second.confidence,
        )
        assertEquals("识别结果应一致", first.tmdbId, second.tmdbId)
    }

    @Test
    fun `缓存保留 MEDIUM 不被提升`() = runBlocking {
        // 反向：MEDIUM 也不该被缓存改成 HIGH
        val s = store()
        val cand = cand(id = 200, local = "伟大的长征", orig = "伟大的长征", year = 2024, pop = 5.0)
        val service = svc(s) { q, _, _ ->
            if (q.contains("伟大的长征")) listOf(cand) else emptyList()
        }

        val dir = ScrapeService.DirInput(
            fid = "wdd",
            name = "伟大的长征",
            files = listOf(file("01.mkv")),
        )

        val first = service.scrapeDirectory(dir) as ScrapeService.Outcome.Matched
        assertEquals("无年份应为 MEDIUM", ScrapeService.Confidence.MEDIUM, first.confidence)

        val second = service.scrapeDirectory(dir) as ScrapeService.Outcome.Matched
        assertEquals(
            "缓存不该把 MEDIUM 变成 HIGH",
            ScrapeService.Confidence.MEDIUM,
            second.confidence,
        )
    }
}
