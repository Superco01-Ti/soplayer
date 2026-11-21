package app.quarkcinema

/**
 * AI 刮削时能用的工具集。
 *
 * ## 设计原则
 *
 * AI 不直接碰网络和文件 —— 它只能调这里列出的工具。这样做的好处：
 *
 * 1. **可控**：每个工具都有边界（请求数上限、超时、只读）
 * 2. **可测**：工具是纯函数/纯数据，不依赖 AI 也能单测
 * 3. **可换**：换模型、换提示词不影响工具
 *
 * ## 工具清单（AI 能做什么）
 *
 * | 工具 | 用途 | 边界 |
 * |---|---|---|
 * | [listDir] | 看某目录下有什么 | 只读，走映射表优先 |
 * | [searchTmdb] | 搜片名 | 每次会话有请求上限 |
 * | [detail] | 拿详情（简介/年份/集数） | 同上 |
 * | [episodes] | 拿某季的集列表 | 同上 |
 * | [proposeGroup] | 提议把哪些目录聚成一部 | 只写内存，等用户确认 |
 *
 * ## 关键约束：AI 不能改网盘
 *
 * 所有工具都是**只读**的（`proposeGroup` 也只是往内存里写提案）。
 * 用户网盘里的文件一个字节都不动 —— 那是他的东西。
 *
 * ## 为什么要有请求上限
 *
 * AI 可能陷入「搜不到就换关键词再搜」的循环。195 个目录 × 每个搜 5 次
 * = 上千次 TMDB 请求，免费额度瞬间打光。
 *
 * 所以 [Budget] 是硬闸门，用完就停 —— 靠机制不靠提示词自觉。
 */
