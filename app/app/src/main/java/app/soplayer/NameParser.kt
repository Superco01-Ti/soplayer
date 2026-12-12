package app.soplayer

/**
 * 从文件名 / 目录名里解析出片名、年份、季集号。
 *
 * ## 为什么单独成一个文件、且零 Android 依赖
 *
 * 这是整个刮削流程里**唯一纯字符串处理**的一环，也是最容易出错的一环：
 * 正则差一个字符，就可能导致某类资源永远匹配不上。
 *
 * 所以它必须能脱离手机、脱离网络单测。零 Android 依赖（不引
 * `android.util.Log`）不是洁癖，是为了两件事：
 *
 *   · JVM 单测秒级跑完，改一行规则立刻验证
 *   · PC 端将来直接复用同一份代码
 *
 * ## 核心规则：季集标记之前才是片名
 *
 * 这是跨语言通用的强规则，优先级高于任何标签剥离：
 *
 * ```
 * VisionQuest.2026.S01E01.No.Strings.2160p...mkv
 * └──────────────┘ └────┘ └─────────────────┘
 *       片名        季集标   单集标题 + 画质标签
 * ```
 *
 * `S01E01` 之后的 `No Strings` 是**这一集**的标题，不是剧名。
 * 先剥画质标签而不先定位季集标记，会把 `No Strings` 混进片名里，
 * 搜出一堆无关结果。
 *
 * 中文同理：`伟大的长征 第01集.mkv` → `第01集` 之前是片名。
 *
 * ## 中英混排要拆候选
 *
 * `复活男 Reawakened Man` 这种结构，整串丢给 TMDB 搜不到 ——
 * 它的搜索不认「中文空格英文」的拼接。所以要拆成候选逐个试。
 */
object NameParser {

    /**
     * 解析结果。
     *
     * @param candidates 候选片名，**按优先级从高到低**。调用方顺序尝试
     * @param year       年份，没有则 null
     * @param season     季号
     * @param episode    集号
     * @param hasEpisodeMark 是否找到了明确的季集标记。false 说明这个
     *        名字里没有任何「这是第几集」的信息，解析出的 episode 为 null
     * @param bareNumber 整个名字就是纯数字时的值（如 `01`）。
     *        它**可能是**集号，也可能是分辨率（`1920`），
     *        必须由调用方结合同目录的数字序列来判断，不能直接当集号用
     */
    data class Parsed(
        val candidates: List<String>,
        val year: Int? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val hasEpisodeMark: Boolean = false,
        val bareNumber: Int? = null,
        /**
         * 这个文件名属于哪种形态。
         *
         * ## 为什么需要它（分层改造）
         *
         * 早先 `Parsed` 只有 `candidates` 一个列表，所有信息挤在一起。
         * 后果是「调用方得自己猜这个文件名是什么类型」：
         *
         * ```
         * 17 4k.mkv   → 是电影《17》？还是某剧第 17 集？
         * 01.mkv      → 是集号？还是分辨率？
         * ```
         *
         * 靠 `bareNumber != null` 反推，但那个字段本身也说不清。
         *
         * 加上这个字段后，形态判断在解析层就定下来，
         * 调用方按形态分支，不用再猜。
         *
         * ## 参考
         *
         * 思路借鉴 GuessIt（Sonarr/Radarr 用的解析库）的「属性分层」：
         * 它把 `title / year / season / episode / screen_size / source`
         * 分开返回，互不干扰。我们做不到那么细，但至少要分清形态。
         */
        val shape: Shape = Shape.Unknown,
        /**
         * 综艺的「分段」标记 —— 同一期里的不同片段。
         *
         * ## 为什么需要它（真机：披荆斩棘 62 个文件）
         *
         * 综艺一期的名字长这样：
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
         * 它们**全是第 1 期**（`episode=1`），但内容完全不同 ——
         * 上是上半集、下是下半集、纯享版是只留舞台、花絮是幕后。
         *
         * 不区分的话，第 1 集会有 8 个「版本」，用户点播放根本不知道
         * 会播哪个。所以要把这个片段标记单独拎出来：
         *
         * · 有 partHint → 同一集的**不同片段**，标题要带上它
         * · 无 partHint → 真正的多版本（不同画质/编码）
         *
         * 值形如「上」「中」「下」「纯享版」「花絮」「彩蛋」「抢先看」。
         */
        val partHint: String? = null,
    ) {
        /** 最优先的候选名。 */
        val primary: String? get() = candidates.firstOrNull()

        /** 什么都没解析出来 —— 这种就交给用户改名。 */
        val isEmpty: Boolean get() = candidates.isEmpty()

        /**
         * 名字的形态。
         *
         * | 形态 | 例子 | 调用方该怎么做 |
         * |---|---|---|
         * | [Titled] | `谷雨` / `Some.Show.S01E01.mkv` | 直接拿候选去搜 |
         * | [BareNumber] | `01` / `2012` | 看同目录有没有序列，再定是集号还是片名 |
         * | [OnlyTags] | `1080p.WEB-DL.mkv` | 搜不了，跳过 |
         */
        enum class Shape {
            /** 有可用的片名候选。 */
            Titled,

            /** 整名就是一个数字。歧义最大，要上下文。 */
            BareNumber,

            /** 剥完只剩标签，没有片名。 */
            OnlyTags,

            /** 空名字或解析不出任何东西。 */
            Unknown,
        }
    }

