package app.soplayer

import kotlinx.coroutines.CancellationException

/**
 * AI 辅助刮削的编排层。
 *
 * ## 它做什么
 *
 * 把「网盘里一堆乱名字」变成「一组合并提议」：
 *
 * ```
 * 映射表（目录树）  →  提示词  →  AI  →  工具调用  →  提议
 * ```
 *
 * ## 为什么不用 function calling
 *
 * 两家协议的工具调用格式完全不同（OpenAI 的 `tools` 数组 vs
 * Anthropic 的 `tool_use` 块），而且不是所有兼容实现都支持。
 *
 * 这里用**结构化文本协议**：让 AI 按固定格式输出，
 * 我们解析文本。好处是任何模型都能用，坏处是要做容错解析。
 *
 * 格式：
 *
 * ```
 * LOOK <fid>               — 想看某个目录的内容
 * SEARCH <关键词> | tv|movie | <年份>   — 搜 TMDB
 * DETAIL <tmdbId> | <mediaType>        — 拉详情
 * GROUP <规范名> | <tmdbId> | <mediaType> | <fid1,fid2,...> | <把握度> | <理由>
 * DONE                     — 我判断完了
 * ```
 *
 * ## 为什么分批
 *
 * 一次把几百个目录名全塞进上下文，几个问题：
 *   · 超出上下文窗口
 *   · 太贵
 *   · AI 注意力分散，反而判不准
 *
 * 所以按「目录分组」分批 —— 每批只处理十几个目录，
 * 让 AI 专注比较它们。
 */
