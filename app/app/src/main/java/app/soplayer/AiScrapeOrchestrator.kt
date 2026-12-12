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
            return Outcome(emptyList(), 0, 0)
        }

        val batches = candidates.chunked(BATCH_SIZE)
        var rounds = 0
        var failed = 0

        for ((i, batch) in batches.withIndex()) {
            try {
                rounds += converse(batch)
            } catch (e: CancellationException) {
                return Outcome(tools.proposals(), rounds, failed, cancelled = true)
            } catch (e: Exception) {
                log?.invoke("第 ${i + 1} 批失败：${e.message}")
                failed++
            }
            onProgress(i + 1, batches.size, "第 ${i + 1}/${batches.size} 批")
        }

        return Outcome(tools.proposals(), rounds, failed)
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

        for (node in tools.driveIndex.all()) {
            if (node.kind != DriveIndex.NodeKind.Dir) continue
            val children = tools.driveIndex.children(node.fid)
            val media = children.filter { it.isMedia }
            if (media.isEmpty()) continue

            /*
             * 只看「本层直接有视频」的目录。
             *
             * 视频全在子目录里的（`剧名/4K SDR/01.mkv`）是正常结构，
             * 交给传统识别的目录级逻辑。
             */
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
            out.add(
                DirSummary(
                    fid = node.fid,
                    name = node.name,
                    videoNames = media.take(MAX_NAMES_PER_DIR).map { it.name },
                    videoCount = media.size,
                    boundTitle = bound?.first ?: "",
                    boundTmdbId = bound?.second ?: 0,
                )
            )
        }

        /*
         * 按名字长度排序 —— 名字越短越可能是规范的片名，
         * 那些交给传统识别更省。长的（带一堆推广词）才是 AI 的活。
         *
         * 只取前 MAX_DIRS 个，防止一次跑几千个目录把额度打光。
         */
        return out
            .sortedByDescending { it.name.length }
            .take(MAX_DIRS)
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
    )

    /**
     * 对一批目录跑一轮多轮对话。
     *
     * @return 用掉的轮数
     */
    private suspend fun converse(batch: List<DirSummary>): Int {
        val messages = ArrayList<AiClient.Message>()
        messages.add(AiClient.Message(AiClient.Message.Role.SYSTEM, SYSTEM_PROMPT))
        messages.add(
            AiClient.Message(
                AiClient.Message.Role.USER,
                buildBatchPrompt(batch),
            )
        )

        var rounds = 0
        while (rounds < MAX_ROUNDS) {
            rounds++

            val completion = client.complete(
                messages = messages,
                maxTokens = RESPONSE_TOKENS,
            )
            val reply = completion.text.trim()
            if (reply.isBlank()) break

            val actions = parseActions(reply)

            /*
             * 没有工具调用 → AI 判断完了。
             *
             * 不强制要求 DONE —— 有些模型会省略，那时只要没动作
             * 就当结束，避免死循环。
             */
            if (actions.isEmpty()) break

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

            messages.add(
                AiClient.Message(
                    AiClient.Message.Role.USER,
                    "工具结果：\n$results\n\n继续，或输出 DONE 结束。",
                )
            )
        }

        return rounds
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
            appendLine("目录名：${d.name}")
            appendLine("视频数：${d.videoCount}")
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
                "目录 ${a.fid} 内容：\n" + list.take(30).joinToString("\n") {
                    "  ${it["name"]}"
                }
            } else {
                r.error ?: "读取失败"
            }
        }

        is Action.Search -> {
            val r = tools.searchTmdb(a.query, a.isTv, a.year)
            if (r.isOk) {
                @Suppress("UNCHECKED_CAST")
                val list = r.data as List<Map<String, Any?>>
                if (list.isEmpty()) {
                    "搜索「${a.query}」没有结果"
                } else {
                    "搜索「${a.query}」结果：\n" + list.take(5).joinToString("\n") {
                        "  id=${it["id"]} ${it["name"]} (${it["year"]}) 类型=${it["mediaType"]}"
                    }
                }
            } else {
                r.error ?: "搜索失败"
            }
        }

        is Action.Detail -> {
            val r = tools.tmdbDetail(a.tmdbId, a.mediaType)
            if (r.isOk) {
                @Suppress("UNCHECKED_CAST")
                val m = r.data as Map<String, Any?>
                "id=${a.tmdbId} 标题=${m["title"]} 年份=${m["year"]} 集数=${m["episodeCount"]}"
            } else {
                r.error ?: "详情失败"
            }
        }

        is Action.Group -> {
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

        /** 最多处理多少个目录（防止一次跑几千个把额度打光）。 */
        private const val MAX_DIRS = 120

        /** 每个目录最多带几个视频名给 AI 看。 */
        private const val MAX_NAMES_PER_DIR = 6

        /** 单批最多几轮对话。防止 AI 陷入死循环。 */
        private const val MAX_ROUNDS = 6

        /** 回复的 token 上限。 */
        private const val RESPONSE_TOKENS = 1200

        private val SYSTEM_PROMPT = """
你是影视资源识别助手。任务：从混乱的网盘目录名判断影视作品，并把属于同一部的目录归为一组。

## 你能用的动作（每行一个，不要加别的格式）

LOOK <fid>
  查看某个目录的完整内容

SEARCH <关键词> | tv 或 movie | <年份或留空>
  搜索 TMDB。中文名和英文名都值得试。
  注意：这个工具可能因为网络原因失败，那时会返回错误信息。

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
  用于「原生把不相干的几个目录并成了一部」的情况。

DONE
  判断完了

## 三种提议怎么选

| 情况 | 用哪个 |
|---|---|
| 几个目录本该是同一部，但还没绑在一起 | GROUP |
| 某个目录**认错了**，应该是另一部 | REBIND |
| 几个目录**被错误地并成了一部**，实际互不相干 | UNGROUP |

**注意：你只是提议，不会直接改动任何数据。** 用户会逐条看过再决定接受哪些。

## 重要：TMDB 可能不可用

SEARCH 和 DETAIL 可能返回「网络失败」或「没有配置」。

**这种情况下不要放弃** —— 用你自己的知识判断：

- 你认识这部作品 → 照样输出 GROUP，把握度给 0.5~0.7
- 你不认识 → 看目录结构和文件名形态判断是不是同一部，
  把握度给 0.3~0.5，理由里写明「仅凭文件名结构推断，未验证」

**但 tmdbId 字段不能瞎填。** 没有 TMDB 结果时：
- 你确定知道它的 TMDB id → 填
- 不确定 → 填 0，并在理由里说明「无 TMDB 条目」

填 0 的提议会被单独标记，用户能看到「这条没验证过」。

## 判断要点

1. **同一部剧的不同版本要合并** —— 不同画质、不同来源的同一部剧是同一个作品。
   例如「4K HDR 高码率」和「4K SDR」是同一部剧的两个版本。

2. **盗版站污染名要剥干净** —— 像
   `《人生切割术 第二季》第05集-4K电视剧在线观看-即看影视.mp4`
   片名是「人生切割术」，「在线观看」「即看影视」都是推广词。
   书名号里的内容通常就是片名。

3. **纯数字文件名要小心** —— `17.mkv` 可能是电影《17》，
   也可能是某剧第 17 集。看同目录其他文件判断：
   如果有 18、19、20，那它是集号；如果只有一个，那是片名。

4. **不确定就搜** —— 你的知识有截止时间，2026 年的新片你可能不认识。
   搜 TMDB 比凭记忆猜准。但如果搜索不可用，就靠文件名结构判断。

5. **拿不准就不要提 GROUP** —— 宁可漏掉，不要归错。
   归错会让用户看到完全不相干的片子。

## 规范名的格式

`片名 (年份)` —— 例如 `幻视任务 (2026)`、`伟大的长征 (2026)`。
不要带画质、来源、集数信息。
年份不确定时可以省略，写成 `片名`。
""".trimIndent()
    }
}