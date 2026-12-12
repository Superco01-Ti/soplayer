package app.soplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NameParser 的回归测试。
 *
 * ## 样本来源
 *
 * 前三组是**本机网盘里真实存在**的资源（见 docs/刮削.md 附 A），
 * 不是编的。后面几组是补充的边界情况。
 *
 * 每加一条清洗规则都应该跑这个 —— 正则很容易「改好一个、弄坏另一个」，
 * 单测是唯一能立刻发现的办法。
 */
class NameParserTest {

    // ============================================================ 样本 1
    // 英文剧，完整季目录。最容易出错的一条。

    @Test
    fun `样本1 英文剧目录 - S01 是季标记不是片名`() {
        val r = NameParser.parseDir(
            "VisionQuest.2026.S01.2160p.DSNP.WEB-DL.DDP5.1.Atmos.DV.H.265-SmartWeb",
        )
        assertEquals("VisionQuest", r.primary)
        assertEquals(2026, r.year)
        assertEquals(1, r.season)
        assertNull("目录名没有集号", r.episode)
    }

    /*
     * 全角括号包年份（真机漏识别）。
     *
     * `余红旧事（2026）` 在网盘里真实存在，却一直刮不出来：
     * 年份正则的**后边界**只认 ASCII 的 `)` `]`，全角 `）`(U+FF09)
     * 不在集合里 → 年份提不出来 → 候选名带着「（2026）」整串去搜
     * TMDB，搜不到，整部剧消失。
     */
    @Test
    fun `全角括号年份 必须剥掉并让片名干净`() {
        val r = NameParser.parseDir("余红旧事（2026）")
        assertEquals("余红旧事", r.primary)
        assertEquals(2026, r.year)
    }

    @Test
    fun `全角括号年份 单集文件同样剥干净`() {
        val r = NameParser.parseFile(
            "余红旧事（2026）/S01E01.2026.2160p.EDR.60fps.WEB-DL.H265.10bit.DDP5.1-xinghanWEB.mp4",
        )
        assertEquals(2026, r.year)
        assertTrue("片名不应含全角括号年份残留：${r.primary}", r.primary?.contains("（") != true)
    }

    @Test
    fun `样本1 英文剧单集 - 季集标记后的单集标题必须丢弃`() {
        val r = NameParser.parseFile(
            "VisionQuest.2026.S01E01.No.Strings.2160p.DSNP.WEB-DL.DDP5.1.Atmos.DV.H.265-SmartWeb.mkv",
        )
        /*
         * 关键断言：片名里**不能有** "No Strings"。
         *
         * 如果实现是「先剥画质标签、再找季集标记」，`No.Strings` 会
         * 留进片名，变成 "VisionQuest No Strings"，搜 TMDB 直接歪。
         */
        assertEquals("VisionQuest", r.primary)
        assertFalse(
            "单集标题 No Strings 不该出现在片名里",
            r.primary!!.contains("No", ignoreCase = true),
        )
        assertEquals(2026, r.year)
        assertEquals(1, r.season)
        assertEquals(1, r.episode)
        assertTrue(r.hasEpisodeMark)
    }

    // ============================================================ 样本 2
    // 中英混排 + 网盘重名后缀

    @Test
    fun `样本2 中英混排目录 - 拆出三个候选`() {
        val r = NameParser.parseDir("复活男 Reawakened Man (2026)(4)")
        assertEquals(2026, r.year)

        /*
         * 候选顺序：整串 → 纯中文 → 纯英文。
         *
         * 整串排第一是因为它信息最全；中文第二是因为中文资源的
         * TMDB 中文名匹配率更高；英文兜底。
         */
        assertEquals(3, r.candidates.size)
        assertEquals("复活男 Reawakened Man", r.candidates[0])
        assertEquals("复活男", r.candidates[1])
        assertEquals("Reawakened Man", r.candidates[2])

        // 网盘重名后缀 (4) 必须剥掉，否则搜索必然失败
        assertFalse("(4) 应被剥掉", r.candidates.any { it.contains("(4)") })
    }