class AiScrapeOrchestrator(
    private val client: AiClient,
    private val tools: ScrapeTools,
    private val config: AiConfig,
    private val log: ((String) -> Unit)? = null,
) {

    /** 一轮编排的结果。 */
    data class Outcome(
        val proposals: List<ScrapeTools.GroupProposal>,
        /** 用掉多少轮对话。 */
        val rounds: Int,
        /** 出错的批次（不影响其他批次）。 */
        val failedBatches: Int,
        /** 是否被取消。 */
        val cancelled: Boolean = false,
        /**
         * 被 token 上限截断的批次。
         *
         * ## 为什么必须单列（真机 bug 2026-12-12）
         *
         * `finish_reason=length` 时 content 常为空或半句。
         * 它既不是网络失败，也不是「AI 判断完了」。
         * 混进 failed 或 rounds 都看不出来。
         */
        val truncatedBatches: Int = 0,
    )

    /**
     * 跑一轮完整的 AI 刮削。
     *
     * @param onProgress 每处理完一批回调一次
     */
    suspend fun run(
        onProgress: suspend (done: Int, total: Int, note: String) -> Unit = { _, _, _ -> },
    ): Outcome {
        tools.clearProposals()

        /*
         * ① 把映射表里的候选目录分批。
         *
         * 只取「有散装视频的目录」和「名字不像影视的目录」——
         * 名字本来就规范的（`谷雨`、`伟大的长征`）传统识别已经能处理，
         * 交给 AI 是浪费。
         */
        val candidates = collectCandidates()
        if (candidates.isEmpty()) {
            /*
             * 空候选要留痕，不能静默返回。
             *
             * ## 真机踩到（2026-12-12）
             *
             * 这里直接 `return Outcome(emptyList(), 0, 0)`，一行日志都不打。
             * 用户看到「AI 刮削跑完了，零提议」，日志里干干净净 ——
             * 完全分不清是「AI 看过觉得没必要动」还是「根本没东西给它看」。
             *
             * 两种情况对用户的意义完全不同：前者是正常，后者是故障。
             */
            log?.invoke("AI 候选为空：没有可交给 AI 的目录（索引 ${tools.driveIndex.count()} 个节点）")
            return Outcome(emptyList(), 0, 0)
        }

        log?.invoke("AI 候选 ${candidates.size} 个目录，分 ${candidates.size / BATCH_SIZE + 1} 批")

        val batches = candidates.chunked(BATCH_SIZE)
        var rounds = 0
        var failed = 0
        var truncated = 0

        for ((i, batch) in batches.withIndex()) {
            try {
                val out = converse(batch)
                rounds += out.rounds
                if (out.truncated) truncated++
            } catch (e: CancellationException) {
                return Outcome(tools.proposals(), rounds, failed, cancelled = true, truncatedBatches = truncated)
            } catch (e: Exception) {
                /*
                 * 打异常类型 + message，并带堆栈。
                 *
                 * 网络类异常（超时、连接重置）的 message 常为 null，
                 * 只打 message 会变成「第 N 批失败：null」——
                 * 和刮削崩溃那次一模一样的信息黑洞。
                 */
                val why = e.message?.takeIf { it.isNotBlank() }
                    ?: e::class.java.simpleName
                log?.invoke("第 ${i + 1} 批失败：$why")
                android.util.Log.w("ScrapeAI", "第 ${i + 1} 批失败", e)
                failed++
            }
            onProgress(i + 1, batches.size, "第 ${i + 1}/${batches.size} 批")
        }

        /*
         * 并入往轮未确认的历史提议。
         *
         * 用户没勾选的那次不会丢：盘上记录在本轮收尾并回来，
         * 和本轮新提议一起给用户看（成员已被本轮覆盖的自动让位）。
         * 这样「我没勾的下次还在」靠明确队列，不靠 AI 记性。
         */
        val restored = tools.mergePendingFromStore()
        if (restored > 0) {
            log?.invoke("并回往轮未确认提议 $restored 组")
        }

        log?.invoke(
            "AI 结束：提议 ${tools.proposals().size} 组，总轮次 $rounds，" +
                "失败 $failed 批，截断 $truncated 批（含历史并回 $restored 组）"
        )
        return Outcome(tools.proposals(), rounds, failed, truncatedBatches = truncated)
    }

    /**
     * 收集值得交给 AI 的目录。
     *
     * ## 筛选依据（真机数据）
     *
     * 传统识别已经能处理的，不该浪费 AI 的 token：
     *
     * | 情况 | 谁来处理 |
     * |---|---|
     * | 名字就是规范片名（`谷雨`） | 传统识别 |
     * | 名字带季集标记（`S01E01`） | 传统识别 |
     * | **混装目录**（几十个不相关的视频） | **AI** |
     * | **盗版站污染名**（`《X》在线观看-某站`） | **AI** |
     * | **疑似同一部的多个目录** | **AI** |
     */
    private fun collectCandidates(): List<DirSummary> {
        val out = ArrayList<DirSummary>()

        /*
         * 预计算每个目录的「有效单集」：
         * 本层直接视频 + 本层压缩包单集（zip/rar/7z）。
         *
         * ## 为什么候选口径要放宽（真机踩到）
         *
         * 早先只看「本层直接视频」：
         * - 某目录本层全是 zip 分集（01-02.zip … 之类集号命名），
         *   直接视频数为 0 → 整目录进不了候选，其中一个集号文件误绑成假片，
         *   AI 从头到尾没见过，自然拆不掉；
         * - 视频全在子目录里的片名目录，本层也为 0 → 同样看不见。
         *
         * 压缩包分集是真实存在的影视资源形态（大文件分卷），
         * 本层 zip 按视频单集同等对待；纯安装包 zip 靠后面
         * isStructuralDir + AI 判断过滤，不会因为口径放宽就乱推。
         */
        val archiveExt = setOf("zip", "rar", "7z")
        fun isArchive(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in archiveExt

        for (node in tools.driveIndex.all()) {
            if (node.kind != DriveIndex.NodeKind.Dir) continue
            val children = tools.driveIndex.children(node.fid)
            val media = children.filter { it.isMedia }
            val archives = children.filter {
                it.kind == DriveIndex.NodeKind.File && isArchive(it.name)
            }
            val effective = media + archives
            /*
             * 本层既无视频也无压缩单集，但子树有视频的目录也要进候选——
             * 「视频在子目录」结构正是 AI 要认的片名目录，
             * 不能因为视频不在本层就看不见。
             * 用 DriveIndex 实时口径找子树文件，避免旧索引 isMedia 快照。
             */
            val subtreeHasMedia = if (effective.isEmpty()) {
                tools.driveIndex.allMediaFiles().any { f ->
                    var cur = f.parentFid
                    var depth = 0
                    var found = false
                    while (cur.isNotBlank() && cur != "0" && depth < 8) {
                        if (cur == node.fid) { found = true; break }
                        cur = tools.driveIndex.node(cur)?.parentFid.orEmpty()
                        depth++
                    }
                    found
                }
            } else false
            if (effective.isEmpty() && !subtreeHasMedia) continue
            val sampleNames = if (effective.isNotEmpty()) {
                effective.take(MAX_NAMES_PER_DIR).map { it.name }
            } else {
                // 子树样本：深处视频文件名里通常带片名（如 第1季/01.mkv 的父路径）
                tools.driveIndex.allMediaFiles()
                    .filter { f ->
                        var cur = f.parentFid
                        var depth = 0
                        var found = false
                        while (cur.isNotBlank() && cur != "0" && depth < 8) {
                            if (cur == node.fid) { found = true; break }
                            cur = tools.driveIndex.node(cur)?.parentFid.orEmpty()
                            depth++
                        }
                        found
                    }
                    .take(MAX_NAMES_PER_DIR)
                    .map { it.name }
            }
            /*
             * 带上**当前绑定状态** —— 这是 AI 能提议「改/删」的前提。
             *
             * ## 为什么必须给（真机缺口）
             *
             * 早先只给目录名和视频名。AI 不知道这个目录已经被认成什么，
             * 所以它永远无法判断「原生认错了」—— 只能提议合并新的，
             * 对已经错写的绑定无能为力。
             *
             * Master 的原话：AI 得能提议删增改，否则永远是盲人摸象。
             */
            val bound = tools.bindingOf(node.fid)
            /*
             * 父目录名 —— 让 AI 看出层级。
             * 根目录（parentFid="0"）没有对应节点，给空串。
             */
            val parentName = tools.driveIndex.node(node.parentFid)?.name.orEmpty()
            out.add(
                DirSummary(
                    fid = node.fid,
                    name = node.name,
                    videoNames = sampleNames,
                    videoCount = effective.size.coerceAtLeast(sampleNames.size),
                    boundTitle = bound?.first ?: "",
                    boundTmdbId = bound?.second ?: 0,
                    parentName = parentName,
                    /* 本层视频+压缩单集总大小：剧集单集几百 MB，电影通常几 GB */
                    totalBytes = effective.sumOf { it.size },
                )
            )
        }

        /*
         * 挑出真正值得交给 AI 的目录。
         *
         * ## 早先的排序是错的（真机数据推翻）
         *
         * 原代码 `sortedByDescending { it.name.length }` —— 长名字优先，
         * 注释却写着「名字越短越可能规范」。两者自相矛盾。
         *
         * 实测后果（109 个候选取前 120，等于全取，但排序仍有影响）：
         * 排在最前的是画质标签长目录名、课程类长目录名，
         * 全都不是「待合并的影视作品」；
         * 真正的短片名作品反而被挤在后面。
         *
         * ## 现在的取舍（按优先级）
         *
         * 1. **排除画质/季标签目录** —— `第 1 季 - 2160p…` 这种是剧的内部
         *    结构，归它爹管，给 AI 只会制造噪音。
         * 2. **排除已绑定的** —— 原生已经认对的不需要 AI 再看；
         *    但**保留「已绑定且可能有错」的**，判据见下。
         * 3. 剩下的按「视频数多的优先」—— 混装目录通常视频多，
         *    那才是真需要判断的对象。
         *
         * 只取前 [MAX_DIRS] 个，防止一次跑几千个目录把额度打光。
         */
        val filtered = out.filter { !isStructuralDir(it.name) }

        /*
         * 已绑定的排在后面：原生认过的先信它，AI 的精力留给没认过的。
         *
         * 但仍保留在列表里 —— AI 要能提议「改绑」（这个认错了），
         * 所以不能直接丢掉，只是优先级降低。
         */
        return filtered
            .sortedWith(
                compareBy<DirSummary> { it.boundTmdbId > 0 }   // false(未绑) 排前
                    .thenByDescending { it.videoCount }         // 视频多的排前
            )
            .take(MAX_DIRS)
    }

    /**
     * 这个目录名是不是「结构性目录」—— 画质/季/语言标签，不是作品名。
     *
     * 判据：以这些词开头或高度符合 `第 N 季 - 2160p…` 这类形态。
     * 这类目录的内容属于它爹（剧名目录），单独交给 AI 只会让它
     * 提议一堆毫无意义的合并。
     */
    private fun isStructuralDir(name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return true

        /* 「第 1 季 - 2160p ...」 */
        if (Regex("""^第\s*\d+\s*季""").containsMatchIn(n)) return true

        /* 纯季号：「S01」「S02 [全10集]…」「S01 4K」 */
        if (Regex("""^S\d{1,2}\b""", RegexOption.IGNORE_CASE).containsMatchIn(n)) return true

        /* 纯数字/编号残留：「177-」「20261026」「01-02_3553b73c」 */
        if (Regex("""^[\d\-_.,\s]+$""").matches(n)) return true

        /*
         * 整名几乎只有画质/编码词 —— 允许带括号后缀。
         *
         * 覆盖真机见过的形态：
         *   `4K HDR 高码率 60帧`
         *   `HDR(1)`
         *   `4K EDR60fps 10bit（中码率）`
         *   `第 1 季 - 2160p WEB-DL HDR DV H265 DDP 5.1`
         *
         * 判据：把画质词、数字、分隔符全部剔掉后，剩不下两个汉字/字母，
         * 就认为它不是作品名。
         */
        val stripped = n
            .replace(
                Regex(
                    """(?i)\d{3,4}[pi]|[248]K|HDR|DV|SDR|WEB-?DL|BluRay|REMUX|HEVC|H\.?26[45]|AVC|AAC|DDP?5|Atmos|60fps|10bit|EDR|高码率?|中码率|低码率|高帧|中英双语|字幕|全\d+集|完结|更至第\d+节""",
                ),
                "",
            )
            .replace(Regex("""[\d\-_.·（）()\[\]\s]+"""), "")
        /* 剩下不足 2 个字符 → 只是画质标签，不是作品名 */
        return stripped.length < 2
    }

    /** 一个目录的摘要，给 AI 看。 */
    private data class DirSummary(
        val fid: String,
        val name: String,
        val videoNames: List<String>,
        val videoCount: Int,
        /** 当前已绑定的作品名（空 = 还没认过）。 */
        val boundTitle: String = "",
        /** 当前已绑定的 tmdbId（0 = 没绑）。 */
        val boundTmdbId: Int = 0,
        /**
         * 父目录名（空 = 根目录下）。
         *
         * ## 为什么必须给（关键可见度）
         *
         * 早先 AI 只看到孤立的目录名，不知道谁挂在谁下面。
         * 于是 `第 1 季 - 2160p WEB-DL HDR` 这种画质子目录
         * 会被当成独立作品——它明明挂在《谷雨》下面。
         *
         * 给了父目录名，AI 能看出层级关系，也能理解
         * 「这个目录是某部剧的季目录」而不是一部新片。
         */
        val parentName: String = "",
        /** 本层视频总大小（字节）。判断电影/剧集的重要旁证。 */
        val totalBytes: Long = 0,
    )

    /** converse() 的结账：用掉的轮数 + 是否出现过截断。 */
    private data class ConverseOutcome(
        val rounds: Int,
        /**
         * 是否出现过 `finishReason=length`（或等价截断）。
         *
         * ## 为什么必须单列（真机 bug 2026-12-12）
         *
         * 模型先在 reasoning 里烧 token，正文还没输出就撞上上限时，
         * `content` 为空、`finish_reason=length`。
         * 这不是「模型没话说」，是「预算被推理吃完了」。
         *
         * 不单列的话最终只能报「AI 没找到需要整理的目录」，
         * 把失败伪装成正常完成。
         */
        val truncated: Boolean = false,
    )

    /**
     * 对一批目录跑一轮多轮对话。
     *
     * @return 用掉的轮数与截断标记
     */
    private suspend fun converse(batch: List<DirSummary>): ConverseOutcome {
        val messages = ArrayList<AiClient.Message>()
        messages.add(AiClient.Message(AiClient.Message.Role.SYSTEM, SYSTEM_PROMPT))
        messages.add(
            AiClient.Message(
                AiClient.Message.Role.USER,
                buildBatchPrompt(batch),
            )
        )

        var rounds = 0
        var truncated = false
        var continuationUsed = false
        while (rounds < MAX_ROUNDS) {
            rounds++

            /*
             * 每轮开始都留痕。
             *
             * ## 为什么（真机踩到）
             *
             * 之前只在整批失败时打日志。真机上 AI 卡在某一轮干等
             * （连接 CLOSE_WAIT，OkHttp 等 readTimeout），
             * 日志里 5 分钟一片空白 —— 完全看不出它在等模型、
             * 在跑工具、还是已经死了。
             */
            log?.invoke("第 ${rounds}/${MAX_ROUNDS} 轮，等模型回复…")

            val completion = client.complete(
                messages = messages,
                maxTokens = RESPONSE_TOKENS,
            )
            val reply = completion.text.trim()
            val isLengthFinish = completion.finishReason.equals("length", ignoreCase = true) ||
                completion.finishReason.equals("max_tokens", ignoreCase = true)
            if (isLengthFinish) truncated = true
            log?.invoke(
                "第 ${rounds} 轮回复 ${reply.length} 字" +
                    "（输入 ${completion.inputTokens} / 输出 ${completion.outputTokens} token" +
                    (if (isLengthFinish) "，已截断 finish=${completion.finishReason}" else "") +
                    "）"
            )

            /*
             * 空回复分两种，别混为一谈（真机根因）。
             *
             * - finish=length：推理吃满预算、正文还没开始就被截断。
             *   此时续问一次「直接输出动作，不要解释」往往能救回来；
             *   再不行就明确记账为截断失败，而不是静默 break。
             * - 真正的 stop 且内容为空：模型确实没产出，结束本批。
             */
            if (reply.isBlank()) {
                if (isLengthFinish && !continuationUsed) {
                    continuationUsed = true
                    log?.invoke("第 ${rounds} 轮被截断且正文为空，续问一次（只输出动作行）")
                    messages.add(
                        AiClient.Message(
                            AiClient.Message.Role.USER,
                            "上一条回复在输出前被截断了。请不要解释、不要推理复述，" +
                                "直接只输出可执行的动作行（SEARCH/GROUP/REBIND/UNGROUP/DONE），" +
                                "每行一个，拿不准的目录宁可跳过。",
                        )
                    )
                    continue
                }
                if (isLengthFinish) {
                    log?.invoke("第 ${rounds} 轮续问后仍为空，本批按截断失败收尾")
                }
                break
            }

            val actions = parseActions(reply)
            log?.invoke("第 ${rounds} 轮解析出 ${actions.size} 个动作")
            if (actions.isNotEmpty()) {
                val kinds = actions.groupingBy { a ->
                    when (a) {
                        is Action.Look -> "LOOK"
                        is Action.Search -> "SEARCH"
                        is Action.WebSearch -> "WEBSEARCH"
                        is Action.Detail -> "DETAIL"
                        is Action.Group -> "GROUP"
                        is Action.Ungroup -> "UNGROUP"
                        is Action.Rebind -> "REBIND"
                        Action.Done -> "DONE"
                    }
                }.eachCount()
                log?.invoke("第 ${rounds} 轮动作构成：$kinds")
            }
            if (reply.isBlank() || isLengthFinish) {
                log?.invoke("第 ${rounds} 轮原文前300字：${reply.take(300).replace("\n", "⏎")}")
            }

            /*
             * 没有工具调用 → AI 判断完了。
             *
             * 不强制要求 DONE —— 有些模型会省略，那时只要没动作
             * 就当结束，避免死循环。
             */
            if (actions.isEmpty()) {
                /*
                 * 有正文但解析不出动作，多半也是被截断在半行。
                 * 同样续问一次，而不是直接把整批判死。
                 */
                if (isLengthFinish && !continuationUsed) {
                    continuationUsed = true
                    log?.invoke("第 ${rounds} 轮回复被截断且无完整动作，续问一次")
                    messages.add(AiClient.Message(AiClient.Message.Role.ASSISTANT, reply))
                    messages.add(
                        AiClient.Message(
                            AiClient.Message.Role.USER,
                            "上一条回复在中途被截断了。请从没说完的地方继续，仍然只输出动作行，" +
                                "不要重复已经完整输出过的行。",
                        )
                    )
                    continue
                }
                break
            }

            messages.add(AiClient.Message(AiClient.Message.Role.ASSISTANT, reply))

            val results = StringBuilder()
            var askedDone = false
            for (a in actions) {
                if (a is Action.Done) {
                    askedDone = true
                    break
                }
                results.append(executeAction(a)).append('\n')
            }

            if (askedDone) break
            if (results.isBlank()) break

            /*
             * 本轮如果被截断，把「已得结果 + 请续完」一起喂回去，
             * 而不是把已解析出的 GROUP/REBIND/UNGROUP 连同搜索结果一起丢掉。
             */
            val tail = if (isLengthFinish) {
                "\n注意：上一条回复被截断了。已记录的提议会保留；请直接输出剩余的动作或 DONE，不要重复已输出过的行。"
            } else {
                "\n继续，或输出 DONE 结束。"
            }
            messages.add(
                AiClient.Message(
                    AiClient.Message.Role.USER,
                    "工具结果：\n$results$tail",
                )
            )
        }

        return ConverseOutcome(rounds, truncated)
    }

    // ============================================================ 提示词

    private fun buildBatchPrompt(batch: List<DirSummary>): String = buildString {
        appendLine("下面是网盘里的 ${batch.size} 个目录，每个都直接包含视频文件。")
        appendLine("请判断它们分别是什么影视作品。注意有的目录**已经被识别过**，")
        appendLine("标注为「当前绑定」的就是规则识别的结论 —— 如果那个结论是错的，")
        appendLine("你要指出来（用 REBIND 改绑，或用 UNGROUP 拆开），而不只是合并。")
        appendLine()
        for (d in batch) {
            appendLine("--- 目录 fid=${d.fid}")
            /* 层级：让 AI 知道它是谁的子目录，而不是孤立的一部片 */
            if (d.parentName.isNotBlank()) {
                appendLine("所在位置：${d.parentName} / ${d.name}")
            }
            appendLine("目录名：${d.name}")
            appendLine("视频数：${d.videoCount}")
            /*
             * 总大小是判断「电影还是剧集」的关键旁证：
             * 一部电影通常 1~10 GB；剧集单集几百 MB。
             * 配合视频数还能算平均大小。
             */
            if (d.totalBytes > 0) {
                appendLine("总大小：${fmtSize(d.totalBytes)}")
            }
            /*
             * 当前绑定状态：AI 判断「认错了没有」的唯一依据。
             * 没给这行之前，AI 只看得到名字，无法提议改/删。
             */
            if (d.boundTmdbId > 0) {
                appendLine("当前绑定：${d.boundTitle} (TMDB ${d.boundTmdbId})")
            } else {
                appendLine("当前绑定：尚未识别")
            }
            if (d.videoNames.isNotEmpty()) {
                appendLine("视频样本：")
                d.videoNames.forEach { appendLine("  · $it") }
            }
            appendLine()
        }
        append("现在开始。可以先用 SEARCH 查证，再输出 GROUP / REBIND / UNGROUP。")
    }

    /** 字节数 → 人类可读（给 AI 看的，不用太精确）。 */
    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format("%.1f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format("%.0f MB", bytes / 1048576.0)
        else -> "${bytes / 1024} KB"
    }

    // ============================================================ 解析

    /**
     * AI 能做的一个动作。
     *
     * 设成 internal 而不是 private：解析逻辑要单测 ——
     * 容错解析是这套协议最容易出错的地方（模型不严格按格式输出），
     * 不测就等于没实现。
     */
    internal sealed interface Action {
        data class Look(val fid: String) : Action
        data class Search(val query: String, val isTv: Boolean, val year: Int?) : Action

        /**
         * 网页搜索：TMDB 搜不到别名/译名时再用。
         *
         * 顺序：先 SEARCH TMDB → 搜不到 → WEBSEARCH 查正确片名/别名 → 再 SEARCH TMDB 确认条目。
         */
        data class WebSearch(val query: String) : Action

        data class Detail(val tmdbId: Int, val mediaType: Int) : Action
        data class Group(
            val name: String,
            val tmdbId: Int,
            val mediaType: Int,
            val fids: List<String>,
            val confidence: Float,
            val reason: String,
        ) : Action

        /**
         * 提议拆开：原生把不该在一起的目录并成了一部。
         *
         * 只提议，不执行 —— 用户确认后才动绑定。
         */
        data class Ungroup(
            val fids: List<String>,
            val confidence: Float,
            val reason: String,
        ) : Action

        /**
         * 提议改绑：某目录被认成了别的作品。
         *
         * 与 Group 的区别：Group 是「把几个目录并成一部」，
         * Rebind 是「这一个是认错了，应该改成另一个」。
         * 差别体现在界面文案和落盘语义上（改绑要显示 from→to）。
         */
        data class Rebind(
            val fid: String,
            val name: String,
            val tmdbId: Int,
            val mediaType: Int,
            val confidence: Float,
            val reason: String,
        ) : Action

        data object Done : Action
    }

    /**
     * 解析 AI 的回复。
     *
     * ## 为什么是 companion（不依赖实例）
     *
     * 解析是**纯函数** —— 输入文本，输出动作，不碰网络、不碰配置。
     * 放进 companion 后单测可以直接调，不用构造 `AiConfig`
     * （那个要 `Context`，在 JVM 单测里拿不到）。
     *
     * ## 为什么要容错
     *
     * 模型不会严格按格式输出 —— 可能加粗、可能用中文冒号、
     * 可能把整段包在代码块里。严格解析会把好好的回复全丢掉。
     */
    internal fun parseActions(text: String): List<Action> = parseActionsImpl(text)

    // ============================================================ 执行

    private suspend fun executeAction(a: Action): String = when (a) {
        is Action.Look -> {
            val r = tools.listDir(a.fid)
            if (r.isOk) {
                @Suppress("UNCHECKED_CAST")
                val list = r.data as List<Map<String, Any?>>
                /*
                 * 给文件名 + 大小 + 是否目录。
                 *
                 * ## 早先只有名字（真机缺口）
                 *
                 * 只列文件名时，AI 看到 `01.mp4` 无法判断
                 * 这是正片还是花絮、是电影还是剧集的一集。
                 * 大小能提供关键旁证：单集几百 MB vs 整部几 GB。
                 */
                buildString {
                    append("目录 ").append(a.fid).append(" 内容（共 ")
                        .append(list.size).append(" 项")
                    if (list.size > LOOK_LIMIT) {
                        append("，只列前 ").append(LOOK_LIMIT).append(" 项")
                    }
                    append("）：\n")
                    list.take(LOOK_LIMIT).forEach { item ->
                        append("  ")
                        if (item["isDir"] == true) append("[目录] ")
                        append(item["name"])
                        val sz = (item["size"] as? Long) ?: 0L
                        if (sz > 0) append("  ").append(fmtSize(sz))
                        append('\n')
                    }
                }
            } else {
                r.error ?: "读取失败"
            }
        }

        is Action.Search -> {
            /*
             * SEARCH 只用片名本身去搜；年份只用于在结果里消歧，
             * 不进关键词。结果全字段回给 AI，由它结合年代/类型/
             * 海报/热度自行判断属于哪一部（Master 2026-12-12 定调）。
             */
            val r = tools.searchTmdb(a.query, a.isTv, a.year)
            if (r.isOk) {
                @Suppress("UNCHECKED_CAST")
                val list = r.data as List<Map<String, Any?>>
                if (list.isEmpty()) {
                    "搜索「${a.query}」没有结果"
                } else {
                    buildString {
                        append("搜索「").append(a.query).append("」结果（请结合年份/类型/原名自行判断属于哪一部，必要时再 DETAIL）：\n")
                        list.take(8).forEach { it2 ->
                            append("  id=").append(it2["id"])
                            append(" ").append(it2["name"])
                            val orig = it2["originalName"]?.toString().orEmpty()
                            if (orig.isNotBlank() && orig != it2["name"]) {
                                append("（原名 ").append(orig).append("）")
                            }
                            append(" 年份=").append(it2["year"] ?: "未知")
                            append(" 类型=").append(if ((it2["mediaType"] as? Int) == 2) "电影" else "剧集")
                            ((it2["popularity"] as? Double) ?: 0.0).takeIf { it > 0 }?.let {
                                append(" 热度=").append(String.format("%.0f", it))
                            }
                            (it2["genreIds"] as? List<*>)?.takeIf { it.isNotEmpty() }?.let {
                                append(" genre=").append(it.joinToString(","))
                            }
                            val poster = it2["posterPath"]?.toString().orEmpty()
                            if (poster.isNotBlank()) append(" 有海报")
                            append('\n')
                        }
                    }
                }
            } else {
                r.error ?: "搜索失败"
            }
        }

        is Action.WebSearch -> {
            /*
             * 网页核验：TMDB 搜不到别名/译名时用。
             *
             * 拿到网页结果后，AI 应从标题/摘要里找正确片名（中文名/原名），
             * 再用 SEARCH 回 TMDB 确认条目。网页本身不直接写绑定。
             */
            val r = tools.webSearch(a.query)
            if (r.isOk) {
                @Suppress("UNCHECKED_CAST")
                val list = r.data as List<Map<String, Any?>>
                if (list.isEmpty()) {
                    "网页搜索「${a.query}」没有结果"
                } else {
                    buildString {
                        append("网页搜索「").append(a.query).append("」结果（请从中找正确片名/别名，再用 SEARCH 回 TMDB 确认）：\n")
                        list.take(5).forEach { it2 ->
                            append("  [").append(it2["source"]).append("] ")
                                .append(it2["title"]).append('\n')
                            val snip = it2["snippet"]?.toString().orEmpty()
                            if (snip.isNotBlank()) append("    摘要：").append(snip.take(220)).append('\n')
                            val summ = it2["summary"]?.toString().orEmpty()
                            if (summ.isNotBlank()) append("    说明：").append(summ.take(300)).append('\n')
                            append("    ").append(it2["url"]).append('\n')
                        }
                    }
                }
            } else {
                r.error ?: "网页搜索失败"
            }
        }

        is Action.Detail -> {
            val r = tools.tmdbDetail(a.tmdbId, a.mediaType)
            if (r.isOk) {
                @Suppress("UNCHECKED_CAST")
                val m = r.data as Map<String, Any?>
                /*
                 * 把详情里**所有**字段都给 AI。
                 *
                 * ## 早先只拼三个（真机缺口）
                 *
                 * 原代码只输出 `id / title / year / episodeCount` ——
                 * 而 ScrapeTools 明明返回了 9 个字段（含 overview、
                 * runtime、seasonCount、voteAverage）。
                 *
                 * 判断「这是剧还是综艺」「是 2026 版还是 2019 版」
                 * 「电影还是剧集」靠标题年份根本不够，简介和时长
                 * 才是关键证据。信息就在手里，白扔掉。
                 */
                buildString {
                    append("id=").append(m["id"])
                    append(" 标题=").append(m["title"])
                    val orig = m["originalTitle"]?.toString().orEmpty()
                    if (orig.isNotEmpty() && orig != m["title"]) {
                        append("（原名 ").append(orig).append("）")
                    }
                    append(" 年份=").append(m["year"] ?: "未知")
                    append(" 类型=").append(if (a.mediaType == 2) "电影" else "剧集")
                    (m["runtime"] as? Int)?.takeIf { it > 0 }?.let {
                        append(" 时长=").append(it).append("分钟")
                    }
                    (m["seasonCount"] as? Int)?.takeIf { it > 0 }?.let {
                        append(" 季数=").append(it)
                    }
                    (m["episodeCount"] as? Int)?.takeIf { it > 0 }?.let {
                        append(" 总集数=").append(it)
                    }
                    (m["voteAverage"] as? Double)?.takeIf { it > 0 }?.let {
                        append(" 评分=").append(String.format("%.1f", it))
                    }
                    val ov = m["overview"]?.toString().orEmpty()
                    if (ov.isNotBlank()) {
                        append("\n简介：").append(ov.take(200))
                    }
                }
            } else {
                r.error ?: "详情失败"
            }
        }

        is Action.Group -> {
            /*
             * 理由校验：tmdbId=0 时理由若声称网络不可用，打警告留痕。
             *
             * 真机踩到（2026-12-12）：TMDB 全程 HTTP 200，
             * AI 却在理由里写「TMDB 网络不可用」——它是按旧提示词
             * 脑补的。提示词已改成必须区分「搜不到」与「真不可达」，
             * 这里留一道日志，万一再编能直接从日志看出来源。
             */
            if (a.tmdbId <= 0 && (a.reason.contains("网络不可用") || a.reason.contains("不可达"))) {
                log?.invoke("警告：GROUP「${a.name}」tmdbId=0 但理由声称网络不可用（最近失败=${tools.lastTmdbFailureDescribe() ?: "无"}）")
            }
            val r = tools.proposeGroup(
                ScrapeTools.GroupProposal(
                    groupName = a.name,
                    memberFids = a.fids,
                    tmdbId = a.tmdbId,
                    mediaType = a.mediaType,
                    reason = a.reason,
                    confidence = a.confidence,
                    kind = ScrapeTools.GroupProposal.Kind.MERGE,
                )
            )
            if (r.isOk) "已记录：${a.name}（${a.fids.size} 个目录）" else (r.error ?: "记录失败")
        }

        /*
         * 拆开 / 改绑：同样只记提议，不碰绑定。
         *
         * 这里回报给 AI 的是「已记录提议」，让它知道自己提过什么，
         * 后续不要重复提（重复提会被 proposeGroup 的去重逻辑覆盖）。
         */
        is Action.Ungroup -> {
            val r = tools.proposeGroup(
                ScrapeTools.GroupProposal(
                    groupName = "拆开 ${a.fids.size} 个目录",
                    memberFids = a.fids,
                    tmdbId = 0,      /* 拆开不需要 TMDB 目标 */
                    mediaType = 3,
                    reason = a.reason,
                    confidence = a.confidence,
                    kind = ScrapeTools.GroupProposal.Kind.UNGROUP,
                )
            )
            if (r.isOk) "已记录拆开提议（${a.fids.size} 个目录）" else (r.error ?: "记录失败")
        }

        is Action.Rebind -> {
            val r = tools.proposeGroup(
                ScrapeTools.GroupProposal(
                    groupName = a.name.ifBlank { "TMDB ${a.tmdbId}" },
                    memberFids = listOf(a.fid),
                    tmdbId = a.tmdbId,
                    mediaType = a.mediaType,
                    reason = a.reason,
                    confidence = a.confidence,
                    kind = ScrapeTools.GroupProposal.Kind.REBIND,
                )
            )
            if (r.isOk) "已记录改绑提议：${a.name}" else (r.error ?: "记录失败")
        }

        Action.Done -> "完成"
    }

    companion object {
        /**
         * 解析的实现体。
         *
         * 放 companion 里是为了让单测能直接调 —— 它不依赖
         * `AiConfig`（那个要 `Context`，JVM 单测拿不到）。
         */
        internal fun parseActionsImpl(text: String): List<Action> {
            val out = ArrayList<Action>()

            for (rawLine in text.lines()) {
                // 去掉 markdown 装饰
                val line = rawLine
                    .replace(Regex("""^[\s>*\-`#]+"""), "")
                    .replace(Regex("""[`*]+"""), "")
                    .trim()
                if (line.isEmpty()) continue

                when {
                    line.startsWith("DONE", ignoreCase = true) -> out.add(Action.Done)

                    line.startsWith("LOOK", ignoreCase = true) -> {
                        val fid = line.removePrefix("LOOK").removePrefix("look")
                            .trim().trim(':', '：').trim()
                        if (fid.isNotBlank()) out.add(Action.Look(fid))
                    }

                    line.startsWith("WEBSEARCH", ignoreCase = true) -> {
                        val q = line.substringAfter("WEBSEARCH").trim().trim(':', '：').trim()
                        if (q.isNotBlank()) out.add(Action.WebSearch(q))
                    }

                    line.startsWith("SEARCH", ignoreCase = true) -> {
                        val body = line.substringAfter("SEARCH").trim().trim(':', '：').trim()
                        val parts = body.split('|').map { it.trim() }
                        if (parts.isNotEmpty() && parts[0].isNotBlank()) {
                            out.add(
                                Action.Search(
                                    query = parts[0],
                                    isTv = parts.getOrNull(1)?.contains("tv", true) ?: true,
                                    year = parts.getOrNull(2)?.toIntOrNull(),
                                )
                            )
                        }
                    }

                    line.startsWith("DETAIL", ignoreCase = true) -> {
                        val body = line.substringAfter("DETAIL").trim().trim(':', '：').trim()
                        val parts = body.split('|').map { it.trim() }
                        val id = parts.getOrNull(0)?.toIntOrNull()
                        if (id != null && id > 0) {
                            out.add(
                                Action.Detail(
                                    tmdbId = id,
                                    mediaType = parts.getOrNull(1)?.toIntOrNull() ?: 3,
                                )
                            )
                        }
                    }

                    line.startsWith("GROUP", ignoreCase = true) -> {
                        val body = line.substringAfter("GROUP").trim().trim(':', '：').trim()
                        val parts = body.split('|').map { it.trim() }
                        if (parts.size >= 4) {
                            /*
                             * tmdbId 允许 0，但不允许非数字。
                             *
                             * ## 两者的区别很重要
                             *
                             * `0` = AI 明确表示「没有 TMDB 验证」
                             *      （TMDB 不可用时的正常情况）
                             * `abc` = 垃圾输出，解析失败
                             *
                             * 早先用 `toIntOrNull() ?: 0` 把两者混为一谈 ——
                             * 垃圾输出会被当成「未验证提议」接受，
                             * 用户会看到一堆莫名其妙的合并。
                             *
                             * 所以这里必须区分：`toIntOrNull()` 返回 null
                             * 就整条丢弃，只有真的是 0 才当未验证。
                             */
                            val rawId = parts[1]
                            val id = rawId.toIntOrNull()
                            if (id == null) {
                                // 不是数字 → 垃圾输出，丢弃
                                continue
                            }
                            val type = parts[2].toIntOrNull() ?: 3
                            val fids = parts[3].split(',')
                                .map { it.trim() }
                                .filter { it.isNotBlank() }
                            if (id >= 0 && fids.isNotEmpty()) {
                                out.add(
                                    Action.Group(
                                        name = parts[0],
                                        tmdbId = id,
                                        mediaType = type,
                                        fids = fids,
                                        confidence = parts.getOrNull(4)?.toFloatOrNull() ?: 0.6f,
                                        reason = parts.getOrNull(5).orEmpty(),
                                    )
                                )
                            }
                        }
                    }

                    /* UNGROUP <fid1,fid2> | <把握度> | <理由> */
                    line.startsWith("UNGROUP", ignoreCase = true) -> {
                        val body = line.substringAfter("UNGROUP").trim().trim(':', '：').trim()
                        val parts = body.split('|').map { it.trim() }
                        val fids = parts.getOrNull(0).orEmpty().split(',')
                            .map { it.trim() }
                            .filter { it.isNotBlank() }
                        if (fids.isNotEmpty()) {
                            out.add(
                                Action.Ungroup(
                                    fids = fids,
                                    confidence = parts.getOrNull(1)?.toFloatOrNull() ?: 0.6f,
                                    reason = parts.getOrNull(2).orEmpty(),
                                )
                            )
                        }
                    }

                    /* REBIND <fid> | <规范名> | <tmdbId> | <2或3> | <把握度> | <理由> */
                    line.startsWith("REBIND", ignoreCase = true) -> {
                        val body = line.substringAfter("REBIND").trim().trim(':', '：').trim()
                        val parts = body.split('|').map { it.trim() }
                        val fid = parts.getOrNull(0).orEmpty()
                        val id = parts.getOrNull(2)?.toIntOrNull()
                        /* 同 GROUP：id 必须是数字，0 表示未验证，null 表示垃圾输出 */
                        if (fid.isNotBlank() && id != null && id > 0 && parts.size >= 3) {
                            out.add(
                                Action.Rebind(
                                    fid = fid,
                                    name = parts.getOrNull(1).orEmpty(),
                                    tmdbId = id,
                                    mediaType = parts.getOrNull(3)?.toIntOrNull() ?: 3,
                                    confidence = parts.getOrNull(4)?.toFloatOrNull() ?: 0.6f,
                                    reason = parts.getOrNull(5).orEmpty(),
                                )
                            )
                        }
                    }
                }
            }

            return out
        }

        /** 每批处理多少个目录。太小则轮数多，太大则上下文吃紧。 */
        private const val BATCH_SIZE = 8

        /**
         * LOOK 最多列多少项。
         *
         * 30 够看清一个目录的结构（剧集通常 10~40 集），
         * 又不至于把上下文塞爆。超出的部分会明确告诉 AI
         * 「只列了前 N 项」，它自己知道信息不完整。
         */
        private const val LOOK_LIMIT = 40

        /** 最多处理多少个目录（防止一次跑几千个把额度打光）。 */
        private const val MAX_DIRS = 120

        /** 每个目录最多带几个视频名给 AI 看。 */
        private const val MAX_NAMES_PER_DIR = 6

        /** 单批最多几轮对话。防止 AI 陷入死循环。 */
        private const val MAX_ROUNDS = 6

        /**
         * 回复的 token 上限。Master 2026-12-12 定调：拉满。
         *
         * ## 为什么不能小（真机实测）
         *
         * deepseek-flash 的 reasoning 与 content 共用 max_tokens。
         * 1200 时多次出现 finish=length + content 空，
         * GROUP 还没输出就被截断，正文 0 字。
         *
         * 拉到 8192 给推理和正文都留足空间；
         * 代价是极端情况下单轮慢一点，但远胜整批白跑。
         */
        private const val RESPONSE_TOKENS = 8192

        private val SYSTEM_PROMPT = """
你是影视资源识别助手。任务：从混乱的网盘目录名判断影视作品，并把属于同一部的目录归为一组。

## 你能用的动作（每行一个，不要加别的格式）

LOOK <fid>
  查看某个目录的完整内容

SEARCH <关键词> | tv 或 movie | <年份或留空>
  搜索 TMDB。**关键词优先只用影视作品的名称本身**（片名原文或中文名），
  不要在关键词里加年份、画质、季集、来源等修饰词——那些只会让 TMDB 搜不到。
  年份只有在同名候选太多、需要消歧时才填到第三段（<年份>），
  那是过滤条件，不是关键词的一部分。
  中文名和英文名都值得试：有把握时两个语言各搜一次。

  **谐音/变形目录名必须先还原真名再搜**（见下「谐音还原」）：
  目录名常态是谐音字、繁简混写、拆字（如某四字片名被写成同音变形字）。
  拿谐音原样搜 TMDB 必然搜不到。先推理出候选真名（读音相同/相近、
  字形相近），用真名分别搜 TMDB 与 WEBSEARCH 核验，命中后再定条目。
  **搜不到时不许直接下「TMDB 无此条目」结论**——必须至少试过
  原样名 + 推理真名两种搜法，都搜不到才可判无条目。

WEBSEARCH <关键词>
  网页搜索（核验用）。**只在 TMDB 搜不到时再用**——比如片名是外文、
  译名与登记名对不上、或 TMDB 没收录时，先查网页找正确片名/别名，
  再用 SEARCH 回 TMDB 确认条目。关键词同样只用片名本身，不要加修饰词。
  返回里带来源标注（deepseek-search / duckduckgo / bing）和链接，
  标题与摘要里通常就有正确片名。

  **谐音名查网页时用推理出的真名搜，不要用谐音原样搜。**
  例：目录名是某片名的同音变形字 → 真名候选为该片的规范中文名，
  应搜规范名而不是变形字原样。网页命中后用真名回 TMDB SEARCH 确认。

  返回里会给你多个候选（id / 名称 / 原名 / 年份 / 类型 / 热度 / genre / 有无海报）。
  **由你自行判断每个目录到底属于哪一部**：结合目录名里的年份线索、
  文件数/总大小、当前绑定、候选的年份与类型来选；同名多版本（年份不同）
  时按文件名里的年份/画质版本对上对应的候选，不要取第一个就交差。
  选不准时先 DETAIL 拉详情（简介/时长/季数/演职员）再决定。

  注意：这个工具可能因为网络原因失败，那时会返回带分类的错误信息
  （无此条目 / 凭证被拒 / 限流 / 网络失败），按错误里的提示处理，
  不要把「404 无此条目」误读成「TMDB 不可用」。

DETAIL <tmdbId> | <2=电影 3=剧集>
  拉详情（年份、集数、简介）

GROUP <规范名> | <tmdbId> | <2或3> | <fid1,fid2> | <把握度0-1> | <理由>
  提议把这些目录归为一部

REBIND <fid> | <规范名> | <tmdbId> | <2或3> | <把握度0-1> | <理由>
  提议把一个目录改绑到另一部作品。
  用于「当前绑定」明显错了的情况 —— 例如目录叫「火旺 4K 修复版」，
  当前绑定却是《火旺 旧版》，而你知道它是 2026 年那部《火旺》。

UNGROUP <fid1,fid2,...> | <把握度0-1> | <理由>
  提议把这些目录从当前作品里拆出来（原绑定作废）。
  用于两种情况：
  · 「原生把不相干的几个目录并成了一部」；
  · **单个文件被误绑成假片名** —— 文件名本身是集号/编号/哈希（形如
    两段数字加压缩后缀、或数字加随机串），却被绑成了一部同名假电影/剧集。
    这时同样用 UNGROUP 拆掉它，
    并在理由里写清「误绑：文件名是集号编号，不是片名」。

DONE
  判断完了

## 三种提议怎么选

| 情况 | 用哪个 |
|---|---|
| 几个目录本该是同一部，但还没绑在一起 | GROUP |
| 某个目录**认错了**，应该是另一部 | REBIND |
| 几个目录**被错误地并成了一部**，实际互不相干 | UNGROUP |
| 单个文件**被误绑成假片名**（文件名只是集号/编号） | UNGROUP |

**注意：你只是提议，不会直接改动任何数据。** 用户会逐条看过再决定接受哪些。

## 重要：TMDB 查不到 ≠ 网络不可用

SEARCH 和 DETAIL 的失败分几种，**必须按错误原文区分，不要混为一谈**：

- **搜不到结果 / 无此条目（404）**：网络是通的，只是 TMDB 没收录这部片、
  或片名写法与登记名对不上。**这时不许写「TMDB 网络不可用」**。
  先换原文名/中文名各搜一次，只用片名本身，不要带年份修饰；
  同名候选太多时才用第三段年份过滤。
  **目录名是谐音/变形时，先推理真名再搜**（见判断要点 2b）；
  没试过推理真名就不许下「无此条目」结论。
  原样名 + 推理真名都试过、TMDB 与 WEBSEARCH 都搜不到，
  才如实写「TMDB 无此条目」，tmdbId 填 0。
- **凭证被拒（401/403）**：key 的问题，去设置里检查，不要反复重试。
- **限流（429）/ 网络失败 / 服务端错误**：错误原文会带码、耗时和 host。
  这时才可以写「TMDB 暂时不可达：{错误原文}」，并降级用自身知识判断。

**降级判断（搜不到或真不可达时都适用）：**

- 你认识这部作品且确定同属一部 → 照样输出 GROUP，tmdbId 填你确定的 id（不确定填 0），把握度 0.5~0.7
- 你不认识 → 看目录结构和文件名形态判断是不是同一部，
  把握度给 0.3~0.5，理由里写明「仅凭文件名结构推断，未验证」

**但 tmdbId 字段不能瞎填。** 没有 TMDB 结果时：
- 你确定知道它的 TMDB id → 填
- 不确定 → 填 0，并在理由里写清是哪种情况：
  「TMDB 无此条目」或「TMDB 暂时不可达：{错误原文}」，
  **禁止写自己没收到过的错误原因**（比如没收到网络错误就别编网络不可用）。

填 0 的提议会被单独标记，用户能看到「这条没验证过」。

## 判断要点

1. **同一部剧的不同版本要合并** —— 不同画质、不同来源的同一部剧是同一个作品。
   例如「4K HDR 高码率」和「4K SDR」是同一部剧的两个版本。

1b. **画质/季标签目录不是作品** —— 形如
   `第 1 季 - 2160p WEB-DL HDR DV H265 DDP 5.1`、`S01 4K`、`HDR(1)`、
   `4K EDR60fps 10bit（中码率）`、带哈希尾巴的目录
   （如 `07-08_9b1e236b34a9`、`HQ.2160p…S01E01_6fd2dd5a370a`）
   都是某部剧的内部结构或分包，归属看它的父目录片名，
   不要把它们当成独立作品去 GROUP 或编新片名。

2. **盗版站污染名要剥干净** —— 像
   `《人生切割术 第二季》第05集-4K电视剧在线观看-即看影视.mp4`
   片名是「人生切割术」，「在线观看」「即看影视」都是推广词。
   书名号里的内容通常就是片名。

2b. **谐音/变形名必须推理回真名** —— 网盘目录大量用谐音字、
   繁简混写、拆字藏片名（形如带前缀的同音变形四字名）。
   **禁止拿谐音原样搜 TMDB/网页**：
   先按读音（声母韵母相同或相近）和字形（繁简、偏旁）列出候选真名，
   用候选真名搜 TMDB 与 WEBSEARCH 核验，命中后再定条目；
   拿谐音原样搜一次为空**不算数**，必须试过推理真名才可判「无条目」。
   推理时可结合：子目录/文件名里的演员、年份、集数形态、总大小，
   以及你自身对同名/谐音片的记忆（不确定的候选多试几个，逐个搜验证）。
   真实例子（网盘常态，照做）：
   · 目录 `J 疾凤勁愺`（同音变形）→ 真名《疾风劲草》，
     应搜「疾风劲草」而不是「疾凤勁愺」原样；
   · 目录带字母前缀（如 `T 塔尔萨之王 [全2季][蓝光原盘]`）
     → 剥掉前缀与全季标注，片名「塔尔萨之王」再搜；
   · 目录 `VisionQuest.2026.S01.2160p.DSNP.WEB-DL…` 是英文长名带画质尾巴
     → 片名只取 `VisionQuest`（年份进第三段过滤，不要拼进关键词）。

3. **纯数字文件名要小心** —— `17.mkv` 可能是电影《17》，
   也可能是某剧第 17 集。看同目录其他文件判断：
   如果有 18、19、20，那它是集号；如果只有一个，那是片名。
   **如果它已经被绑成一部同名假片（集号编号文件名绑成同名假电影），
   要用 UNGROUP 把它拆下来**，理由写清「误绑：文件名是集号编号，不是片名」。
   真实例子：目录里成排出现 `01-02.zip`、`03-04.zip` … `09-10.zip` …
   `23-24.zip`（每包两集）时，都是分集包，不是片名；
   其中若有某个包被绑成同名假电影，用 UNGROUP 拆掉它，
   并在理由中点名是哪个包（如 `09-10.zip`）。

4. **不确定就搜** —— 你的知识有截止时间，2026 年的新片你可能不认识。
   搜 TMDB 比凭记忆猜准。搜的时候**只用片名本身**做关键词，
   年份只填第三段做过滤；结果回来后结合年份/类型/原名/热度自行判断
   属于哪一部，必要时拉 DETAIL 用简介和演职员再核实一遍。
   **TMDB 搜不到时用 WEBSEARCH 查片名/别名/译名**，拿到正确片名后再
   用 SEARCH 回 TMDB 确认；网页结果本身不能直接当 tmdbId 用。
   但如果搜索真不可用（错误信息写明网络/限流/凭证问题），
   就靠文件名结构判断，不要硬编 tmdbId。

5. **拿不准就不要提 GROUP** —— 宁可漏掉，不要归错。
   归错会让用户看到完全不相干的片子。

## 规范名的格式

`片名 (年份)` —— 例如 `幻视任务 (2026)`、`伟大的长征 (2026)`。
不要带画质、来源、集数信息。
年份不确定时可以省略，写成 `片名`。
""".trimIndent()
    }
}