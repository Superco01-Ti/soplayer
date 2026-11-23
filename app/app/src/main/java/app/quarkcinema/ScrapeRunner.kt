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

                _state.value = State.Done(
                    mode = ScrapeMode.NATIVE,
                    dirs = scanned,
                    works = countWorks(),
                    message = "已重新识别「${work.title}」：$scanned 个资源",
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
        val dev = DevMode(components.app)
        val forceFull = dev.enabled && dev.forceFullSync
        val forceInc = dev.enabled && dev.forceIncremental

        if (!hasSnapshot || tooOld || !canIncremental || forceFull) {
            /*
             * 这条日志是排查「为什么又走全量」的唯一证据。
             *
             * 四个值分别对应四个可能原因，缺一个就不知道到底卡在哪：
             * · hasSnapshot=false  → 索引没建（首次 / 被清）
             * · tooOld=true        → 距上次同步超 12 小时
             * · canIncremental=false → 不是夸克源，或没注入指纹能力
             * · forceFull=true     → 开发者模式强制
             */
            DevLog.i(
                "Sync",
                "走全量 hasSnapshot=$hasSnapshot tooOld=$tooOld canIncremental=$canIncremental " +
                    "forceFull=$forceFull " +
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
