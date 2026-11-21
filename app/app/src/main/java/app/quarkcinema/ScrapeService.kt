package app.quarkcinema

/**
 * 刮削编排：三级降级链。
 *
 * ## 降级链（核心设计）
 *
 * 资源命名质量参差，识别必须分级，能停在前面就绝不往下走。
 * 每往下一级，代价和不确定性都更高。
 *
 * ```
 * 第 1 级  目录名锁定剧集 → 单集只认集数，不再单独刮削
 * 第 2 级  逐集用单集文件名识别
 * 第 3 级  标记待改名，提示用户自行重命名
 * ```
 *
 * 第 1 级是主力。真实资源里绝大多数剧集目录属于这两种：
 *
 * | 形态 | 例子 | 处理 |
 * |---|---|---|
 * | 目录有剧名，单集有集数 | `谷雨/谷雨.S01E01.mkv` | 目录定剧，文件名只取集号 |
 * | 目录有剧名，单集只有纯数字 | `伟大的长征/01.mkv` | 目录定剧，序号当集号 |
 *
 * **关键收益**：一次目录级匹配解决整部剧，24 集只需 1 次 TMDB 请求，
 * 而不是 24 次。
 *
 * ## 为什么搜索用函数类型注入而不是直接传 TmdbClient
 *
 * 单测时塞一个假实现进去，完全不碰网络。这样「集数分配」「置信度判定」
 * 「降级路径」这些真正容易出错的逻辑能被秒级验证，
 * 而不是靠装机点一遍。
 */
