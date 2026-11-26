package app.quarkcinema

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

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
    /**
     * 查详情（用于同名候选消歧）。
     *
     * ## 为什么是可选闭包
     *
     * 大多数匹配用不到它，只有「多个同名候选分不出来」时才调。
     * 注入而不是直接 new TmdbClient：Service 不认识网络层，
     * 单测也能塞假实现。
     *
     * null = 没有详情能力 → 消歧退回热度判断。
     */
    private val detailOf: (suspend (id: Int, mediaType: Int) -> TmdbClient.Detail?)? = null,
    /**
     * 拉某部剧的季列表。用来按年份匹配季号（综艺）。
     *
     * null = 没有这个能力 → 一律当第 1 季（老行为）。
     */
    private val seasonsOf: (suspend (tvId: Int) -> List<TmdbClient.SeasonInfo>)? = null,
) {

    companion object {
        /**
         * 目录名里的 4 位年份。
         *
         * 用来判断「这属于第几季」（综艺按年份排季）：
         * `披荆斩棘2025` → 2025 → TMDB 的 S5。
         *
         * 边界用 `(?<!\d)` / `(?!\d)` 而不是 `\b`：中文紧邻数字时
         * `\b` 不成立（`披荆斩棘2025` 里「棘」和「2」之间没有词边界），
         * 用 \b 会漏掉最常见的中文命名。
         */
        private val YEAR_IN_NAME = Regex("""(?<!\d)(19\d{2}|20\d{2})(?!\d)""")

        /**
         * 逐集识别时探测几个文件。
         *
         * 3 个足够：同一部剧的集名高度相似，2 个指向同一条目就能定。
         * 24 集全探是 24 次请求，完全没必要。
         */
        private const val PROBE_COUNT = 3

        /**
         * 集数消歧的容差。
         *
         * TMDB 的集数偶尔落后于实际（连载中、特别篇、分集重剪），
         * 差几集不该否决。177 集的文件对 210 集的动画版，
         * 余量充足；对 30 集的真人剧则差得远，不会误选。
         */
        private const val EPISODE_TOLERANCE = 10

        /**
         * 逐文件兜底时的并发度。
         *
         * ## 为什么需要（真机卡死）
         *
         * 散装合集动辄上百个文件（「来自：云收藏」133 个），
         * 每个都要搜一次 TMDB。串行跑实测十几分钟没有进展。
         *
         * 取 4 和目录扫描的 [LibraryScanner.SCAN_CONCURRENCY] 一致：
         * TMDB 免费额度对突发请求不友好，开太大会被限流。
         *
         * 注意只并发**网络搜索**，写库仍串行 ——
         * [ScrapeStore] 的 map + batchDepth 不是线程安全的。
         */
        internal const val FLAT_EACH_CONCURRENCY = 4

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
                detailOf = { id, mediaType -> tmdb.detail(id, mediaType) },
                seasonsOf = { tvId -> tmdb.tvSeasons(tvId) },
            )
        }
    }

    // ============================================================ 输入输出

    /** 一个待识别的媒体文件。 */
    data class FileInput(
        val fid: String,
        val name: String,
        /**
         * 这个文件所在目录的名字（相对源的根）。
         *
         * ## 为什么要带（画质识别）
         *
         * 画质标签常只写在**目录**上，文件名里没有：
         *
         * ```
         * 伟大的长征/4K SDR/02.mkv      ← 画质在「4K SDR」这一层
         * 余红旧事/4K 高码率 HDR/01.zip
         * ```
         *
         * 只拿文件名去解析会全变成「未知画质」，用户在
         * 「3 个版本」弹窗里根本没法区分该选哪个。
         *
         * 空串表示未提供（解析时退回只看文件名）。
         */
        val dirHint: String = "",
    )

    /** 一个待识别的目录。 */
    data class DirInput(
        val fid: String,
        val name: String,
        /** 目录下的媒体文件（已过滤掉非音视频）。 */
        val files: List<FileInput>,
        /** 来源资源源 id，写绑定时落进去，供海报墙播放时找回源。 */
        val sourceId: String = SourceRegistry.QUARK_ID,
    )

    /** 置信度。 */
    enum class Confidence { HIGH, MEDIUM, LOW }

    /** 一部剧里某一集的归属。 */
    data class EpisodeAssignment(
        val fileFid: String,
        val fileName: String,
        val season: Int,
        val episode: Int,
        /** 文件所在目录名（画质标签常写在这里）。 */
        val dirHint: String = "",
        /**
         * 综艺分段标记（上/中/下/纯享版/花絮…）。
         *
         * 同一期里的不同片段。有它时 UI 要显示成独立条目，
         * 不能并成同一集的多个画质版本 —— 否则用户点播放
         * 不知道会播正片还是花絮。
         */
        val partHint: String? = null,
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
    suspend fun scrapeDirectory(input: DirInput, ignoreCache: Boolean = false): Outcome {
        // ① 缓存命中且名字没变
        //
        // ignoreCache=true 用于「长按海报→重新识别」：用户明确要求重扫，
        // 这时必须重新问 TMDB，不能拿旧绑定敷衍。
        if (!ignoreCache) {
            store.loadSeries(input.fid)?.let { cached ->
                if (cached.dirName == input.name || cached.manual) {
                return Outcome.Matched(
                    tmdbId = cached.tmdbId,
                    tmdbName = cached.tmdbName,
                    mediaType = cached.mediaType,
                    season = cached.season,
                    episodes = assignEpisodes(input.files, cached.season ?: 1),
                    /*
                     * 置信度从存下来的浮点值还原，**不要**写死 MEDIUM。
                     *
                     * ## 一个真机才暴露的 bug
                     *
                     * 早先是 `if (cached.manual) HIGH else MEDIUM` ——
                     * 结果 VisionQuest 第一次识别是 HIGH（分数 141），
                     * 第二次进来命中缓存变成 MEDIUM，界面上多出
                     * 一个「可能有误」标签。
                     *
                     * 用户看到的是：同一部剧，第一次认对了，再进来
                     * 突然说「可能有误」—— 会以为系统不稳定。
                     *
                     * 正确做法是把当初判定的置信度存下来、取出来，
                     * 缓存不该改变结论。
                     */
                    confidence = when {
                        cached.manual -> Confidence.HIGH
                        cached.confidence >= 0.9f -> Confidence.HIGH
                        cached.confidence >= 0.5f -> Confidence.MEDIUM
                        else -> Confidence.LOW
                    },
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
        }

        if (input.files.isEmpty()) {
            return Outcome.NeedsRename("这个目录里没有可识别的音视频文件")
        }

        // ② 目录名锁定剧集
        val byDir = matchDirectoryName(input)
        if (byDir != null) {
            val (cand, conf) = byDir
            /*
             * 先定「这属于第几季」，再算集分配。
             *
             * ## 为什么不能一律第 1 季（真机：披荆斩棘2025）
             *
             * 综艺的季在 TMDB 里按年份排：
             * ```
             * S1 第 1 季 2021 / S5 2025 / S6 2026
             * ```
             * 目录名「披荆斩棘2025」里的年份是 2025，原代码把
             * `defaultSeason` 写死成 1，于是 2025 那季被标成第 1 季 ——
             * 用户看到的季号是错的，选季标签也点不对。
             *
             * 用目录名里的年份去 TMDB 季列表里找对应季号。
             * 找不到（普通剧集没有年份季名）就退回 1，行为不变。
             */
            val seasonNum = resolveSeason(input.name, cand.id, cand.mediaType)
            val eps = assignEpisodes(input.files, seasonNum)
            store.saveSeries(
                ScrapeStore.SeriesBinding(
                    dirFid = input.fid,
                    dirName = input.name,
                    mediaType = cand.mediaType,
                    tmdbId = cand.id,
                    tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                    season = if (seasonNum != 1) seasonNum else null,
                    confidence = when (conf) {
                        Confidence.HIGH -> 1f
                        Confidence.MEDIUM -> 0.6f
                        Confidence.LOW -> 0.3f
                    },
                    manual = false,
                    updatedAt = System.currentTimeMillis(),
                    sourceId = input.sourceId,
                    episodes = eps.map {
                        ScrapeStore.SeriesBinding.EpisodeAssignment(
                            fileFid = it.fileFid,
                            fileName = it.fileName,
                            season = it.season,
                            episode = it.episode,
                            dirHint = it.dirHint,
                            partHint = it.partHint,
                        )
                    },
                )
            )
            return Outcome.Matched(
                tmdbId = cand.id,
                tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                mediaType = cand.mediaType,
                season = null,
                episodes = eps,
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
            val seasonNum = resolveSeason(input.name, cand.id, cand.mediaType)
            val eps = assignEpisodes(input.files, seasonNum)
            store.saveSeries(
                ScrapeStore.SeriesBinding(
                    dirFid = input.fid,
                    dirName = input.name,
                    mediaType = cand.mediaType,
                    tmdbId = cand.id,
                    tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                    season = if (seasonNum != 1) seasonNum else null,
                    confidence = 0.5f,
                    manual = false,
                    updatedAt = System.currentTimeMillis(),
                    sourceId = input.sourceId,
                    episodes = eps.map {
                        ScrapeStore.SeriesBinding.EpisodeAssignment(
                            fileFid = it.fileFid,
                            fileName = it.fileName,
                            season = it.season,
                            episode = it.episode,
                            dirHint = it.dirHint,
                            partHint = it.partHint,
                        )
                    },
                )
            )
            return Outcome.Matched(
                tmdbId = cand.id,
                tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                mediaType = cand.mediaType,
                season = null,
                episodes = eps,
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

    /**
     * 识别一组「散装文件」—— 没有有意义的目录名可用。
     *
     * ## 场景（真机）
     *
     * 1. **根目录**直接放着 `The.Voyeours.2021.1080p.mp4`，
     *    而根目录叫「我的网盘」，拿它搜 TMDB 只会得到噪音。
     * 2. **「来自：云收藏」**里有 58 个散装 .mp4，一个子目录都没有 ——
     *    目录名也搜不出东西（见下面「为什么不直接用目录名」）。
     *
     * 唯一可用的信号是**文件名**。
     *
     * ## 为什么不直接用目录名
     *
     * 「云收藏」这三个字本身也是可以拿去搜的，但搜出来是噪音。
     * 而它下面 58 个视频文件各自的名字才是真信号。
     *
     * 所以散装场景一律绕过目录名，直接按文件名识别。
     *
     * ## 做法
     *
     * 逐个文件解析 → 解析出的候选去搜 → 第一个达到中等置信度的就定案，
     * 其余文件**全部绑到同一作品**（它们是同一层的散装视频）。
     *
     * ## 已知局限
     *
     * 如果这一层是**电影合集**（10 个不相关的片子平铺），
     * 只能识别出第一个，其余都归到它名下。这是错的，
     * 但比全部丢失强 —— 记在天花板里。
     *
     * @return true 表示识别成功并已写绑定
     */
    suspend fun scrapeFlat(files: List<FileInput>, dirFid: String = "0"): Boolean {
        if (files.isEmpty()) return false

        for (f in files) {
            val parsed = NameParser.parseFile(f.name)
            for (q in parsed.candidates) {
                if (q.isBlank()) continue

                val found = try {
                    /*
                     * 剧集还是电影。
                     *
                     * 散装视频**默认当电影** —— 根目录或收藏夹里
                     * 平铺着一个视频，最常见的就是一部电影。
                     * 只有文件名里明确有季集标记时才按剧集搜。
                     */
                    search(q, parsed.hasEpisodeMark, parsed.year)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    continue
                }
                if (found.isEmpty()) continue

                val ranked = rankCandidates(q, parsed.year, found)
                val best = ranked.firstOrNull() ?: continue
                if (decideConfidence(q, parsed.year, ranked) == Confidence.LOW) continue

                store.saveSeries(
                    ScrapeStore.SeriesBinding(
                        dirFid = dirFid,
                        dirName = best.localizedName.ifEmpty { best.originalName },
                        mediaType = best.mediaType,
                        tmdbId = best.id,
                        tmdbName = best.localizedName.ifEmpty { best.originalName },
                        season = null,
                        confidence = 0.6f,
                        manual = false,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
                return true
            }
        }
        return false
    }

    /**
     * 逐文件识别「散装目录」里的每个视频。
     *
     * ## 为什么不能用 [scrapeFlat]
     *
     * `scrapeFlat` 找到第一个匹配就停，把所有文件归到那一个作品。
     * 那个设计只适用于「这一层只有一部片」的情况（比如根目录）。
     *
     * 但真实场景里有大量**混装目录**：
     *
     * ```
     * 来自：云收藏/                 ← 58 个文件，58 部不同的片
     *   ├── 《人生切割术 第二季》第05集-...mp4
     *   ├── 《偷窥者2021》恐怖片HD...mp4
     *   ├── 《喜剧之王·单口季》全集...mp4
     *   └── ...
     * ```
     *
     * 用 `scrapeFlat` 会把 58 部片全挂到《人生切割术》名下 ——
     * 用户点开看到 58 个资源，全是无关的片子。
     *
     * ## 做法：每个文件独立一条 FileBinding
     *
     * `ScrapeStore` 本来就有单集级绑定（`FileBinding`），
     * 之前一直没用上。混装目录正是它的用途：
     * 一个文件 → 一个 tmdbId，互不影响。
     *
     * ## 成本
     *
     * 每个文件最多 2 次搜索（中英各一次）。58 个文件 = 上百次请求。
     * 所以调用方要限流（见 LibraryScanner 的 [MAX_FLAT_FILES]）。
     *
     * ## 纯数字文件名：不能一刀切跳过
     *
     * ### 一类：纯数字是**集号**
     *
     * ```
     * 伟大的长征/4K SDR/
     *   ├── 01.mkv
     *   ├── 02.mkv
     *   └── 03.mkv          ← 它们是同一部剧的分集
     * ```
     *
     * 拿 `17` 去搜 TMDB 会瞎猜出「十七岁」，`09` 搜出 `(09)`，
     * `12` 搜出「12怒汉：大审判」—— 真机全部踩到。
     *
     * ### 二类：纯数字本身就是**片名**
     *
     * ```
     * 2012.mp4    → TMDB id=14161  《2012》（2009，灾难片）
     * 731.mp4     → TMDB id=1321624《731》（2025）
     * 1917.mp4    → 《1917》
     * ```
     *
     * 这些都是真片子，跳过就永远看不到。
     *
     * ### 怎么区分
     *
     * 看**同一批文件里**有没有别的线索：
     *
     * | 情况 | 判定 |
     * |---|---|
     * | 只有这一个纯数字文件 | 当片名，去搜 |
     * | 多个纯数字且构成连续序列（01,02,03） | 是集号，全跳过 |
     * | 多个纯数字但互不相干（2012, 731） | 各自当片名 |
     *
     * 序列判断复用 [looksLikeEpisodeSequence] —— 那套规则已经在
     * 集数分配里验证过了。
     *
     * @return 成功识别的文件数
     */
    suspend fun scrapeFlatEach(
        files: List<FileInput>,
        onProgress: suspend (done: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
        sourceId: String = SourceRegistry.QUARK_ID,
    ): Int {
        if (files.isEmpty()) return 0

        /*
         * 先算出「哪些纯数字是集号」。
         *
         * 只对纯数字文件做序列判断 —— 有片名的文件不参与，
         * 否则 `01.mkv` + `某剧.S01E05.mkv` 这种混合目录会被误判。
         *
         * ## 为什么不用 [looksLikeEpisodeSequence]
         *
         * 那个方法是为**集数分配**写的，判据是「能不能当集号」，
         * 对单个数字默认返回 true（`numbers[0] in 1..200`）。
         *
         * 但这里问的是另一个问题：**这个数字是集号还是片名？**
         *
         * ```
         * [2012, 731]  → 两个都是片名，不能当集号
         * [1917]       → 单个也是片名
         * [01,02,03]   → 集号
         * ```
         *
         * 判据不同，不能复用。
         */
        val bareNumbers = files.mapNotNull { f ->
            val p = NameParser.parseFile(f.name)
            /*
             * 用 shape 判断，不用 `bareNumber != null` 反推。
             *
             * 那是分层改造的意义：形态在解析层就定下来了，
             * 调用方按形态分支，不用猜。
             */
            if (p.shape == NameParser.Parsed.Shape.BareNumber) f.fid to p.bareNumber else null
        }.mapNotNull { (fid, n) -> if (n != null) fid to n else null }
        val episodeFids = episodeNumbersAmong(bareNumbers.map { it.second })
            .let { eps -> bareNumbers.filter { it.second in eps }.map { it.first }.toSet() }

        var ok = 0
        val idx = java.util.concurrent.atomic.AtomicInteger(0)
        /*
         * 并发搜索，串行落库。
         *
         * ## 为什么要并发（真机卡死）
         *
         * 这里原来是纯串行 for 循环。散装合集动辄上百个文件
         * （实测「来自：云收藏」133 个），每个都要搜一次 TMDB ——
         * 串行跑十几分钟没有进展，用户以为卡死。
         *
         * 并发度取 [FLAT_EACH_CONCURRENCY] = 4，和目录扫描那边一致：
         * TMDB 免费额度对突发请求不友好，开太大会被限流。
         *
         * ## 为什么不能连写库一起并发
         *
         * [ScrapeStore.batch] 是 `batchDepth` 计数 + 内存 map，
         * 并发调用会互相踩（`persist` 里遍历 map 时被改 → 崩）。
         * 所以只把**网络搜索**放进并发，结果收回来再串行写。
         */
        val gate = Semaphore(FLAT_EACH_CONCURRENCY)
        val results = coroutineScope {
            files.map { f ->
                async {
                    gate.withPermit {
                        val done = idx.incrementAndGet()
                        onProgress(done, files.size, f.name)
                        matchOneFlat(f, episodeFids, sourceId)
                    }
                }
            }.awaitAll()
        }

        for (r in results) {
            if (r == null) continue
            store.saveFile(r)
            ok++
        }
        return ok
    }

    /**
     * 识别单个散装文件，返回要写的绑定（认不出返回 null）。
     *
     * 纯函数式：只读 store 之外的状态、不发写操作 ——
     * 这样才能安全地并发调用（见 [scrapeFlatEach]）。
     */
    private suspend fun matchOneFlat(
        f: FileInput,
        episodeFids: Set<String>,
        sourceId: String,
    ): ScrapeStore.FileBinding? {
        val parsed = NameParser.parseFile(f.name)

        /*
         * 判定为集号的纯数字文件跳过。
         *
         * 它们的正确归属由**目录级识别**决定（整个目录当一部剧），
         * 不该在这里单独识别。
         */
        if (f.fid in episodeFids) return null

        /*
         * 待搜的候选名。
         *
         * ## 纯数字片名要手动补一个候选（真机踩过）
         *
         * `NameParser` 对「整名是数字」返回**空候选** ——
         * 那是刻意的：它不知道 `01` 是集号还是片名，
         * 交给调用方判断（见 [Parsed.shape] == BareNumber）。
         *
         * 但这里已经判定过「不是集号」，那它就只能是片名
         * （`2012.mp4` / `731.mp4` / `1917.mp4`）。
         * 不补这个候选，这类片子永远搜不到。
         */
        val queries = when (parsed.shape) {
            NameParser.Parsed.Shape.BareNumber ->
                listOfNotNull(parsed.bareNumber?.toString())
            else -> parsed.candidates
        }

        var hit: TmdbClient.Candidate? = null
        for (q in queries) {
            if (q.isBlank()) continue
            val found = try {
                search(q, parsed.hasEpisodeMark, parsed.year)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                continue
            }
            if (found.isEmpty()) continue

            val ranked = rankCandidates(q, parsed.year, found)
            val best = ranked.firstOrNull() ?: continue
            if (decideConfidence(q, parsed.year, ranked) == Confidence.LOW) continue
            hit = best
            break
        }

        val found = hit ?: return null
        return ScrapeStore.FileBinding(
            fileFid = f.fid,
            fileName = f.name,
            mediaType = found.mediaType,
            tmdbId = found.id,
            tmdbName = found.localizedName.ifEmpty { found.originalName },
            season = parsed.season ?: 1,
            episode = parsed.episode ?: 1,
            confidence = 0.6f,
            manual = false,
            updatedAt = System.currentTimeMillis(),
            sourceId = sourceId,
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
            var conf = decideConfidence(query, parsed.year, ranked)

            /*
             * 同名分歧兜底。
             *
             * 判 LOW 多半是「多个候选名字一样、分差太小」。这时别急着丢，
             * 用集数看看谁装得下这些文件 —— 这是产品层面真正该用的信号。
             * 消歧不出来就维持 LOW（绝不为了「认出来」而随便猜一个）。
             */
            if (conf == Confidence.LOW && ranked.size >= 2) {
                val picked = disambiguateByEpisodeCount(ranked, input.files)
                if (picked != null) {
                    return picked to Confidence.MEDIUM
                }
            }

            if (conf == Confidence.LOW) continue
            return best to conf
        }
        return null
    }

    /**
     * 同名候选的集数消歧。
     *
     * ## 解决什么问题
     *
     * TMDB 里常有多部同名作品，名字分一样、分差 < 15，
     * [decideConfidence] 会判 LOW 直接丢弃 ——
     * 真机：《凡人修仙传》既有动画版（210 集，id=106449），
     * 又有真人剧（30 集，id=243224），两条名字完全相同，
     * 结果整部剧刮不出来。
     *
     * ## 判据：文件里的最大集号落在哪个候选的集数范围内
     *
     * 用户下了一堆 `S01E177.mkv` 这样的文件 → 他要的是 210 集的动画版，
     * 不是 30 集的真人剧。这比「热度谁高选谁」更硬：
     * 热度会变，但「177 集放不进 30 集的版本」是确定的。
     *
     * ## 成本
     *
     * 只对前 [PROBE_COUNT] 个候选查详情，且只在同名分歧时触发 ——
     * 绝大多数刮削完全不会走到这里。
     *
     * @return 选出的候选；判不出来返回 null（调用方退回原逻辑）
     */
    private suspend fun disambiguateByEpisodeCount(
        ranked: List<TmdbClient.Candidate>,
        files: List<FileInput>,
    ): TmdbClient.Candidate? {
        val detail = detailOf ?: return null
        if (ranked.size < 2) return null

        /*
         * 从文件名解析最大集号。
         *
         * 只看有 SxxEyy 标记的（有明确集号），
         * 纯数字文件名也认（bareNumber），但要求它们确实像集号序列。
         */
        val episodes = files.mapNotNull { f ->
            val p = NameParser.parseFile(f.name)
            p.episode ?: p.bareNumber
        }.filter { it in 1..10000 }
        if (episodes.isEmpty()) return null
        val maxEpisode = episodes.maxOrNull() ?: return null

        /*
         * 查前几个候选的集数，找能覆盖最大集号的。
         *
         * 只查 tv（剧集）；电影的 episodeCount 是 null，跳过。
         */
        for (cand in ranked.take(PROBE_COUNT)) {
            if (!cand.isTv) continue
            val d = try {
                detail(cand.id, cand.mediaType)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val total = d?.episodeCount ?: continue
            if (total <= 0) continue
            /*
             * 能覆盖 → 选它。
             *
             * 留一点余量（total + 10）：有些剧集号会超过 TMDB 的记录
             * （连载中、特别篇），差个几集不该因此否决。
             */
            if (maxEpisode <= total + EPISODE_TOLERANCE) {
                DevLog.i(
                    "Scrape",
                    "集数消歧：${cand.localizedName}(${cand.id}) $total 集覆盖第 $maxEpisode 集 → 选中",
                )
                return cand
            }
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
         * ## 必须按目录分组判（真机回归）
         *
         * 一部剧常按画质分目录，每个目录里各有自己的一套集号：
         *
         * ```
         * 4K SDR/  02.mkv 03.mkv 05(4).mkv 26(3).mkv 42.mkv
         * 4K HDR/  02.mkv 03.mkv 05(4).mkv 26(3).mkv 42.mkv
         * ```
         *
         * 混在一起判：数字翻倍、跨度极大 → 判成「不是集号」，
         * 整部剧一集都解析不出来（真机上就是详情页空列表）。
         *
         * 分组判则每个目录各自成立 —— 同一集在两个目录各有一份，
         * 正好聚合成「多个版本」，这才是详情页要的结构。
         */
        val bareByDir = bare.groupBy { it.first.dirHint }
        val bareIsEpisodesByDir = bareByDir.mapValues { (_, list) ->
            looksLikeEpisodeSequence(list.map { it.second })
        }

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
                out.add(
                    EpisodeAssignment(
                        fileFid = f.fid,
                        fileName = f.name,
                        season = d.first,
                        episode = d.second,
                        dirHint = f.dirHint,
                        /*
                         * 综艺分段（真机：披荆斩棘 62 个文件）。
                         *
                         * 「第1期上/中/下、纯享版、花絮、彩蛋」全都是
                         * episode=1，但内容不同。带上标记后 UI 才能
                         * 把它们显示成独立条目，而不是「第1集的 8 个版本」。
                         */
                        partHint = NameParser.parsePartHint(f.name),
                    )
                )
            } else if (bareIsEpisodesByDir[f.dirHint] == true) {
                val idx = bare.indexOfFirst { it.first.fid == f.fid }
                if (idx >= 0) {
                    out.add(
                        EpisodeAssignment(
                            fileFid = f.fid,
                            fileName = f.name,
                            season = defaultSeason,
                            episode = bare[idx].second,
                            dirHint = f.dirHint,
                            // 纯数字文件不会有分段词，但保持一致性
                            partHint = NameParser.parsePartHint(f.name),
                        )
                    )
                }
            }
        }
        return out
    }

    /**
     * 从目录名里的年份推断「这是第几季」。
     *
     * ## 为什么要这个（真机：披荆斩棘2025）
     *
     * 综艺的季号不能靠「目录里有几个季」数出来 —— 用户手里可能
     * 只有 2025 那一季，而它在 TMDB 是 S5。一律当第 1 季会让
     * 季标签、集号全错位。
     *
     * ## 判据
     *
     * 目录名里的 4 位年份（`披荆斩棘2025` → 2025），拿去和 TMDB
     * 的季列表匹配（季名 `2025` 或首播日期 2025-xx-xx）。
     *
     * 匹配不到就返回 1 —— 普通剧集没有年份季名，行为保持不变。
     *
     * ## 成本
     *
     * 一次 `tvSeasons` 请求。只在**目录名含 4 位年份且是剧集**时才发，
     * 其余情况直接返回 1，不增加常规刮削的请求量。
     */
    internal suspend fun resolveSeason(dirName: String, tvId: Int, mediaType: Int): Int {
        if (mediaType != 3) return 1
        val year = YEAR_IN_NAME.find(dirName)?.groupValues?.get(1)?.toIntOrNull() ?: return 1
        // 年份得像个影视年份（1950~2100），避免把「1080」当年份
        if (year !in 1950..2100) return 1
        val fetch = seasonsOf ?: return 1
        return try {
            val seasons = fetch(tvId)
            val hit = seasonByYear(seasons, year) ?: return 1
            DevLog.i("Scrape", "季号：${dirName} → S$hit（按年份 $year 匹配）")
            hit
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            1
        }
    }

    /**
     * 按年份找季号。
     *
     * 判据优先级：
     * 1. 季名就是年份（综艺最常见：`S5` 名字就叫 `2025`）
     * 2. 季名含年份
     * 3. 首播日期年份
     *
     * 找不到返回 null，调用方退回默认季。
     */
    internal fun seasonByYear(seasons: List<TmdbClient.SeasonInfo>, year: Int): Int? {
        if (year <= 0 || seasons.isEmpty()) return null
        seasons.firstOrNull { it.name.trim() == year.toString() }?.let { return it.number }
        seasons.firstOrNull { it.name.contains(year.toString()) }?.let { return it.number }
        seasons.firstOrNull { it.airDate?.startsWith(year.toString()) == true }?.let { return it.number }
        return null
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

        // 全部落在合理集号范围内（`1920x1080` 这类早被 parseFile 挡住，
        // 这里只兜住 `1500` 那种离谱值）
        if (sorted.any { it < 1 || it > 200 }) return false

        /*
         * 至少要有**一对待相邻的**集号。
         *
         * ## 为什么不再要求「整体连续」（真机回归）
         *
         * 真实分集常严重跳号：`02 03 05 09 26 39 42`（缺集、多画质目录
         * 各留一份）。要求整体连续会把整部剧判死，详情页一集都不显示。
         *
         * 但也不能全放开 —— `[1, 50, 100]` 更像「三个不同编号的散装片」
         * 而不是一部剧的分集。所以留一条最低门槛：至少有一对差 ≤ 2。
         *
         * 上面 `02/03` 这种相邻对几乎总是存在（发布组按顺序压的），
         * 而 `[1,50,100]` 一对都没有。
         */
        val hasAdjacentPair = sorted.zipWithNext { a, b -> b - a }.any { it <= 2 }
        return hasAdjacentPair
    }

    /**
     * 判断一组纯数字里，哪些**确实是集号**（而不是片名）。
     *
     * ## 和 [looksLikeEpisodeSequence] 的区别
     *
     * 那个回答「这些数字能不能当集号」，用于集数分配。
     * 这个回答「这些数字里哪些是集号、哪些是片名」，用于散装文件识别。
     *
     * ## 判据（真机数据支撑）
     *
     * ```
     * [01, 02, 03, 04]      → 全是集号（连续序列）
     * [2012, 731]           → 都不是（跨度大，互不相干）
     * [1917]                → 不是（单个数字，倾向当片名）
     * [1, 2, 3, 731]        → 1/2/3 是集号，731 不是
     * ```
     *
     * ## 为什么单个数字不算集号
     *
     * `1917.mp4`、`2012.mp4`、`731.mp4` 都是真电影名。
     * 而「目录里只有一个纯数字文件」的情况，那更可能是某部片
     * （而不是一部只有一集的剧）。
     *
     * 反过来说：如果它真是某剧的唯一一集，目录级识别会把它归进去 ——
     * 那条路优先于逐文件识别。
     *
     * ## 为什么用「最大连续段」而不是「整体是否连续」
     *
     * 真实目录可能混着两类：
     *
     * ```
     * 某目录/
     *   ├── 01.mkv  02.mkv  03.mkv   ← 某剧的集
     *   └── 2012.mp4                 ← 一部电影
     * ```
     *
     * 整体看是 `[1,2,3,2012]`，不连续。但前三个明显是集号。
     * 所以找出**最长的连续段**（步长 1~2，允许缺集），
     * 段内的当集号，段外的当片名。
     *
     * @return 判定为集号的数字集合
     */
    internal fun episodeNumbersAmong(numbers: List<Int>): Set<Int> {
        if (numbers.size < 2) return emptySet()

        val sorted = numbers.distinct().sorted()

        /*
         * 找出最长连续段。
         *
         * 「连续」放宽到步长 ≤2 —— 真实资源会缺集（01,02,04,05）。
         */
        var bestStart = 0
        var bestLen = 1
        var curStart = 0
        var curLen = 1

        for (i in 1 until sorted.size) {
            val gap = sorted[i] - sorted[i - 1]
            if (gap in 1..2) {
                curLen++
                if (curLen > bestLen) {
                    bestLen = curLen
                    bestStart = curStart
                }
            } else {
                curStart = i
                curLen = 1
            }
        }

        /*
         * 段至少要有 2 个数才算集号序列。
         *
         * 1 个数字没有「序列」可言 —— 那正是 `1917` / `2012` 的情况。
         */
        if (bestLen < 2) return emptySet()

        val segment = sorted.subList(bestStart, bestStart + bestLen)

        /*
         * 集号不会太大。
         *
         * 一季通常 10~30 集，长篇动画到几百集。取 200 为上限 ——
         * 超过这个数几乎必然是年份/编号，不是集号。
         *
         * 注意这条只对**段内**生效：`2012` 单独成段（长度 1）已经
         * 被上面的 bestLen 规则挡掉了。
         */
        return segment.filter { it in 1..200 }.toSet()
    }

    /**
     * 生成改名建议。
     *
     * 用户自己能看懂才有意义 —— 所以给的是「把文件夹改成什么」，
     * 不是「请提供 TMDB ID」。
     *
     * ## 真机踩到的坑：建议可能是垃圾
     *
     * 之前直接从文件名里取第一个能解析出的候选。实测在
     * 「来自：分享」这种**混装目录**里，解析出的是某个录屏文件名
     * 的碎片，于是界面显示：
     *
     * ```
     * 试试把文件夹改名为：能干什么
     * ```
     *
     * 这比不给建议更糟 —— 用户会真去改，然后还是认不出。
     *
     * 所以加了几道过滤：
     *   · 太短的（少于 2 个字）不要
     *   · 全是通用词的不要
     *   · 和目录名同样的不要
     *   · **拿这个候选去搜能搜到才给**（成本最高但最有效，
     *     不过那要发网络请求，这里不做 —— 改成只做静态过滤）
     */
    internal fun buildSuggestions(input: DirInput): List<String> {
        val parsed = NameParser.parseDir(input.name)
        val out = ArrayList<String>()

        // 目录名本身能用 → 建议补年份
        parsed.primary
            ?.takeIf { it.isUsableAsTitle() }
            ?.let { out.add("$it (${parsed.year ?: "年份"})") }

        /*
         * 从文件名里找线索。
         *
         * ## 不能只看「第一个能解析出的候选」（真机踩过）
         *
         * 在「来自：分享」这种混装目录里，第一个文件可能是
         * `能干什么.mp4` 这种录屏碎片，解析出「能干什么」，
         * 于是界面建议用户把文件夹改成它。
         *
         * 用户会真去改，然后还是认不出 —— 比不给建议更糟。
         *
         * ## 改成「多数一致」策略
         *
         * 只有当**多数文件都指向同一个候选**时，才认为它是这部剧的名字。
         * 混装目录里文件名各不相同，投票一定不通过，自然不给建议。
         */
        val votes = input.files
            .mapNotNull { f -> NameParser.parseFile(f.name).primary?.takeIf { it.isUsableAsTitle() } }
            .groupingBy { it }
            .eachCount()

        votes.entries
            .filter { (_, count) ->
                // 至少 2 票，且占全部可解析文件的多数
                count >= 2 && count * 2 >= votes.values.sum()
            }
            .maxByOrNull { it.value }
            ?.key
            ?.let { if (it != parsed.primary) out.add(it) }

        return out.distinct().take(2)
    }

    /**
     * 一个字符串够不够格当「片名建议」。
     *
     * ## 判据来自真机的反例
     *
     * 被挡掉的实例：`能干什么`（录屏文件名碎片）、`S`（单个字母）、
     * `Screenrecorder`（设备默认名）。
     *
     * 规则：
     *   · 至少 2 个字符（中文 2 字、英文 3 字母起）
     *   · 不含路径分隔、纯数字
     *   · 不是设备默认命名
     */
    internal fun String.isUsableAsTitle(): Boolean {
        val s = trim()
        if (s.length < 2) return false
        if (s.all { it.isDigit() }) return false

        // 设备/软件默认命名，不可能是片名
        val banned = listOf(
            "screenrecorder", "screen recorder", "mme xport", "mmexport",
            "screenshot", "录屏", "屏幕录制", "未命名", "新建文件夹",
            "download", "下载", "img", "vid", "dsc",
        )
        val lower = s.lowercase()
        if (banned.any { lower.startsWith(it) }) return false

        /*
         * 英文要求至少 3 个字母：`S`、`V` 这种单字母多半是
         * 从 `S01E01` 里切出来的残渣。
         */
        val letters = s.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (letters in 1..2 && s.none { it > '\u4e00' && it < '\u9fff' }) return false

        return true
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