    // ================================================================ 入口

    /**
     * 解析目录名。
     *
     * 目录名的特点是**通常没有集号**（一个目录对应整部剧），但可能有季号：
     * `VisionQuest.2026.S01.2160p...` 里的 `S01` 是季标记，不是片名的一部分。
     */
    fun parseDir(name: String): Parsed = parse(name, allowBareSeason = true)

    /**
     * 解析文件名。
     *
     * 文件名的特点是有集号，且季集标记之后往往跟着**单集标题**要丢弃。
     */
    /**
     * 解析一个文件名。
     *
     * ## 分段标记在这里统一补（而不是散在 parse 的每个 return）
     *
     * `parse()` 内部有 4 个返回分支（正常、纯数字、只有标签…）。
     * 早先只在最后一个分支算 `partHint`，结果「第1期上.2160p」这种
     * 走到别的分支的文件拿不到分段 —— 界面上又变回一堆重复的 E1。
     *
     * 包一层统一补：只要认出了季集标记，就一定有分段判定。
     */
    fun parseFile(name: String): Parsed {
        val r = parse(name, allowBareSeason = true)
        if (!r.hasEpisodeMark || r.partHint != null) return r
        val hint = parsePartHint(name) ?: return r
        return r.copy(partHint = hint)
    }

    // ================================================================ 主流程

