package app.soplayer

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
    /**
     * 查某个目录当前绑到了哪部作品（作品名, tmdbId）。
     *
     * ## 为什么要注入而不是直接 new ScrapeStore
     *
     * `ScrapeStore` 要 Context/目录，而 ScrapeTools 在 JVM 单测里也要能构造。
     * 用闭包注入：线上传真实 store 查询，单测传个 lambda 就行。
     *
     * ## 为什么 AI 需要它（关键）
     *
     * AI 要能提议「改绑 / 拆开」，前提是知道**当前认成了什么**。
     * 不给这个信息，它看到 `火旺` 目录只知道名字，无法判断
     * 原生把它认成了《火旺》还是《火旺 旧版》—— 也就无从纠正。
     */
    private val bindingLookup: ((String) -> Pair<String, Int>?)? = null,
    private val log: ((String) -> Unit)? = null,
    /**
     * 网页搜索客户端。
     *
     * ## 为什么注入而不是在工具里 new
     *
     * 它需要当前 AiConfig（判断是不是 DeepSeek、拿 key），
     * 而 ScrapeTools 本身不持有 AiConfig —— 和 TMDB 同样靠注入。
     * JVM 单测里不传就是没这个工具，返回明确的未启用错误。
     */
    private val webSearch: WebSearchClient? = null,
    /**
     * 待确认提议存储。
     *
     * ## 为什么注入
     *
     * 提议生成即落盘（见 [PendingProposalsStore]），
     * 未勾选的下次刮削还能再提给用户看 —— 不再是「关掉就没了」。
     * 不传（单测）时退化为纯内存行为，不影响测试。
     */
    private val pendingStore: PendingProposalsStore? = null,
) {

    /** 查目录的当前绑定；没绑或没注入返回 null。 */
    fun bindingOf(dirFid: String): Pair<String, Int>? = bindingLookup?.invoke(dirFid)

    /** 最近一次 TMDB 失败的人话版（无失败返回 null）。供编排层校验 AI 理由。 */
    fun lastTmdbFailureDescribe(): String? = tmdb?.lastFailure?.describe()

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
        /**
         * 网页搜索次数。
         *
         * ## 为什么单独立项（不能和 TMDB 搜索共用一个计数）
         *
         * DeepSeek 官方搜索按次计费（5 元/1000 次），
         * 免费源虽不花钱但会被限流。两种来源的成本和限流完全不同，
         * 混在一起就没法单独熔断。
         *
         * 一轮刮削里网页核验主要用于「TMDB 搜不到的别名/译名」，
         * 量级远小于 TMDB 搜索。给 40 次足够覆盖，
         * 又不会因为 AI 反复查同一片名把额度打光。
         */
        var webSearchesLeft: Int = DEFAULT_WEB_SEARCHES,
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

        fun useWebSearch(): Boolean {
            if (webSearchesLeft <= 0) return false
            webSearchesLeft--
            return true
        }

        companion object {
            const val DEFAULT_SEARCHES = 200
            const val DEFAULT_DETAILS = 60
            const val DEFAULT_WEB_SEARCHES = 40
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
            if (found.isEmpty()) {
                val f = client.lastFailure
                if (f != null) {
                    ToolResult.Err("搜索无结果：${f.describe()}。${searchHint(f)}")
                } else {
                    ToolResult.Err("搜索「$query」无结果（TMDB 返回空列表）")
                }
            } else ToolResult.Ok(
                found.map {
                    mapOf(
                        "id" to it.id,
                        "name" to it.localizedName,
                        "originalName" to it.originalName,
                        "mediaType" to it.mediaType,
                        "year" to it.year,
                        "popularity" to it.popularity,
                        "posterPath" to it.posterPath,
                        "genreIds" to it.genreIds,
                    )
                }
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val f = client.lastFailure
            ToolResult.Err(
                if (f != null) "搜索失败：${f.describe()}。${searchHint(f)}"
                else "搜索失败：${e.message ?: e::class.java.simpleName}"
            )
        }
    }

    /**
     * 网页搜索：核验别名/译名/年份。
     *
     * ## 什么时候用（提示词也会写）
     *
     * TMDB 搜不到时再用——查这片的中文名、英文名、别名是什么，
     * 拿到正确片名后回 TMDB 用 SEARCH 重新查条目。
     * 直接用片名搜，不要带年份画质等修饰词。
     *
     * ## 来源标注
     *
     * 每条结果带 `source`（deepseek-search / duckduckgo / bing），
     * AI 和日志能看出这次核验走了哪条路。
     */
    suspend fun webSearch(query: String, count: Int = 5): ToolResult {
        val client = webSearch ?: return ToolResult.Err("网页搜索未启用")
        val b = budget ?: return ToolResult.Err("没有预算")
        if (!b.useWebSearch()) {
            return ToolResult.Err("网页搜索次数已用完（上限 ${Budget.DEFAULT_WEB_SEARCHES}）")
        }
        return try {
            when (val r = client.search(query, count)) {
                is WebSearchClient.WebOutcome.Ok -> ToolResult.Ok(
                    r.hits.map {
                        mapOf(
                            "title" to it.title,
                            "url" to it.url,
                            "snippet" to it.snippet,
                            "summary" to it.summary,
                            "source" to it.source,
                        )
                    }
                )
                is WebSearchClient.WebOutcome.Failed ->
                    ToolResult.Err("网页搜索失败：${r.message}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.Err("网页搜索失败：${e.message ?: e::class.java.simpleName}")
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
            if (d == null) {
                val f = client.lastFailure
                ToolResult.Err(
                    when (f) {
                        is TmdbClient.FetchFailure.NotFound ->
                            "TMDB 无此条目（$id，type=$mediaType）：${f.describe()}。" +
                                "换用另一类型重试过仍无，或 id 选错了；请用 SEARCH 重新查候选，不要直接判 TMDB 不可用。"
                        is TmdbClient.FetchFailure.Auth ->
                            "TMDB 凭证被拒：${f.describe()}。这是 key 问题，不是条目问题。"
                        is TmdbClient.FetchFailure.RateLimited ->
                            "TMDB 限流：${f.describe()}。短暂等待后可重试。"
                        is TmdbClient.FetchFailure.Network,
                        is TmdbClient.FetchFailure.ServerError ->
                            "TMDB 暂时不可达：${f.describe()}。可降级用已有知识判断，但 tmdbId 不要瞎填。"
                        null -> "TMDB 没有这个条目：$id（type=$mediaType）"
                    }
                )
            } else ToolResult.Ok(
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
                    "genreIds" to d.genreIds,
                    "showType" to d.showType,
                    "posterPath" to d.posterPath,
                    "cast" to d.cast.map {
                        mapOf(
                            "name" to it.name,
                            "character" to it.character,
                        )
                    },
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val f = client.lastFailure
            ToolResult.Err(
                if (f != null) "请求详情失败：${f.describe()}"
                else "请求详情失败：${e.message ?: e::class.java.simpleName}"
            )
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

    /** 按 TMDB 失败分类给 AI 一句可执行的下一步提示。 */
    private fun searchHint(f: TmdbClient.FetchFailure): String = when (f) {
        is TmdbClient.FetchFailure.NotFound ->
            "这多半是片名写法或语言不对；只用片名本身重试，不要带年份、画质、季集等词。"
        is TmdbClient.FetchFailure.Auth ->
            "这是凭证问题，先去设置里检查 TMDB key；重试搜片名不会变好。"
        is TmdbClient.FetchFailure.RateLimited ->
            "限流了，稍后再搜；不要连环重试。"
        is TmdbClient.FetchFailure.ServerError,
        is TmdbClient.FetchFailure.Network ->
            "这是网络/服务端问题；只搜片名再试一次，仍失败就只用片名本身再搜，不要加修饰词。"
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
        /**
         * 这条提议要做什么。
         *
         * ## 为什么需要区分类型（Master 要求：AI 能提议删增改）
         *
         * 早先只有「合并」一种 —— 但原生识别会出错，AI 的价值恰恰在
         * 于能指出「这个认错了」。只有合并的话，认错的作品 AI 动不了。
         *
         * 三种动作都**只是提议**，用户确认后才写绑定：
         * · [Kind.MERGE]  几个目录本该是同一部 → 合并
         * · [Kind.UNGROUP] 一个目录被拆错了 → 拆开（丢弃该作品的绑定）
         * · [Kind.REBIND] 认成了别的作品 → 改绑到正确的
         */
        val kind: Kind = Kind.MERGE,
    ) {
        enum class Kind {
            /** 合并：把几个目录归成一部作品。 */
            MERGE,
            /** 拆开：原生把本该分属不同作品的目录并成了一部，提议拆散。 */
            UNGROUP,
            /** 改绑：认成了 A，实际是 B。 */
            REBIND,
        }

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
        /*
         * 生成即落盘到待确认队列。
         *
         * 用户没勾选/关掉面板后内存态会被清，但盘上记录保留，
         * 下次刮削并回来再提给用户看（见 AiScrapeOrchestrator.run 的并入）。
         * 落盘失败只记日志，不影响本轮提议展示。
         */
        runCatching {
            pendingStore?.mergeIn(
                listOf(
                    PendingProposalsStore.Pending(
                        groupName = p.groupName,
                        memberFids = p.memberFids,
                        tmdbId = p.tmdbId,
                        mediaType = p.mediaType,
                        reason = p.reason,
                        confidence = p.confidence,
                        kind = p.kind.name,
                        createdAt = System.currentTimeMillis(),
                    )
                )
            )
        }.onFailure { e ->
            log?.invoke("待确认提议落盘失败：${e.message}")
        }
        return ToolResult.Ok("已记录提议「${p.groupName}」，${p.memberFids.size} 个成员")
    }

    /** 当前所有提议。用户确认后才应用。 */
    fun proposals(): List<GroupProposal> = proposals.toList()

    /**
     * 把盘上未确认的历史提议并回当前内存（本轮新提议去重优先）。
     *
     * ## 为什么必须在编排层收尾做
     *
     * 内存提议是本轮 AI 新产的；盘上是往轮没勾选的。
     * 两者按成员 fid 去重：本轮已覆盖的成员，历史组自动让位；
     * 本轮没覆盖的，未勾选组原样并回，再次交给用户确认。
     *
     * ## 过时组必须过滤（真机踩到）
     *
     * 历史组生成后，成员可能已经被正确绑定（手动确认、原生重扫、
     * 或用户在别处处理过）。这时并回它只会重复提一个已解决的问题，
     * 还会显示错误的结论（如旧的「无条目」）。
     * 判据：成员目录当前已绑到任一已验证条目（tmdbId>0），
     * 或历史组的目标与当前绑定一致 → 视为已处理，跳过并从盘上删掉；
     * 未验证历史组若成员已正确绑定的，同样作废。
     */
    fun mergePendingFromStore(): Int {
        val store = pendingStore ?: return 0
        val pending = runCatching { store.loadAll() }.getOrDefault(emptyList())
        if (pending.isEmpty()) return 0
        val covered = proposals.flatMap { it.memberFids }.toSet()
        var added = 0
        val staleKeys = HashSet<String>()
        for (p in pending) {
            val proposal = p.toProposal()
            if (proposal.memberFids.any { it in covered }) continue
            if (proposals.any { old -> old.memberFids.any { it in proposal.memberFids } }) continue
            /*
             * 已处理过滤：成员已绑到已验证条目 → 历史组作废并删盘。
             * UNGROUP 历史组除外：它提议拆开，成员若仍绑着才有意义，
             * 不能因为「已绑定」就过滤掉——正相反，它就是冲着绑定来的。
             */
            val membersAlreadyBound = proposal.kind != GroupProposal.Kind.UNGROUP &&
                proposal.memberFids.isNotEmpty() &&
                proposal.memberFids.all { fid ->
                    val b = bindingLookup?.invoke(fid)
                    b != null && b.second > 0
                }
            if (membersAlreadyBound) {
                staleKeys.add(p.key)
                log?.invoke("丢弃已处理的历史提议：${proposal.groupName}（成员已正确绑定）")
                continue
            }
            proposals.add(proposal)
            added++
        }
        if (staleKeys.isNotEmpty()) {
            runCatching { store.removeKeys(staleKeys) }
                .onFailure { e -> log?.invoke("删过时待确认记录失败：${e.message}") }
        }
        return added
    }

    /** 用户已接受并落盘的组：从待确认盘上删掉。 */
    fun forgetPending(proposalsToForget: List<GroupProposal>) {
        val store = pendingStore ?: return
        val keys = proposalsToForget.map { p ->
            PendingProposalsStore.Pending(
                groupName = p.groupName,
                memberFids = p.memberFids,
                tmdbId = p.tmdbId,
                mediaType = p.mediaType,
                reason = p.reason,
                confidence = p.confidence,
                kind = p.kind.name,
                createdAt = 0L,
            ).key
        }.toSet()
        runCatching { store.removeKeys(keys) }
            .onFailure { e -> log?.invoke("删待确认记录失败：${e.message}") }
    }

    /**
     * 清空内存提议（重新跑一轮时用）。
     *
     * 注意：只清内存，不清盘 —— 盘上是用户还没确认的待确认队列，
     * 下次刮削会并回来。真正删盘上记录只走 [forgetPending]。
     */
    fun clearProposals() {
        proposals.clear()
    }
}
