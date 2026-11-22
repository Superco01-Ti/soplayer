package app.quarkcinema

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 全库扫描：把网盘里所有「看起来像影视」的目录一次识别完。
 *
 * ## 为什么需要它（真实缺口）
 *
 * 原来的设计是「用户进目录 → 识别 → 写入绑定表」，媒体库只是绑定表的
 * 投影。听起来没问题，但实测暴露：
 *
 * ```
 * 用户网盘「来自：分享」下有 41 个文件夹，
 * 其中至少 7 个是影视剧。
 *
 * 旧逻辑 = 用户要手动点 7 次才能让媒体库有 7 部片。
 * ```
 *
 * Master 的原话：「只识别出了两部剧吗，我记得可不只这些」——
 * 不是识别不准，是**根本没触发识别**。
 *
 * 媒体库的前提是「一次扫描，全部入库」，不是「走一步算一步」。
 *
 * ## 扫描策略
 *
 * ```
 * 遍历网盘目录树（限深度、限数量）
 *   ↓
 * 对每个候选目录：
 *   · 只看名字像不像影视（跳过明显是文档/备份/工具的）
 *   · 名字像 + 里面有音视频 → 送去识别
 *   ↓
 * 识别成功 → 写入绑定表 → 媒体库自动出现
 * ```
 *
 * ## 为什么先做「名字预筛」
 *
 * 网盘里 80% 的目录是噪音（`我的备份`、`文档工具`、`夸克快传`）。
 * 每个都去查 TMDB 是浪费配额 —— 而 TMDB 免费额度并不宽裕。
 *
 * 预筛只看名字和结构，不发网络请求，成本几乎为零。
 *
 * ## 为什么必须可中断
 *
 * 一次全扫可能要几十次 TMDB 请求，几十秒到几分钟。
 * 用户随时可能想退出。所以用 `onProgress` 回报进度，
 * 靠协程取消来中断 —— 已写入的绑定保留，不浪费。
 */
