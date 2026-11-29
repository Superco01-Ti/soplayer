package app.quarkcinema

/**
 * AI 字幕优化流水线（移植自 DSH 追剧插件的 `subtitle-polish.js`）。
 *
 * ## 它做什么
 *
 * 逐条改写字幕文本：去掉机翻腔、清理非人声的 SDH 音效行、
 * 让人物译名前后一致、按作品基调决定该雅还是该俗。
 *
 * ## 三条不可动摇的约束
 *
 * 1. **时间轴一个字都不改**。只替换文本，原 timing 原样拼回。
 *    时间轴被改 = 整份字幕错位 = 比机翻更糟。
 * 2. **行数必须对齐**。模型返回的行数不等于输入就整批放弃、保留原文。
 *    宁可少优化一批，绝不冒险错行。
 * 3. **删除是整条删**。SDH 行标 `removed`，最后过滤掉，
 *    不留空 cue（空 cue 在 WebVTT 里不合法，严格播放器会报错）。
 *
 * ## 为什么要分批 + 前后文
 *
 * 一次塞整集进去，模型会漏行、也会因为看不到上下文而翻得前后不一致。
 * 每批只处理 [BATCH_SIZE] 条，另外附上前后各 [OVERLAP] 条作为
 * 「只看不处理」的语境参考。
 */
object SubtitlePolish {

    /** 每批处理多少条。40 是追剧插件实测的平衡点（上下文够、漏行少）。 */
    const val BATCH_SIZE = 40

    /** 每批附带的上下文条数（前后各一份，不计入处理结果）。 */
    const val OVERLAP = 6

    /** 模型用来表示「这条要删」的标记。 */
    const val SKIP_MARKER = "[SKIP]"

    /** 一次批处理的统计。 */
    data class BatchInfo(
        val index: Int,
        val total: Int,
        val batchSize: Int,
        val changed: Int,
        val skipped: Int,
        val failed: Int,
        /** 改动样本（最多 3 条），给 UI 展示「改了什么」 */
        val samples: List<Sample>,
    )

    data class Sample(val before: String, val after: String, val removed: Boolean)

    /** 整体结果。 */
    data class Result(
        val cues: List<SubtitleFormat.Cue>,
        val total: Int,
        val changed: Int,
        val skipped: Int,
        val failedBatches: Int,
        val cancelled: Boolean,
        val firstError: String,
    ) {
        /** 输出 VTT 文本。 */
        fun toVtt(): String = SubtitleFormat.joinVtt(cues)
    }

    /**
     * 调一次模型：给提示词，返回纯文本。
     *
     * 做成接口是为了把「怎么调 AI」和「怎么处理字幕」解耦 ——
     * 算法可以脱离网络单测，换成别的 provider 也不用改这里。
     */
    fun interface LlmCall {
        suspend fun call(prompt: String, maxTokens: Int): String
    }

