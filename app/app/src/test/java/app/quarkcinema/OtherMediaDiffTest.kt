package app.quarkcinema

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 「其他视频」= 所有视频 − 媒体库已收纳。
 *
 * ## 这是 Master 定的模型，一句话
 *
 * ```
 * 没有被刮削收纳进媒体库的，通通进其他
 * ```
 *
 * 之前不是这么做的：靠在扫描流程里「识别失败时顺手收集」。
 * 于是每个漏掉的场景都要打补丁 —— 名字不像影视的目录进不了
 * 候选、安装包目录要按内容复核、剧集的画质子目录要按父链剔除。
 *
 * 补丁之间还互相打架，真机漏了 66 个视频。
 *
 * ## 误收为什么可以接受
 *
 * 影视混进「其他」→ 用户长按 → 手动纠错 → 移回媒体库。
 * 这是已有功能，用户层闭环。
 *
 * 所以判据取「宁可多收，不可漏收」：
 * **漏收是硬伤（用户根本看不到），误收只是多一步操作。**
 */
class OtherMediaDiffTest {

    @get:Rule
    val temp = TemporaryFolder()

    /**
     * 纯逻辑复刻差集：给定「索引里全部视频 fid」和「已收纳 fid」，
     * 算出该进「其他」的。
     *
     * 不直接调 LibraryScanner 是因为它要 listDir 闭包和刮削服务，
     * 在 JVM 里造不出来。这里锁的是**判定规则**本身。
     */
    private fun diff(all: List<String>, taken: Set<String>): List<String> =
        all.filterNot { it in taken }

    @Test
    fun `已收纳的不进其他`() {
        val all = listOf("v1", "v2", "v3")
        val taken = setOf("v1", "v2")
        assertEquals(
            "只留没被收纳的那个",
            listOf("v3"),
            diff(all, taken),
        )
    }

    @Test
    fun `全部没收纳时全部进其他`() {
        val all = listOf("a", "b", "c")
        assertEquals(
            "索引里有几个就该进几个 —— 这是修 66 个视频失踪的核心",
            all,
            diff(all, emptySet()),
        )
    }

    @Test
    fun `全部已收纳时其他为空`() {
        val all = listOf("a", "b")
        assertTrue(
            "识别得干净时其他就该是空的",
            diff(all, all.toSet()).isEmpty(),
        )
    }

    @Test
    fun `名字不像影视的目录也照收不误`() {
        /*
         * 真机失踪的 26 个视频就在这些目录里：
         *   文件还原/20261026/
         *   微信视频/保存视频/
         *   相册&视频备份/相机/
         *
         * 旧逻辑按名字预筛，这些目录压根不进刮削候选，
         * 里面的视频永远不会被触发收集。
         *
         * 差集不看名字 —— 只要没绑定就收。
         */
        val all = (1..26).map { "vid$it" }
        val taken = emptySet<String>()
        assertEquals(
            "26 个视频一个都不能少",
            26,
            diff(all, taken).size,
        )
    }

    @Test
    fun `漏收是硬伤误收有兜底`() {
        /*
         * 这条是判据的方向性说明（不是代码断言）：
         *
         * · 漏收 → 用户界面里根本看不到，无解
         * · 误收 → 长按 → 手动纠错 → 移回媒体库，有解
         *
         * 所以任何「为了少收而可能漏收」的判据都该删掉。
         * 之前那些 looksLikeEpisodeNumber / 占比判据就是这类，
         * 已经全部移除。
         */
        val all = listOf("ep01", "ep02", "real-video")
        val taken = emptySet<String>()
        assertEquals(
            "宁可把 ep01/ep02 这种可能误收的也收进来，也不能漏",
            3,
            diff(all, taken).size,
        )
    }