    private fun parse(rawName: String, allowBareSeason: Boolean): Parsed {
        // ① 去扩展名。只认「点 + 2~5 位字母数字」的尾巴，避免把
        //    `H.264` 之类误当扩展名砍掉。
        var s = rawName.trim().removeSuffixExtension()

        // ② 纯数字整名：`01` / `1920`。可能是集号也可能是分辨率，
        //    交调用方判断，这里只记录。
        val bare = s.toIntOrNull()
        if (bare != null) {
            return Parsed(
                candidates = emptyList(),
                bareNumber = bare,
                shape = Parsed.Shape.BareNumber,
            )
        }

        // ③ 先找季集标记 —— **必须在剥标签之前**，因为标记之后的内容
        //    （单集标题 + 全部画质标签）都要整段丢弃。
        val mark = findEpisodeMark(s)
        var season = mark?.season
        var episode = mark?.episode
        var hasMark = mark != null

        if (mark != null) {
            s = s.substring(0, mark.start)
        }

        /*
         * ③.5 书名号优先。
         *
         * ## 真实场景（云收藏里全是这种）
         *
         * 从影视网站下载/录制的文件，片名包在《》里，后面跟着一大段
         * 推广词，末尾还有网站名：
         *
         * ```
         * 《人生切割术 第二季》第05集-4K电视剧在线观看-即看影视.mp4
         * 《偷窥者2021》恐怖片HD中字免费版高清 - 天天影视.mp4
         * 《喜剧之王·单口季》全集完整版高清在线观看播放下载 - BT电影天堂.mp4
         * ```
         *
         * ## 为什么用书名号而不是维护推广词黑名单
         *
         * 推广词是无穷的（每个盗版网站一套话术），黑名单永远补不完。
         * 而书名号是**作者自己标的边界**，比任何猜测都准。
         *
         * 只要出现《》，就取里面当片名，外面整段丢弃 ——
         * 集号在第 ③ 步已经取到了，不会丢。
         *
         * ## 顺序为什么在 ③ 之后
         *
         * `《人生切割术 第二季》第05集-...` 的「第05集」在书名号**外面**。
         * 若先取书名号再找集号，集号就丢了。
         * 先找集号并截断，剩下的正好是 `《人生切割术 第二季》`。
         */
        Regex("""《([^》]{1,60})》""").find(s)?.let {
            s = it.groupValues[1]
        }

        // ④ 剥干扰前缀、重名后缀、年份
        s = stripNoisePrefix(s)
        s = stripDuplicateSuffix(s)
        val (noYear, year) = extractYear(s)
        s = noYear

        /*
         * ⑤ 剥画质 / 编码 / 音频 / 字幕等标签。
         *
         * 注意这一步在「点号转空格」之前 —— 标签里有点号（`H.264`、
         * `AAC2.0`），先转空格就再也匹配不上了。
         */
        s = stripQualityTags(s)

        // ⑥ 剥发布组后缀（`-HamiltonShare`）。
        /*
         * ## 为什么必须在剥标签之后
         *
         * 真实文件名用**点号**分隔，发布组前面没有空格：
         *
         * ```
         * ...H.264.AAC2.0-HamiltonShare
         *                 ↑ 前面是 '0'，不是空白
         * ```
         *
         * 直接在原串上找 `\s+-` 永远不匹配。
         *
         * 但剥完标签后，`AAC2.0` 变成空格，`-HamiltonShare` 前面
         * 就有空白了 —— 这时才匹配得上。
         *
         * ## 顺序依赖一个前提
         *
         * [stripQualityTags] 末尾压缩分隔符时**不能碰连字符**，
         * 否则 ` -` 会被压成 ` `，连字符一样消失。那里已经注明。
         *
         * ## 为什么用 `\s+-` 而不是裸 `-`
         *
         * `Spider-Man` 的连字符前面没有空白，不能被当分隔符，
         * 否则片名会被剥成 `Spider`。
         */
        s = s.replace(Regex("""\s+-\s*[A-Za-z0-9@]{2,20}$"""), " ")

        // ⑦ 目录名里剩下的裸季标记（`S01` / `Season 1` / 第一季）。
        //    放在标签剥离之后做，因为 `S01` 前面可能压着一堆标签。
        if (allowBareSeason) {
            val bareSeason = findBareSeason(s)
            if (bareSeason != null) {
                if (season == null) season = bareSeason.value
                s = s.substring(0, bareSeason.start)
            }
        }

        // ⑧ 清掉剥离后留下的空括号，再统一分隔符
        /*
         * ## 为什么需要这一步
         *
         * `复活男 Reawakened Man (2026)(4)` 的处理顺序是：
         *
         * ```
         * 剥重名后缀 (4)     → ... (2026)
         * 提取年份 2026      → ... ()      ← 括号留下了
         * ```
         *
         * 不清理的话候选名变成 `复活男 Reawakened Man ()`，
         * 拿这个去搜 TMDB 也会歪。
         */
        s = s.replace(Regex("""[（(]\s*[)）]"""), " ")

        s = s.replace('.', ' ')
            .replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('-', '·', '—', '|')
            .trim()

        if (s.isEmpty()) {
            return Parsed(
                candidates = emptyList(),
                year = year,
                season = season,
                episode = episode,
                hasEpisodeMark = hasMark,
                bareNumber = null,
                /*
                 * 剥完什么都不剩。
                 *
                 * 两种可能：原串就是空/纯标签（`1080p.WEB-DL.mkv`），
                 * 或者剥得太狠把片名也剥掉了。
                 *
                 * 前者是 OnlyTags（明确没片名），后者是 Unknown
                 * （可能是我们的规则有问题）。
                 */
                shape = if (rawName.isBlank()) {
                    Parsed.Shape.Unknown
                } else {
                    Parsed.Shape.OnlyTags
                },
            )
        }

        val cands = splitCandidates(s)

        /*
         * ⑨ 剥完之后再判一次纯数字。
         *
         * ## 为什么需要这一步（真机回归）
         *
         * 第 ② 步只在**原始名**是纯数字时生效。但真实文件名常带重名后缀：
         *
         * ```
         * 32(2).mkv   → 剥掉 (2) 后剩 `32`
         * 09(3).mkv   → 剥掉 (3) 后剩 `09`
         * ```
         *
         * 这些在 ② 步不是纯数字（`32(2)`），走到这里才变成 `32` ——
         * 于是被判成 Titled，拿 `32` 去搜 TMDB，搜出《32》这部电影，
         * 媒体库里冒出 `(09)`、`02`、`04` 这些莫名其妙的「电影」，
         * 还带「6 版」角标（6 个不同编号归到同一部）。
         *
         * 而它们其实是**某部剧的分集文件**（`伟大的长征/4K SDR/01.mkv`
         * 那种结构被复制成了多份）。
         *
         * 复检后归成 BareNumber，交给调用方的 `episodeNumbersAmong`
         * 用序列判断来定夺。
         */
        val reBare = s.toIntOrNull()
        if (reBare != null) {
            return Parsed(
                candidates = emptyList(),
                year = year,
                season = season,
                episode = episode,
                hasEpisodeMark = hasMark,
                bareNumber = reBare,
                shape = Parsed.Shape.BareNumber,
            )
        }

        return Parsed(
            candidates = cands,
            year = year,
            season = season,
            episode = episode,
            hasEpisodeMark = hasMark,
            shape = if (cands.isEmpty()) Parsed.Shape.OnlyTags else Parsed.Shape.Titled,
        )
    }