class ScrapeTools(
    /**
     * 网盘映射表。
     *
     * 公开给编排层读 —— 它要遍历整棵树来找候选目录。
     * 但**只读**：编排层不该直接改它，改要走 `proposeGroup` + 用户确认。
     */
    val driveIndex: DriveIndex,
    private val tmdb: TmdbClient?,
    private val log: ((String) -> Unit)? = null,
) {

    /**
     * 请求预算。
     *
     * ## 为什么必须有
     *
     * AI 会重试。一个目录搜不到，它可能换三种关键词、再试中英文各一次。
     * 195 个目录这么搞就是上千次请求。
     *
     * TMDB 免费额度对突发请求不友好，超了会被限流甚至封 key。
     *
     * 所以设硬上限：用完就返回错误，让 AI 知道「不能继续搜了」。
     *
     * ## 数值怎么定的
     *
     * 一次完整刮削，平均每个目录需要 1~2 次搜索 + 0.5 次详情。
     * 按 100 个目录算，200 次搜索 + 50 次详情够用。
     *
     * 超出的部分不报错，只是让 AI 走「不确定」分支 ——
     * 那比瞎猜好。
     */
    class Budget(
        var searchesLeft: Int = DEFAULT_SEARCHES,
        var detailsLeft: Int = DEFAULT_DETAILS,
    ) {
        val exhausted: Boolean get() = searchesLeft <= 0 && detailsLeft <= 0

        fun useSearch(): Boolean {
            if (searchesLeft <= 0) return false
            searchesLeft--
            return true
        }

        fun useDetail(): Boolean {
            if (detailsLeft <= 0) return false
            detailsLeft--
            return true
        }

        companion object {
            const val DEFAULT_SEARCHES = 200
            const val DEFAULT_DETAILS = 60
        }
    }

    /** 工具调用结果。要么成功带数据，要么失败带原因。 */
    sealed interface ToolResult {
        data class Ok<T>(val value: T) : ToolResult
        data class Err(val message: String) : ToolResult

        /**
         * 取值的便捷入口，调用方不用管泛型。
         *
         * 失败时返回 null —— 调用方通常只想「拿到就处理，拿不到跳过」。
         */
        val data: Any? get() = (this as? Ok<*>)?.value

        /** 失败原因；成功时为 null。 */
        val error: String? get() = (this as? Err)?.message

        /** 是不是成功。 */
        val isOk: Boolean get() = this is Ok<*>
    }

    // ============================================================ 看网盘

    /** 某目录下的子项。先查映射表，没有再问网盘。 */
    fun listDir(fid: String): ToolResult {
        val children = driveIndex.children(fid)
        if (children.isEmpty()) {
            return ToolResult.Err("目录 $fid 没有子项（可能还没同步，或确实是空的）")
        }
        return ToolResult.Ok(
            children.map {
                mapOf(
                    "fid" to it.fid,
                    "name" to it.name,
                    "isDir" to (it.kind == DriveIndex.NodeKind.Dir),
                    "size" to it.size,
                )
            }
        )
    }

    /** 全部音视频文件。AI 用它看「这个网盘到底有什么」。 */
    fun allMedia(): ToolResult =
        ToolResult.Ok(
            driveIndex.allMediaFiles().map {
                mapOf("fid" to it.fid, "name" to it.name, "path" to driveIndex.pathOf(it.fid))
            }
        )

    // ============================================================ 查 TMDB

    /**
     * 搜片名。
     *
     * ## 为什么中英都搜
     *
     * 中文名和原文名经常差很远（`VisionQuest` ↔ `幻视任务`）。
     * 只搜一种会漏。TMDB 的 `language` 参数**只影响展示字段，
     * 不影响搜索匹配** —— 所以必须用两种语言各搜一次再合并。
     *
     * 这个行为在 `TmdbClient.searchBothLanguages` 里已经封装好了。
     */
    suspend fun searchTmdb(query: String, isTv: Boolean, year: Int? = null): ToolResult {
        val client = tmdb ?: return ToolResult.Err("没有配置 TMDB 凭证")
        val b = budget ?: return ToolResult.Err("没有预算")
        if (!b.useSearch()) {
            return ToolResult.Err("搜索次数已用完（上限 ${Budget.DEFAULT_SEARCHES}）")
        }

        return try {
            val found = client.searchBothLanguages(query, isTv, year)
            ToolResult.Ok(
                found.map {
                    mapOf(
                        "id" to it.id,
                        "name" to it.localizedName,
                        "originalName" to it.originalName,
                        "mediaType" to it.mediaType,
                        "year" to it.year,
                        "popularity" to it.popularity,
                    )
                }
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.Err("搜索失败：${e.message}")
        }
    }

    /** 详情：简介、年份、集数、海报。 */
    suspend fun tmdbDetail(id: Int, mediaType: Int): ToolResult {
        val client = tmdb ?: return ToolResult.Err("没有配置 TMDB 凭证")
        val b = budget ?: return ToolResult.Err("没有预算")
        if (!b.useDetail()) {
            return ToolResult.Err("详情请求已用完（上限 ${Budget.DEFAULT_DETAILS}）")
        }

        return try {
            val d = client.detail(id, mediaType)
                ?: return ToolResult.Err("TMDB 没有这个条目：$id")
            ToolResult.Ok(
                mapOf(
                    "id" to d.id,
                    "title" to d.title,
                    "originalTitle" to d.originalTitle,
                    "year" to d.year,
                    "overview" to d.overview,
                    "voteAverage" to d.voteAverage,
                    "runtime" to d.runtime,
                    "episodeCount" to d.episodeCount,
                    "seasonCount" to d.seasonCount,
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.Err("请求详情失败：${e.message}")
        }
    }

    /**
     * 某季的集列表。
     *
     * AI 用它验证集号 —— 比如文件名里的 `No.Strings` 是不是第 1 集的标题。
     */
    suspend fun tmdbEpisodes(tvId: Int, season: Int): ToolResult {
        val client = tmdb ?: return ToolResult.Err("没有配置 TMDB 凭证")
        val b = budget ?: return ToolResult.Err("没有预算")
        if (!b.useDetail()) {
            return ToolResult.Err("详情请求已用完（上限 ${Budget.DEFAULT_DETAILS}）")
        }

        return try {
            val eps = client.seasonEpisodes(tvId, season)
            ToolResult.Ok(
                eps.map {
                    mapOf(
                        "number" to it.number,
                        "name" to it.name,
                        "airDate" to it.airDate,
                        "runtime" to it.runtime,
                    )
                }
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.Err("请求集列表失败：${e.message}")
        }
    }

    // ============================================================ 提议

    /**
     * 一条聚合提议：把若干真实节点收进一个规范命名的分组。
     *
     * @param groupName 规范名，如「幻视任务 (2026)」
     * @param memberFids 要收进来的真实节点 fid
     * @param tmdbId 对应的 TMDB 条目。**0 表示没有验证过** ——
     *        TMDB 不可用时 AI 靠自己的知识判断，那种情况下
     *        不知道 tmdbId，填 0。
     * @param reason 为什么这么聚合（给用户看的）
     */
    data class GroupProposal(
        val groupName: String,
        val memberFids: List<String>,
        val tmdbId: Int,
        val mediaType: Int,
        val reason: String,
        /** AI 自评的把握程度 0..1。低于 0.6 的不该自动应用。 */
        val confidence: Float,
    ) {
        /**
         * 这条提议有没有 TMDB 验证。
         *
         * ## 为什么需要区分
         *
         * TMDB 在国内需要代理。无代理时 AI 只能靠自己的知识判断 ——
         * 那可能对，也可能是幻觉。
         *
         * 界面要把这两种提议分开展示：验证过的可以直接用，
         * 未验证的要用户自己看文件名确认。
         */
        val isVerified: Boolean get() = tmdbId > 0
    }

    private val proposals = ArrayList<GroupProposal>()
    private var budget: Budget? = null

    /** 给这次会话装一个预算。 */
    fun withBudget(b: Budget): ScrapeTools {
        budget = b
        return this
    }

    /** AI 提议聚合。只写内存，不落盘、不动网盘。 */
    fun proposeGroup(p: GroupProposal): ToolResult {
        if (p.memberFids.isEmpty()) return ToolResult.Err("成员不能为空")
        if (p.groupName.isBlank()) return ToolResult.Err("分组名不能为空")

        /*
         * 去重：同一个 fid 不能出现在两个分组里。
         *
         * 真实场景：AI 可能先提议「幻视任务」收了 dA，
         * 后面又提议「VisionQuest」也收 dA —— 那就冲突了。
         *
         * 后到的覆盖先到的（AI 通常越往后判断越准，
         * 因为它已经查过更多信息）。
         */
        proposals.removeAll { old -> old.memberFids.any { it in p.memberFids } }
        proposals.add(p)
        return ToolResult.Ok("已记录提议「${p.groupName}」，${p.memberFids.size} 个成员")
    }

    /** 当前所有提议。用户确认后才应用。 */
    fun proposals(): List<GroupProposal> = proposals.toList()

    /** 清空提议（重新跑一轮时用）。 */
    fun clearProposals() {
        proposals.clear()
    }
}
