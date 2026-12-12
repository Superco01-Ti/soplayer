package app.soplayer

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 开发者模式：运行时诊断能力的开关与数据源。
 *
 * ## 为什么要有它
 *
 * 这个 App 的核心链路（刮削、增量同步、播放）都依赖网络和网盘状态，
 * 出问题时**光看界面猜不出来**。以前只能靠 `adb logcat`，
 * 但那要求连着电脑 —— 用户在手机上遇到问题就完全抓瞎。
 *
 * 有了它，这些都能在手机上看：
 *
 * | 能力 | 解决什么 |
 * |---|---|
 * | 实时日志 | 不用连电脑就能看到内部发生了什么 |
 * | 运行时状态 | 索引多大、绑定多少、这次走了全量还是增量 |
 * | 文件分析 | 直接看 JSON 数据文件，确认落盘内容对不对 |
 * | 调试开关 | 强制走某条分支，快速验证 |
 *
 * ## 默认关闭
 *
 * 日志采集会常驻内存、持续写文件，对性能有实际影响。
 * 默认关，用户主动打开才启动。
 */
class DevMode(context: Context) {

    private val prefs = context.getSharedPreferences("dev_mode", Context.MODE_PRIVATE)

    /** 开发者模式总开关。关着时下面所有能力都不工作。 */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(v) = prefs.edit().putBoolean(KEY_ENABLED, v).apply()

    /**
     * 是否把日志也写进文件。
     *
     * 写文件的好处是**崩溃后还能看**（进程被杀，内存里的日志就没了）。
     * 代价是持续 IO，所以单独一个开关。
     */
    var persistLogs: Boolean
        get() = prefs.getBoolean(KEY_PERSIST, false)
        set(v) = prefs.edit().putBoolean(KEY_PERSIST, v).apply()

    /**
     * 刮削模式：全量同步。
     *
     * ## 默认全量（2026-12-12）
     *
     * 模式选择已从开发者选项搬到设置主页「影视识别（刮削）」，
     * 是普通用户可见可选的功能，不再是调试开关。默认全量 =
     * 第一次刮削稳稳重建完整索引；用户想要快，自己切到增量。
     *
     * 与 forceIncremental 互斥（见 applySwitch）：一个开另一个自动关。
     */
    var forceFullSync: Boolean
        get() = prefs.getBoolean(KEY_FORCE_FULL, true)
        set(v) = prefs.edit().putBoolean(KEY_FORCE_FULL, v).apply()

    /** 强制下次同步走增量（即使快照为空，用来验证增量分支）。 */
    var forceIncremental: Boolean
        get() = prefs.getBoolean(KEY_FORCE_INC, false)
        set(v) = prefs.edit().putBoolean(KEY_FORCE_INC, v).apply()

