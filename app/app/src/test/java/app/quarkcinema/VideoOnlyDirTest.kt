package app.quarkcinema

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「名字不像影视的目录」里的视频也要进「其他」。
 *
 * ## 真机现场（Master 报「很多视频都没有」）
 *
 * 差集算出来 66 个视频彻底失踪，其中 26 个来自这几个目录：
 *
 * ```
 * 文件还原/20261026/      12 个视频
 * 微信视频/保存视频/        8 个视频
 * 相册&视频备份/相机/       6 个视频
 * ```
 *
 * 根因：刮削候选按名字预筛（`looksLikeMedia`）省 TMDB 请求，
 * 这些名字不像影视 → 不进候选 → 扫描循环碰都不碰 → 既没被
 * 识别成作品，也没被任何 collectAsOther 收走 → 从界面消失。
 *
 * 修法的关键是**拆开两件事**：
 * · 「要不要去 TMDB 搜」→ 名字像影视才搜（省请求，不变）
 * · 「里面的视频要不要进其他」→ 一律要（用户能找到）
 *
 * 之前这两件事被同一个判据捆住了。
 */
class VideoOnlyDirTest {

    private fun entry(name: String, dir: Boolean = false) =
        DriveEntry(
            fid = name.hashCode().toString(),
            fidToken = "",
            name = name,
            size = 0,
            isDir = dir,
        )

    @Test
    fun `录屏目录有视频就该被判定为可收`() {
        val entries = listOf(
            entry("Screenrecorder-2026-01-28.mp4"),
            entry("Screenrecorder-2026-01-23.mp4"),
            entry("mmexport1769604527396.mp4"),
        )
        assertTrue(
            "纯视频目录必须能收 —— 这类目录在真机里全是录屏",
            VideoGuard.looksLikeVideoDir(entries),
        )
    }

    @Test
    fun `相册目录视频少但杂物多仍要收`() {
        /*
         * 真机「相机」目录：6 个视频 + 194 个 jpg。
         *
         * 这里刻意不用「视频占比」判据 —— 占比会算成 3%，
         * 直接否决掉这 6 个视频。而它们是真视频，
         * 只是和照片放在一起。
         */
        val entries = ArrayList<DriveEntry>()
        repeat(6) { entries.add(entry("VID_$it.mp4")) }
        repeat(194) { entries.add(entry("IMG_$it.jpg")) }
        assertTrue(
            "照片混着的少量视频也要收 —— 不能因为占比低就丢掉",
            VideoGuard.looksLikeVideoDir(entries),
        )
    }

    @Test
    fun `安装包目录仍然不收`() {
        // 这一条是防回归：宽松化不能把安装包目录放进来
        val entries = listOf(
            entry("PR 2026.zip"),
            entry("AI 2025.rar"),
            entry("安装说明.txt"),
        )
        assertFalse(
            "没有视频就不能收 —— 否则「其他」变垃圾桶",
            VideoGuard.looksLikeVideoDir(entries),
        )
    }

    @Test
    fun `教程视频淹没在安装包里时不收`() {
        // 1 个教程视频 + 20 个安装包 → 视频不构成主体
        val entries = ArrayList<DriveEntry>()
        entries.add(entry("安装教程.mp4"))
        repeat(20) { entries.add(entry("setup$it.zip")) }
        assertFalse(
            "少量教程视频救不了一个安装包目录",
            VideoGuard.looksLikeVideoDir(entries),
        )
    }

    @Test
    fun `云收藏这种混装目录要收`() {
        // 真机：112 视频 + 60 压缩包，用户的真实场景就是混装
        val entries = ArrayList<DriveEntry>()
        repeat(112) { entries.add(entry("clip$it.mp4")) }
        repeat(60) { entries.add(entry("pack$it.rar")) }
        assertTrue(
            "视频占多数时该收 —— 第一版一票否决误杀过它",
            VideoGuard.looksLikeVideoDir(entries),
        )
    }
}