    /**
     * 认综艺的「分段」标记。
     *
     * ## 为什么需要（真机：披荆斩棘）
     *
     * 一期的名字：
     * ```
     * 2025.08.08-第1期上.mp4           → 上
     * 2025.08.08-纯享版第1期.mp4        → 纯享版
     * 2025.08.11-独家超长花絮第1期.mp4   → 花絮
     * ```
     * 全是 `episode=1`，但内容不同。不区分的话第 1 集会显示
     * 8 个「版本」，用户点播放不知道播哪个。
     *
     * ## 判据
     *
     * 只认**明确的分段词**，不做模糊匹配 —— 认错比不认更糟
     * （会把正片标成花絮）。按优先级返回第一个命中的。
     *
     * 顺序有讲究：先长词后短词（「纯享版」要先于「纯享」，
     * 「超前营业」要先于「超前」）。
     */
    internal fun parsePartHint(rawName: String): String? {
        val s = rawName.substringBeforeLast('.', rawName)

        /*
         * 上/中/下 单独判：它们常写成「第1期上」「第1期（下）」
         * 「第1期中」，需要看「期/集」后面紧跟的那个字。
         */
        Regex("""第\s*\d{1,4}\s*[集话話期]\s*[（(]?\s*([上中下])\s*[)）]?""")
            .find(s)?.let { return it.groupValues[1] }

        /*
         * 其他分段词：出现在任意位置都算。
         * 长词在前，避免「纯享版」被「纯享」截断。
         */
        val parts = listOf(
            "纯享版", "舞台纯享", "超前营业", "抢先看", "会员彩蛋",
            "独家超长花絮", "超长花絮", "花絮", "彩蛋", "幕后",
            "加更", "plus版", "PLUS版", "精华版", "未播",
        )
        for (p in parts) {
            if (s.contains(p, ignoreCase = true)) return p
        }
        return null
    }