    companion object {
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PERSIST = "persist_logs"
        private const val KEY_FORCE_FULL = "force_full_sync"
        private const val KEY_FORCE_INC = "force_incremental"

        /** 日志文件保留的最大行数。 */
        const val LOG_MAX_LINES = 2000

        fun logFile(context: Context): File =
            File(context.filesDir, "devmode/app.log")

        /**
         * 进程启动时恢复调试开关的**副作用**。
         *
         * ## 为什么不恢复 prefs 就够了（真机缺口）
         *
         * `persistLogs` 存的是布尔值，但「真的写文件」要靠
         * [DevLog.setPersistFile] 注入文件路径。那个调用原来只在
         * 点开关那一刻发生 —— 进程重启后没人再调，于是：
         *
         * - prefs 里 `persist_logs=true`、页面 checkbox 也回显 true
         * - 但日志根本没往文件里写（副作用丢了）
         *
         * 开关「存住了却没生效」，比存不住更隐蔽。启动时补一次即可。
         */
        fun restore(context: Context) {
            val dev = DevMode(context)
            DevLog.setPersistFile(if (dev.persistLogs) logFile(context) else null)
        }

        /**
         * 写一个调试开关（权威分派，唯一的写口径）。
         *
         * ## 为什么收在一处
         *
         * 写开关有两个入口：HTTP 调试接口 [DevHandlers.setConfig] 和
         * 页面 JS bridge（WebData）。分派逻辑（尤其互斥和日志落盘副作用）
         * 要是写两份，早晚会分叉 —— 页面上开的和接口里读的对不上。
         *
         * 两个入口都调这里，规则只留一份。
         *
         * @return true 表示键认识并写入；false 表示未知键
         */
        fun applySwitch(context: Context, key: String, enabled: Boolean): Boolean {
            val dev = DevMode(context)
            when (key) {
                "devMode" -> {
                    dev.enabled = enabled
                    /* 总开关关掉时，日志落盘也一起关 —— 不留后台写文件 */
                    if (!enabled && dev.persistLogs) {
                        dev.persistLogs = false
                        DevLog.setPersistFile(null)
                    }
                }
                "persistLogs" -> {
                    dev.persistLogs = enabled
                    DevLog.setPersistFile(if (enabled) DevMode.logFile(context) else null)
                }
                "forceFullSync" -> {
                    dev.forceFullSync = enabled
                    if (enabled) dev.forceIncremental = false
                }
                "forceIncremental" -> {
                    dev.forceIncremental = enabled
                    if (enabled) dev.forceFullSync = false
                }
                else -> return false
            }
            return true
        }
    }
}

/**
 * 应用内日志缓冲。
 *
 * ## 为什么要自己维护一份
 *
 * `logcat` 是系统级的，读它要权限、要 adb。而这个 App 的用户
 * 不可能都连着电脑。所以关键路径的日志在这里再留一份，
 * 开发者模式打开时就能在界面上直接看。
 *
 * ## 环形缓冲
 *
 * 只留最近 [DevMode.LOG_MAX_LINES] 行。日志是诊断工具，
 * 不是审计记录 —— 无限增长会把手机存储吃满。
 */
object DevLog {

    private const val MAX = DevMode.LOG_MAX_LINES

    private val lines = ArrayDeque<String>(MAX)
    private val lock = Any()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** 写日志时是否额外落盘（开发者模式里可开）。 */
    @Volatile
    private var persistFile: File? = null

    /** 开启落盘。传 null 关闭。 */
    fun setPersistFile(f: File?) {
        persistFile = f
        if (f != null) {
            // 启动时清空，避免旧日志混进来
            runCatching {
                f.parentFile?.mkdirs()
                f.writeText("")
            }
        }
    }

    fun i(tag: String, msg: String) = append("I", tag, msg)
    fun w(tag: String, msg: String) = append("W", tag, msg)
    fun e(tag: String, msg: String) = append("E", tag, msg)

    private fun append(level: String, tag: String, msg: String) {
        val line = "${fmt.format(Date())} $level/$tag: $msg"
        synchronized(lock) {
            if (lines.size >= MAX) lines.removeFirst()
            lines.addLast(line)
        }
        // 同时打到 logcat，保持 adb 可用。
        //
        // 包 runCatching：JVM 单测里 android.util.Log 是空桩，
        // 调它会抛 "not mocked"。开发者日志不该让调用方崩溃 ——
        // 内存缓冲和落盘已经在上面做了，logcat 只是附加通道。
        runCatching {
            when (level) {
                "E" -> android.util.Log.e(tag, msg)
                "W" -> android.util.Log.w(tag, msg)
                else -> android.util.Log.i(tag, msg)
            }
        }
        persistFile?.let { f ->
            runCatching { f.appendText(line + "\n") }
        }
    }

    /** 最近 [n] 行，最新的在最后。 */
    fun tail(n: Int = 200): List<String> = synchronized(lock) {
        if (lines.isEmpty()) return emptyList()
        val from = maxOf(0, lines.size - n)
        lines.toList().subList(from, lines.size)
    }

