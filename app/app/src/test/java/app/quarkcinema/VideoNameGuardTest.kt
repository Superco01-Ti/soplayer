package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 视频判定的口径。
 *
 * ## 背景（真机漏收）
 *
 * 网盘里有一大类文件名是「视频本体 + 来源标注」：
 *
 * ```
 * 100_MiU_Bubble_Gum_1080p.mp4 | Bunkr
 * 117_MiU_Bad_azz_sexy_dance_4K.mp4 | Bunkr
 * ```
 *
 * 这些来自分享/收藏目录。早先的判定只看最后一个 `.` 之后的内容，
 * 得到 `mp4 | bunkr` —— 不在扩展名表里，于是**真实视频被判成非视频**：
 *
 * · 网盘页不显示
 * · 媒体库收不到
 * · 「其他」也兜不住
 *
 * 用户眼里就是「视频凭空消失」。
 *
 * 实测：云收藏 172 个文件里有 60 个被这样漏掉。
 */
class VideoNameGuardTest {

    @Test
    fun `正常扩展名照旧认`() {
        assertTrue(VideoGuard.isVideoName("01.mkv"))
        assertTrue(VideoGuard.isVideoName("剧集.S01E02.mp4"))
        assertTrue(VideoGuard.isVideoName("movie.MP4"))
    }

    @Test
    fun `扩展名后面跟着来源标注也要认`() {
        /*
         * 这是漏收的那批。
         */
        assertTrue(
            "分享来的文件名常带来源标注",
            VideoGuard.isVideoName("100_MiU_Bubble_Gum_1080p.mp4 | Bunkr"),
        )
        assertTrue(VideoGuard.isVideoName("117_MiU_Bad_azz_sexy_dance_4K.mp4 | Bunkr"))
        assertTrue(VideoGuard.isVideoName("影片.mkv（高清）"))
    }

    @Test
    fun `名字中间带扩展名形态的也认`() {
        /* 网盘里真实存在这种被转义弄坏的文件名 */
        assertTrue(VideoGuard.isVideoName("{{node.likes}}.m3u8.mp4"))
    }

    @Test
    fun `非视频照旧不认`() {
        assertFalse(VideoGuard.isVideoName("安装包.apk"))
        assertFalse(VideoGuard.isVideoName("资料.zip"))
        assertFalse(VideoGuard.isVideoName("说明.txt"))
        assertFalse(VideoGuard.isVideoName("README"))
        /*
         * 文件名叫 `mp4`（没有点）不算 —— 那是名字不是扩展名。
         */
        assertFalse(VideoGuard.isVideoName("mp4"))
    }

    @Test
    fun `DriveEntry 与 VideoGuard 口径一致`() {
        /*
         * 两处分裂会出现「网盘页显示是视频、其他视频里没有」的错位。
         */
        val names = listOf(
            "01.mkv",
            "100_MiU_Bubble_Gum_1080p.mp4 | Bunkr",
            "安装包.apk",
            "资料.zip",
            "README",
            "{{node.likes}}.m3u8.mp4",
        )
        for (n in names) {
            val entry = DriveEntry(
                fid = "f", fidToken = "", name = n, size = 1L, isDir = false,
            )
            assertEquals(
                "口径必须一致：$n",
                VideoGuard.isVideoName(n),
                entry.isVideo,
            )
        }
    }

    @Test
    fun `目录永远不算视频文件`() {
        val dir = DriveEntry(fid = "d", fidToken = "", name = "某目录.mp4", size = 0L, isDir = true)
        assertFalse("目录名字像视频也不算", dir.isVideo)
    }
}