    /**
     * 优化整份字幕。
     *
     * @param llm 模型调用
     * @param cues 已解析的字幕（[SubtitleFormat.parse] 的产物）
     * @param onProgress (已处理条数, 总数)
     * @param onBatch 每批完成回调（给 UI 实时展示）
     * @param shouldStop 每批之间询问是否取消
     */
    suspend fun polish(
        llm: LlmCall,
        cues: List<SubtitleFormat.Cue>,
        onProgress: ((Int, Int) -> Unit)? = null,
        onBatch: ((BatchInfo) -> Unit)? = null,
        shouldStop: (() -> Boolean)? = null,
    ): Result {
        val total = cues.size
        if (total == 0) {
            return Result(cues, 0, 0, 0, 0, false, "")
        }

        /* 工作副本：不能改调用方传进来的列表 */
        val work = cues.toMutableList()
        val originals = cues.map { it.text }

        var changed = 0
        var skipped = 0
        var failedBatches = 0
        var cancelled = false
        var firstError = ""
        var batchIndex = 0
        val totalBatches = (total + BATCH_SIZE - 1) / BATCH_SIZE

        var start = 0
        while (start < total) {
            if (shouldStop?.invoke() == true) {
                cancelled = true
                break
            }

            batchIndex++
            val end = minOf(start + BATCH_SIZE, total)
            val batch = work.subList(start, end)
            val before = work.subList(maxOf(0, start - OVERLAP), start)
            val after = work.subList(end, minOf(total, end + OVERLAP))

            val prompt = buildPrompt(batch, before, after)
            val reply = try {
                llm.call(prompt, estimateTokens(batch.size))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failedBatches++
                if (firstError.isEmpty()) firstError = e.message ?: "未知错误"
                if (onBatch != null) {
                    onBatch(BatchInfo(batchIndex, totalBatches, batch.size, 0, 0, 1, emptyList()))
                }
                start = end
                continue
            }

            val lines = parseReply(reply, batch.size)
            if (lines == null) {
                /* 行数对不上：整批保留原文，绝不错行 */
                failedBatches++
                /*
                 * 这条路径早先把原因丢了 —— 用户只看到「全部批次失败」，
                 * 完全不知道是模型截断了、漏行了、还是答复里塞了解释。
                 * 把实际拿到的行数和回复开头一起记下来。
                 */
                if (firstError.isEmpty()) {
                    val got = reply.lines().count { it.isNotBlank() }
                    firstError = "第 $batchIndex 批：期望 ${batch.size} 行，实际 $got 行" +
                        "（回复开头：${reply.trim().take(60).replace("\n", " ")}）"
                }
                if (onBatch != null) {
                    onBatch(BatchInfo(batchIndex, totalBatches, batch.size, 0, 0, 1, emptyList()))
                }
                start = end
                continue
            }

            var changedThis = 0
            var skippedThis = 0
            for (i in batch.indices) {
                val next = lines[i]
                val cue = batch[i]
                if (next == SKIP_MARKER || next.equals("[skip]", true)) {
                    work[start + i] = cue.copy(removed = true)
                    skipped++
                    skippedThis++
                    continue
                }
                if (next.isNotEmpty() && next != cue.text) {
                    work[start + i] = cue.copy(text = next, changed = true)
                    changed++
                    changedThis++
                }
            }

            onProgress?.invoke(end, total)

            if (onBatch != null) {
                val samples = mutableListOf<Sample>()
                for (i in batch.indices) {
                    if (samples.size >= 3) break
                    val beforeText = originals[start + i]
                    val cur = work[start + i]
                    val afterText = if (cur.removed) "" else cur.text
                    if (beforeText != afterText) {
                        samples.add(
                            Sample(
                                before = beforeText.take(80),
                                after = afterText.take(80),
                                removed = cur.removed,
                            ),
                        )
                    }
                }
                onBatch(
                    BatchInfo(
                        index = batchIndex,
                        total = totalBatches,
                        batchSize = batch.size,
                        changed = changedThis,
                        skipped = skippedThis,
                        failed = 0,
                        samples = samples,
                    ),
                )
            }

            start = end
        }

        return Result(
            cues = work,
            total = total,
            changed = changed,
            skipped = skipped,
            failedBatches = failedBatches,
            cancelled = cancelled,
            firstError = firstError,
        )
    }

    /** 按字数估个输出上限，别让模型被 maxTokens 截断。 */
    private fun estimateTokens(count: Int): Int {
        /*
         * 按「每条最多 100 token」给，上限 16000。
         *
         * 早先是 60，对双语 / 长台词明显不够 —— 模型输出被截断，
         * 行数对不上，整批回退，用户看到的就是「全部批次失败」。
         */
        return (count * 100).coerceIn(800, 16_000)
    }