    // ================================================================ 季集标记

    private data class Mark(
        val start: Int,
        val season: Int?,
        val episode: Int?,
    )

    private data class BareSeason(val start: Int, val value: Int)

    /**
     * 找季集标记，返回它的**起始位置**和解析出的季集号。
     *
     * 按「信息量从多到少」的顺序尝试，第一个命中的就用：
     *
     * | 写法 | 例子 |
     * |---|---|
     * | S01E02 | `VisionQuest.S01E01` |
     * | 1x02 | `Show.1x02` |
     * | 第01集 | `伟大的长征 第01集` |
     * | EP02 / E02 | `Show.EP02` |
     * | S01（只有季） | `Show.S01.2160p` |
     */
    private fun findEpisodeMark(s: String): Mark? {
        /*
         * S01E02 / s1e2
         *
         * ## 尾部不能用 \b（真机 bug：火旺一集都识别不出）
         *
         * `\b` 的词边界里，`_` 算 **word character**（[A-Za-z0-9_]）。
         * 所以 `S01E01_4K.mp4` 里 `E01` 后面紧贴 `_`，`1` 与 `_` 之间
         * 没有边界 → `\bS(\d+)E(\d+)\b` 整个不匹配。
         *
         * 实测（2026-12-12，真机火旺目录）：
         *   S01E01.mp4          ✅ 匹配
         *   S01E01_4K.mp4       ❌ 不匹配   ← 三个文件全挂
         *   Show.S01E01.1080p   ✅ 匹配
         *
         * 目录里 3 个文件全带 `_4K` 后缀，于是 `解析出 0 集`，
         * 详情页选集空白、卡片显示 18 集却一集都播不了。
         *
         * 改成「后面不是数字」——数字才是真正要防的
         * （S01E011 不该被切成 E01），下划线/字母/点/横杠都该放行。
         */
        Regex("""(?i)\bS(\d{1,2})\s*E(\d{1,3})(?!\d)""").find(s)?.let {
            return Mark(it.range.first, it.groupValues[1].toInt(), it.groupValues[2].toInt())
        }

        // 1x02
        Regex("""\b(\d{1,2})x(\d{1,3})(?!\d)""").find(s)?.let {
            return Mark(it.range.first, it.groupValues[1].toInt(), it.groupValues[2].toInt())
        }

        /*
         * 第01集 / 第1话
         *
         * 不能用 `\b` —— 中文是 word character，`第` 前面紧贴汉字时
         * 边界不存在，`\b第` 永远不匹配。
         */
        Regex("""第\s*(\d{1,4})\s*[集话話期]""").find(s)?.let {
            return Mark(it.range.first, null, it.groupValues[1].toInt())
        }

        // EP02 / E02
        // 同上：尾部 \b 遇到下划线不成立（`E02_4K`），改成「后面不是数字」
        Regex("""(?i)\bEP?\s*(\d{1,3})(?!\d)""").find(s)?.let {
            return Mark(it.range.first, null, it.groupValues[1].toInt())
        }

        // S01 单独出现（季标记，无集号）
        // 同上：`S01_4K` 这种带下划线后缀的也要认出来
        Regex("""(?i)\bS(\d{1,2})(?!\d)""").find(s)?.let {
            return Mark(it.range.first, it.groupValues[1].toInt(), null)
        }

        return null
    }

    /**
     * 找落单的季标记（`Season 1` / `第一季`）。
     *
     * 和 [findEpisodeMark] 分开是因为这些写法**可能出现在片名里**
     * （比如剧名叫「第一季的雨」），所以只在标签剥离之后、
     * 且作为兜底手段使用。
     */
    private fun findBareSeason(s: String): BareSeason? {
        Regex("""(?i)\bSeason\s*(\d{1,2})\b""").find(s)?.let {
            return BareSeason(it.range.first, it.groupValues[1].toInt())
        }
        Regex("""第\s*([0-9一二三四五六七八九十]{1,3})\s*季""").find(s)?.let {
            val n = chineseNumber(it.groupValues[1])
            if (n != null) return BareSeason(it.range.first, n)
        }
        return null
    }