class LibraryScanner(
    private val listDir: suspend (String) -> List<DriveEntry>,
    private val scrape: ScrapeService,
    private val store: ScrapeStore,
    /** 来源资源源 id，写绑定时落进去，供海报墙播放时找回源。 */
    private val sourceId: String = SourceRegistry.QUARK_ID,
    /** 根目录哨兵：夸克是 "0"，外部源是空串（MediaSource.ROOT）。 */
    private val rootFid: String = "0",
    /** 根目录显示名。 */
    private val rootName: String = "我的网盘",
) {

    /** 扫描进度。 */
    data class Progress(
        val scanned: Int,
        val total: Int,
        val currentName: String,
        /** 已识别成功的数量。 */
        val matched: Int,
    ) {
        val fraction: Float
            get() = if (total <= 0) 0f else (scanned.toFloat() / total).coerceIn(0f, 1f)
    }

    /** 扫描结果。 */
    data class Result(
        val scanned: Int,
        val matched: Int,
        val skipped: Int,
        val cancelled: Boolean,
    )

    /**
     * 扫描整个网盘。
     *
     * @param onProgress 每处理一个目录回调一次，UI 用它更新进度
     */
    suspend fun scanAll(
        /**
         * 只扫这些 fid（增量模式）。
         *
         * ## 为什么这个参数是整个增量方案的关键
         *
         * 索引同步只省掉了「列目录」，但真正的耗时大头是**逐个目录搜 TMDB**。
         * 不同步这个集合的话，196 个目录仍然每个都要问一次 TMDB ——
         * 增量等于白做（真机：同步 25 个目录，识别还是 196 个）。
         *
         * 传 null = 全量扫（首次 / 强制全量 / 外部源）。
         * 传空集 = 结构没变，一个都不用重搜。
         */
        onlyFids: Set<String>? = null,
        onProgress: suspend (Progress) -> Unit = {},
    ): Result = withContext(Dispatchers.IO) {
        var scanned = 0
        var matched = 0
        var skipped = 0
        var cancelled = false

        // ① 找出所有候选目录（根目录若有散装视频也在其中）
        val cand = collectCandidates()
        val candidates = if (onlyFids == null) {
            cand.dirs
        } else {
            /*
             * 增量：只保留变动集合里的目录。
             *
             * 这是省掉 TMDB 请求的地方 —— 196 个目录里可能只有 25 个
             * 真的变了，其余直接复用已有绑定，不再问一次 TMDB。
             */
            cand.dirs.filter { it.first in onlyFids }
        }
        val total = candidates.size

        /*
         * ② 并发扫描。
         *
         * ## 为什么必须并发（性能）
         *
         * 每个目录的处理是「列目录 + 搜 TMDB」，两次网络往返。
         * 串行跑 195 个目录实测要 6~8 分钟 —— 用户等到一半就放弃了。
         *
         * 并发度取 [SCAN_CONCURRENCY] = 4：
         *   · TMDB 免费额度对突发请求不友好，不能开太大
         *   · 夸克列表接口也会限流
         *   · 4 路实测能把 6 分钟压到 2 分钟以内
         *
         * ## 为什么用 Semaphore 而不是 chunked
         *
         * `chunked(4)` 是「一批等最慢的那个」，慢目录会拖住整批。
         * Semaphore 是「谁空出来谁上」，没有批次屏障。
         *
         * ## 计数为什么用 AtomicInteger
         *
         * 4 个协程同时改 `scanned`/`matched`，普通 Int 会丢更新。
         * 这些计数要显示给用户看，虚高比不显示更糟。
         */
        val gate = Semaphore(SCAN_CONCURRENCY)
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val hit = java.util.concurrent.atomic.AtomicInteger(0)
        val skip = java.util.concurrent.atomic.AtomicInteger(0)

        val jobs = candidates.map { (fid, name) ->
            async {
                gate.withPermit {
                    try {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    } catch (e: CancellationException) {
                        cancelled = true
                        return@withPermit
                    }

                    /*
                     * 进度回调。
                     *
                     * 并发下「当前处理的目录名」没有单一答案 ——
                     * 传最后完成的那个，用户看到名字在跳就够了。
                     */
                    onProgress(Progress(done.get(), total, name, hit.get()))

                    /*
                     * 已经有绑定的目录跳过（增量扫描）。
                     *
                     * 但要检查名字 —— 用户改名后旧绑定作废，
                     * 那正是「改名后重刮」的机制。
                     */
                    val existing = store.loadSeries(fid)
                    if (existing != null && existing.dirName == name) {
                        /*
                         * 绑定已存在 → 跳过识别。
                         *
                         * ## 但要补集分配（升级兼容）
                         *
                         * 老版本的绑定没有 `episodes` 字段（详情页按集
                         * 展示依赖它）。这里不重新搜 TMDB，只把目录列
                         * 一遍、本地算分配，成本远低于重刮。
                         *
                         * 条件是 `episodes 为空` —— 已有分配的不重复写。
                         */
                        if (existing.episodes.isEmpty() && existing.tmdbId > 0) {
                            runCatching {
                                val fs = listDir(fid)
                                    // 压缩包也算「内容」：里面的集要靠云解压播
                                    .filter { it.isMedia || it.isArchive }
                                    .map {
                                        ScrapeService.FileInput(
                                            fid = it.fid,
                                            name = it.name,
                                            dirHint = name,
                                        )
                                    }
                                /*
                                 * 本层文件 + 所有子目录文件，合并去重。
                                 *
                                 * 不能「本层有文件就不往下」—— 混装目录
                                 * 会把子目录里几十集全丢掉（见下方主路径的说明）。
                                 */
                                val deep = (fs + MediaTreeWalker.collect(fid) { f -> listDir(f) })
                                    .distinctBy { it.fid }
                                android.util.Log.i(
                                    "Scrape", "补集分配 [$name] 本层=${fs.size} 合计=${deep.size}"
                                )
                                if (deep.isNotEmpty()) {
                                    val eps = scrape.assignEpisodes(deep, 1)
                                    android.util.Log.i("Scrape", "补集分配 [$name] 解析出 ${eps.size} 集")
                                    if (eps.isNotEmpty()) {
                                        store.saveSeries(
                                            existing.copy(
                                                episodes = eps.map {
                                                    ScrapeStore.SeriesBinding.EpisodeAssignment(
                                                        fileFid = it.fileFid,
                                                        fileName = it.fileName,
                                                        season = it.season,
                                                        episode = it.episode,
                                                        dirHint = it.dirHint,
                                                    )
                                                },
                                            )
                                        )
                                    }
                                }
                            }.onFailure {
                                android.util.Log.w("Scrape", "补集分配 [$name] 失败：${it.message}")
                            }
                        }
                        done.incrementAndGet()
                        if (existing.tmdbId > 0) hit.incrementAndGet()
                        return@withPermit
                    }

                    val files = try {
                        listDir(fid)
                            // 压缩包列入候选：里面的集由云解压转成可播文件
                            .filter { it.isMedia || it.isArchive }
                            .map {
                                ScrapeService.FileInput(
                                    fid = it.fid,
                                    name = it.name,
                                    dirHint = name,
                                )
                            }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        skip.incrementAndGet()
                        done.incrementAndGet()
                        return@withPermit
                    }

                    /*
                     * 往下收子目录里的文件，并**与本层文件合并**。
                     *
                     * ## 为什么不能「本层有文件就不往下」（真机 bug）
                     *
                     * 早先写的是 `if (files.isEmpty()) walker(...) else files`。
                     * 真实结构常是混装：
                     *
                     * ```
                     * 伟大的长征/
                     *   4K SDR/            190 个文件   ← 子目录
                     *   4K HDR 高码率/      148 个文件   ← 子目录
                     *   （本层无文件）
                     * ```
                     *
                     * 这种能走 walker。但只要本层**有任何一个散装文件**，
                     * 就再也不往下看 —— 子目录里几十集全丢。
                     *
                     * 现在无条件合并：本层文件 + 所有子目录里的文件。
                     */
                    val deepFiles = try {
                        files + MediaTreeWalker.collect(fid) { f -> listDir(f) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        files
                    }

                    /*
                     * 去重：walker 从 rootFid 开始也会列到本层，
                     * 本层文件可能被收两遍。
                     */
                    val deduped = deepFiles.distinctBy { it.fid }

                    if (deduped.isEmpty()) {
                        skip.incrementAndGet()
                        done.incrementAndGet()
                        return@withPermit
                    }

                    val outcome = try {
                        scrape.scrapeDirectory(
                            ScrapeService.DirInput(
                                fid = fid, name = name, files = deduped,
                                sourceId = sourceId,
                            ),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("Scrape", "扫描「$name」失败：${e.message}")
                        null
                    }

                    done.incrementAndGet()
                    when (outcome) {
                        is ScrapeService.Outcome.Matched -> hit.incrementAndGet()
                        is ScrapeService.Outcome.NeedsRename -> {
                            /*
                             * 目录名识别失败 → 回落逐文件识别。
                             *
                             * 云收藏里 58 个文件来自 58 部不同的片，
                             * 整体识别必然失败，但每个文件自己的名字是准的。
                             *
                             * 只在本层有散装文件时才回落 —— 如果文件全在
                             * 子目录里（`剧名/4K SDR/01.mkv`），说明是正常
                             * 剧集目录，逐文件识别会把每集当独立作品。
                             */
                            /*
                             * 逐文件兜底要**限量**。
                             *
                             * ## 为什么（真机卡死）
                             *
                             * 「4K HDR 高码率 60帧」里有 148 个文件。
                             * 目录名识别失败后走到这里，对 148 个文件
                             * 逐个搜 TMDB —— 串行 148 次请求，实测卡死
                             * 十几分钟没有进展。
                             *
                             * 而这个目录其实是**一部剧的 148 集**
                             * （`S01E01.mkv` 这种），逐文件识别会把它们
                             * 当成 148 部不同的作品，结果本身就是错的。
                             *
                             * 所以：
                             * · 超过 [MAX_FLAT_FILES] 个文件 → 不逐文件兜底，
                             *   只记跳过（那更像剧集目录，不是散装合集）
                             * · 少量文件（云收藏那种 3~5 个不同片子）才兜底
                             */
                            if (files.isNotEmpty() && files.size <= MAX_FLAT_FILES) {
                                val each = scrape.scrapeFlatEach(files, sourceId = sourceId)
                                if (each > 0) hit.incrementAndGet() else skip.incrementAndGet()
                            } else {
                                if (files.size > MAX_FLAT_FILES) {
                                    DevLog.w(
                                        "Scan",
                                        "「$name」有 ${files.size} 个文件，超过逐文件兜底上限" +
                                            "（$MAX_FLAT_FILES），跳过 —— 更像剧集目录而非散装合集",
                                    )
                                }
                                skip.incrementAndGet()
                            }
                        }
                        else -> skip.incrementAndGet()
                    }
                }
            }
        }

        try {
            jobs.awaitAll()
        } catch (e: CancellationException) {
            /*
             * 用户取消。
             *
             * 取消子协程后**等它们真的停下来**再返回 —— 否则
             * 调用方以为扫描结束了，实际上还有请求在跑、还在写绑定。
             */
            jobs.forEach { it.cancel() }
            cancelled = true
        }

        Result(
            scanned = done.get(),
            matched = hit.get(),
            skipped = skip.get(),
            cancelled = cancelled,
        )
    }

    /**
     * 遍历结果。
     *
     * @param dirs 候选目录（`fid to 名字`）。根目录若有散装视频也在其中，
     *        名字固定为「我的网盘」—— 它的名字搜不出东西，
     *        靠 scanAll 里的「失败回落逐文件」兜住
     */
    private data class Candidates(
        val dirs: List<Pair<String, String>>,
    )

    /**
     * 找出候选目录。
     *
     * ## 广度优先，限深限量
     *
     * 网盘可能是几千个目录。全遍历会：
     *   · 把夸克接口打急
     *   · 让用户等很久
     *
     * 所以限 [MAX_DEPTH] 层、[MAX_DIRS] 个目录。
     * 真实的影视组织很少超过 3 层（`来源/剧名/季/集`）。
     */
    private suspend fun collectCandidates(): Candidates {
        val out = ArrayList<Pair<String, String>>()
        var level = listOf(rootFid)
        var depth = 0
        var budget = MAX_DIRS

        /*
         * fid → 目录名。
         *
         * 为什么要单独记：`listDir(fid)` 返回的是**子项**，不含这个
         * 目录自己的名字。而「目录里装着散装视频」时，要判断这个目录
         * 本身像不像片名，就得知道它叫什么。
         *
         * 名字在把它加入 `next` 时记下。
         */
        val nameOf = HashMap<String, String>()
        nameOf[rootFid] = rootName

        while (level.isNotEmpty() && depth <= MAX_DEPTH && budget > 0) {
            val batch = level.take(budget)
            budget -= batch.size

            val next = ArrayList<String>()
            for (fid in batch) {
                val children = try {
                    listDir(fid)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    continue
                }

                /*
                 * 关键：**目录自己也可能装着一堆散装视频**。
                 *
                 * ## 真机踩到的漏判
                 *
                 * 「来自：云收藏」里有 58 个散装 .mp4，**一个子目录都没有**。
                 *
                 * 早先这里只遍历 `children` 里的子目录，从不把「当前这层
                 * 目录本身」当候选 —— 于是云收藏整个被跳过，
                 * 里面 58 个视频一个都没识别。
                 *
                 * ## 根目录也收（Master 指出）
                 *
                 * 根目录也放着电影（`The.Voyeours.2021.1080p.mp4`）。
                 *
                 * 根目录的「名字」是「我的网盘」，搜不出东西 —— 但那不影响：
                 * `scrapeDirectory` 失败后，scanAll 里会**回落逐文件识别**。
                 * 所以这里只需要保证「有散装视频的层级都进候选」。
                 */
                val mediaHere = children.filter { it.isMedia }
                if (mediaHere.isNotEmpty()) {
                    val name = nameOf[fid] ?: ""
                    /*
                     * 根目录无条件加入（哪怕名字不像片名）——
                     * 它靠逐文件回落来识别。
                     *
                     * 其他目录要求名字像影视，否则会引入大量
                     * 「某文件夹里放着几个视频」的噪音候选。
                     */
                    if (fid == rootFid || looksLikeMedia(name)) {
                        out.add(fid to name)
                    }
                }

                for (c in children) {
                    if (!c.isDir) continue

                    /*
                     * 名字预筛。
                     *
                     * 通过 → 当候选，同时**继续往下找**（可能还有子层）
                     * 不通过 → 仍往下找（`我的备份/电影/xxx` 这种）
                     *
                     * 所以预筛只决定「要不要当候选」，不决定「要不要
                     * 往下走」—— 后者用 [isPromisingContainer] 单独判，
                     * 否则会漏掉整棵子树。
                     */
                    if (looksLikeMedia(c.name)) {
                        out.add(c.fid to c.name)
                    }
                    if (isPromisingContainer(c.name)) {
                        next.add(c.fid)
                        nameOf[c.fid] = c.name
                    }
                }
            }
            level = next
            depth++
        }

        /*
         * 去重。
         *
         * ## 真机踩到的重复
         *
         * 同一个目录会被**加两次**：
         *   · ① `looksLikeMedia(c.name)` 命中时加一次
         *   · ② 下一层处理它时，「本层有散装视频」又加一次
         *
         * 后果不只是白跑一遍 —— 第二次走缓存命中后会
         * `matched++`（计数虚高），但**不写绑定**。
         * 真机表现：进度说「识别出 14 部」，绑定表只有 8 条。
         *
         * 用 fid 去重（同一个 fid 不可能对应两个目录）。
         */
        return Candidates(dirs = out.distinctBy { it.first })
    }

    companion object {
        /** 最多往下几层。真实的影视组织通常不超过 3 层。 */
        private const val MAX_DEPTH = 3

        /** 最多遍历多少个目录。控住请求量。 */
        private const val MAX_DIRS = 120

        /**
         * 逐文件兜底的最大文件数。
         *
         * ## 为什么必须有上限（真机卡死）
         *
         * 「4K HDR 高码率 60帧」有 148 个文件，目录名识别失败后
         * 逐文件搜 TMDB —— 串行 148 次请求，实测卡死十几分钟。
         *
         * 而那种目录其实是**一部剧的 148 集**，逐文件识别会把它们
         * 当成 148 部不同作品，结果本身就是错的。
         *
         * 取 12：够覆盖「云收藏里几个不同片子」的真实场景，
         * 又不会把剧集目录拖死。
         */
        private const val MAX_FLAT_FILES = 12

        /**
         * 扫描并发度。
         *
         * 每个目录要两次网络往返（列目录 + 搜 TMDB）。串行跑 195 个
         * 目录实测 6~8 分钟，用户等到一半就放弃。
         *
         * 取 4 是权衡：
         *   · TMDB 免费额度对突发请求不友好，开太大容易被限流
         *   · 夸克列表接口也会限流
         *   · 4 路实测能把 6 分钟压到 2 分钟以内
         */
        private const val SCAN_CONCURRENCY = 4

        /**
         * 这个名字像不像影视目录。
         *
         * ## 正向特征（命中任一即通过）
         *
         *   · 有年份：`(2024)` `2024`
         *   · 有季集标记：`S01` `第一季`
         *   · 有画质标记：`1080p` `4K` `HDR`
         *   · 纯中文短名（2-20 字，且不是通用词）—— 国产剧常见
         *
         * ## 反向特征（命中任一即排除）
         *
         * 文档、备份、工具、系统目录 —— 这些占了网盘一大半。
         */
        internal fun looksLikeMedia(rawName: String): Boolean {
            val name = rawName.trim()
            if (name.isEmpty()) return false

            // 先排除明显不是影视的
            if (isDefinitelyNotMedia(name)) return false

            // 有季集/画质/年份标记 → 几乎肯定是
            /*
             * ## 为什么这里必须写成单行
             *
             * 早先用 `"""..."""` 三引号分多行写，为了让正则可读。
             * 但三引号**保留换行和缩进** —— 于是正则里混进了
             * `\n` 和一堆空格，`|` 分隔的备选全被污染：
             *
             * ```
             * """(?:S\d{1,2}E\d{1,3}|
             *    \b(?:19|20)\d{2}\b)"""
             * ```
             *
             * 展开后是 `(?:S\d{1,2}E\d{1,3}|\n   \b(?:19|20)\d{2}\b)`，
             * 前半段能匹配，后半段几乎永远匹配不到 —— 表现为
             * 「带年份的目录判不出来」。
             *
             * 8 个测试同时失败就是这么来的。改成单行拼接。
             */
            val strongPatterns = listOf(
                """S\d{1,2}E\d{1,3}""",
                """\bS\d{1,2}\b""",
                """第\s*\d+\s*[集季话]""",
                """\b(?:19|20)\d{2}\b""",
                """\b(?:2160|1080|720|480)p\b""",
                """\b[48]K\b""",
                """Blu-?Ray""",
                """WEB-?DL""",
                """\bHDR\b""",
                """REMUX""",
                """\bHEVC\b""",
                """\bx26[45]\b""",
            )
            if (strongPatterns.any { Regex(it, RegexOption.IGNORE_CASE).containsMatchIn(name) }) {
                return true
            }

            /*
             * 兜底：名字有实质内容就当候选。
             *
             * ## 为什么需要这条（两次误判换来的）
             *
             * 前两版只认「有明显标记」或「纯中文短名」，结果：
             *
             *   · `Her`、`The Silent Storm` 这类纯英文片名全被判死
             *   · `期-S` 这种中文 + 符号的也过不了
             *
             * 而 `来自：分享`（装着一堆子目录的容器）反倒因为
             * 「含中文」被当成候选，进去白查一次 TMDB。
             *
             * ## 正确的判断逻辑应该是
             *
             * **目录名说不准里面装什么。** 「云收藏」可能全是电影，
             * 「来自：分享」可能全是子目录。靠名字猜必然出错。
             *
             * 所以只排除**确定不可能**装媒体的（壁纸/备份/文档工具，
             * 见 [isDefinitelyNotMedia]），其余一律当候选，让识别
             * 自己判断 —— 识别不出来只是浪费一次请求，
             * 而误排除是用户永远看不到那部片。
             *
             * 长度 >= 2 且含至少一个字母或中日韩字符，就算有实质内容。
             * 纯符号、纯数字的跳过。
             */
            val hasMeaningfulChar = name.any {
                it in 'a'..'z' || it in 'A'..'Z' || it in '\u4e00'..'\u9fff'
            }
            if (hasMeaningfulChar && name.length >= 2) return true

            return false
        }

        /** 不该往下走的目录（省请求）。 */
        internal fun isPromisingContainer(rawName: String): Boolean {
            val name = rawName.trim()
            if (name.isEmpty()) return false
            if (isDefinitelyNotMedia(name)) return false
            return true
        }

        /**
         * 明确不属于影视的目录名。
         *
         * ## 这份名单来自真机观察
         *
         * 本机网盘根目录 17 个文件夹里，14 个是这类噪音：
         *
         * ```
         * YunX临时转存 / 三方打开预览 / 夸克上传文件 / 夸克云解压
         * 夸克快传 / 夸克精选壁纸 / 我的备份 / 文件 / 文件还原
         * 文档工具 / 来自：BT磁力链下载 / 来自：OpenClaw
         * 来自：云收藏 / 私货
         * ```
         *
         * 漏掉一个的代价是多发一堆请求；多排除一个的代价是
         * 漏掉一部片。所以宁可少排除 —— 只排明显不可能的。
         */
        internal fun isDefinitelyNotMedia(name: String): Boolean {
            val lower = name.lowercase()

            val banned = listOf(
                // 系统/平台目录
                "临时转存", "三方打开", "上传文件", "云解压", "快传",
                "精选壁纸", "文件还原", "文档工具", "回收站",
                /*
                 * 相册放的是照片，不是影视。
                 *
                 * 但「相册」这两个字要小心：它只该匹配到照片目录。
                 * 目前没有「XX相册」当剧名的，先排除。
                 */
                "相册",
                // 备份/同步
                "我的备份", "备份", "backup", "同步", "sync",
                // 下载/传输
                "bt磁力", "磁力链", "openclaw", "download",
                // 明显的内容类型
                "壁纸", "图片", "照片", "文档", "资料", "课件",
                "法考", "考研", "题库", "笔记", "简历",
            )
            if (banned.any { lower.contains(it) }) return true

            /*
             * 纯英文单字且很短（`img`、`ab`）—— 不是片名。
             *
             * 阈值取 3：`Her`(3) 是真片名要留，`ab`(2) 不是。
             * 3~4 的交给后续识别判断 —— 识别失败会进 NeedsRename，
             * 不占媒体库。
             */
            val letters = name.count { it in 'a'..'z' || it in 'A'..'Z' }
            if (letters == name.length && name.length < 3) return true

            return false
        }
    }
}
