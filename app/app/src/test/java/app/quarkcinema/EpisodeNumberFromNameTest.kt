package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 从「其他视频」升格成影视时，**必须解析文件名拿集号**。
 *
 * ## 真机现场（Master 报的「悬案」）
 *
 * 「悬案」是新剧，用户从「其他视频」里长按逐个拉回媒体库。
 * 拉回来之后发现单集信息全乱：17 个文件
 * （`01.mkv`…`17临时.mp4`、`SQ.2160p.60fps.S01E01.mp4`、`S01E02.mp4`）
 * 的 episode **全部被写成 1** —— 文件名里明明有集号。
 *
 * 根因：升格代码写死了
 *
 * ```kotlin
 * season = 1,
 * episode = 1,      // 从来没解析过文件名
 * ```
 *
 * 后果：详情页 17 个文件挤成「第 1 集的 17 个版本」，
 * 选集形同虚设，用户以为识别功能坏了。
 *
 * ## 修复的两道
 *
 * ① 升格时解析（本条测试锁的）
 * ② 已写错的绑定靠「TMDB 信息补全」重算
 */
class EpisodeNumberFromNameTest {

    /**
     * 复刻升格时的集号解析优先级。
     *
     * 和 `CorrectWorkDialog` 里那段保持一致：
     * `episode` → `bareNumber` → 兜底 1
     */
    private fun episodeOf(name: String): Pair<Int, Int> {
        val p = NameParser.parseFile(name)
        val ep = p.episode ?: p.bareNumber?.takeIf { it in 1..10000 } ?: 1
        val sn = p.season ?: 1
        return sn to ep
    }

    @Test
    fun `纯数字文件名要当成集号`() {
        // 真机「悬案」里的那批文件名
        assertEquals("01.mkv 是第 1 集", 1 to 1, episodeOf("01.mkv"))
        assertEquals("07.mkv 是第 7 集", 1 to 7, episodeOf("07.mkv"))
        assertEquals("13.mkv 是第 13 集", 1 to 13, episodeOf("13.mkv"))
    }

    @Test
    fun `标准季集标记要解析出季和集`() {
        assertEquals(
            "S01E02 明确写了季集",
            1 to 2,
            episodeOf("SQ.2160p.60fps.S01E02.mp4"),
        )
        assertEquals(1 to 1, episodeOf("SQ.2160p.60fps.S01E01.mp4"))
    }

    @Test
    fun `一批文件不能全变成第1集`() {
        /*
         * 真机 bug 的核心断言：17 个文件全被写成 ep=1。
         *
         * 注意这里不能断言「集号各不相同」—— `01.mkv` 和
         * `SQ.S01E01.mp4` 本来就是**同一集的两个版本**，集号相同是对的。
         *
         * 正确的判据：解析出的集号必须覆盖多个值，且不能全是 1。
         */
        val names = (1..13).map { "%02d.mkv".format(it) } +
            listOf("SQ.2160p.60fps.S01E01.mp4", "SQ.2160p.60fps.S01E02.mp4")
        val episodes = names.map { episodeOf(it).second }

        assertEquals(
            "有 13 个纯数字文件，集号该覆盖 1..13",
            (1..13).toList(),
            episodes.distinct().sorted(),
        )
    }

    @Test
    fun `解析不出来才退回第1集`() {
        /*
         * 兜底必须有：总得给个值，否则这条绑定非法。
         * 但「解析不出来」不能变成常态 —— 上面的测试保证有集号时不会走到兜底。
         */
        assertEquals(
            "完全没有集号信息时才退回 1",
            1 to 1,
            episodeOf("某个没有编号的视频.mp4"),
        )
    }

    @Test
    fun `第几集这种中文写法也要认`() {
        // 国产剧常这么命名
        assertEquals(1 to 5, episodeOf("第5集.mp4"))
    }
}
