package app.soplayer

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
    /**
     * 批量取目录指纹（增量同步用）。
     *
     * ## 为什么是注入而不是直接 new QuarkApi
     *
     * 只有夸克有 `path_list` 接口。外部源（WebDAV/SMB）没有等价能力，
     * 传 null 即可 —— 那种情况下增量退化成「每次都全量」，
     * 行为正确只是慢。
     *
     * 也便于单测：塞个假实现就能验证调度逻辑。
     */
    private val pathList: (suspend (List<String>) -> Map<String, DriveEntry>)? = null,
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
     * 上一轮增量里「因变动而重列」的目录路径。
     *
     * ## 为什么要跨轮记住
     *
     * 夸克有 5.5 秒节流：父目录刷新后 5.5 秒内的改名不刷新
     * `updated_at`，条数也不变。本轮刚动过的目录，下一轮
     * 无条件再看一次才能确保看见（实测见调研文档 §5.7）。
     */
    private var pendingRecheck: Set<String> = emptySet()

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
                /*
                 * 打完整堆栈，不能只打 message。
                 *
                 * ## 为什么（真机踩到）
                 *
                 * 早先只有 `Log.w("Scrape", "刮削失败：${e.message}")` ——
                 * 而 NPE 这类异常的 message 是 null，日志里就只剩
                 * 「刮削失败：null」，完全看不出是哪个文件哪一行崩的。
                 * 排查时等于什么都没有。
                 */
                android.util.Log.w("Scrape", "刮削失败：${e.message}", e)
                /*
                 * 失败提示要说人话。
                 *
                 * TMDB 不通是这里最常见的失败原因，优先如实说出来；
                 * 其次用异常自身的 message；都没有才给兜底文案。
                 */
                val tmdbDown = components.tmdb?.isTmdbUnreachable() == true
                _state.value = State.Failed(
                    when {
                        tmdbDown -> "连不上 TMDB（网络或代理问题），识别无法进行。稍后再试或检查网络。"
                        !e.message.isNullOrBlank() -> e.message!!
                        /*
                         * 有堆栈但没 message：把异常类型说出来，
                         * 至少能区分是空指针、越界还是并发修改。
                         */
                        else -> "刮削中断了（${e::class.java.simpleName}）。可以再试一次；" +
                            "反复失败请在设置 → 开发者模式 → 日志里看详细堆栈。"
                    }
                )
            } finally {
                job = null
            }
        }
    }

    /** 取消。 */
    fun cancel() {
        job?.cancel()
    }

    /**
     * 确认终态（Done / Failed / Cancelled）已经展示过，清回 [State.Idle]。
     *
     * ## 为什么需要这个（真机踩到）
     *
     * 终态是**粘性**的：`_state` 停在 Done 上不会自己回 Idle。
     * 页面每次进入都重新订阅（`subscribeScrape`），一订阅就收到
     * Done → 底部「刮削完成」提示条又冒出来。用户从别的 Tab 切回
     * 媒体库就看见它回来一次，永远消不掉。
     *
     * 所以由 UI 在「提示已展示完/用户已收起」时调这个方法确认一次，
     * 后端才把状态清回 Idle。之后再进页面就不会重复弹。
     *
     * 只在终态时生效 —— 正在跑的时候不能被清掉。
     */
    fun acknowledgeTerminal() {
        when (_state.value) {
            is State.Done, is State.Failed, State.Cancelled -> _state.value = State.Idle
            else -> Unit
        }
    }

    /**
     * 重新识别指定作品（长按海报 → 重新识别）。
     *
     * ## 和普通刮削的区别
     *
     * | | 普通刮削 | 重扫单部 |
     * |---|---|---|
     * | 范围 | 全部（或增量变动） | 只这几个绑定目录 |
     * | 索引同步 | 要（全量/增量） | **不要** —— 目录已经知道，不用再列结构 |
     * | 缓存 | 命中绑定直接用 | **忽略** —— 用户明确要重新问 TMDB |
     *
     * @param work 作品；用它所有绑定的 dirFid 作为扫描范围
     * @param onDone 完成回调（成功与否），UI 据此收起 dialog 并刷新
     */
    fun rescanWork(
        work: MediaLibrary.Work,
        onDone: (success: Boolean) -> Unit = {},
    ) {
        if (isRunning) {
            onDone(false)
            return
        }
        /*
         * 按绑定类型分流（真机必需）：
         *
         * · 目录级绑定（isFile=false）：dirFid 是目录，走 scanAll
         * · 文件级绑定（isFile=true）：dirFid 其实是 fileFid，
         *   没有目录可列 —— 必须直接重搜文件名
         *
         * 真机场景：ANIMAL 是两堆散装 mp4（文件级绑定），
         * 只走目录扫描会显示「0 个目录」，等于没扫。
         */
        val dirFids = work.sources.filter { !it.isFile }.map { it.dirFid }.toSet()
        val fileSources = work.sources.filter { it.isFile }
        if (dirFids.isEmpty() && fileSources.isEmpty()) {
            onDone(false)
            return
        }

        /*
         * 重扫统一走当前绑定的 listDir（夸克）。
         *
         * 作品可能来自多个源，但 dirFid 是网盘 fid —— 只有夸克的
         * listDir 认这种 fid。外部源（WebDAV/SMB）用的是路径，
         * 那是另一套寻址，重扫它们需要单独支持，这里先限夸克。
         */
        currentSource = null

        job = scope.launch {
            try {
                var scanned = 0
                val svc = components.serviceOrNull()

                /*
                 * ① 目录级：走 scanAll，忽略缓存。
                 */
                if (dirFids.isNotEmpty() && svc != null) {
                    val r = runNative(
                        prefix = "重新识别「${work.title}」· ",
                        onlyFids = dirFids,
                        ignoreCache = true,
                    )
                    scanned += r.dirs
                }

                /*
                 * ② 文件级：直接重搜文件名。
                 *
                 * 用 scrapeFlatEach —— 它逐文件问 TMDB、没有缓存命中，
                 * 正是「散装文件重新识别」需要的。
                 */
                if (fileSources.isNotEmpty() && svc != null) {
                    val inputs = fileSources.map { s ->
                        ScrapeService.FileInput(
                            fid = s.dirFid,
                            name = s.dirName,
                            dirHint = "",
                        )
                    }
                    _state.value = State.Scanning(
                        LibraryScanner.Progress(
                            0, inputs.size, "重新识别「${work.title}」· 文件", 0,
                        )
                    )
                    val n = svc.scrapeFlatEach(inputs, sourceId = effectiveSourceId)
                    scanned += n
                }

                /*
                 * ③ TMDB 信息补全（「重新识别」的真正语义）。
                 *
                 * 资源重搜只解决「这部片是谁」；补全解决「这部片
                 * 的信息全不全」—— 海报/演职员/集数/每集标题剧照。
                 *
                 * 必须用**重搜后**的 work 信息吗？不用：tmdbId 没变
                 * 的话 work 里的就是对的；变了的话下面重新取一次。
                 */
                val fresh = components.library.buildCatalog(
                    bindings = components.store.allSeries(),
                    files = components.store.allFiles(),
                ).let { cat ->
                    (cat.movies + cat.tvShows + cat.variety)
                        .firstOrNull { it.tmdbId == work.tmdbId } ?: work
                }
                DevLog.i(
                    "Scrape",
                    "补全目标：${fresh.title} isTv=${fresh.isTv} 资源=${fresh.sources.size}",
                )
                enrichTmdbInfo(fresh) { stage, d, t ->
                    _state.value = State.Scanning(
                        LibraryScanner.Progress(
                            d, t, "重新识别「${work.title}」· $stage", 0,
                        )
                    )
                }

                _state.value = State.Done(
                    mode = ScrapeMode.NATIVE,
                    dirs = scanned,
                    works = countWorks(),
                    message = "「${work.title}」TMDB 信息已补全",
                )
                onDone(true)
            } catch (e: CancellationException) {
                _state.value = State.Cancelled
                onDone(false)
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "重扫「${work.title}」失败：${e.message}")
                _state.value = State.Failed(e.message ?: "重扫失败")
                onDone(false)
            } finally {
                currentSource = null
                job = null
            }
        }
    }

    /**
     * 用户已接受并落盘的组：从待确认盘上删掉。
     *
     * 和 [clearProposals] 分开：
     * - 接受 → 删盘上对应组 + 清内存态
     * - 拒绝/关掉 → 只清内存态，盘上保留，下次刮削再提
     */
    fun forgetAcceptedProposals(accepted: List<ScrapeTools.GroupProposal>) {
        runCatching {
            val keys = accepted.map { p ->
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
            components.pendingProposals.removeKeys(keys)
        }.onFailure { e ->
            android.util.Log.w("Scrape", "删已确认提议记录失败：${e.message}")
        }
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

    /**
     * 当前是不是夸克源。
     *
     * ## 为什么要单独判（真机 bug）
     *
     * 早先写的是 `currentSource == null` —— 假设「null 就是夸克」。
     * 但全源刮削时 targets 来自 `registry.all()`，里面是**真实的
     * QuarkSource 对象**，不是 null。于是这个判断永远为 false，
     * 整个索引同步被静默跳过：`drive_index.json` 根本没生成，
     * 增量能力形同虚设。
     *
     * 改成按 `id` 判，不管调用方传的是 null 还是 QuarkSource 都正确。
     */
    private fun isQuarkSource(): Boolean =
        currentSource == null || currentSource?.id == SourceRegistry.QUARK_ID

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

        /*
         * 还有待确认的 AI 提议时，不要覆盖成 Done。
         *
         * ## 真机 bug（2026-12-12）
         *
         * runAi() 结束时已正确设 State.Proposing（9 组提议），
         * 但这里无条件 _state = Done，前端还没来得及弹面板
         * 就被完成态冲掉，用户只看到「刮削完成」。
         *
         * 提议态必须存活到用户确认/忽略为止（见 clearProposals）。
         */
        if (_state.value is State.Proposing) {
            return
        }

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
         * ① 同步网盘结构（仅夸克）。
         *
         * ## 为什么现在所有模式都要同步
         *
         * 早先只有 AI 模式同步 —— 因为 DriveIndex 只被当成「AI 的映射表」。
         * 但它是**整个网盘的本地镜像**，原生刮削同样需要：
         *
         * · 候选集从快照取（而不是「这一轮 BFS 走到的目录」），
         *   这样没变的目录也还在候选里
         * · 结构变动靠 diff 算出来，只对变了的目录重搜 TMDB
         *
         * 有快照 → 走增量（只列变了的目录）；没快照/太旧 → 走全量。
         * 外部源没有指纹接口，保持实时列目录，跳过这一步。
         */
        /*
         * 同步索引，拿到「哪些目录需要重新识别」。
         *
         * null = 全量（要扫全部候选）；非 null = 只扫这些。
         */
        val dirtyFids = if (isQuarkSource()) syncIndex(prefix) else null

        val effectiveMode = when {
            !allowAi && mode == ScrapeMode.AI -> {
                android.util.Log.i("Scrape", "外部源不支持 AI 刮削（无映射表），降级为原生")
                ScrapeMode.NATIVE
            }
            else -> mode
        }

        return when (effectiveMode) {
            ScrapeMode.NATIVE -> runNative(prefix, dirtyFids)
            ScrapeMode.AI -> runAi(prefix, dirtyFids)
        }
    }

    /**
     * 同步网盘结构：有快照走增量，否则走全量。
     *
     * ## 判定
     *
     * | 条件 | 走哪条 |
     * |---|---|
     * | 快照为空 | 全量（首次） |
     * | 距上次全量 > [FULL_SYNC_MAX_AGE] | 全量（兜底，防止增量漂移累积） |
     * | 增量抛错 | 全量（宁可慢，不能空） |
     * | 其余 | 增量 |
     *
     * ## 为什么要有「定期全量」
     *
     * 增量靠指纹，指纹判错就会一直错下去（漂移累积）。
     * 定期全量把基准拉回来。12 小时是权衡：太勤等于没做增量，
     * 太懒则错了要错很久。
     *
     * ## 返回值
     *
     * 返回「**哪些目录需要重新识别**」。null = 全量（要扫全部候选），
     * 空集 = 结构没变（一个都不用重搜）。
     *
     * 这个集合是整个增量方案的收益来源：不传下去的话，
     * 索引同步省了列目录，但识别仍会逐个搜 TMDB（真机踩过）。
     */
    private suspend fun syncIndex(prefix: String): Set<String>? {
        val idx = components.driveIndex
        val hasSnapshot = !idx.isEmpty()

        /*
         * 「距上次同步多久」从**索引里读**，不用进程内变量。
         *
         * 用变量的话 App 一重启就归零，每次启动后的第一次刮削都变全量 ——
         * 增量的意义就没了（真机踩过：重启后又扫 195 个目录）。
         */
        val lastSynced = idx.lastSyncedAt()
        val tooOld = lastSynced > 0 &&
            System.currentTimeMillis() - lastSynced > FULL_SYNC_MAX_AGE

        /*
         * 没有指纹能力 → 只能全量。
         *
         * 两种情况：
         * · 外部源（WebDAV/SMB）没有等价接口
         * · 构造时没传 pathList（单测/降级）
         */
        val canIncremental = pathList != null && isQuarkSource()

        /*
         * 开发者模式的强制开关优先于自动判断。
         *
         * 用途：验证「增量到底生效没有」。自动判断出错时，
         * 靠它把两条路径分别跑一遍，才能确定问题在判断逻辑还是增量本身。
         */
        /*
         * 刮削模式（全量 / 增量）从开发者选项搬到了设置主页，
         * 是普通用户可见的功能 —— 所以**不再要求 dev.enabled**：
         * 不开开发者模式，用户选的模式照样生效。
         */
        val dev = DevMode(components.app)
        val forceFull = dev.forceFullSync
        val forceInc = dev.forceIncremental

        /*
         * 绑定表为空 → 强制全量。
         *
         * ## 为什么必须加这条（真机踩到）
         *
         * 增量只看「索引有没有变动」。但索引和绑定表是两套数据：
         * 清 App 数据后 `drive_index.json` 可能还在（或刚同步完），
         * 而 `scrape_bindings.json` 已经空了。
         *
         * 此时增量判定「无变动」→ 返回极小的脏集合 → 只扫几个目录，
         * 结果是「扫描完成：4 个目录，识别出 0 部」，而索引里明明
         * 有 900 多个媒体文件。用户看到的是「点了刮削什么都没发生」。
         *
         * 绑定为空意味着「一部作品都还没识别过」，这时必须全量扫，
         * 否则永远刮不出东西。
         */
        val noBindings = components.store.allSeries().isEmpty() &&
            components.store.allFiles().isEmpty()

        /*
         * 用户显式选了「增量」→ 覆盖所有自动的全量兜底，强制走增量。
         *
         * ## 为什么需要 forceInc 真正参与判断
         *
         * 这里原来定义了 forceInc 却没用 —— 用户选了增量，
         * 只要快照稍旧(>12h)或绑定为空，仍被自动打回全量，
         * 表现是"选了增量没反应"。
         *
         * forceInc 与 forceFull 互斥（DevMode.applySwitch 保证），
         * 所以这里不会两者同时为真。
         *
         * 仍需 canIncremental：外部源没有指纹接口，物理上无法增量。
         */
        val autoFull = !hasSnapshot || tooOld || noBindings
        if (autoFull && !forceInc || !canIncremental || forceFull) {
            /*
             * 这条日志是排查「为什么又走全量」的唯一证据。
             *
             * 几个值分别对应几个可能原因，缺一个就不知道到底卡在哪：
             * · hasSnapshot=false  → 索引没建（首次 / 被清）
             * · tooOld=true        → 距上次同步超 12 小时
             * · canIncremental=false → 不是夸克源，或没注入指纹能力
             * · forceFull=true     → 用户在设置页选了「全量刮削」
             * · forceInc=true 却仍进这支 → 外部源无法增量（canIncremental=false）
             */
            DevLog.i(
                "Sync",
                "走全量 hasSnapshot=$hasSnapshot tooOld=$tooOld canIncremental=$canIncremental " +
                    "forceFull=$forceFull noBindings=$noBindings " +
                    "lastSynced=${if (lastSynced > 0) "${(System.currentTimeMillis() - lastSynced) / 1000}s前" else "无"} " +
                    "nodes=${idx.count()}",
            )
            SyncTrace.record("全量同步", "索引 ${idx.count()} 节点，上次同步 ${if (lastSynced > 0) "有" else "无"}")
            _state.value = State.Syncing(DriveSync.Progress(0, 0, 0, "${prefix}正在同步网盘结构…"))
            try {
                val sync = DriveSync(listDir = effectiveListDir, index = idx)
                sync.sync { p -> _state.value = State.Syncing(p) }
                pendingRecheck = emptySet()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "全量同步失败：${e.message}")
            }
            // 全量 → 所有候选都要重新识别
            return null
        }

        /*
         * 增量。
         */
        _state.value = State.Syncing(DriveSync.Progress(0, 0, 0, "${prefix}检查网盘变动…"))
        try {
            val inc = IncrementalSync(
                pathList = pathList!!,
                listDir = effectiveListDir,
                index = idx,
            )
            val r = inc.run(recheck = pendingRecheck) { p ->
                _state.value = State.Syncing(
                    DriveSync.Progress(
                        dirsDone = p.relisted,
                        dirsTotal = p.checkedTotal,
                        filesFound = 0,
                        currentName = "${prefix}检查变动 ${p.checked}/${p.checkedTotal}",
                    )
                )
            }
            pendingRecheck = inc.lastRecheck
            DevLog.i(
                "Sync",
                "走增量：检查 ${r.checked} 个目录，重列 ${r.relisted} 个，变动 ${r.changes.size} 条",
            )
            SyncTrace.record(
                if (r.isNoop) "增量同步（无变动）" else "增量同步",
                "检查 ${r.checked} 个目录，重列 ${r.relisted} 个，变动 ${r.changes.size} 条",
            )
            /*
             * 交给识别层的集合：变动涉及的目录。
             *
             * 用「重列过的目录」而不是「changes 里的 fid」：
             * changes 里既有目录也有文件，而识别是按**目录**做的。
             * 重列过的目录正好覆盖了所有可能变化的目录。
             */
            return r.relistedFids
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            /*
             * 增量失败 → 退回全量。宁可慢一轮，也不能让索引停在旧状态。
             */
            DevLog.w("Sync", "增量同步失败，退回全量：${e.message}")
            SyncTrace.record("增量失败→全量", e.message ?: "")
            try {
                val sync = DriveSync(listDir = effectiveListDir, index = idx)
                sync.sync { p -> _state.value = State.Syncing(p) }
                pendingRecheck = emptySet()
            } catch (e2: CancellationException) {
                throw e2
            } catch (e2: Exception) {
                android.util.Log.w("Scrape", "全量同步也失败：${e2.message}")
            }
            return null
        }
    }

    private suspend fun runNative(
        prefix: String = "",
        onlyFids: Set<String>? = null,
        ignoreCache: Boolean = false,
    ): OneResult {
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
            otherMedia = components.otherMedia,
            /* 索引只对夸克有效；外部源跳过 DriveSync，里面是别的源的数据 */
            driveIndex = if (isQuarkSource()) components.driveIndex else null,
        )

        val result = scanner.scanAll(onlyFids = onlyFids, ignoreCache = ignoreCache) { p ->
            _state.value = State.Scanning(
                p.copy(currentName = prefix + p.currentName)
            )
        }

        /*
         * 清掉网盘里已经不存在的绑定。
         *
         * ## 为什么放在扫描之后
         *
         * 扫描用的是绑定表里的条目；先把死的清掉，后面补元信息、
         * 重建「其他」看到的才是干净数据。
         *
         * ## 为什么必须有（真机 bug）
         *
         * 索引会跟着网盘更新，绑定表从来没人清 —— 用户删了一批文件后，
         * 媒体库里那些作品还在，点进去一个可播放文件都没有
         * （实测「庆余年」显示 83 集，`variantCount == 0`）。
         *
         * 索引只覆盖夸克，所以外部源跳过。
         */
        if (isQuarkSource() && !components.driveIndex.isEmpty()) {
            val alive = HashSet<String>(components.driveIndex.count() * 2)
            components.driveIndex.all().forEach { alive.add(it.fid) }
            val pruned = components.store.pruneMissing(alive, effectiveSourceId)
            if (pruned > 0) {
                DevLog.i("Scrape", "清理失效绑定：$pruned 条（网盘里已不存在）")
            }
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

    private suspend fun runAi(prefix: String = "", onlyFids: Set<String>? = null): OneResult {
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
            otherMedia = components.otherMedia,
            /* 索引只对夸克有效；外部源跳过 DriveSync，里面是别的源的数据 */
            driveIndex = if (isQuarkSource()) components.driveIndex else null,
        )
        scanner.scanAll(onlyFids = onlyFids) { p ->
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
            /*
             * 让 AI 知道每个目录当前认成了什么 —— 它才能提议改绑/拆开。
             * 返回 (作品名, tmdbId)，没绑返回 null。
             */
            bindingLookup = { fid ->
                components.store.loadSeries(fid)?.let { b -> b.tmdbName to b.tmdbId }
            },
            /*
             * 网页核验（别名/译名）。
             *
             * DeepSeek 官方搜索优先（复用用户 key，按次计费），
             * 不通或非 DeepSeek 时降级免费搜索。见 WebSearchClient。
             */
            webSearch = WebSearchClient(aiConfig),
            pendingStore = components.pendingProposals,
        ).withBudget(ScrapeTools.Budget())

        val orch = AiScrapeOrchestrator(
            client = AiClient(aiConfig),
            tools = tools,
            config = aiConfig,
            /*
             * 必须注入 log —— 否则 AI 阶段完全静默。
             *
             * ## 真机踩到（2026-12-12）
             *
             * 这里早先没传 log，而 AiScrapeOrchestrator 里所有失败
             * 都是 `log?.invoke(...)`：log 为 null 时一行都不打。
             *
             * 后果：AI 每批都失败（网络、模型拒绝、解析不出来），
             * 用户看到的是「AI 跑完了但一个提议都没有」，
             * 日志里也干干净净，完全查不出发生了什么。
             */
            log = { msg -> DevLog.w("ScrapeAI", msg) },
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

        if (isQuarkSource() && !components.driveIndex.isEmpty()) {
            LibraryScanner.rebuildOtherFromIndex(
                idx = components.driveIndex,
                store = components.store,
                dest = components.otherMedia,
                sourceId = effectiveSourceId,
            )
        }

        val works = countWorks()

        if (outcome.proposals.isEmpty()) {
            /*
             * 措辞要区分三种情况 —— 都是「没提议」，但原因完全不同：
             *
             * · 全部批次都失败 → 是**出错了**，不是「没什么可整理」。
             *   早先一律说「AI 没找到需要合并的目录」，用户会以为
             *   AI 看过并认为无需调整，实际是它压根没跑通。
             * · 有部分批次失败 → 结果不完整，要如实说。
             * · 全部成功但没提议 → 才是真的「没什么可整理」。
             */
            val msg = when {
                outcome.truncatedBatches > 0 && outcome.proposals.isEmpty() ->
                    "规则识别 $nativeCount 条；AI 有 ${outcome.truncatedBatches} 批被截断" +
                        "（模型推理占满上限），已续问补救仍未产出，见开发者日志"
                outcome.failedBatches > 0 && outcome.rounds == 0 ->
                    "规则识别 $nativeCount 条；AI 全部 ${outcome.failedBatches} 批都失败了，" +
                        "没拿到结果（检查 AI 配置或网络）"
                outcome.failedBatches > 0 ->
                    "规则识别 $nativeCount 条；AI 有 ${outcome.failedBatches} 批出错，" +
                        "结果可能不完整"
                else ->
                    "规则识别 $nativeCount 条；AI 检查过，没有需要整理的目录"
            }
            _state.value = State.Done(
                mode = ScrapeMode.AI,
                dirs = 0,
                works = works,
                message = msg,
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
        /*
         * 和媒体库用同一份 alive 集合 —— 否则「识别出 N 部」
         * 和海报墙上实际显示的数量对不上（删过源时必然出现）。
         */
        components.library.aliveSourceIds = aliveSourceIds()
        val catalog = components.library.buildCatalog(
            bindings = components.store.allSeries(),
            files = components.store.allFiles(),
        )
        return catalog.total
    }

    /**
     * 当前活着的源 id。
     *
     * 从注册表读，而不是缓存 —— 用户随时可能增删源。
     * 读不到（没注入）时返回 null，表示「不过滤」。
     */
    private fun aliveSourceIds(): Set<String>? =
        sourcesProvider?.invoke()?.map { it.id }?.toSet()

    /** 源列表提供者。UI 层注入。 */
    private var sourcesProvider: (() -> List<MediaSource>)? = null

    fun bindSources(provider: () -> List<MediaSource>) {
        sourcesProvider = provider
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

    /**
     * 接受 AI 提议后，为**刚写入绑定**的作品补拉元信息。
     *
     * ## 为什么必须单独补（真机 bug）
     *
     * 整轮刮削里 `fillMissingMeta` 跑在「AI 生成提议之后、用户确认之前」：
     * 那时新提议指向的 tmdbId 还没写入绑定表，missingMeta 看不到它们。
     * 用户点「接受」后绑定才落盘 —— 这些新作品从没拉过 TMDB 详情，
     * 海报墙只剩占位无图，要等下一次整轮刮削才补上，看起来就是
     * 「刮削完图片没马上出来」。
     *
     * 这里只对传入的 tmdbId 补缺：每补完一条推一次 Scanning 进度，
     * 页面照常按 running 节流重绘（海报一张张冒出来）；
     * 全部补完推 Done 让提示条复位，数据已齐的不重复请求。
     */
    fun fillMetaForIds(tmdbIds: Collection<Int>) {
        val wanted = tmdbIds.filter { it > 0 }.toSet()
        if (wanted.isEmpty()) return
        val tmdb = components.tmdb ?: return
        scope.launch {
            val lastProgress = java.util.concurrent.atomic.AtomicReference<State?>(null)
            try {
                val missing = components.library
                    .missingMeta(components.store.allSeries(), components.store.allFiles())
                    .filter { it.first in wanted }
                if (missing.isEmpty()) return@launch
                val total = missing.size
                val done = java.util.concurrent.atomic.AtomicInteger(0)
                val gate = Semaphore(META_CONCURRENCY)
                fun publish(scanned: Int) {
                    val st = State.Scanning(
                        LibraryScanner.Progress(scanned, total, "正在补全海报与简介…", 0)
                    )
                    lastProgress.set(st)
                    _state.value = st
                }
                publish(0)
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
                                    android.util.Log.w("Scrape", "补元信息 $tmdbId 失败：${e.message}")
                                }
                                publish(done.incrementAndGet())
                            }
                        }
                    }.awaitAll()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "接受提议后补元信息失败：${e.message}", e)
            } finally {
                /*
                 * 只在状态仍是我们最后一帧进度时复位 Done ——
                 * 若中途用户又点了新一轮刮削，不能把新状态盖掉。
                 */
                if (_state.value === lastProgress.get()) {
                    _state.value = State.Done(
                        mode = ScrapeMode.AI,
                        dirs = 0,
                        works = countWorks(),
                        message = "已补全海报与简介",
                    )
                }
            }
        }
    }

    /**
     * TMDB 信息补全（「重新识别」的真正语义）。
     *
     * ## 三件事（Master 2026-11-24 明确）
     *
     * ```
     * 重新识别 = TMDB 信息补全，包括：
     *   ① 元信息（海报/简介/演职员/多图）
     *   ② 集数（这部剧到底几季几集）
     *   ③ 集数信息（每集的标题和剧照）
     * ```
     *
     * 早先这里只做「重搜资源匹配」，Meta 只在**缺失时**才补
     * （`fillMissingMeta` 里 `missingMeta` 会跳过已有的），
     * 于是用户明明点了「重新识别」，海报还是旧的 —— 语义不符。
     *
     * ## 为什么强制重拉而不是只补缺
     *
     * 用户主动点这个菜单项 = 「我怀疑现在的不对」。只补缺的话，
     * TMDB 那边改了海报/演职员，本地永远看不到。
     *
     * 代价：一次只处理这一部作品，1~2 个请求，可忽略。
     *
     * @param work 目标作品
     * @param onProgress 进度回调（阶段名, 已完成, 总数）
     */
    private suspend fun enrichTmdbInfo(
        work: MediaLibrary.Work,
        onProgress: suspend (stage: String, done: Int, total: Int) -> Unit = { _, _, _ -> },
    ) {
        val tmdb = components.tmdb ?: run {
            DevLog.w("Scrape", "补全跳过：没配 TMDB 凭证")
            return
        }
        if (work.tmdbId <= 0) {
            DevLog.w("Scrape", "补全跳过：tmdbId=${work.tmdbId}")
            return
        }

        val isTv = work.isTv

        // ① 元信息：强制重拉，不查缓存
        onProgress("补全海报与演职员", 0, 1)
        try {
            val detail = tmdb.detail(work.tmdbId, if (isTv) 3 else 2)
            if (detail != null) {
                components.library.putMeta(MediaLibrary.metaOf(detail))
                DevLog.i(
                    "Scrape",
                    "TMDB 补全：${work.title} 图${detail.galleryPaths.size} 演职员${detail.cast.size}",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Scrape", "补全元信息失败：${e.message}")
        }
        onProgress("补全海报与演职员", 1, 1)

        if (!isTv) return

        /*
         * ② 集数 + ③ 集数信息：按季拉 TMDB 的集列表。
         *
         * ## 为什么按季而不是整部
         *
         * `seasonEpisodes` 一次只给一季。60 集的剧通常 1~2 季，
         * 也就是 1~2 个请求。整部剧几百集全拉没有对应接口。
         *
         * ## 存哪
         *
         * 存 `EpisodeInfoStore`（按 tvId:season 索引），不碰绑定表 ——
         * 那是刮削产物，这是 TMDB 补全数据，生命周期不同。
         *
         * 详情页读它来显示集名和剧照，命中缓存就不走网络。
         */
        /*
         * 要补哪几季。
         *
         * ## 两条路都要（真机「悬案」踩的）
         *
         * · 目录级绑定：`seasonGroups()` 有季集结构 → 从它取
         * · 文件级绑定：sources 里没有 episodes → `seasonGroups()` 返回空，
         *   于是 `if (seasons.isEmpty()) return` 把后面**全部**跳过 ——
         *   集数补全和重算集号都不执行。
         *
         * 「悬案」就是文件级绑定（17 个散装文件手动升格），
         * 结果它一点都补不上。所以文件级要按各绑定自己的 season 取。
         */
        val seasons = run {
            val fromDirs = work.seasonGroups()
                .flatMap { it.seasons.asSequence() }
                .map { it.season }
            val fromFiles = work.sources
                .asSequence()
                .filter { it.isFile }
                .mapNotNull { components.store.loadFile(it.dirFid)?.season }
            (fromDirs + fromFiles).distinct().sorted().toList()
        }
        if (seasons.isEmpty()) {
            DevLog.i("Scrape", "集数补全跳过：${work.title} 没有可用的季信息")
            return
        }

        onProgress("补全集数信息", 0, seasons.size)
        var done = 0
        var tmdbTotal = 0
        for (s in seasons) {
            try {
                val infos = tmdb.seasonEpisodes(work.tmdbId, s)
                if (infos.isNotEmpty()) {
                    tmdbTotal += infos.size
                    components.episodeInfos.put(
                        work.tmdbId,
                        s,
                        infos.map { Triple(it.number, it.name, it.stillPath) },
                    )
                    DevLog.i(
                        "Scrape",
                        "TMDB 集数补全：${work.title} 第 $s 季 ${infos.size} 集",
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "补全集数 S$s 失败：${e.message}")
            }
            done++
            onProgress("补全集数信息", done, seasons.size)
        }

        /*
         * 集数校验：TMDB 说几集 vs 本地解析出几集。
         *
         * ## 为什么要校验（真机痛点）
         *
         * 集分配完全靠**文件名**解析（`assignEpisodes`）。文件名不规整时
         * 会解析失败，表现为详情页选集是空的 —— 但用户看不出为什么。
         *
         * 有了 TMDB 的集数就能给出判据：
         *
         * | 本地 | TMDB | 结论 |
         * |---|---|---|
         * | 0 | 24 | 文件命名解析不出来，需要改文件名 |
         * | 24 | 24 | 正常 |
         * | 26 | 24 | 多了 2 集（花絮/特别篇），正常 |
         * | 8 | 24 | 只解析出 1/3，多半是命名不统一 |
         *
         * 只记日志不改数据 —— 自动「补齐」集号需要猜，
         * 猜错比空着更糟（用户点第 5 集会播错文件）。
         */
        val localTotal = work.sources.sumOf { it.episodes.size }
        if (tmdbTotal > 0) {
            val diff = localTotal - tmdbTotal
            val hint = when {
                localTotal == 0 ->
                    "本地一集都没解析出来，多半是文件名没有集号"
                diff < -2 * (tmdbTotal / 10).coerceAtLeast(1) ->
                    "本地比 TMDB 少很多，文件名可能不统一"
                else -> "正常"
            }
            DevLog.i(
                "Scrape",
                "集数校验：${work.title} 本地 $localTotal 集 / TMDB $tmdbTotal 集 —— $hint",
            )
        }

        /*
         * ④ 重算集号（修已存在的错绑定）。
         *
         * ## 为什么必须有这一步（Master 报的「悬案」）
         *
         * 「悬案」是从「其他视频」手动升格成影视的。升格代码当时写死了
         * `episode = 1`，于是 17 个文件（`01.mkv`…`17临时.mp4`、
         * `S01E01.mp4`/`S01E02.mp4`）全变成「第 1 集的 17 个版本」——
         * 文件名里明明有集号。
         *
         * 光修升格代码不够：**已经写错的数据还躺在绑定表里**。
         * 用户点「TMDB 信息补全」就该把它修正，这也是这个功能的语义。
         *
         * ## 修什么、不修什么
         *
         * 只重算 season/episode，**不动 tmdbId 和 manual 标记** ——
         * 用户手动选的片是对的，错的只是集号。
         */
        onProgress("重算集号", 0, 1)
        rebuildEpisodeNumbers(work)
        onProgress("重算集号", 1, 1)
    }

    /**
     * 重算一部作品的集号（只改 season/episode，不动 tmdbId/manual）。
     *
     * 两条路分开走：
     *
     * | 绑定类型 | 怎么重算 |
     * |---|---|
     * | 目录级（series） | 重新列目录 → `assignEpisodes` 全套分配 |
     * | 文件级（files） | 逐个重新解析文件名 |
     *
     * 目录级不能只按单个文件名解析：一部剧的集常常在多层画质子目录里
     * （`剧名/4K SDR/01.mkv`），`assignEpisodes` 会按目录分组判序列，
     * 单文件解析会漏掉这个上下文。
     */
    private suspend fun rebuildEpisodeNumbers(work: MediaLibrary.Work) {
        // ① 目录级
        for (src in work.sources.filter { !it.isFile }) {
            val binding = components.store.loadSeries(src.dirFid) ?: continue
            try {
                /*
                 * 文件列表优先从**索引**取，而不是重新列目录。
                 *
                 * ## 为什么（真机：披荆斩棘列到 0 个文件）
                 *
                 * `effectiveListDir` 在 `rescanWork` 里绑的是默认夸克源，
                 * 而这条绑定的 fid 未必在那个源的可见范围内 ——
                 * 真机现象是日志「列到 0 个媒体文件」，于是季号、
                 * 集号全部重算不了，用户点多少次补全都没用。
                 *
                 * 索引是网盘的本地镜像（62 个子项都在），直接读它
                 * 既准确又零请求。
                 */
                val indexed = components.driveIndex.children(src.dirFid)
                    .filter { it.kind == DriveIndex.NodeKind.File && it.isMedia }
                    .map {
                        ScrapeService.FileInput(
                            fid = it.fid,
                            name = it.name,
                            dirHint = binding.dirName,
                        )
                    }
                val files = if (indexed.isNotEmpty()) {
                    indexed
                } else {
                    // 索引里没有 → 退回实时列目录
                    effectiveListDir(src.dirFid)
                        .filter { it.isMedia || it.isArchive }
                        .map {
                            ScrapeService.FileInput(
                                fid = it.fid,
                                name = it.name,
                                dirHint = binding.dirName,
                            )
                        }
                }
                DevLog.i("Scrape", "重算目录 ${binding.dirName}：拿到 ${files.size} 个媒体文件")
                if (files.isEmpty()) continue
                /*
                 * 季号：**先按目录名里的年份重新解析**，再用它当默认季。
                 *
                 * ## 为什么不能直接用 binding.season（真机：披荆斩棘2025）
                 *
                 * 老的绑定 `season` 是 null（识别时没算季），于是
                 * `?: 1` 把 2025 那季永远定成第 1 季 —— 用户点了
                 * 「TMDB 信息补全」也改不过来，因为这里只重算集号、
                 * 没重算季号。
                 *
                 * TMDB 里它是 S5（S1=2021、S5=2025、S6=2026），
                 * 靠目录名「披荆斩棘2025」的年份匹配才对得上。
                 */
                val svc = components.serviceOrNull() ?: continue
                val seasonNum = svc.resolveSeason(
                    dirName = binding.dirName,
                    tvId = binding.tmdbId,
                    mediaType = binding.mediaType,
                )
                val eps = svc.assignEpisodes(files, seasonNum)
                if (eps.isEmpty()) continue

                /*
                 * 换类型：ScrapeService.EpisodeAssignment → 绑定表那个。
                 *
                 * 两个类字段完全一样，历史原因各留了一份（一个在网络层
                 * 一个在存储层，都不该反向依赖对方）。这里显式转换，
                 * 让两边保持独立。
                 */
                val stored = eps.map {
                    ScrapeStore.SeriesBinding.EpisodeAssignment(
                        fileFid = it.fileFid,
                        fileName = it.fileName,
                        season = it.season,
                        episode = it.episode,
                        dirHint = it.dirHint,
                        partHint = it.partHint,
                    )
                }

                val changed = epNumbersDiffer(binding.episodes, stored)
                val seasonChanged = binding.season != (if (seasonNum != 1) seasonNum else null)
                components.store.saveSeries(
                    binding.copy(
                        episodes = stored,
                        // 季号也写回去 —— 否则下次进来又退回第 1 季
                        season = if (seasonNum != 1) seasonNum else null,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
                if (seasonChanged) {
                    DevLog.i(
                        "Scrape",
                        "重算季号：${binding.dirName} 第 $seasonNum 季（按目录年份匹配）",
                    )
                }
                if (changed) {
                    DevLog.i("Scrape", "重算集号：${binding.dirName} ${stored.size} 集（有变化）")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Scrape", "重算集号失败 ${binding.dirName}：${e.message}")
            }
        }

        /*
         * ② 文件级：**整批**重算，不是逐个解析。
         *
         * ## 为什么必须整批（真机：伟大的长征 E0 有 240 个版本）
         *
         * 那 336 个文件叫 `12(2).mkv`、`09(2).mkv`、`39.mkv` ——
         * 全是纯数字带副本后缀。逐个 `NameParser.parseFile` 只能拿到
         * `bareNumber`，而「这个数字是集号还是分辨率」必须看
         * **同目录的序列**才能判断。
         *
         * 原先这里逐个解析 → 拿不到 episode → 全部保持原值 0 →
         * 详情页出现「第 0 集 · 240 个版本」。
         *
         * `assignEpisodes` 就是干这个的：它按 dirHint 分组判序列。
         * 把文件级绑定当成一个虚拟目录喂给它，一次算准。
         */
        val fileSources = work.sources.filter { it.isFile }
        if (fileSources.isEmpty()) return

        val bindings = fileSources.mapNotNull { src ->
            components.store.loadFile(src.dirFid)?.let { it to src }
        }
        if (bindings.isEmpty()) return

        // 用文件名当 FileInput，dirHint 用绑定里已有的（区分画质子目录）
        val inputs = bindings.map { (b, _) ->
            ScrapeService.FileInput(
                fid = b.fileFid,
                name = b.fileName,
                dirHint = "",
            )
        }
        val assigned = components.serviceOrNull()?.assignEpisodes(inputs, 1) ?: return
        if (assigned.isEmpty()) return

        val byFid = assigned.associateBy { it.fileFid }
        var fixed = 0
        for ((b, _) in bindings) {
            val a = byFid[b.fileFid] ?: continue
            // 还是算不出来（episode 没变）就跳过，别无意义写盘
            if (a.season == b.season && a.episode == b.episode) continue
            components.store.saveFile(
                b.copy(
                    season = a.season,
                    episode = a.episode,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            fixed++
        }
        if (fixed > 0) {
            DevLog.i("Scrape", "重算集号：${work.title} 修正 $fixed 个文件的集号（整批）")
        }
    }

    /** 集分配有没有实质变化（避免无意义的写盘）。 */
    private fun epNumbersDiffer(
        old: List<ScrapeStore.SeriesBinding.EpisodeAssignment>,
        fresh: List<ScrapeStore.SeriesBinding.EpisodeAssignment>,
    ): Boolean {
        if (old.size != fresh.size) return true
        val byFid = old.associateBy { it.fileFid }
        for (n in fresh) {
            val o = byFid[n.fileFid] ?: return true
            if (o.season != n.season || o.episode != n.episode) return true
        }
        return false
    }

    private companion object {
        /**
         * 距上次全量超过这个时长，强制走一次全量。
         *
         * ## 为什么需要
         *
         * 增量靠指纹判脏，判错会一直错下去（漂移累积）。
         * 定期全量把基准拉回来。
         *
         * 12 小时是权衡：太勤等于没做增量（每次刮削都全量），
         * 太懒则错了要错很久（用户看到旧数据）。
         */
        private const val FULL_SYNC_MAX_AGE = 12L * 60 * 60 * 1000

        /**
         * 补元信息的并发度。
         *
         * 和扫描同为 4 路：TMDB 免费额度对突发请求不友好，
         * 开太大容易被限流；4 路已能把串行的 20~40 秒压到 10 秒内。
         */
        const val META_CONCURRENCY = 4
    }
}