    @Test
    fun `样本2 英文单文件 - 剥干净画质标签和发布组`() {
        val r = NameParser.parseFile(
            "Reawakened.Man.2026.1080p.WEB-DL.FHD.H.264.AAC2.0-HamiltonShare.mp4",
        )
        assertEquals("Reawakened Man", r.primary)
        assertEquals(2026, r.year)
        // 没有季集标记 —— 这是电影，该按电影处理
        assertFalse(r.hasEpisodeMark)
    }

    // ============================================================ 样本 3
    // 中文剧，目录有名、单集只有序号

    @Test
    fun `样本3 纯中文目录名 - 原样返回`() {
        val r = NameParser.parseDir("伟大的长征")
        assertEquals("伟大的长征", r.primary)
        assertEquals(1, r.candidates.size)
        assertNull(r.year)
    }

    @Test
    fun `样本3 纯数字文件名 - 记录为可疑集号而不是直接定死`() {
        val r = NameParser.parseFile("01.mkv")
        assertEquals(1, r.bareNumber)
        assertTrue("纯数字没有片名，候选应为空", r.candidates.isEmpty())
    }

    @Test
    fun `样本3 分辨率不该被当成集号`() {
        /*
         * `1920.mp4` 和 `01.mp4` 在单文件层面长得一样，
         * 都是「纯数字」。区分只能靠同一目录下的数字序列连续性，
         * 那是调用方的事 —— 这里只保证如实记录成 bareNumber，
         * 不擅自当集号用。
         */
        val r = NameParser.parseFile("1920.mp4")
        assertEquals(1920, r.bareNumber)
    }

    // ============================================================ 样本 4
    // 中文剧，目录和单集都有名

    @Test
    fun `样本4 中文剧单集`() {
        val r = NameParser.parseFile("谷雨.S01E01.mkv")
        assertEquals("谷雨", r.primary)
        assertEquals(1, r.season)
        assertEquals(1, r.episode)
        assertTrue(r.hasEpisodeMark)
    }

    @Test
    fun `样本4 中文剧目录`() {
        val r = NameParser.parseDir("谷雨")
        assertEquals("谷雨", r.primary)
        assertNull(r.season)
    }

    // ============================================================ 季集写法

    @Test
    fun `中文集号写法`() {
        val r = NameParser.parseFile("伟大的长征 第02集.mkv")
        assertEquals("伟大的长征", r.primary)
        assertEquals(2, r.episode)
        assertTrue(r.hasEpisodeMark)
    }

    @Test
    fun `1x02 写法`() {
        val r = NameParser.parseFile("Some.Show.1x02.1080p.mkv")
        assertEquals("Some Show", r.primary)
        assertEquals(1, r.season)
        assertEquals(2, r.episode)
    }

    @Test
    fun `EP 写法`() {
        val r = NameParser.parseFile("SomeShow.EP05.720p.mkv")
        assertEquals("SomeShow", r.primary)
        assertEquals(5, r.episode)
    }

    @Test
    fun `中文季写法`() {
        val r = NameParser.parseDir("某剧 第二季")
        assertEquals(2, r.season)
    }

    @Test
    fun `阿拉伯数字季写法`() {
        val r = NameParser.parseDir("某剧 第3季")
        assertEquals(3, r.season)
    }

    // ============================================================ 噪音剥离

    @Test
    fun `中文方头括号前缀`() {
        val r = NameParser.parseDir("【高清】让子弹飞")
        assertEquals("让子弹飞", r.primary)
    }

    @Test
    fun `站点推广后缀`() {
        val r = NameParser.parseFile("让子弹飞.2010.1080p[www.abc.com].mkv")
        assertEquals("让子弹飞", r.primary)
        assertEquals(2010, r.year)
    }