    private fun chineseNumber(s: String): Int? {
        s.toIntOrNull()?.let { return it }
        val digit = mapOf(
            '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
            '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10,
        )
        if (s.length == 1) return digit[s[0]]
        // 十一 / 十二 ... 十九
        if (s.length == 2 && s[0] == '十') return digit[s[1]]?.plus(10)
        // 二十 / 三十
        if (s.length == 2 && s[1] == '十') return digit[s[0]]?.times(10)
        if (s.length == 3 && s[1] == '十') {
            val a = digit[s[0]] ?: return null
            val b = digit[s[2]] ?: return null
            return a * 10 + b
        }
        return null
    }

    // ================================================================ 清洗

    /**
     * 剥干扰前缀。
     *
     * 网盘转存/搬运的资源常带这些：
     *   · `【高清】` `【完结】` 这类中文方头括号
     *   · `[www.xxx.com]` 这类推广站点
     *   · `夸克网盘` `我的资源` 这类平台标记
     *
     * **但 `[tmdbid=xxx]` 要保留** —— 那是用户主动指定的 ID，
     * 精确度 100%，剥掉等于扔掉最好的信息。
     */
    private fun stripNoisePrefix(s: String): String {
        var r = s

        // 【...】中文方头括号，全部是噪音
        r = r.replace(Regex("""^\s*【[^】]*】\s*"""), "")
        r = r.replace(Regex("""\s*【[^】]*】\s*"""), " ")

        // [xxx.com] / [www.xxx] 站点推广。
        // 排除 [tmdbid=...] / [imdbid-...]，那是有效标识。
        r = r.replace(Regex("""\s*\[(?!tmdbid|imdbid|tmdb|imdb)[^\]]*\.(?:com|cn|net|org|cc|tv|me)[^\]]*]\s*""", RegexOption.IGNORE_CASE), " ")

        // 平台标记
        r = r.replace(
            Regex("""(?i)^\s*(夸克网盘|夸克云盘|我的资源|来自[：:]分享|来自[：:])\s*"""),
            "",
        )

        return r.trim()
    }

    /**
     * 剥网盘转存重名后缀 `(1)` `(2)`…`(99)`。
     *
     * `复活男 Reawakened Man (2026)(4)` 最后那个 `(4)` 是重复转存时
     * 夸克自动加的，不剥掉搜索必然失败。
     *
     * 只剥**末尾连续的**小数字括号，避免误伤 `(2026)` 这种年份括号 ——
     * 年份是四位，这里限制 1~2 位。
     */
    private fun stripDuplicateSuffix(s: String): String {
        var r = s
        // 可能叠多个
        while (true) {
            val next = r.replace(Regex("""\s*\(\d{1,2}\)\s*$"""), "")
            if (next == r) break
            r = next
        }
        return r.trim()
    }