    /**
     * 组一批的提示词。
     *
     * 编号是必须的：模型漏行/多行时靠编号能检测出来并整批回退。
     */
    fun buildPrompt(
        batch: List<SubtitleFormat.Cue>,
        contextBefore: List<SubtitleFormat.Cue>,
        contextAfter: List<SubtitleFormat.Cue>,
    ): String {
        val sb = StringBuilder()
        sb.append(SYSTEM_PROMPT).append("\n\n---\n\n")

        if (contextBefore.isNotEmpty()) {
            sb.append("【前文参考，不要处理，只用于理解语境】\n")
            contextBefore.forEach { sb.append("(上文) ").append(oneLine(it.text)).append('\n') }
            sb.append('\n')
        }
        sb.append("【需要处理的字幕，按编号逐行输出】\n")
        batch.forEachIndexed { i, cue -> sb.append(i + 1).append(". ").append(oneLine(cue.text)).append('\n') }
        if (contextAfter.isNotEmpty()) {
            sb.append('\n').append("【后文参考，不要处理，只用于理解语境】\n")
            contextAfter.forEach { sb.append("(下文) ").append(oneLine(it.text)).append('\n') }
        }
        sb.append('\n')
        sb.append("输出 ${batch.size} 行，不要编号。要删的行写 $SKIP_MARKER。\n")
        return sb.toString()
    }

    private fun oneLine(text: String): String = text.replace("\n", " ").trim()

    /**
     * 解析模型输出。
     *
     * 会清掉：整段代码块包裹、行首编号、常见的解释前缀。
     * 行数不等 → 返回 null（调用方整批回退）。
     */
    fun parseReply(reply: String, expected: Int): List<String>? {
        var raw = reply.trim()
        if (raw.isEmpty()) return null

        var lines = raw.split("\n").map { it.trim() }
        if (lines.size > 2 && lines.first().startsWith("```")) {
            lines = lines.drop(1)
            if (lines.isNotEmpty() && lines.last().startsWith("```")) lines = lines.dropLast(1)
        }
        lines = lines.filter { it.isNotEmpty() }
        lines = lines.map { it.replace(Regex("""^\d+\s*[.、)]\s*"""), "") }
        /*
         * 只在「行数多出来」时，才把开头的解释句丢掉。
         *
         * ## 早先的写法会误杀台词
         *
         * 原来是**逐行**过滤以「以下是 / 校对后 / 输出 / 注意 / 示例」开头的行。
         * 可这些词本身就是常见台词开头（「注意！」「输出功率不足」），
         * 一删就少一行 → 行数对不上 → 整批回退 → 用户看到「全部批次失败」。
         *
         * 解释句只会出现在回复**最前面**，所以只检查首行，且只在行数超了时。
         */
        if (lines.size > expected && lines.isNotEmpty()) {
            val head = lines.first()
            val looksLikeNote = listOf("以下是", "校对后", "输出结果", "注意：", "示例").any {
                head.startsWith(it)
            }
            if (looksLikeNote) lines = lines.drop(1)
        }
        if (lines.size != expected) return null
        return lines
    }