class ScrapeService(
    /**
     * 搜索函数。
     *
     * @param query 候选片名
     * @param tv    true 搜剧集，false 搜电影
     * @param year  年份，用于消歧
     */
    private val search: suspend (query: String, tv: Boolean, year: Int?) -> List<TmdbClient.Candidate>,
    private val store: ScrapeStore,
) {

    companion object {
        /**
         * 逐集识别时探测几个文件。
         *
         * 3 个足够：同一部剧的集名高度相似，2 个指向同一条目就能定。
         * 24 集全探是 24 次请求，完全没必要。
         */
        private const val PROBE_COUNT = 3

        /**
         * 按配置造一个 Service；**没配 key 时返回 null**。
         *
         * ## 为什么用 null 而不是「返回一个空实现的 Service」
         *
         * 空实现会让调用方写出「调了但什么都没发生」的代码 ——
         * 那种代码看着能跑，实际什么都不做，排查时最难。
         *
         * 返回 null 逼调用方显式处理「刮削没开」这个状态
         * （不显示识别区、不发请求），意图清楚。
         *
         * ## 为什么工厂放这里
         *
         * 「有没有 key / 用 v3 还是 v4」是凭证层的事，不该散到 UI。
         * 收在 companion 里，UI 只问一句「能不能用」。
         */
        fun createOrNull(
            config: ScrapeConfig,
            storeDir: java.io.File,
            log: ((String) -> Unit)? = null,
        ): ScrapeService? {
            val key = config.tmdbApiKey
            if (key.isBlank()) return null

            val tmdb = TmdbClient(key)
            return ScrapeService(
                search = { query, tv, year ->
                    /*
                     * 走两轮语言搜索。
                     *
                     * 单轮（只有 zh-CN）会漏掉「中文译名与文件名差太远」的情况：
                     * 比如文件名是 `VisionQuest`，zh-CN 返回 `幻视任务` ——
                     * 靠 original_name 能命中，但有些冷门条目中文轮压根搜不到。
                     */
                    val raw = tmdb.searchBothLanguages(query, tv, year)
                    /*
                     * 排序在 Service 层做（它有自己的 score/rank 实现），
                     * 这里只返回原始候选。但 TmdbClient 也有一份排序 ——
                     * 那份是给直接调用方用的，两条路径共用同一套打分规则，
                     * 见两个类里各自的 score()。
                     */
                    raw
                },
                store = ScrapeStore(storeDir, log),
            )
        }
    }

    // ============================================================ 输入输出

    /** 一个待识别的媒体文件。 */
    data class FileInput(
        val fid: String,
        val name: String,
    )

    /** 一个待识别的目录。 */
    data class DirInput(
        val fid: String,
        val name: String,
        /** 目录下的媒体文件（已过滤掉非音视频）。 */
        val files: List<FileInput>,
    )

    /** 置信度。 */
    enum class Confidence { HIGH, MEDIUM, LOW }

    /** 一部剧里某一集的归属。 */
    data class EpisodeAssignment(
        val fileFid: String,
        val fileName: String,
        val season: Int,
        val episode: Int,
    )

    /** 刮削结果。 */
    sealed interface Outcome {
        /**
         * 识别成功。
         *
         * @param fromCache 是否来自绑定表（没发网络请求）
         */
        data class Matched(
            val tmdbId: Int,
            val tmdbName: String,
            val mediaType: Int,
            val season: Int?,
            val episodes: List<EpisodeAssignment>,
            val confidence: Confidence,
            val fromCache: Boolean,
        ) : Outcome

        /**
         * 需要用户改名。
         *
         * @param reason      给用户看的原因
         * @param suggestions 建议的改名值（可能是空的）
         */
        data class NeedsRename(
            val reason: String,
            val suggestions: List<String> = emptyList(),
        ) : Outcome

        /** 网络/接口不可用。和「识别失败」要区分开 —— 这种该重试而不是改名。 */
        data class Failed(val message: String) : Outcome
    }

    // ============================================================ 主流程

    /**
     * 识别一个目录。
     *
     * 顺序：
     *   ① 查绑定表（名字没变就直接用）
     *   ② 目录名锁定剧集
     *   ③ 逐集识别
     *   ④ 让用户改名
     */
    suspend fun scrapeDirectory(input: DirInput): Outcome {
        // ① 缓存命中且名字没变
        store.loadSeries(input.fid)?.let { cached ->
            if (cached.dirName == input.name || cached.manual) {
                return Outcome.Matched(
                    tmdbId = cached.tmdbId,
                    tmdbName = cached.tmdbName,
                    mediaType = cached.mediaType,
                    season = cached.season,
                    episodes = assignEpisodes(input.files, cached.season ?: 1),
                    confidence = if (cached.manual) Confidence.HIGH else Confidence.MEDIUM,
                    fromCache = true,
                )
            }
            /*
             * 名字变了 → 旧绑定作废。
             *
             * 这正是「改名后刷新可重刮」的实现点：fid 不变但名字变了，
             * 说明用户改了名（可能改对了），必须重新识别。
             * 删掉旧记录，继续往下走完整流程。
             */
            store.removeSeries(input.fid)
        }

        if (input.files.isEmpty()) {
            return Outcome.NeedsRename("这个目录里没有可识别的音视频文件")
        }

        // ② 目录名锁定剧集
        val byDir = matchDirectoryName(input)
        if (byDir != null) {
            val (cand, conf) = byDir
            store.saveSeries(
                ScrapeStore.SeriesBinding(
                    dirFid = input.fid,
                    dirName = input.name,
                    mediaType = cand.mediaType,
                    tmdbId = cand.id,
                    tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                    season = null,
                    confidence = when (conf) {
                        Confidence.HIGH -> 1f
                        Confidence.MEDIUM -> 0.6f
                        Confidence.LOW -> 0.3f
                    },
                    manual = false,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            return Outcome.Matched(
                tmdbId = cand.id,
                tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                mediaType = cand.mediaType,
                season = null,
                episodes = assignEpisodes(input.files, 1),
                confidence = conf,
                fromCache = false,
            )
        }

        // ③ 逐集识别
        val byFiles = matchByFiles(input)
        if (byFiles != null) {
            val (cand, conf) = byFiles
            /*
             * 逐集识别成功 → **回写目录级绑定**。
             *
             * 这样下次进来直接命中缓存，不用再逐集搜一遍。
             * 相当于「第 2 级补出了第 1 级缺的信息」。
             */
            store.saveSeries(
                ScrapeStore.SeriesBinding(
                    dirFid = input.fid,
                    dirName = input.name,
                    mediaType = cand.mediaType,
                    tmdbId = cand.id,
                    tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                    season = null,
                    confidence = 0.5f,
                    manual = false,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            return Outcome.Matched(
                tmdbId = cand.id,
                tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                mediaType = cand.mediaType,
                season = null,
                episodes = assignEpisodes(input.files, 1),
                confidence = conf,
                fromCache = false,
            )
        }

        // ④ 让用户改名
        return Outcome.NeedsRename(
            reason = "无法从目录名或文件名识别出是哪部片",
            suggestions = buildSuggestions(input),
        )
    }

    // ============================================================ 第 1 级：目录名

    private suspend fun matchDirectoryName(
        input: DirInput,
    ): Pair<TmdbClient.Candidate, Confidence>? {
        val parsed = NameParser.parseDir(input.name)
        if (parsed.isEmpty) return null

        /*
         * 判断是剧集还是电影。
         *
         * 判据：目录下**多个**媒体文件 → 剧集（一部电影不会拆成多个文件，
         * 除非是分段，那种情况下面 further 会按集数解析失败、退回让用户处理）。
         * 单个 → 优先当电影，但如果文件名里有季集标记，仍按剧集处理。
         */
        val tv = input.files.size > 1 ||
            input.files.any { NameParser.parseFile(it.name).hasEpisodeMark }

        for (query in parsed.candidates) {

            val found = try {
                search(query, tv, parsed.year)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "搜索「$query」异常：${e.message}")
                continue
            }
            if (found.isEmpty()) continue

            val ranked = rankCandidates(query, parsed.year, found)
            val best = ranked.firstOrNull() ?: continue
            val conf = decideConfidence(query, parsed.year, ranked)
            if (conf == Confidence.LOW) continue
            return best to conf
        }
        return null
    }

    // ============================================================ 第 2 级：逐集

    /**
     * 逐集识别。
     *
     * ## 只探前几个，不探全部
     *
     * 24 集每集都搜 = 24 次请求。而同一部剧的集名高度相似，
     * 前 3 个里只要有 2 个指向同一条目，基本就能定。
     *
     * ## 指向不同条目时不强行合并
     *
     * 那说明目录里混了不同剧，硬合并只会更错。直接返回 null 交给下一级。
     */
    private suspend fun matchByFiles(
        input: DirInput,
    ): Pair<TmdbClient.Candidate, Confidence>? {
        val probes = input.files.take(PROBE_COUNT)
        val votes = HashMap<Int, Pair<TmdbClient.Candidate, Int>>()

        for (file in probes) {
            val parsed = NameParser.parseFile(file.name)
            for (query in parsed.candidates) {
                val found = try {
                    // 单集文件名的候选里如果有季集标记，按剧集搜；否则先按剧集
                    // （因为目录级都失败的场景，多半是剧集目录）
                    search(query, true, parsed.year)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    continue
                }
                if (found.isEmpty()) continue

                val ranked = rankCandidates(query, parsed.year, found)
                val best = ranked.firstOrNull() ?: continue
                if (decideConfidence(query, parsed.year, ranked) == Confidence.LOW) continue

                val prev = votes[best.id]
                votes[best.id] = if (prev == null) best to 1 else prev.first to prev.second + 1
                break
            }
        }

        if (votes.isEmpty()) return null

        // 得票最多的那个
        val top = votes.values.maxByOrNull { it.second } ?: return null
        val (cand, count) = top

        /*
         * 得票要求：
         *   · 只有 1 个可探测文件时，1 票即可（没法交叉验证）
         *   · 多个时可探测文件，至少 2 票或过半
         */
        val needed = if (probes.size <= 1) 1 else minOf(2, probes.size)
        if (count < needed) return null

        val conf = if (count >= probes.size && probes.size >= 2) Confidence.HIGH else Confidence.MEDIUM
        return cand to conf
    }

    // ============================================================ 集数分配

    /**
     * 把文件列表分配成第几季第几集。
     *
     * ## 三种文件名形态
     *
     * ```
     * 谷雨.S01E01.mkv        有完整标记 → 直接取
     * 伟大的长征 第02集.mkv   有中文标记 → 直接取
     * 01.mkv                 纯数字    → 靠序列判断
     * ```
     *
     * ## 纯数字的判断（关键）
     *
     * `01.mkv` 是第 1 集，但 `1920.mp4` 可能是分辨率。
     * 单个文件分不出来 —— **必须看整个序列**：
     *
     * ```
     * 01, 02, 03, ...       连续递增 → 是集号
     * 1920, 1080            不连续   → 不是集号
     * ```
     *
     * 判据用「去重排序后是否构成步长为 1 的等差序列」。
     */
    internal fun assignEpisodes(files: List<FileInput>, defaultSeason: Int): List<EpisodeAssignment> {
        if (files.isEmpty()) return emptyList()

        /*
         * 第一遍：能直接解析出集号的先解析。
         */
        val direct = HashMap<String, Pair<Int, Int>>() // fid -> (season, episode)
        val bare = ArrayList<Pair<FileInput, Int>>()   // 纯数字待定

        for (f in files) {
            val p = NameParser.parseFile(f.name)
            if (p.hasEpisodeMark && p.episode != null) {
                direct[f.fid] = (p.season ?: defaultSeason) to p.episode
            } else if (p.bareNumber != null) {
                bare.add(f to p.bareNumber)
            }
        }

        /*
         * 第二遍：纯数字的按序列判断。
         *
         * 只有当它们构成连续序列时才当集号 —— 这是防
         * `1920/1080` 被误判的关键。
         */
        val bareIsEpisodes = looksLikeEpisodeSequence(bare.map { it.second })

        val out = ArrayList<EpisodeAssignment>(files.size)
        for (f in files) {
            /*
             * 必须是 if / else if，不能是两个独立 if。
             *
             * 独立写的话：一个文件同时命中了 `direct`（有明确标记）
             * 又被 `bareIsEpisodes` 判断覆盖时，会被 **add 两次** ——
             * 表现为界面上同一集出现两遍。
             */
            val d = direct[f.fid]
            if (d != null) {
                out.add(EpisodeAssignment(f.fid, f.name, d.first, d.second))
            } else if (bareIsEpisodes) {
                val idx = bare.indexOfFirst { it.first.fid == f.fid }
                if (idx >= 0) {
                    out.add(EpisodeAssignment(f.fid, f.name, defaultSeason, bare[idx].second))
                }
            }
        }
        return out
    }

    /**
     * 一组数字看起来像不像集号序列。
     *
     * ## 判据
     *
     * ```
     * 去重排序后，相邻差值是否都为 1
     * ```
     *
     * - `[1,2,3,4]`     → 是
     * - `[1,3,5]`       → 不是（跳号，可能是别的编号体系）
     * - `[1920,1080]`   → 不是
     * - `[1]`           → 是（单个无法判断，倾向认为是 ——
     *                      因为纯数字文件名最常见的就是集号）
     *
     * 跳号的情况真实存在（缺集），所以放宽一档：允许**最多 30% 的跳号**，
     * 但差值不能超过 3。全跳号的（差值 100+）肯定不是集号。
     */
    internal fun looksLikeEpisodeSequence(numbers: List<Int>): Boolean {
        if (numbers.isEmpty()) return false
        if (numbers.size == 1) {
            // 单个：数值合理就当集号（1~200 之间，集数不会更多）
            return numbers[0] in 1..200
        }

        val sorted = numbers.distinct().sorted()

        // 全部在合理集号范围内
        if (sorted.any { it < 1 || it > 200 }) return false

        // 相邻差值
        val gaps = sorted.zipWithNext { a, b -> b - a }
        if (gaps.any { it > 3 }) return false
        if (gaps.any { it <= 0 }) return false

        // 允许少量跳号：正常步长（1）占多数即可
        val normal = gaps.count { it == 1 }
        return normal * 2 >= gaps.size
    }

    /**
     * 生成改名建议。
     *
     * 用户自己能看懂才有意义 —— 所以给的是「把文件夹改成什么」，
     * 不是「请提供 TMDB ID」。
     */
    private fun buildSuggestions(input: DirInput): List<String> {
        val parsed = NameParser.parseDir(input.name)
        val out = ArrayList<String>()

        val base = parsed.primary
        if (!base.isNullOrBlank()) {
            // 目录名本身就不差，可能是别名问题，建议补年份
            out.add("$base (${parsed.year ?: "年份"})")
        }

        /*
         * 从文件名里找线索：如果单集文件名解析出的候选比目录名更完整，
         * 建议用那个。
         */
        val fromFile = input.files.firstNotNullOfOrNull { f ->
            NameParser.parseFile(f.name).primary?.takeIf { it.isNotBlank() }
        }
        if (!fromFile.isNullOrBlank() && fromFile != base) {
            out.add(fromFile)
        }

        return out.distinct().take(3)
    }

    // ============================================================ 打分与置信度

    /**
     * 按分数排序候选。
     *
     * 分数用 [TmdbClient.score] 的同一套规则 —— 这里重复实现一份
     * 是为了 [ScrapeService] 不依赖具体的 TmdbClient 实例（可注入）。
     */
    internal fun rankCandidates(
        query: String,
        year: Int?,
        candidates: List<TmdbClient.Candidate>,
    ): List<TmdbClient.Candidate> {
        return candidates.sortedByDescending { score(query, year, it) }
    }

    internal fun score(query: String, year: Int?, c: TmdbClient.Candidate): Double {
        var s = 0.0
        val q = normalize(query)
        val orig = normalize(c.originalName)
        val local = normalize(c.localizedName)

        when {
            orig == q -> s += 100
            local == q -> s += 95
            orig.contains(q) || q.contains(orig) -> s += 50
            local.contains(q) || q.contains(local) -> s += 45
        }

        if (year != null && c.year != null) {
            val diff = kotlin.math.abs(year - c.year)
            s += when {
                diff == 0 -> 40.0
                diff <= 1 -> 20.0
                else -> -30.0
            }
        }

        s += (c.popularity.coerceIn(0.0, 1000.0) / 100.0).coerceAtMost(10.0)
        return s
    }

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("""[\s._\-:：·，,。！!？?'"（）()\[\]【】]"""), "")

    /**
     * 判定置信度。
     *
     * ## 为什么需要这一层
     *
     * 搜索结果几乎总有东西。搜「伟大的长征」可能返回一堆不相干的剧，
     * 最上面那个分数也不低。如果不设阈值，会**自信地给出错误答案** ——
     * 那比「识别不出来」更糟：用户不知道是错的，还以为系统认对了。
     *
     * ## 判据
     *
     * ```
     * 高：分数 ≥ 140（名字精确 + 年份命中）
     * 中：分数 ≥ 95（名字精确，但没年份可验证）且与第二名拉开差距
     * 低：其余，或者第一名和第二名咬得太近
     * ```
     *
     * 「咬得太近」= 分差 < 15。两个候选分数差不多，说明信号不足，
     * 这种情况猜错概率高，交给用户。
     */
    internal fun decideConfidence(
        query: String,
        year: Int?,
        ranked: List<TmdbClient.Candidate>,
    ): Confidence {
        if (ranked.isEmpty()) return Confidence.LOW

        val first = score(query, year, ranked[0])

        // 名字完全没匹配上，不管分数多少都不行
        val q = normalize(query)
        val nameHit = ranked[0].let {
            normalize(it.originalName) == q || normalize(it.localizedName) == q
        }
        if (!nameHit) {
            // 只有互相包含算弱命中
            val weak = ranked[0].let {
                normalize(it.originalName).contains(q) || q.contains(normalize(it.originalName)) ||
                    normalize(it.localizedName).contains(q) || q.contains(normalize(it.localizedName))
            }
            if (!weak) return Confidence.LOW
        }

        // 分差检查
        if (ranked.size >= 2) {
            val second = score(query, year, ranked[1])
            if (first - second < 15) return Confidence.LOW
        }

        return when {
            first >= 140 -> Confidence.HIGH
            first >= 95 -> Confidence.MEDIUM
            else -> Confidence.LOW
        }
    }
}