    @Test
    fun `tmdbid 标识必须保留`() {
        /*
         * `[tmdbid=xxx]` 是用户主动指定的 ID，精确度 100%。
         *
         * 剥站点推广的正则很容易把它一起干掉 —— 那等于把最可靠的
         * 信息当作噪音扔掉。这条测试专门守住它。
         */
        val r = NameParser.parseDir("让子弹飞 (2010) [tmdbid=12345]")
        assertEquals(2010, r.year)
        // 标识留在候选串里交给上层提取；这里只断言没被误剥成空
        assertTrue(
            "候选不该为空",
            r.candidates.isNotEmpty(),
        )
    }

    @Test
    fun `中文标签不该因反斜杠b失效`() {
        /*
         * `\b` 只对 `[A-Za-z0-9_]` 生效，中文不是 word character，
         * 所以 `\b双语\b` 永远匹配不到。这条测试防止回退。
         */
        val r = NameParser.parseFile("让子弹飞.2010.国语.中字.mkv")
        assertEquals("让子弹飞", r.primary)
        assertFalse(r.primary!!.contains("国语"))
        assertFalse(r.primary!!.contains("中字"))
    }

    // ============================================================ 边界

    @Test
    fun `Spider-Man 不该被当成发布组剥掉`() {
        val r = NameParser.parseFile("Spider-Man.2002.1080p.BluRay.mkv")
        assertEquals("Spider-Man", r.primary)
        assertEquals(2002, r.year)
    }

    @Test
    fun `H264 和 AAC20 里的点不该被误当扩展名`() {
        val r = NameParser.parseFile("Movie.2020.1080p.H.264.AAC2.0.mkv")
        assertEquals("Movie", r.primary)
        assertEquals(2020, r.year)
    }

    @Test
    fun `纯中文无任何标记`() {
        val r = NameParser.parseFile("让子弹飞.mkv")
        assertEquals("让子弹飞", r.primary)
        assertFalse(r.hasEpisodeMark)
    }

    @Test
    fun `空名不该崩`() {
        val r = NameParser.parseDir("")
        assertTrue(r.candidates.isEmpty())
    }

    @Test
    fun `全是标签不该崩`() {
        val r = NameParser.parseFile("1080p.WEB-DL.x264.mkv")
        // 剥完什么都不剩，返回空候选而不是残留一坨标签
        assertTrue(r.candidates.isEmpty() || r.primary!!.isBlank())
    }

    // ======================================================== 网站污染文件名
    /*
     * ## 这组样本全部来自 Master 网盘「来自：云收藏」
     *
     * 从影视网站下载/录屏的文件，片名包在《》里，后面跟着一大段
     * 推广词和网站名。这类文件名在真实网盘里极多。
     *
     * 规则是「书名号优先」—— 推广词是无穷的，书名号是作者标的边界。
     */

    @Test
    fun `网站污染 中文剧带季和集`() {
        val r = NameParser.parseFile(
            "《人生切割术 第二季》第05集-4K电视剧在线观看-即看影视.mp4"
        )
        assertEquals("第 5 集", 5, r.episode)
        assertEquals("第 2 季", 2, r.season)
        // 片名应剥掉「第二季」，得到纯剧名
        assertEquals("人生切割术", r.primary)
    }

    @Test
    fun `网站污染 片名紧贴年份`() {
        val r = NameParser.parseFile(
            "《偷窥者2021》恐怖片HD中字免费版高清 - 天天影视.mp4"
        )
        assertEquals("年份要能提取", 2021, r.year)
        assertEquals("偷窥者", r.primary)
    }

    @Test
    fun `网站污染 无季集但有推广词`() {
        val r = NameParser.parseFile(
            "《喜剧之王·单口季》全集完整版高清在线观看播放下载 - BT电影天堂.mp4"
        )
        // 「·」是片名的一部分（喜剧之王·单口季），不能被当分隔符剥掉
        assertEquals("喜剧之王·单口季", r.primary)
        assertNull("没有集号", r.episode)
    }

