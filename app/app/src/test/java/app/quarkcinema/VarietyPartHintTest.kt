package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 综艺的分段识别。
 *
 * ## 真机现场（Master 报的「披荆斩棘」补全有问题）
 *
 * 那个目录有 62 个文件，命名是这样：
 *
 * ```
 * 2025.08.08-第1期上.mp4
 * 2025.08.08-第1期中.mp4
 * 2025.08.09-第1期（下）.mp4
 * 2025.08.08-纯享版第1期.mp4
 * 2025.08.11-独家超长花絮第1期.mp4
 * 2025.08.12-会员彩蛋第1期.mp4
 * 2025.08.13-漂流计划第1期.mp4
 * 2025.08.14-超前营业第1期.mp4
 * ```
 *
 * NameParser 本来就能认出「第1期」→ episode=1。问题是**8 个内容
 * 完全不同的视频全变成第 1 集**，界面上显示成「第1集的 8 个版本」，
 * 用户点播放不知道会播正片还是花絮。
 *
 * 修法：把「上/中/下/纯享版/花絮/彩蛋」这些分段词单独拎出来，
 * 分组键变成 `(episode, partHint)` —— 同一期的不同片段各占一格。
 */
class VarietyPartHintTest {

    private fun hint(name: String) = NameParser.parsePartHint(name)

    @Test
    fun `上中下要能认出来`() {
        assertEquals("上", hint("2025.08.08-第1期上.mp4"))
        assertEquals("中", hint("2025.08.08-第1期中.mp4"))
        assertEquals("下", hint("2025.08.09-第1期（下）.mp4"))
        assertEquals("下", hint("2025.08.09-第1期(下).mp4"))
    }

    @Test
    fun `各种分段词都要能认`() {
        assertEquals("纯享版", hint("2025.08.08-纯享版第1期.mp4"))
        assertEquals("独家超长花絮", hint("2025.08.11-独家超长花絮第1期.mp4"))
        assertEquals("会员彩蛋", hint("2025.08.12-会员彩蛋第1期.mp4"))
        assertEquals("超前营业", hint("2025.08.14-超前营业第1期.mp4"))
        assertEquals("抢先看", hint("2025.08.10-一公真人秀抢先看（上）.mp4"))
    }

    @Test
    fun `长词优先 纯享版不能被截成纯享`() {
        /*
         * 词表里「纯享版」在「纯享」之前 —— 顺序错了会返回短的，
         * 界面上就少了个字。这类细节决定显示是否专业。
         */
        assertEquals("纯享版", hint("纯享版第1期.mp4"))
    }

    @Test
    fun `普通剧集不该有分段标记`() {
        /*
         * 关键防误伤：剧集的分集文件不能被当成分段。
         * 否则「伟大的长征」每集都会多出一个奇怪的段名。
         */
        assertNull(hint("伟大的长征 第01集.mkv"))
        assertNull(hint("Some.Show.S01E05.1080p.mkv"))
        assertNull(hint("02.mkv"))
    }

    @Test
    fun `正片没有分段词时返回 null`() {
        // 「滚烫集结号」是正片，没有上中下也不是花絮
        assertNull(hint("2025.08.06-滚烫集结号.mp4"))
        assertNull(hint("2025.08.14-夏日纳凉联欢会.mp4"))
    }

    @Test
    fun `同一期的不同片段必须区分开`() {
        /*
         * 这条是核心：真机上 8 个文件全解析成 episode=1。
         * 加上 partHint 后，键 (1, "上") 和 (1, "纯享版") 不同，
         * 界面上才能各占一格。
         */
        val names = listOf(
            "第1期上.mp4", "第1期中.mp4", "第1期（下）.mp4",
            "纯享版第1期.mp4", "独家超长花絮第1期.mp4",
            "会员彩蛋第1期.mp4", "超前营业第1期.mp4",
        )
        val keys = names.map { n ->
            val p = NameParser.parseFile(n)
            p.episode to p.partHint
        }
        assertEquals(
            "7 个文件应该产生 7 个不同的分组键",
            names.size,
            keys.distinct().size,
        )
    }

    @Test
    fun `同一片段的不同画质仍然合并`() {
        /*
         * 反面保证：`第1期上` 的两个画质版本应该**合并**成「2版本」，
         * 不能被 partHint 拆成两格。
         *
         * 它们的 partHint 都是「上」，所以键相同，自然合并。
         */
        val a = NameParser.parseFile("第1期上.2160p.mp4")
        val b = NameParser.parseFile("第1期上.1080p.mp4")
        assertEquals("上", a.partHint)
        assertEquals("上", b.partHint)
        assertEquals(
            "同为「上」且同集，键应相同 → 合并成多版本",
            a.episode to a.partHint,
            b.episode to b.partHint,
        )
    }
}