    /**
     * 提取年份并切除。
     *
     * 只认 `19xx` / `20xx`，且要求**不在数字串中间**（`1920x1080`
     * 里的 `1920` 不是年份 —— 后面紧跟 `x` 就不是）。
     *
     * 用 `groups[1].range` 直接定位取位置，不用 `indexOf` 反算 ——
     * 后者在有重复数字时会算错（`2001.S01E01.2001` 两个候选）。
     */
    private fun extractYear(s: String): Pair<String, Int?> {
        /*
         * ## 为什么允许「中文紧邻」
         *
         * 影视网站的文件名常把年份直接贴在片名后面，中间没有分隔符：
         *
         * ```
         * 《偷窥者2021》恐怖片HD中字...     ← 者与2之间无空格
         * ```
         *
         * 早先的规则要求年份前必须是 `^` / 空格 / `.` / `_` / `(`，
         * 于是 `偷窥者2021` 整串被当成片名 —— 拿它去搜 TMDB 搜不到。
         *
         * 加 `(?<=[\u4e00-\u9fff])` 兜住这种写法；后面同理允许紧跟中文。
         *
         * ## 已知的误判
         *
         * `2001太空漫游` 里的 2001 既是片名也是年份，会被剥。
         * 但那种年份本身也对（片子是 1968 年的，会靠原标题名兜住），
         * 而且这种情况远少于「网站文件名」的规模。
         */
        val m = Regex(
            """(?:^|[\s._(\[（]|(?<=[\u4e00-\u9fff]))((?:19|20)\d{2})""" +
                """(?=$|[\s._)\]）]|(?=[\u4e00-\u9fff]))"""
        ).find(s) ?: return s to null

        val group = m.groups[1] ?: return s to null
        val year = group.value.toIntOrNull() ?: return s to null
        if (year !in 1900..2100) return s to null

        // 按字符位置精确切除那四位，前面那个分隔符留着给后面统一压缩
        val cleaned = s.removeRange(group.range)
        return cleaned to year
    }

    /**
     * 剥画质 / 编码 / 音频 / 字幕 / 版本标签。
     *
     * ## 为什么标签表这么长
     *
     * 这类标签是发布组拼出来的，写法极不统一。漏一个的表现不是报错，
     * 而是那个词留进片名里 —— 搜索直接搜不到，还不容易发现原因。
     *
     * 宁可多列一些。误剥的风险由「只剥完整词」这个约束控住。
     */
    private fun stripQualityTags(s: String): String {
        var r = s

        val patterns = listOf(
            // 分辨率
            """\b(?:2160|1080|720|480|360|240)p\b""",
            """\b[48]K\b""",
            """\bUHD\b""",

            // 来源
            """\bBlu-?Ray\b""",
            """\bBD(?:Rip|Remux)?\b""",
            """\bWEB-?DL\b""",
            """\bWEB-?Rip\b""",
            """\bHDTV\b""",
            """\bDVD(?:Rip|Scr)?\b""",
            """\bREMUX\b""",
            """\bHD-?Rip\b""",
            """\bBDRip\b""",

            // 编码（`H.264` 的点要单独处理）
            """[HX]\.?26[45]""",
            """\bHEVC\b""",
            """\bAVC\b""",
            """\bAV1\b""",
            """\bXviD\b""",
            """\bDivX\b""",

            // HDR / 杜比
            """\bHDR(?:10\+?)?\b""",
            """\bHLG\b""",
            """\bDo(?:lby)?\.?Vi(?:sion)?\b""",
            """\bDOVI\b""",
            """\bDV\b""",

            // 音频
            """\bDD[P+]?\s*\d(?:\.\d)?\b""",
            """\bAAC\s*\d?(?:\.\d)?\b""",
            """\bE?AC-?3\b""",
            """\bDTS(?:-?HD)?\b""",
            """\bTrueHD\b""",
            """\bAtmos\b""",
            """\bFLAC\b""",
            """\bMP3\b""",
            """\bOpus\b""",
            """\b\d\.\d\b""",       // 裸声道数如 5.1 / 2.0

            // 位深
            """\b\d{1,2}\s*-?\s*bit\b""",

            // 版本 / 发行标记
            """\bPROPER\b""",
            """\bREPACK\b""",
            """\bEXTENDED\b""",
            """\bUNRATED\b""",
            """\bREMASTERED\b""",
            """\bIMAX\b""",
            """\bCriterion\b""",
            """\bDirectors?-?Cut\b""",
            """\bComplete\b""",
            """\bREPACK\b""",
            """\bFHD\b""",
            """\bFullHD\b""",
            """\bHD\b""",
            """\bSD\b""",
            """\b\d+Audio\b""",
            """\bMulti\b""",

            // 字幕标记（拉丁字母部分）
            """\bCHS\b""",
            """\bCHT\b""",
            """\bGB\b""",
            """\bBIG5\b""",
        )

        for (p in patterns) {
            r = r.replace(Regex(p, RegexOption.IGNORE_CASE), " ")
        }

        /*
         * 中文标签单独一组，**绝对不能用 `\b`**。
         *
         * Java/Kotlin 的 `\b` 判定依据是 `\w`，而 `\w` 只包含
         * `[A-Za-z0-9_]`，**中文不算 word character** ——
         * 于是 `双语` 这种两侧都是非 word 字符的串，
         * `\b双语\b` 根本匹配不到。
         *
         * 这个坑很隐蔽：正则本身合法、不报错，只是永远不生效，
         * 表现是「某些中文标签剥不掉」，很难联想到 `\b` 上。
         */
        val cjkTags = listOf(
            """中[\u4e00-\u9fa5]{0,2}字""",
            """[简繁]体""",
            """双语""",
            """中英""",
            """内[封嵌]""",
            """外挂""",
            """字幕""",
            """国语""",
            """粤语""",
            """日语""",
            """韩语""",
            """完整版""",
            """未删减""",
            """导演剪辑""",
            """高清""",
            """超清""",
            """蓝光""",
        )

        for (p in cjkTags) {
            r = r.replace(Regex(p), " ")
        }

        /*
         * 剥离后可能留下孤立的分隔符。
         *
         * ## 这里**不能**包含连字符
         *
         * 早先是 `[\s._-]{2,}`，把 `-` 也算作可压缩分隔符。
         * 后果：`AAC2.0-HamiltonShare` 剥掉 `AAC2.0` 后变成
         * ` -HamiltonShare`，空格+连字符被压成一个空格，
         * 连字符消失 → 后面的组名正则再也匹配不到 →
         * 片名里永久留着一个 `HamiltonShare`。
         *
         * 只压缩空格和点。连字符留给上层的组名剥离处理。
         */
        r = r.replace(Regex("""[\s.]{2,}"""), " ")
            .replace(Regex("""^[\s._-]+"""), "")
            .replace(Regex("""[\s._-]+$"""), "")

        return r.trim()
    }

