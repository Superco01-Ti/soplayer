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

    // ============================================================ 散装文件

    @Test
    fun `散装文件 根目录单部电影能识别`() = runBlocking {
        /*
         * 真机场景：根目录直接放着 The.Voyeours.2021.1080p.mp4，
         * 而根目录叫「我的网盘」—— 名字搜不出东西，只能靠文件名。
         */
        val s = store()
        val service = svc(s) { q, tv, _ ->
            if (q.contains("Voyeours", ignoreCase = true) && !tv) {
                listOf(
                    cand(
                        id = 800,
                        local = "偷窥者",
                        orig = "The Voyeours",
                        tv = false,
                        year = 2021,
                    )
                )
            } else {
                emptyList()
            }
        }

        val ok = service.scrapeFlat(
            listOf(file("The.Voyeours.2021.1080p.mp4")),
            dirFid = "0",
        )

        assertTrue("应该识别成功", ok)
        val binding = s.loadSeries("0")
        assertNotNull("绑定应写入", binding)
        assertEquals(800, binding!!.tmdbId)
        assertEquals("偷窥者", binding.tmdbName)
        assertEquals("应该是电影", 2, binding.mediaType)
    }

    @Test
    fun `散装文件 云收藏那类多文件目录能识别`() = runBlocking {
        /*
         * 「来自：云收藏」下有 58 个散装 mp4，没有一个子目录。
         * 早先扫描只认「目录名可搜」的候选，这类整个被跳过。
         */
        val s = store()
        val service = svc(s) { q, _, _ ->
            if (q.contains("Voyeours", ignoreCase = true)) {
                listOf(cand(id = 800, local = "偷窥者", orig = "The Voyeours", tv = false, year = 2021))
            } else emptyList()
        }

        val ok = service.scrapeFlat(
            listOf(
                file("某个无法识别的文件.mp4"),
                file("The.Voyeours.2021.1080p.mp4"),
                file("另一个乱名.mp4"),
            ),
            dirFid = "cloud",
        )

        assertTrue("应该在第三个文件上识别成功", ok)
        assertEquals(800, s.loadSeries("cloud")!!.tmdbId)
    }

    @Test
    fun `散装文件 全都识别不出返回 false`() = runBlocking {
        val s = store()
        val service = svc(s) { _, _, _ -> emptyList() }

        val ok = service.scrapeFlat(
            listOf(file("a1b2c3.mp4"), file("x9y8z7.mp4")),
            dirFid = "0",
        )

        assertTrue("不该成功", !ok)
        assertNull("不该写绑定", s.loadSeries("0"))
    }

    @Test
    fun `散装文件 空列表直接返回 false`() = runBlocking {
        val service = svc { _, _, _ -> emptyList() }
        assertTrue(!service.scrapeFlat(emptyList()))
    }

    @Test
    fun `散装文件 有季集标记时按剧集搜`() = runBlocking {
        /*
         * 文件名里有 S01E03 → 那是剧集，不能当电影搜。
         */
        var searchedAsTv: Boolean? = null
        val s = store()
        val service = svc(s) { q, tv, _ ->
            searchedAsTv = tv
            if (q.contains("Some Show", ignoreCase = true)) {
                listOf(cand(id = 900, local = "某剧", orig = "Some Show", tv = true, year = 2024))
            } else emptyList()
        }

        service.scrapeFlat(listOf(file("Some.Show.S01E03.1080p.mkv")), dirFid = "x")

        assertEquals("应该按剧集搜", true, searchedAsTv)
        assertEquals(900, s.loadSeries("x")!!.tmdbId)
    }

    @Test
    fun `散装文件 没有季集标记时按电影搜`() = runBlocking {
        var searchedAsTv: Boolean? = null
        val service = svc { q, tv, _ ->
            searchedAsTv = tv
            emptyList()
        }

        service.scrapeFlat(listOf(file("Some.Movie.2021.1080p.mp4")), dirFid = "x")

        assertEquals("应该按电影搜", false, searchedAsTv)
    }

    // ============================================================ 混装目录逐文件

    @Test
    fun `逐文件识别 混装目录每个文件独立成条`() = runBlocking {
        /*
         * ## 这是「云收藏」场景的核心断言
         *
         * 云收藏里 58 个文件来自 58 部不同的片。整体识别必然失败
         * （没有共同片名），必须**每个文件独立识别**。
         *
         * 早先用 scrapeFlat 会把 58 部片全挂到第一部名下 ——
         * 用户点开看到 58 个资源，全是无关的片子。
         */
        val s = store()
        val service = svc(s) { q, _, _ ->
            when {
                q.contains("人生切割术") -> listOf(
                    cand(id = 1001, local = "人生切割术", orig = "Severance", tv = true, year = 2022),
                )
                q.contains("偷窥者") -> listOf(
                    cand(id = 1002, local = "偷窥者", orig = "The Voyeurs", tv = false, year = 2021),
                )
                q.contains("喜剧之王") -> listOf(
                    cand(id = 1003, local = "喜剧之王单口季", orig = "喜剧之王单口季", tv = true, year = 2024),
                )
                else -> emptyList()
            }
        }

        val n = service.scrapeFlatEach(
            listOf(
                file("《人生切割术 第二季》第05集-4K电视剧在线观看-即看影视.mp4", fid = "f1"),
                file("《偷窥者2021》恐怖片HD中字免费版高清 - 天天影视.mp4", fid = "f2"),
                file("《喜剧之王·单口季》全集完整版高清在线观看播放下载 - BT电影天堂.mp4", fid = "f3"),
            )
        )

        assertEquals("三个文件应该都识别出来", 3, n)

        // 三条独立的单集级绑定，指向三个不同的 tmdbId
        assertEquals(1001, s.loadFile("f1")?.tmdbId)
        assertEquals(1002, s.loadFile("f2")?.tmdbId)
        assertEquals(1003, s.loadFile("f3")?.tmdbId)

        val ids = listOf("f1", "f2", "f3").mapNotNull { s.loadFile(it)?.tmdbId }
        assertEquals("必须互不相同（不能全挂到第一部）", 3, ids.distinct().size)
    }

    @Test
    fun `逐文件识别 认不出的文件不写绑定`() = runBlocking {
        val s = store()
        val service = svc(s) { _, _, _ -> emptyList() }

        val n = service.scrapeFlatEach(
            listOf(file("random_stuff.mp4", fid = "x1"), file("a1b2c3.mp4", fid = "x2"))
        )

        assertEquals("都认不出", 0, n)
        assertNull(s.loadFile("x1"))
        assertNull(s.loadFile("x2"))
    }

    @Test
    fun `逐文件识别 部分成功时成功的写入`() = runBlocking {
        val s = store()
        val service = svc(s) { q, _, _ ->
            if (q.contains("偷窥者")) {
                listOf(cand(id = 1002, local = "偷窥者", orig = "偷窥者", tv = false, year = 2021))
            } else emptyList()
        }

        val n = service.scrapeFlatEach(
            listOf(
                file("无法识别的东西.mp4", fid = "a"),
                file("《偷窥者2021》恐怖片.mp4", fid = "b"),
            )
        )

        assertEquals("一个成功", 1, n)
        assertNull(s.loadFile("a"))
        assertEquals(1002, s.loadFile("b")?.tmdbId)
    }

    @Test
    fun `逐文件识别 空列表返回 0`() = runBlocking {
        val service = svc { _, _, _ -> emptyList() }
        assertEquals(0, service.scrapeFlatEach(emptyList()))
    }

    @Test
    fun `逐文件识别 连续纯数字序列是集号要跳过`() = runBlocking {
        /*
         * ## 真机误判（必须守住）
         *
         * 这些文件其实是某部剧的分集（`伟大的长征/4K SDR/01.mkv`），
         * 只是平铺在同一层。拿纯数字去搜 TMDB 必然瞎猜：
         *
         * ```
         * 17(3).mkv  → tmdb=1619815 '十七岁'
         * 09(2).mkv  → tmdb=492027  '(09)'
         * 12(2).mkv  → tmdb=20714   '12怒汉：大审判'
         * ```
         */
        var searchCount = 0
        val s = store()
        val service = svc(s) { _, _, _ ->
            searchCount++
            listOf(cand(id = 999, local = "瞎猜的", orig = "瞎猜的", year = 2020))
        }

        // 连续序列 → 是集号
        val n = service.scrapeFlatEach(
            listOf(
                file("01.mkv", fid = "a"),
                file("02.mkv", fid = "b"),
                file("03.mkv", fid = "c"),
                file("04.mkv", fid = "d"),
            )
        )

        assertEquals("连续数字是集号，全跳过", 0, n)
        assertEquals("不该发出任何搜索请求", 0, searchCount)
        assertNull(s.loadFile("a"))
    }

    @Test
    fun `逐文件识别 纯数字片名不能被跳过`() = runBlocking {
        /*
         * ## Master 指出的边界
         *
         * `2012`、`731`、`1917` 都是**真片名**：
         *
         * ```
         * 2012.mp4 → TMDB id=14161  《2012》（2009 灾难片）
         * 731.mp4  → TMDB id=1321624《731》（2025）
         * ```
         *
         * 一刀切跳过纯数字会把这类片子永远挡在媒体库外。
         *
         * 判据：**互不相干**的纯数字（不构成连续序列）当片名处理。
         */
        val s = store()
        val service = svc(s) { q, _, _ ->
            when (q) {
                "2012" -> listOf(cand(id = 14161, local = "2012", orig = "2012", tv = false, year = 2009))
                "731" -> listOf(cand(id = 1321624, local = "731", orig = "731", tv = false, year = 2025))
                else -> emptyList()
            }
        }

        val n = service.scrapeFlatEach(
            listOf(
                file("2012.mp4", fid = "y2012"),
                file("731.mp4", fid = "y731"),
            )
        )

        assertEquals("两部都该识别出来", 2, n)
        assertEquals(14161, s.loadFile("y2012")?.tmdbId)
        assertEquals(1321624, s.loadFile("y731")?.tmdbId)
    }

    @Test
    fun `逐文件识别 单个纯数字文件当片名处理`() = runBlocking {
        /*
         * 只有一个纯数字文件时，没有「序列」可参照 ——
         * 倾向当片名（`1917.mp4` 这种很常见）。
         */
        val s = store()
        val service = svc(s) { q, _, _ ->
            if (q == "1917") {
                listOf(cand(id = 530915, local = "1917", orig = "1917", tv = false, year = 2019))
            } else emptyList()
        }

        val n = service.scrapeFlatEach(listOf(file("1917.mp4", fid = "x")))

        assertEquals("单个纯数字当片名", 1, n)
        assertEquals(530915, s.loadFile("x")?.tmdbId)
    }

    @Test
    fun `逐文件识别 带季集标记的不算纯数字`() = runBlocking {
        val s = store()
        val service = svc(s) { q, _, _ ->
            if (q.contains("某剧")) {
                listOf(cand(id = 777, local = "某剧", orig = "某剧", tv = true, year = 2024))
            } else emptyList()
        }

        val n = service.scrapeFlatEach(listOf(file("某剧.S01E03.mkv", fid = "x")))

        assertEquals("有片名的要识别", 1, n)
        assertEquals(777, s.loadFile("x")?.tmdbId)
    }

    // ============================================================ 集号 vs 片名

    @Test
    fun `集号判定 连续序列是集号`() {
        val service = svc { _, _, _ -> emptyList() }
        assertEquals(
            setOf(1, 2, 3, 4),
            service.episodeNumbersAmong(listOf(1, 2, 3, 4)),
        )
        // 允许缺集：输入 [1,2,4,5]（缺 3），四个都是集号
        assertEquals(
            setOf(1, 2, 4, 5),
            service.episodeNumbersAmong(listOf(1, 2, 4, 5)),
        )
    }

    @Test
    fun `集号判定 年份和编号不是集号`() {
        val service = svc { _, _, _ -> emptyList() }
        // Master 指出的：2012 / 731 都是真片名
        assertTrue(
            "2012 和 731 都不该当集号",
            service.episodeNumbersAmong(listOf(2012, 731)).isEmpty(),
        )
        assertTrue(
            "单个 1917 不该当集号",
            service.episodeNumbersAmong(listOf(1917)).isEmpty(),
        )
        assertTrue(
            "单个 1 也不该当集号（没有序列可言）",
            service.episodeNumbersAmong(listOf(1)).isEmpty(),
        )
    }

    @Test
    fun `集号判定 混合时只取连续段`() {
        /*
         * 真实目录可能混着两类：
         *   01/02/03 是某剧的集，2012 是一部电影
         *
         * 整体 [1,2,3,2012] 不连续，但前三个明显是集号。
         */
        val service = svc { _, _, _ -> emptyList() }
        val eps = service.episodeNumbersAmong(listOf(1, 2, 3, 2012))
        assertEquals(setOf(1, 2, 3), eps)
        assertTrue("2012 不在集号里", 2012 !in eps)
    }

    @Test
    fun `集号判定 空和单元素`() {
        val service = svc { _, _, _ -> emptyList() }
        assertTrue(service.episodeNumbersAmong(emptyList()).isEmpty())
        assertTrue(service.episodeNumbersAmong(listOf(5)).isEmpty())
    }

    @Test
    fun `集号判定 超大的编号不算`() {
        val service = svc { _, _, _ -> emptyList() }
        // 2160/1080 这类分辨率不会构成连续段
        assertTrue(service.episodeNumbersAmong(listOf(1080, 2160)).isEmpty())
    }
}