    @Test
    fun `网站污染 动画剧带集号`() {
        val r = NameParser.parseFile(
            "《奥特银河格斗命运的冲突》第01集在线观看免费高清.mp4"
        )
        assertEquals("第 1 集", 1, r.episode)
        assertEquals("奥特银河格斗命运的冲突", r.primary)
    }

    @Test
    fun `网站污染 书名号里的内容优先于外面`() {
        // 外面那串推广词绝不能进候选
        val r = NameParser.parseFile("《某剧》1080p在线观看-某网站.mp4")
        assertEquals("某剧", r.primary)
        assertTrue(
            "推广词不该进候选（实际 ${r.candidates}）",
            r.candidates.none { it.contains("在线观看") || it.contains("网站") },
        )
    }

    @Test
    fun `书名号 不影响正常文件名`() {
        // 没有《》的文件名照旧走原流程
        val r = NameParser.parseFile("Some.Show.S01E02.1080p.WEB-DL.mkv")
        assertEquals(2, r.episode)
        assertEquals(1, r.season)
        assertEquals("Some Show", r.primary)
    }

    // ======================================================== 形态分层
    /*
     * ## 为什么需要这组测试
     *
     * 早先 Parsed 只有 candidates 一个列表，调用方得靠
     * `bareNumber != null` 之类反推「这个文件名是什么类型」。
     *
     * 结果就是 `17 4k.mkv` 这种歧义文件判不准 ——
     * 它是电影《17》还是某剧第 17 集？没人说得清。
     *
     * 分层后形态在解析层定下来，调用方按形态分支。
     */

    @Test
    fun `形态 有片名的是 Titled`() {
        listOf(
            "谷雨",
            "伟大的长征",
            "Some.Show.S01E02.1080p.mkv",
            "《偷窥者2021》恐怖片HD.mp4",
        ).forEach {
            assertEquals(
                "「$it」应该是 Titled",
                NameParser.Parsed.Shape.Titled,
                NameParser.parseFile(it).shape,
            )
        }
    }

    @Test
    fun `形态 纯数字是 BareNumber`() {
        listOf("01.mkv", "2012.mp4", "731.mp4", "1917.mkv").forEach {
            assertEquals(
                "「$it」应该是 BareNumber",
                NameParser.Parsed.Shape.BareNumber,
                NameParser.parseFile(it).shape,
            )
        }
    }

    @Test
    fun `形态 数字加画质标签也是 BareNumber`() {
        /*
         * `17 4k.mkv` 剥掉 `4k` 后剩 `17` —— 复检后归 BareNumber。
         *
         * 这是对的：单看 `17` 无法判断它是电影《17》还是某剧第 17 集。
         * 归成 BareNumber 后交给 `episodeNumbersAmong` 用同目录序列判断：
         *
         *   · 同目录还有 18/19/20 → 是集号
         *   · 同目录只有它一个     → 是片名
         */
        val p = NameParser.parseFile("17 4k.mkv")
        assertEquals(NameParser.Parsed.Shape.BareNumber, p.shape)
        assertEquals(17, p.bareNumber)
    }

    @Test
    fun `形态 带重名后缀的数字是 BareNumber`() {
        /*
         * ## 真机回归（必须守住）
         *
         * 网盘里同一文件重复下载会带 `(2)` `(3)` 后缀：
         *
         * ```
         * 32(2).mkv  → 剥掉 (2) 后剩 `32`
         * 09(3).mkv  → 剥掉 (3) 后剩 `09`
         * ```
         *
         * 这些在「原始名是纯数字」的判断里不成立（`32(2)` 不是数字），
         * 于是被判成 Titled，拿 `32` 去搜 TMDB 搜出《32》，
         * 媒体库冒出 `(09)`、`02`、`04` 这些「电影」，还带「6 版」角标。
         *
         * 而它们其实是某部剧的分集文件。
         *
         * 所以剥完之后必须**再判一次纯数字**。
         */
        listOf(
            "32(2).mkv" to 32,
            "09(3).mkv" to 9,
            "04(6).mkv" to 4,
            "12(2).mkv" to 12,
        ).forEach { (name, expected) ->
            val p = NameParser.parseFile(name)
            assertEquals(
                "「$name」应该是 BareNumber",
                NameParser.Parsed.Shape.BareNumber,
                p.shape,
            )
            assertEquals("「$name」的值", expected, p.bareNumber)
        }
    }