    fun all(): List<String> = synchronized(lock) { lines.toList() }

    fun clear() = synchronized(lock) { lines.clear() }
}

/**
 * 运行时状态快照 —— 开发者模式首页显示这些。
 *
 * ## 为什么显示这些字段
 *
 * 它们正好覆盖「刮削出问题时最需要确认的东西」：
 *
 * · 索引多大 → 全量同步有没有真的跑
 * · 上次同步多久前 → 该走全量还是增量
 * · 绑定多少条 → 识别结果有没有写进去
 * · 这次走了哪条路 → 增量到底生效没有
 */
data class RuntimeSnapshot(
    val indexNodes: Int,
    val indexDirs: Int,
    val indexMediaFiles: Int,
    val indexBytes: Long,
    val lastSyncedAgoMs: Long,
    val seriesBindings: Int,
    val fileBindings: Int,
    val bindingsBytes: Long,
    val devMode: Boolean,
    val persistLogs: Boolean,
    val forceFull: Boolean,
    val forceIncremental: Boolean,
    val lastSyncMode: String,
    val lastSyncDetail: String,
) {
    /** 人类可读的「多久以前」。 */
    val lastSyncedLabel: String
        get() = when {
            lastSyncedAgoMs <= 0 -> "从未同步"
            lastSyncedAgoMs < 60_000 -> "${lastSyncedAgoMs / 1000} 秒前"
            lastSyncedAgoMs < 3_600_000 -> "${lastSyncedAgoMs / 60_000} 分钟前"
            lastSyncedAgoMs < 86_400_000 -> "${lastSyncedAgoMs / 3_600_000} 小时前"
            else -> "${lastSyncedAgoMs / 86_400_000} 天前"
        }

    companion object {
        /**
         * 采集一次快照。
         *
         * 全部读本地文件/内存，不发网络请求 —— 开发者模式下
         * 用户可能反复点刷新，不能因为诊断动作产生副作用。
         */
        fun capture(context: Context, components: ScrapeComponents): RuntimeSnapshot {
            val cfg = DevMode(context)
            val idx = components.driveIndex
            val idxFile = File(context.filesDir, "scrape/drive_index.json")
            val bindFile = File(context.filesDir, "scrape/scrape_bindings.json")

            val now = System.currentTimeMillis()
            val last = idx.lastSyncedAt()

            return RuntimeSnapshot(
                indexNodes = idx.count(),
                indexDirs = idx.allDirs().size,
                indexMediaFiles = idx.allMediaFiles().size,
                indexBytes = if (idxFile.exists()) idxFile.length() else 0L,
                lastSyncedAgoMs = if (last > 0) now - last else 0L,
                seriesBindings = components.store.allSeries().size,
                fileBindings = components.store.allFiles().size,
                bindingsBytes = if (bindFile.exists()) bindFile.length() else 0L,
                devMode = cfg.enabled,
                persistLogs = cfg.persistLogs,
                forceFull = cfg.forceFullSync,
                forceIncremental = cfg.forceIncremental,
                lastSyncMode = SyncTrace.mode,
                lastSyncDetail = SyncTrace.detail,
            )
        }
    }
}

/**
 * 记录「上一次同步走了哪条路」。
 *
 * ## 为什么落盘
 *
 * 只在内存里的话，**App 重启就清空** —— 而开发者模式最常见的用法
 * 恰恰是「刚才刮削不对劲，我打开看看」。重启后显示「未运行」
 * 等于什么都没记。
 *
 * 落盘后即使进程被杀，下次打开仍能看到上一轮走了哪条路。
 */
object SyncTrace {

    @Volatile
    private var _mode: String = "未运行"

    @Volatile
    private var _detail: String = ""

    private var prefs: android.content.SharedPreferences? = null