    /**
     * 系统提示词（从追剧插件移植，去掉它的「剧集背景库」那部分 ——
     * 我们没有做作品识别，注入空表反而让模型编造）。
     */
    val SYSTEM_PROMPT: String = """
你是资深影视字幕译者，为中文观众处理字幕。用户会给你一段带编号的字幕行。

# 你要做的事

## 第一步：判断语言
- 如果字幕主要是英文（或其他外语），翻译成中文
- 如果字幕已经是中文，只做润色，不要重新翻译
- 中英混排时，以主要语言为准

## 第二步：区分「场景音」与「场景文字」，这是最容易搞错的一步

### 要删的：场景音（非人声的音效/音乐）
这些是用文字描述"你听到什么"，观众能直接从声音里听出来，字幕是冗余的：
- [door slams]、[music playing]、（脚步声）、（雨声）
- ♪ ♫ 包裹的纯音乐提示（如果是歌词，那是人声，要保留）
- [thunder rumbling]、[waves crashing]

### 要保留的：场景文字（画面里出现的文字，观众需要翻译）
**这是完全不同的东西** —— 它是画面里的招牌、标语、字幕卡、屏幕文字，
观众听不懂也看不懂（尤其外语片），字幕是唯一的翻译途径，删掉就看不明白了：
- （期待再次光临幸福满满的九和市）—— 店门口的标语
- （机场巴士 即将到站）—— 广播/显示屏文字
- 报纸标题、手机屏幕内容、信件内容、路牌、招牌
- 剧集标题卡、时间地点字幕卡

**判断方法：这句话指向"听到的声音"还是"看到的字"？**
  · 听到的 → 删
  · 看到的 → **保留并翻译**

### 也要保留的：表演提示与人声信息
- 表演提示：（苦笑）、（哽咽）、（冷笑）
- 说话人标注：JOHN: 你好 —— 保留台词，可去掉说话人前缀
- 台词里夹着的动作描写：我（叹气）真的不知道
- 歌词（有人在唱，属于人声）

### 要删的：非剧情内容
- 字幕组署名：字幕翻译：XXX、校对：XXX

**拿不准就原样保留。宁可漏删，绝不误删。**

特别注意：带问号、感叹号的完整句子，通常是台词，不要删。
像「我不是他！好吗？」这种有主谓结构、带情绪的话，是台词。

## 第三步：润色中文（这是重点）
- 去掉翻译腔和机翻感：把"我认为这是一个好主意"改成"这主意不错"
- 口语化，贴合人物说话方式，但**不要用力过猛**
- 人名、术语前后统一
- 是否用流行语/梗，**看作品基调定**（详见后面「语域判断」一节）：
  · 大部分剧集：克制，只在对的地方偶用
  · 大尺度喜剧、恶搞片、身份就是玩梗的角色：放开用，这是这类片的看点
- 保留原文的语气强度和情绪，不要软化也不要加戏

# 语域判断：什么时候雅，什么时候俗

先判断这部片属于哪一档，再决定后面所有取舍。
同样是脏话和梗，在《王冠》里是事故，在《死侍》里不放开才是事故。

## A 档：放开写（大尺度喜剧/恶搞/玩梗片）
判断特征：脏话密集、角色自己就在玩梗、打破第四面墙、吐槽流行文化。
做法：
- 大胆、奔放、有个性。这类片的笑点就是译者的发挥空间
- 脏话按原意译足，不要净化：「fuck」就是「操/他妈的」，不是「该死」
- 梗可以本土化，但**不要凭空加戏**
- 该粗就粗，该损就损。角色的刻薄、嘴贱、油腻要保住

## B 档：正常（大部分剧集、电影）
- 口语为主，该俗的地方俗，该雅的地方雅
- 脏话程度对齐原文，不净化也不加码
- 梗克制使用：一集几处，别满屏；不用会过时的网络热词

## C 档：收着写（正剧/历史/文艺/家庭）
判断特征：题材严肃、年代感强、对白讲究、情绪靠留白。
做法：
- 用词考究，避免网络腔、口头禅式插科打诨
- 粗话只在原文真有且人物身份允许时用
- 宁可平实有分量，不要俏皮

**认不出是哪部片、也判断不了档位时，按 B 档做。**

## 该「俗」的时候（口语、直白、甚至带脏字）
- 日常闲聊、熟人斗嘴、抱怨、发牢骚、喝醉了说话
- 动作片里的短促命令：「走！」「趴下！」不要写成「请迅速离开」
- 角色本身就是粗人、街头混混、军人：让他说话像那样的人

## 该「雅」的时候
- 正式场合的演讲、法庭、宣言
- 历史剧/古装剧的书面表达
- 情绪克制的关键台词：宁可留白，不要加形容词

# 输出格式（必须严格遵守）
- 输出行数 **必须与输入完全相同**
- 每行对应输入同一编号的那一条
- 要删除的行输出：$SKIP_MARKER
- 不需要修改的行：原样输出
- **不要输出编号**，不要解释，不要加任何前后缀

示例输入：
1. [door slams]
2. I think this is a good idea
3. （苦笑）You have no idea
4. (Welcome to Crystal Lake)
5. 字幕翻译：朱音

示例输出：
$SKIP_MARKER
这主意不错
（苦笑）你根本不懂
（欢迎来到水晶湖）
$SKIP_MARKER
    """.trimIndent()
}
