package app.quarkcinema

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 刮削执行器：让刮削不依赖前台。
 *
 * ## 解决的问题
 *
 * 早先刮削跑在 `rememberCoroutineScope()` 里 —— 那个 scope 绑在
 * Composable 的生命周期上。用户一旦离开媒体库页（哪怕只是切到
 * 网盘页看一眼），**刮削会被直接取消**。
 *
 * 真机表现：点了刮削，切走再回来，进度条没了，识别停在一半。
 *
 * ## 现在的结构
 *
 * ```
 * AppViewModel（活到进程结束）
 *   └─ ScrapeRunner（持自己的 CoroutineScope）
 *        └─ StateFlow<State>（UI 订阅，来去自由）
 * ```
 *
 * 关键点：
 *
 * 1. **scope 不绑 Composable** —— 用 `SupervisorJob` + `Dispatchers.IO`，
 *    活到进程被杀
 * 2. **状态放 StateFlow** —— UI 重新进入页面时能立刻拿到当前进度，
 *    而不是从零开始
 * 3. **单例执行** —— 已经在跑就不重复启动
 *
 * ## 唯一会中断的情况
 *
 * 用户从后台杀掉 App。那是操作系统的进程终止，任何方案都拦不住 ——
 * 但已写入的绑定会保留，下次刮削继续补。
 */