    /**
     * 拆中英混排的候选。
     *
     * `复活男 Reawakened Man` → `[整串, 复活男, Reawakened Man]`
     *
     * 只含一种语言时原样返回 —— 硬拆只会把 `Spider Man` 拆成两半。
     */
    private fun splitCandidates(name: String): List<String> {
        val hasCjk = name.any { isCjk(it) }
        val hasLatin = name.any { it in 'A'..'Z' || it in 'a'..'z' }

        if (!hasCjk || !hasLatin) return listOf(name)

        val words = name.split(' ').filter { it.isNotBlank() }
        val cjkPart = words.filter { w -> w.any { isCjk(it) } }.joinToString(" ")
        val latinPart = words.filter { w -> w.none { isCjk(it) } }.joinToString(" ")

        val out = LinkedHashSet<String>()
        out.add(name)
        if (cjkPart.isNotBlank()) out.add(cjkPart)
        if (latinPart.isNotBlank()) out.add(latinPart)

        return out.toList()
    }

    private fun isCjk(c: Char): Boolean = c in '\u4e00'..'\u9fff'

    /**
     * 去扩展名。
     *
     * 只认「点 + 2~5 位字母数字」的尾巴。这样 `H.264` 不会被当成
     * 扩展名（`264` 是三位数字，但它是**内部**的点，不是结尾 ——
     * 而且 `H.264` 后面通常还有内容）。
     */
    private fun String.removeSuffixExtension(): String {
        val m = Regex("""\.([A-Za-z0-9]{2,5})$""").find(this) ?: return this
        // 纯数字结尾不当扩展名（`01.mp4` 的 `mp4` 是字母，`1.264` 的 264 是数字）
        val ext = m.groupValues[1]
        if (ext.all { it.isDigit() }) return this
        return substring(0, m.range.first)
    }
}