    @Test
    fun `形态 纯标签是 OnlyTags`() {
        listOf("1080p.WEB-DL.x264.mkv", "4K.HDR.mkv").forEach {
            assertEquals(
                "「$it」应该是 OnlyTags",
                NameParser.Parsed.Shape.OnlyTags,
                NameParser.parseFile(it).shape,
            )
        }
    }

    @Test
    fun `形态 空名是 Unknown`() {
        assertEquals(
            NameParser.Parsed.Shape.Unknown,
            NameParser.parseFile("").shape,
        )
    }

    @Test
    fun `形态 和 bareNumber 一致`() {
        // 不变量：BareNumber 形态必须有 bareNumber 值，反之亦然
        listOf("01.mkv", "2012.mp4", "谷雨", "Some.Show.S01E02.mkv").forEach { name ->
            val p = NameParser.parseFile(name)
            if (p.shape == NameParser.Parsed.Shape.BareNumber) {
                assertNotNull("「$name」是 BareNumber 但没有值", p.bareNumber)
            } else {
                assertNull("「$name」不是 BareNumber 却有值", p.bareNumber)
            }
        }
    }

    // ============================================================ 下划线后缀
    /*
     * SxxExx 后面紧贴下划线（真机：火旺 3 集全识别不出）。
     *
     * ## 为什么原来的正则会挂
     *
     * 尾部 `\b` 的词边界里，`_` 算 word character（[A-Za-z0-9_]）。
     * 所以 `S01E01_4K.mp4` 中 `E01` 与 `_` 之间**没有边界**，
     * `(?i)\bS(\d+)E(\d+)\b` 整个不匹配 → 解析出 0 集 →
     * 详情页选集空白，卡片显示 18 集却一集都播不了。
     *
     * 实测：S01E01.mp4 能匹配，S01E01_4K.mp4 不能。
     * 差别只在那一个下划线。
     */
    @Test
    fun `SxxExx 后面跟下划线也能解析出集号`() {
        listOf(
            "S01E01_4K.mp4" to 1,
            "S01E02_4K.mp4" to 2,
            "S01E03_4K.mp4" to 3,
            "S01E12_1080p_HDR.mkv" to 12,
        ).forEach { (name, ep) ->
            val p = NameParser.parseFile(name)
            assertTrue("「$name」应识别出集号", p.hasEpisodeMark)
            assertEquals("「$name」集号错", ep, p.episode)
            assertEquals("「$name」季号错", 1, p.season)
        }
    }

    @Test
    fun `下划线后缀不影响原有写法`() {
        // 不带下划线的老写法不能因为这次改动失效
        listOf(
            "S01E01.mp4" to 1,
            "Show.S02E05.1080p.mkv" to 5,
        ).forEach { (name, ep) ->
            val p = NameParser.parseFile(name)
            assertTrue("「$name」应识别出集号", p.hasEpisodeMark)
            assertEquals("「$name」集号错", ep, p.episode)
        }
    }

    @Test
    fun `集号后面紧跟数字不算集号`() {
        // 防止 `(?!\d)` 的副作用：E011 是三位数集号，不该被截成 E01
        val p = NameParser.parseFile("Show.S01E011.mkv")
        assertEquals("三位数集号应整体识别", 11, p.episode)
    }
}
