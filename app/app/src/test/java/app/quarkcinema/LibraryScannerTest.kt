package app.quarkcinema

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扫描预筛规则的测试。
 *
 * ## 这组规则为什么值得测
 *
 * 它决定「哪些目录会被送去识别」。判错的两种后果都不小：
 *
 *   · **漏判**：真正的剧集被跳过 → 媒体库里永远没有它
 *     （用户会说「我记得可不只这些」）
 *   · **多判**：噪音目录被送去查 TMDB → 浪费配额、拖慢扫描
 *
 * 测试数据全部来自**本机网盘的真实目录名**（2026-11 实测）。
 */
class LibraryScannerTest {

    // ============================================================ 该识别的

    @Test
    fun `真实剧集目录应该通过`() {
        /*
         * 这些是本机网盘「来自：分享」下真实存在的目录名。
         * 前四个是真剧，必须全部通过。
         */
        listOf(
            "谷雨",
            "伟大的长征",
            "VisionQuest.2026.S01.2160p.DSNP.WEB-DL.DDP5.1.Atmos.DV.H.265-SmartWeb",
            "复活男 Reawakened Man (2026)(4)",
            "余红往事.十 (2026)",
            "野兽之心",
            "期-S",
            "G 谷骨",
        ).forEach {
            assertTrue("「$it」应该被认成影视目录", LibraryScanner.looksLikeMedia(it))
        }
    }

    @Test
    fun `带年份的通过`() {
        assertTrue(LibraryScanner.looksLikeMedia("某电影 (2024)"))
        assertTrue(LibraryScanner.looksLikeMedia("Some Movie 2019"))
    }

    @Test
    fun `带季集标记的通过`() {
        assertTrue(LibraryScanner.looksLikeMedia("Show.S01E01"))
        assertTrue(LibraryScanner.looksLikeMedia("某剧 第一季"))
        assertTrue(LibraryScanner.looksLikeMedia("某剧 第3集"))
    }

    @Test
    fun `带画质标记的通过`() {
        assertTrue(LibraryScanner.looksLikeMedia("Movie.1080p.BluRay"))
        assertTrue(LibraryScanner.looksLikeMedia("Movie.2160p.HDR"))
        assertTrue(LibraryScanner.looksLikeMedia("Movie.WEB-DL.x265"))
        assertTrue(LibraryScanner.looksLikeMedia("Movie.4K.REMUX"))
    }

    @Test
    fun `长英文名通过`() {
        // 英文片名不算「噪音」，要能过
        assertTrue(LibraryScanner.looksLikeMedia("The Silent Storm"))
        assertTrue(LibraryScanner.looksLikeMedia("Person of Interest"))
    }

    // ============================================================ 不该识别的

    @Test
    fun `真实噪音目录应该被排除`() {
        /*
         * 本机网盘根目录 17 个文件夹里 14 个是这类。
         * 每个都去查 TMDB 是浪费配额。
         */
        listOf(
            "YunX临时转存",
            "三方打开预览",
            "夸克上传文件",
            "夸克云解压",
            "夸克快传",
            "夸克精选壁纸",
            "我的备份",
            "文件还原",
            "文档工具",
            "来自：BT磁力链下载",
            "来自：OpenClaw",
        ).forEach {
            assertFalse("「$it」不该被认成影视目录", LibraryScanner.looksLikeMedia(it))
        }
    }

    @Test
    fun `云收藏不能被排除`() {
        /*
         * ## 一次真实的误判（Master 指出）
         *
         * 我原本把「云收藏」加进了噪音名单，理由是「看起来像夸克的
         * 功能目录」。Master 指出：**云收藏里也有大量剧集和电影**。
         *
         * 这是「凭名字猜内容」的典型错误：目录名说的是它的来历
         * （从云收藏同步来的），不是里面装什么。
         *
         * 教训：预筛只该排除**确定不可能**装媒体的目录
         * （壁纸、备份、文档工具），凡是有可能装片子的一律放过 ——
         * 识别错了最多浪费一次请求，误排除则是用户永远看不到那部片。
         */
        assertTrue(
            "云收藏里也有影视，必须能作为容器往下走",
            LibraryScanner.isPromisingContainer("来自：云收藏"),
        )
    }

    @Test
    fun `学习资料被排除`() {
        // 真机上真有「【2026法考客观题】」这种目录
        assertFalse(LibraryScanner.looksLikeMedia("【2026法考客观题】"))
        assertFalse(LibraryScanner.looksLikeMedia("考研资料"))
        assertFalse(LibraryScanner.looksLikeMedia("简历模板"))
    }