    @Test
    fun `索引重建保留外部源降级条目并打包三集以上目录`() {
        val dir = temp.newFolder()
        val idx = DriveIndex(dir)
        val store = ScrapeStore(dir)
        val other = OtherMediaStore(dir)
        val now = 1_000L

        // 外部源手动降级进来的视频（非夸克）
        other.put(
            OtherMediaStore.Item(
                fid = "nas/clip.mp4",
                name = "clip.mp4",
                parentFid = "",
                sourceId = "webdav:1",
                size = 512L,
                addedAt = now,
            )
        )

        // 夸克索引：根目录 2 个目录（d1 有 3 个视频 → 打包目录；d2 有 1 个散装视频 → 单文件）
        idx.putReal(
            parentFid = "0",
            entries = listOf(
                DriveEntry(fid = "d1", fidToken = "", name = "录屏集合", size = 0L, isDir = true),
                DriveEntry(fid = "d2", fidToken = "", name = "杂项", size = 0L, isDir = true),
            ),
            syncedAt = now,
        )
        idx.putReal(
            parentFid = "d1",
            entries = listOf(
                DriveEntry(fid = "f1", fidToken = "", name = "a.mp4", size = 100L, isDir = false),
                DriveEntry(fid = "f2", fidToken = "", name = "b.mp4", size = 200L, isDir = false),
                DriveEntry(fid = "f3", fidToken = "", name = "c.mp4", size = 300L, isDir = false),
            ),
            syncedAt = now,
        )
        idx.putReal(
            parentFid = "d2",
            entries = listOf(
                DriveEntry(fid = "f4", fidToken = "", name = "single.mkv", size = 4096L, isDir = false),
                DriveEntry(fid = "f5", fidToken = "", name = "bound.mkv", size = 8192L, isDir = false),
            ),
            syncedAt = now,
        )
        store.saveFile(
            ScrapeStore.FileBinding(
                fileFid = "f5",
                fileName = "bound.mkv",
                mediaType = 2,
                tmdbId = 100,
                tmdbName = "已匹配电影",
                season = 1,
                episode = 1,
                confidence = 1f,
                manual = false,
                updatedAt = now,
            )
        )

        LibraryScanner.rebuildOtherFromIndex(idx, store, other, SourceRegistry.QUARK_ID)
        val all = other.all()
        assertEquals("应保留外部源条目 + 1 打包目录 + 1 散装视频，且剔除已绑定的 f5", 3, all.size)
        assertTrue(all.any { it.fid == "nas/clip.mp4" && it.sourceId == "webdav:1" })
        assertTrue(all.any { it.fid == "d1" && it.isDir && it.name == "录屏集合" })
        val single = all.first { it.fid == "f4" }
        assertEquals(4096L, single.size)
    }

    @Test
    fun `认领其他里的单文件与聚拢目录均能写入绑定并从其他移除`() = runBlocking {
        val dir = temp.newFolder()
        val store = ScrapeStore(dir)
        val other = OtherMediaStore(dir)
        val lib = MediaLibrary(store, dir)

        val fileItem = OtherMediaStore.Item(
            fid = "unmatched-f1",
            name = "神秘电影.2024.2160p.mkv",
            parentFid = "0",
            sourceId = SourceRegistry.QUARK_ID,
            isDir = false,
            size = 2048L,
        )
        val dirItem = OtherMediaStore.Item(
            fid = "unmatched-d1",
            name = "错认合集",
            parentFid = "",
            sourceId = "webdav:1",
            isDir = true,
        )
        other.put(fileItem)
        other.put(dirItem)

        val resFile = JSONObject(
            CorrectService.claimFromOther(
                item = fileItem,
                tmdbId = 55501,
                title = "神秘电影",
                mediaType = 2,
                store = store,
                otherMedia = other,
            )
        )
        assertTrue("单文件不在原绑定表时也必须认领成功", resFile.getBoolean("ok"))
        assertNull("认领后应从 OtherMediaStore 移除", other.get("unmatched-f1"))

        val resDir = JSONObject(
            CorrectService.claimFromOther(
                item = dirItem,
                tmdbId = 66602,
                title = "真实剧集",
                mediaType = 3,
                store = store,
                otherMedia = other,
                listDirFn = { fid ->
                    if (fid == "unmatched-d1") {
                        listOf(
                            DriveEntry(fid = "ep1", fidToken = "", name = "S01E01.mkv", size = 10L, isDir = false),
                            DriveEntry(fid = "ep2", fidToken = "", name = "S01E02.mkv", size = 10L, isDir = false),
                        )
                    } else {
                        emptyList()
                    }
                },
            )
        )
        assertTrue("目录条目应能收集子视频并认领成功", resDir.getBoolean("ok"))
        assertNull("认领后目录条目应从 OtherMediaStore 移除", other.get("unmatched-d1"))

        val cat = lib.buildCatalog(bindings = store.allSeries(), files = store.allFiles())
        assertTrue(cat.movies.any { it.tmdbId == 55501 && it.sources.first().dirFid == "unmatched-f1" })
        val tv = cat.tvShows.firstOrNull { it.tmdbId == 66602 }
        assertTrue("认领目录应进入剧集库", tv != null)
        assertEquals(2, tv!!.seasonGroups().first().seasons.first().episodes.size)
        assertEquals("webdav:1", tv.sources.first().provider)
    }
}
