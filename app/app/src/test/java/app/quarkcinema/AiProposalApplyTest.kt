package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AI 提议应用的测试。
 *
 * ## 为什么单独测这个
 *
 * 真机上出现过一个 bug：点「应用」后提示「已应用 N 组」，
 * 但海报墙**一点变化都没有**。
 *
 * 根因：`onApply` 只写了 `DriveIndex`（映射表），
 * 而媒体库读的是 `ScrapeStore`（绑定表）。两者完全不相通 ——
 * 数据写到了没人看的地方。
 *
 * 这类 bug 不会报错、不会崩溃，只是**功能静默失效**。
 * 所以必须有测试守住「两个存储都要写」。
 */
class AiProposalApplyTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun setup(): Triple<DriveIndex, ScrapeStore, MediaLibrary> {
        val dir = temp.newFolder()
        val index = DriveIndex(dir)
        val store = ScrapeStore(dir)
        val library = MediaLibrary(store = store, dir = dir)
        return Triple(index, store, library)
    }

    private fun dirEntry(fid: String, name: String) = DriveEntry(
        fid = fid, fidToken = "", name = name, size = 0, isDir = true,
    )

    private fun fileEntry(fid: String, name: String) = DriveEntry(
        fid = fid, fidToken = "", name = name, size = 100, isDir = false,
    )

    /**
     * 复刻 `onApply` 的逻辑。
     *
     * 不直接调 Composable 里的 lambda —— 那要 UI 环境。
     * 但逻辑必须和真代码一致，否则测了个假的。
     */
    private fun applyProposals(
        index: DriveIndex,
        store: ScrapeStore,
        proposals: List<ScrapeTools.GroupProposal>,
    ): Int {
        val now = System.currentTimeMillis()

        // ① 映射表：建虚拟分组
        index.rebuildGroups(
            proposals.associate { it.groupName to it.memberFids },
            syncedAt = now,
        )

        // ② 绑定表：让媒体库能显示
        var written = 0
        for (p in proposals) {
            for (fid in p.memberFids) {
                val node = index.node(fid) ?: continue
                val confidence = if (p.isVerified) {
                    p.confidence
                } else {
                    p.confidence.coerceAtMost(0.3f)
                }

                when (node.kind) {
                    DriveIndex.NodeKind.Dir -> {
                        store.saveSeries(
                            ScrapeStore.SeriesBinding(
                                dirFid = fid,
                                dirName = node.name,
                                mediaType = p.mediaType,
                                tmdbId = p.tmdbId,
                                tmdbName = p.groupName,
                                season = null,
                                confidence = confidence,
                                manual = true,
                                updatedAt = now,
                            )
                        )
                        written++
                    }
                    DriveIndex.NodeKind.File -> {
                        store.saveFile(
                            ScrapeStore.FileBinding(
                                fileFid = fid,
                                fileName = node.name,
                                mediaType = p.mediaType,
                                tmdbId = p.tmdbId,
                                tmdbName = p.groupName,
                                season = 1,
                                episode = 0,
                                confidence = confidence,
                                manual = true,
                                updatedAt = now,
                            )
                        )
                        written++
                    }
                    else -> Unit
                }
            }
        }

        return written
    }

    // ============================================================ 核心回归

    @Test
    fun `应用提议后媒体库能看到`() {
        /*
         * ## 这是那个真机 bug 的复现
         *
         * 应用前：媒体库空
         * 应用后：必须出现
         *
         * 早先只写 DriveIndex，媒体库读不到 —— 这个断言会失败。
         */
        val (index, store, library) = setup()
        index.putReal("0", listOf(dirEntry("dA", "目录A"), dirEntry("dB", "目录B")), 1L)

        // 应用前：空
        assertTrue(
            "应用前媒体库该是空的",
            library.buildCatalog(store.allSeries(), store.allFiles()).total == 0,
        )

        val written = applyProposals(
            index, store,
            listOf(
                ScrapeTools.GroupProposal(
                    groupName = "某剧 (2024)",
                    memberFids = listOf("dA", "dB"),
                    tmdbId = 100,
                    mediaType = 3,
                    reason = "文件名一致",
                    confidence = 0.9f,
                )
            ),
        )

        assertEquals("两个目录都该写入", 2, written)

        val catalog = library.buildCatalog(store.allSeries(), store.allFiles())
        assertEquals("媒体库该出现一部", 1, catalog.total)
        assertEquals(100, catalog.tvShows[0].tmdbId)
        assertEquals("两个目录归到同一部", 2, catalog.tvShows[0].sources.size)
    }

    @Test
    fun `应用提议同时写映射表和绑定表`() {
        // 两个存储都要有 —— 缺任何一个都是 bug
        val (index, store, _) = setup()
        index.putReal("0", listOf(dirEntry("dA", "目录A")), 1L)

        applyProposals(
            index, store,
            listOf(
                ScrapeTools.GroupProposal(
                    "某剧", listOf("dA"), 100, 3, "", 0.9f,
                )
            ),
        )

        // 映射表：虚拟分组
        assertTrue(
            "映射表该有分组",
            index.children("0").any { it.kind == DriveIndex.NodeKind.Group },
        )
        // 绑定表：series binding
        assertTrue("绑定表该有条目", store.allSeries().isNotEmpty())
        assertEquals("dA", store.allSeries()[0].dirFid)
    }

    // ============================================================ 未验证提议

    @Test
    fun `未验证提议压低置信度`() {
        /*
         * tmdbId=0 表示 AI 没验证过（TMDB 不可用时）。
         *
         * 这种提议要压到 0.3 以下 —— 界面上会显示「识别可能有误」，
         * 提醒用户这条不太可靠。
         */
        val (index, store, _) = setup()
        index.putReal("0", listOf(dirEntry("dA", "目录A")), 1L)

        applyProposals(
            index, store,
            listOf(
                ScrapeTools.GroupProposal(
                    "某剧", listOf("dA"), 0, 3, "仅凭文件名推断", 0.7f,
                )
            ),
        )

        val b = store.allSeries()[0]
        assertEquals(0, b.tmdbId)
        assertTrue(
            "未验证的置信度要压到 0.3 以下（实际 ${b.confidence}）",
            b.confidence <= 0.3f,
        )
    }

    @Test
    fun `验证过的提议保留原置信度`() {
        val (index, store, _) = setup()
        index.putReal("0", listOf(dirEntry("dA", "目录A")), 1L)

        applyProposals(
            index, store,
            listOf(ScrapeTools.GroupProposal("某剧", listOf("dA"), 100, 3, "", 0.85f)),
        )

        assertEquals(0.85f, store.allSeries()[0].confidence, 0.001f)
    }

    // ============================================================ 边界

    @Test
    fun `成员是散装文件时写文件绑定`() {
        val (index, store, library) = setup()
        index.putReal("0", listOf(fileEntry("f1", "电影.mp4")), 1L)

        applyProposals(
            index, store,
            // mediaType = 2 是电影 → 会进 movies 而不是 tvShows
            listOf(ScrapeTools.GroupProposal("某电影 (2024)", listOf("f1"), 200, 2, "", 0.9f)),
        )

        assertEquals("该写文件绑定", 1, store.allFiles().size)
        assertTrue("目录绑定该为空", store.allSeries().isEmpty())

        val catalog = library.buildCatalog(store.allSeries(), store.allFiles())
        assertEquals("该进电影分类", 1, catalog.movies.size)
        assertEquals(200, catalog.movies[0].tmdbId)
        assertTrue("不该进剧集分类", catalog.tvShows.isEmpty())
    }

    @Test
    fun `不存在的 fid 被跳过`() {
        // 用户删了目录后，提议里可能残留旧 fid
        val (index, store, _) = setup()
        index.putReal("0", listOf(dirEntry("dA", "目录A")), 1L)

        val written = applyProposals(
            index, store,
            listOf(ScrapeTools.GroupProposal("某剧", listOf("dA", "已删除"), 100, 3, "", 0.9f)),
        )

        assertEquals("只写存在的那个", 1, written)
    }

    @Test
    fun `空提议不写任何东西`() {
        val (index, store, _) = setup()
        index.putReal("0", listOf(dirEntry("dA", "目录A")), 1L)

        val written = applyProposals(index, store, emptyList())

        assertEquals(0, written)
        assertTrue(store.allSeries().isEmpty())
        assertTrue(store.allFiles().isEmpty())
    }

    @Test
    fun `多组提议各自独立`() {
        val (index, store, library) = setup()
        index.putReal(
            "0",
            listOf(dirEntry("dA", "A"), dirEntry("dB", "B"), dirEntry("dC", "C")),
            1L,
        )

        applyProposals(
            index, store,
            listOf(
                ScrapeTools.GroupProposal("剧一 (2024)", listOf("dA", "dB"), 100, 3, "", 0.9f),
                ScrapeTools.GroupProposal("剧二 (2025)", listOf("dC"), 200, 3, "", 0.9f),
            ),
        )

        val catalog = library.buildCatalog(store.allSeries(), store.allFiles())
        assertEquals("该有两部作品", 2, catalog.total)
        assertEquals(
            "剧一有两个来源",
            2,
            catalog.tvShows.first { it.tmdbId == 100 }.sources.size,
        )
        assertEquals(
            "剧二有一个来源",
            1,
            catalog.tvShows.first { it.tmdbId == 200 }.sources.size,
        )
    }
}