    @Test
    fun `壁纸相册被排除`() {
        assertFalse(LibraryScanner.looksLikeMedia("精选壁纸"))
        assertFalse(LibraryScanner.looksLikeMedia("我的相册"))
        assertFalse(LibraryScanner.looksLikeMedia("手机照片"))
    }

    @Test
    fun `备份同步被排除`() {
        assertFalse(LibraryScanner.looksLikeMedia("我的备份"))
        assertFalse(LibraryScanner.looksLikeMedia("backup 2024"))
        assertFalse(LibraryScanner.looksLikeMedia("自动同步"))
    }

    @Test
    fun `太短的英文被排除`() {
        /*
         * `img` / `ab` 这类不是片名。
         *
         * 阈值取 3 是权衡结果：
         *   · `Her`(3) 是真片名，必须留
         *   · `img`(3) 是噪音
         *
         * 单看长度分不出来，所以只有 <3 才排除。
         * 3~4 的交给后续识别判断 —— 识别失败会进 NeedsRename，
         * 不会污染媒体库。
         */
        assertFalse("两字母太短", LibraryScanner.looksLikeMedia("ab"))
        assertFalse("单字母太短", LibraryScanner.looksLikeMedia("x"))
        // 三字母的要留（可能是真片名）
        assertTrue("Her 是真片名", LibraryScanner.looksLikeMedia("Her"))
        assertTrue("长英文名要留", LibraryScanner.looksLikeMedia("VisionQuest"))
    }

    @Test
    fun `空名被排除`() {
        assertFalse(LibraryScanner.looksLikeMedia(""))
        assertFalse(LibraryScanner.looksLikeMedia("   "))
    }

    // ============================================================ 容器判定

    @Test
    fun `容器判定 噪音目录不该往下走`() {
        /*
         * `我的备份` 下面可能有几百个目录，往下走纯烧请求。
         */
        assertFalse(LibraryScanner.isPromisingContainer("我的备份"))
        assertFalse(LibraryScanner.isPromisingContainer("文档工具"))
        assertFalse(LibraryScanner.isPromisingContainer("夸克快传"))
    }

    @Test
    fun `容器判定 普通目录该往下走`() {
        /*
         * 关键：`来自：分享` 本身**不是**影视目录（名字不像），
         * 但必须往下走 —— 里面装着 41 个剧集目录。
         *
         * 如果这里判 false，整个「来自：分享」子树都会被跳过，
         * 那就一部片都扫不到了。
         */
        assertTrue(LibraryScanner.isPromisingContainer("来自：分享"))
        assertTrue(LibraryScanner.isPromisingContainer("私货"))
        assertTrue(LibraryScanner.isPromisingContainer("电影收藏"))
    }

    @Test
    fun `容器判定 和影视判定是两件事`() {
        /*
         * 这两个方法必须分开：
         *   · looksLikeMedia        → 要不要当候选去识别
         *   · isPromisingContainer  → 要不要往下遍历
         *
         * 「我的备份」是两者都 false 的典型；
         * 「来自：分享」在新逻辑下两者都 true —— 因为名字说不准
         * 里面装什么，它既可能装子目录也可能装片子。
         *
         * 关键的**反例**是没有的：两者判断依据相同（都靠
         * isDefinitelyNotMedia 排除），分开只是为了将来能独立演进
         * —— 比如以后想「候选只认有标记的，容器全都走」，
         * 改一处不影响另一处。
         */
        assertFalse(
            "备份目录既不是候选也不该往下走",
            LibraryScanner.looksLikeMedia("我的备份"),
        )
        assertFalse(
            "同上",
            LibraryScanner.isPromisingContainer("我的备份"),
        )
        assertTrue(
            "分享目录必须往下走 —— 里面装着用户的片子",
            LibraryScanner.isPromisingContainer("来自：分享"),
        )
    }

    // ============================================================ 边界

    @Test
    fun `中文加英文混排通过`() {
        assertTrue(LibraryScanner.looksLikeMedia("复活男 Reawakened Man (2026)(4)"))
    }

    @Test
    fun `带重名后缀的通过`() {
        assertTrue(LibraryScanner.looksLikeMedia("谷雨 (2)"))
    }

    @Test
    fun `超长名字不该崩`() {
        val long = "A".repeat(500)
        // 不崩就行，结果不重要
        LibraryScanner.looksLikeMedia(long)
    }
}