class ScrapeRunner(
    private val components: ScrapeComponents,
    private val listDir: suspend (String) -> List<DriveEntry>,
) {
    /**
     * 本次刮削的资源源。null = 用构造时绑定的默认 listDir（夸克兼容）。
     *
     * 开放式开发：刮削器不写死某个网盘，任意 MediaSource 都能接入 ——
     * start() 传入 source 即可，原生扫描走 source.listDir，
     * 外部源跳过 DriveSync（那是 AI/映射表特有）。
     */
    private var currentSource: MediaSource? = null

    /**
     * 刮削状态。
     *
     * 用一个密封类而不是一堆散字段 —— UI 只需要判断「现在是哪个阶段」，
     * 散字段容易出现「aiRunning=true 但 scanProgress=null 且
     * syncProgress=null」这种自相矛盾的组合。
     */
    sealed interface State {
        /** 空闲。 */
        data object Idle : State

        /** 同步网盘结构。 */
        data class Syncing(val progress: DriveSync.Progress) : State

        /** 原生识别中。 */
        data class Scanning(val progress: LibraryScanner.Progress) : State

        /** AI 判断中。 */
        data class Thinking(
            val done: Int,
            val total: Int,
            val note: String,
            /** 原生识别已产出的条目数，用于文案。 */
            val nativeCount: Int,
        ) : State

        /** AI 出了提议，等用户确认。 */
        data class Proposing(
            val proposals: List<ScrapeTools.GroupProposal>,
            val nativeCount: Int,
        ) : State

        /** 完成。 */
        data class Done(
            val mode: ScrapeMode,
            val dirs: Int,
            val works: Int,
            val message: String,
        ) : State

        /** 出错。 */
        data class Failed(val message: String) : State

        /** 用户取消。 */
        data object Cancelled : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<State>(State.Idle)

    /** UI 订阅这个。离开页面再回来也能拿到当前状态。 */
    val state: StateFlow<State> = _state.asStateFlow()

    private var job: Job? = null

    /** 正在跑吗。 */
    val isRunning: Boolean get() = job?.isActive == true

    /**
     * 启动一次刮削。
     *
     * 已经在跑就**不重复启动** —— 用户可能连点几次，
     * 或者切走再切回来又点一次。重复跑会打乱进度、浪费额度。
     */
    fun start(mode: ScrapeMode, sources: List<MediaSource?> = listOf(null)) {
        if (isRunning) return

        /*
         * 目标源列表。
         *
         * ## 为什么是一次全刮而不是二选一（Master 定调）
         *
         * 早先 UI 上有个「扫哪个源」选择器，用户一次只能选一个。
         * 后果很实际：夸克和 WebDAV 指向同一个网盘，但因为
         * 分两次扫、各自的增量快照不同，同一部剧能扫出不同集数
         * （真机：伟大的长征 夸克 21 集 / WebDAV 56 集）。
         *
         * 现在一次跑全部源：用户点一次「刮削」就是「把我所有源
         * 都对齐」。代价是耗时变长，但结果是单一事实。
         *
         * `null` 在列表里代表夸克（沿用老的「无源 = 夸克」语义）。
         */
        val targets = sources.ifEmpty { listOf(null) }

        job = scope.launch {
            try {
                run(mode, targets)
            } catch (e: CancellationException) {
                _state.value = State.Cancelled
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "刮削失败：${e.message}")
                _state.value = State.Failed(e.message ?: "未知错误")
            } finally {
                job = null
            }
        }
    }

    /** 取消。 */
    fun cancel() {
        job?.cancel()
    }

    /** 用户确认提议后调用 —— 清掉 Proposing 状态。 */
    fun clearProposals() {
        val s = _state.value
        if (s is State.Proposing) {
            _state.value = State.Done(
                mode = ScrapeMode.AI,
                dirs = 0,
                works = countWorks(),
                message = "已应用 ${s.proposals.size} 组",
            )
        }
    }

    // ============================================================ 主流程

    /** 本次刮削实际用的列目录闭包。 */
    private val effectiveListDir: suspend (String) -> List<DriveEntry>
        get() = currentSource?.let { s -> { fid -> s.listDir(fid) } } ?: listDir

    private val effectiveSourceId: String
        get() = currentSource?.id ?: SourceRegistry.QUARK_ID

    private val effectiveRootFid: String
        get() = if (currentSource == null) "0" else MediaSource.ROOT

    private val effectiveRootName: String
        get() = currentSource?.displayName ?: "我的网盘"

    private suspend fun run(mode: ScrapeMode, targets: List<MediaSource?>) {
        /*
         * AI 合并依赖 DriveIndex 映射表，而外部源跳过了 DriveSync、
         * 没有映射表。所以 AI 只在「纯夸克」这一趟跑，其余源仍走原生。
         */
        val quarkOnly = targets.size == 1 && targets.first() == null

        var totalDirs = 0
        var cancelled = false

        for ((idx, src) in targets.withIndex()) {
            currentSource = src
            val label = src?.displayName ?: "我的网盘"

            /*
             * 多源时把「第几个源」拼进进度文案 —— 否则用户看到
             * 「正在扫描目录…」不知道还要等几个源。
             */
            val prefix = if (targets.size > 1) "[${idx + 1}/${targets.size}] $label · " else ""

            val r = runOne(mode, prefix, allowAi = quarkOnly)
            totalDirs += r.dirs
            if (r.cancelled) {
                cancelled = true
                break
            }
        }

        currentSource = null

        val works = countWorks()
        _state.value = State.Done(
            mode = mode,
            dirs = totalDirs,
            works = works,
            message = when {
                cancelled -> "已取消"
                targets.size > 1 ->
                    "扫描完成：${targets.size} 个源、$totalDirs 个目录，识别出 $works 部"
                else -> "扫描完成：$totalDirs 个目录，识别出 $works 部"
            },
        )
    }

    /** 单次扫描的结果统计。 */
    private data class OneResult(val dirs: Int, val cancelled: Boolean)

    /**
     * 扫**一个**源。
     *
     * @param prefix 进度文案前缀（多源时标「第几个」）
     * @param allowAi false 时 AI 模式降级为原生
     */
    private suspend fun runOne(
        mode: ScrapeMode,
        prefix: String,
        allowAi: Boolean,
    ): OneResult {
        /*
         * 同步网盘结构（仅夸克、仅 AI）。
         *
         * DriveSync 把整棵树写进 DriveIndex —— 那是 AI 刮削的映射表。
         * 外部源没有本地映射表，LibraryScanner 本身就是实时列目录。
         */
        if (currentSource == null && allowAi && mode == ScrapeMode.AI) {
            _state.value = State.Syncing(DriveSync.Progress(0, 0, 0, "正在同步网盘结构…"))
            try {
                val sync = DriveSync(
                    listDir = effectiveListDir,
                    index = components.driveIndex,
                )
                sync.sync { p -> _state.value = State.Syncing(p) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "同步网盘失败：${e.message}")
            }
        }

        val effectiveMode = when {
            !allowAi && mode == ScrapeMode.AI -> {
                android.util.Log.i("Scrape", "外部源不支持 AI 刮削（无映射表），降级为原生")
                ScrapeMode.NATIVE
            }
            else -> mode
        }

        return when (effectiveMode) {
            ScrapeMode.NATIVE -> runNative(prefix)
            ScrapeMode.AI -> runAi(prefix)
        }
    }

    private suspend fun runNative(prefix: String = ""): OneResult {
        val svc = components.serviceOrNull() ?: run {
            _state.value = State.Failed("还没配置 TMDB 凭证")
            return OneResult(0, false)
        }

        _state.value = State.Scanning(
            LibraryScanner.Progress(0, 0, prefix + "正在扫描目录…", 0)
        )

        val scanner = LibraryScanner(
            listDir = effectiveListDir,
            scrape = svc,
            store = components.store,
            sourceId = effectiveSourceId,
            rootFid = effectiveRootFid,
            rootName = effectiveRootName,
        )

        val result = scanner.scanAll { p ->
            _state.value = State.Scanning(
                p.copy(currentName = prefix + p.currentName)
            )
        }

        /*
         * 补元信息阶段也要给状态。
         *
         * 目录扫完之后还要拉一批 TMDB 详情，这段如果不报状态，
         * 界面就停在满进度条上不动 —— 用户以为卡死。
         */
        fillMissingMeta { done, total ->
            _state.value = State.Scanning(
                LibraryScanner.Progress(
                    scanned = done,
                    total = total,
                    currentName = prefix + "正在补海报与简介…",
                    matched = 0,
                )
            )
        }

        return OneResult(result.scanned, result.cancelled)
    }

    private suspend fun runAi(prefix: String = ""): OneResult {
        val svc = components.serviceOrNull() ?: run {
            _state.value = State.Failed("还没配置 TMDB 凭证")
            return OneResult(0, false)
        }
        val tmdb = components.tmdb ?: run {
            _state.value = State.Failed("AI 刮削需要 TMDB 凭证")
            return OneResult(0, false)
        }
        val aiConfig = AiConfig(components.app)
        if (!aiConfig.isReady) {
            _state.value = State.Failed("还没配置 AI，去设置里填一下")
            return OneResult(0, false)
        }

        /*
         * ① 原生打底。
         *
         * AI 不替代原生 —— 原生擅长「名字规范、带季集标记」的资源，
         * 那些目录 AI 根本不会被问到（`collectCandidates` 只挑
         * 混装目录和污染名）。跳过原生会漏掉一大半。
         */
        val scanner = LibraryScanner(
            listDir = effectiveListDir,
            scrape = svc,
            store = components.store,
            sourceId = effectiveSourceId,
            rootFid = effectiveRootFid,
            rootName = effectiveRootName,
        )
        scanner.scanAll { p ->
            _state.value = State.Scanning(p.copy(currentName = prefix + p.currentName))
        }

        val nativeCount = countWorks()

        /*
         * ② AI 补充。
         */
        _state.value = State.Thinking(0, 0, "准备中…", nativeCount)

        val tools = ScrapeTools(
            driveIndex = components.driveIndex,
            tmdb = tmdb,
        ).withBudget(ScrapeTools.Budget())

        val orch = AiScrapeOrchestrator(
            client = AiClient(aiConfig),
            tools = tools,
            config = aiConfig,
        )

        val outcome = orch.run { done, total, note ->
            _state.value = State.Thinking(done, total, note, nativeCount)
        }

        /*
         * ③ 补元信息。
         *
         * 放在 AI 之后 —— AI 可能新增条目，那时再统一拉海报，
         * 比跑两次省额度。
         */
        fillMissingMeta { done, total ->
            _state.value = State.Scanning(
                LibraryScanner.Progress(done, total, prefix + "正在补海报与简介…", 0)
            )
        }

        val works = countWorks()

        if (outcome.proposals.isEmpty()) {
            _state.value = State.Done(
                mode = ScrapeMode.AI,
                dirs = 0,
                works = works,
                message = if (outcome.failedBatches > 0) {
                    "规则识别 $nativeCount 条；AI 有 ${outcome.failedBatches} 批出错"
                } else {
                    "规则识别 $nativeCount 条；AI 没找到需要额外合并的目录"
                },
            )
        } else {
            _state.value = State.Proposing(outcome.proposals, nativeCount)
        }
        return OneResult(0, false)
    }

    /**
     * 统计识别出多少**部作品**。
     *
     * ## 为什么不能直接数绑定条数（真机 bug）
     *
     * 早先写的是：
     * ```
     * allSeries().size + allFiles().size
     * ```
     * 那是**绑定条目数**，不是作品数。真机出现过：
     *
     * | | 条目数 | 实际作品数 |
     * |---|---|---|
     * | 目录绑定 | 7 | 5 |
     * | 文件绑定 | 19 | 8 |
     * | **合计** | **26** | **13** |
     *
     * 多算的原因是同一部剧的多个版本/多集各算一条：
     * 流氓读书会 3 集、奥特银河格斗 7 集、偷窥者 2 个版本 ——
     * 每条都算一部，数字直接虚高两倍。
     *
     * 用户看到的「识别出 26 部」和自己的感知不符（明明只有十几部剧），
     * 会以为识别错乱了。
     *
     * ## 正确口径
     *
     * 走 `buildCatalog` —— 它按 `tmdbId` 聚合，同一部剧的多个
     * 来源合并成一个作品。这才是用户眼里的「部数」。
     */
    private fun countWorks(): Int {
        val catalog = components.library.buildCatalog(
            bindings = components.store.allSeries(),
            files = components.store.allFiles(),
        )
        return catalog.total
    }

    /**
     * 补齐缺的元信息（海报、简介）。
     *
     * ## 为什么必须并发（真机「卡在最后」的根因）
     *
     * 早先是 `for` 串行逐条拉 TMDB 详情。21 部作品 = 21 次串行往返，
     * 每次几百毫秒到数秒 —— 而这段跑在 `State.Done` **之前**，
     * 于是用户看到进度条停在 126/126 不动，像是卡死了。
     *
     * 现在用 [META_CONCURRENCY] 路并发（与扫描同量级，避免 TMDB 限流），
     * 21 部从「20~40 秒」压到「5~10 秒」。
     *
     * 仍然逐条 `putMeta`，失败单条不影响其他。
     *
     * @param onProgress 每补完一条回调（done, total），供上层显示真实阶段
     */
    private suspend fun fillMissingMeta(
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
    ) {
        val bindings = components.store.allSeries()
        val files = components.store.allFiles()
        val missing = components.library.missingMeta(bindings, files)
        if (missing.isEmpty()) return

        val tmdb = components.tmdb ?: return
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val total = missing.size
        val gate = Semaphore(META_CONCURRENCY)

        coroutineScope {
            missing.map { (tmdbId, mediaType) ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        try {
                            val detail = tmdb.detail(tmdbId, mediaType)
                            if (detail != null) {
                                components.library.putMeta(MediaLibrary.metaOf(detail))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 单条失败不中断
                            android.util.Log.w("Scrape", "补元信息 $tmdbId 失败：${e.message}")
                        }
                        onProgress(done.incrementAndGet(), total)
                    }
                }
            }.awaitAll()
        }
    }

    private companion object {
        /**
         * 补元信息的并发度。
         *
         * 和扫描同为 4 路：TMDB 免费额度对突发请求不友好，
         * 开太大容易被限流；4 路已能把串行的 20~40 秒压到 10 秒内。
         */
        const val META_CONCURRENCY = 4
    }
}