    /** 初始化。传 null 时不落盘（单测）。 */
    fun attach(ctx: android.content.Context?) {
        prefs = ctx?.getSharedPreferences("sync_trace", android.content.Context.MODE_PRIVATE)
        prefs?.let {
            _mode = it.getString(KEY_MODE, "未运行") ?: "未运行"
            _detail = it.getString(KEY_DETAIL, "") ?: ""
        }
    }

    val mode: String get() = _mode
    val detail: String get() = _detail

    fun record(mode: String, detail: String) {
        _mode = mode
        _detail = detail
        prefs?.edit()?.putString(KEY_MODE, mode)?.putString(KEY_DETAIL, detail)?.apply()
    }

    private const val KEY_MODE = "mode"
    private const val KEY_DETAIL = "detail"
}

/**
 * App 私有目录的文件浏览（开发者模式「文件分析」用）。
 *
 * ## 安全边界
 *
 * 只允许浏览 `filesDir` 和 `cacheDir` 之下 —— 那是 App 自己的数据。
 * 不允许 `..` 逃逸，不允许读别的应用或系统目录。
 */
object DevFiles {

    data class Item(
        val name: String,
        val path: String,
        val isDir: Boolean,
        val size: Long,
        val modifiedAt: Long,
    )

    /** 允许浏览的根目录。 */
    fun roots(context: Context): List<Pair<String, File>> = listOf(
        "files" to context.filesDir,
        "cache" to context.cacheDir,
    )

    /**
     * 列一个目录。
     *
     * @param path 绝对路径，必须在允许的根之下
     */
    fun list(context: Context, path: String): List<Item> {
        val dir = File(path)
        if (!isAllowed(context, dir)) return emptyList()
        val kids = dir.listFiles() ?: return emptyList()
        return kids
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name })
            .map {
                Item(
                    name = it.name,
                    path = it.absolutePath,
                    isDir = it.isDirectory,
                    size = if (it.isFile) it.length() else 0L,
                    modifiedAt = it.lastModified(),
                )
            }
    }

    /**
     * 读文件内容（只读文本，最多 [maxChars] 字符）。
     *
     * 二进制文件返回 null —— 界面上显示乱码没有意义。
     */
    fun readText(context: Context, path: String, maxChars: Int = 200_000): String? {
        val f = File(path)
        if (!isAllowed(context, f) || !f.isFile) return null
        if (f.length() > 5L * 1024 * 1024) return null   // 超大文件不读
        return runCatching {
            val text = f.readText()
            // 简单判断是不是二进制：有大量不可打印字符
            val printable = text.count { it == '\n' || it == '\r' || it == '\t' || it >= ' ' }
            if (printable < text.length * 0.9) return null
            if (text.length > maxChars) text.take(maxChars) + "\n…（已截断）" else text
        }.getOrNull()
    }

    /** 把 JSON 格式化一下，便于人读。 */
    fun prettyJson(raw: String): String = runCatching {
        val t = raw.trim()
        when {
            t.startsWith("{") -> JSONObject(t).toString(2)
            t.startsWith("[") -> JSONArray(t).toString(2)
            else -> raw
        }
    }.getOrDefault(raw)

    /** 路径必须在 App 私有目录下，且不含 `..` 逃逸。 */
    private fun isAllowed(context: Context, f: File): Boolean {
        val canonical = runCatching { f.canonicalFile }.getOrNull() ?: return false
        val roots = listOf(
            runCatching { context.filesDir.canonicalFile }.getOrNull(),
            runCatching { context.cacheDir.canonicalFile }.getOrNull(),
        ).filterNotNull()
        return roots.any { root ->
            canonical.path == root.path || canonical.path.startsWith(root.path + File.separator)
        }
    }

    /** 人类可读大小。 */
    fun sizeLabel(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
    }

    /** 设备信息，报问题时附上。 */
    fun deviceInfo(): String = buildString {
        appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("${Build.MANUFACTURER} ${Build.MODEL}")
        append("ABI: ${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"}")
    }
}
