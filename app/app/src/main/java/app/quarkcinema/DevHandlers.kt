package app.quarkcinema

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 把 App 的真实能力接给 [DevServer]。
 *
 * ## 为什么单独一个文件
 *
 * [DevServer] 只管 HTTP，不认识 ViewModel / ScrapeStore / DriveIndex。
 * 这里是「胶水层」：把那些能力翻译成接口要的形状。
 *
 * 分开的好处是 [DevServer] 可以单测（塞假 Handlers），
 * 而这里不需要单测（它只做转发）。
 */
class DevHandlers(
    private val context: Context,
    private val components: ScrapeComponents,
    private val viewModel: AppViewModel,
    /** 夸克 API。调试接口自己绑刮削依赖时要用。 */
    private val quark: QuarkApi,
    /** 当前 cookie。闭包而不是值 —— 登录态会刷新。 */
    private val cookieOf: () -> String,
) : DevServer.Handlers {

    /**
     * 确保刮削依赖已就绪。
     *
     * ## 为什么接口要自己绑一次
     *
     * `bindScrapeRunner` 由媒体库页调用 —— 那是 UI 的生命周期。
     * 但调试接口是「随时可用」的入口，不该要求用户先点某个页面。
     *
     * 这里直接用当前 cookie 重新绑一次。代价是每次刮削多一次
     * 读 SharedPreferences，可以忽略。
     */
    private fun ensureScrapeBound() {
        val cookie = cookieOf()
        if (cookie.isBlank()) return
        viewModel.bindScrapeRunner(
            listDir = { fid -> quark.listDrive(cookie, fid) },
            pathList = { paths -> quark.pathList(cookie, paths) },
        )
    }

    override fun state(): JSONObject {
        val s = RuntimeSnapshot.capture(context, components)
        return JSONObject()
            .put("ok", true)
            .put("indexNodes", s.indexNodes)
            .put("indexDirs", s.indexDirs)
            .put("indexMediaFiles", s.indexMediaFiles)
            .put("indexBytes", s.indexBytes)
            .put("lastSyncedAgoMs", s.lastSyncedAgoMs)
            .put("lastSyncedLabel", s.lastSyncedLabel)
            .put("seriesBindings", s.seriesBindings)
            .put("fileBindings", s.fileBindings)
            .put("bindingsBytes", s.bindingsBytes)
            .put("devMode", s.devMode)
            .put("lastSyncMode", s.lastSyncMode)
            .put("lastSyncDetail", s.lastSyncDetail)
            .put("scanState", viewModel.scrapeRunner.state.value.toString())
    }

    override fun logs(n: Int): JSONArray {
        val arr = JSONArray()
        for (line in DevLog.tail(n.coerceIn(1, 2000))) arr.put(line)
        return arr
    }

    override fun syncTrace(): JSONObject = JSONObject()
        .put("ok", true)
        .put("mode", SyncTrace.mode)
        .put("detail", SyncTrace.detail)

    override fun scrape(mode: String): JSONObject {
        val cfg = DevMode(context)

        // 接口可能在任何页面被调用，先保证依赖就绪
        ensureScrapeBound()

        /*
         * 强制开关要在触发前设好 —— ScrapeRunner 在 runOne 里读它。
         */
        when (mode.lowercase()) {
            "full" -> {
                cfg.enabled = true
                cfg.forceFullSync = true
                cfg.forceIncremental = false
            }
            "incremental", "inc" -> {
                cfg.enabled = true
                cfg.forceIncremental = true
                cfg.forceFullSync = false
            }
            "auto" -> {
                cfg.forceFullSync = false
                cfg.forceIncremental = false
            }
            else -> return JSONObject()
                .put("ok", false)
                .put("error", "mode 只能是 auto/full/incremental")
        }

        val runner = viewModel.scrapeRunner
        if (runner.isRunning) {
            return JSONObject()
                .put("ok", false)
                .put("error", "刮削已在运行中")
                .put("state", runner.state.value.toString())
        }

        /*
         * 一次全源刮削。和 UI 上点「开始」走同一条路径 ——
         * 接口调试必须命中真实链路，否则验的不是用户会遇到的东西。
         *
         * ## 源列表为空时的兜底
         *
         * `sourcesForScrape()` 依赖 UI 进过媒体库页才会绑定。
         * 但接口是「随时可用」的调试入口，不该要求用户先点某个页面。
         *
         * 空列表时退回「只有夸克」—— 那是默认源，也是最常见的场景。
         * 不能直接返回错误，否则调试第一步就卡住。
         */
        val sources = viewModel.sourcesForScrape()
        val targets: List<MediaSource?> = if (sources.isEmpty()) {
            listOf(null)
        } else {
            sources.map { it as MediaSource? }
        }
        val hasExternal = targets.any { it?.id != SourceRegistry.QUARK_ID }
        val runMode = if (hasExternal) ScrapeMode.NATIVE else ScrapeMode.AI

        runner.start(runMode, targets)

        return JSONObject()
            .put("ok", true)
            .put("started", true)
            .put("mode", mode)
            .put("runMode", runMode.name)
            .put("sources", targets.size)
            .put("hint", "轮询 /state 的 scanState 看进度，/logs 看过程")
    }

    override fun listFiles(path: String?): JSONArray {
        val arr = JSONArray()
        if (path.isNullOrBlank()) {
            // 根：列出允许的两个入口
            for ((label, dir) in DevFiles.roots(context)) {
                arr.put(
                    JSONObject()
                        .put("name", label)
                        .put("path", dir.absolutePath)
                        .put("isDir", true)
                        .put("size", 0)
                )
            }
            return arr
        }
        for (it in DevFiles.list(context, path)) {
            arr.put(
                JSONObject()
                    .put("name", it.name)
                    .put("path", it.path)
                    .put("isDir", it.isDir)
                    .put("size", it.size)
                    .put("sizeLabel", DevFiles.sizeLabel(it.size))
                    .put("modifiedAt", it.modifiedAt)
            )
        }
        return arr
    }

    override fun readFile(path: String): JSONObject {
        val raw = DevFiles.readText(context, path)
            ?: return JSONObject().put("ok", false).put("error", "无法读取（二进制/过大/越权）")
        val pretty = DevFiles.prettyJson(raw)
        return JSONObject()
            .put("ok", true)
            .put("path", path)
            .put("bytes", File(path).length())
            .put("content", pretty)
    }

    override fun config(): JSONObject {
        val dev = DevMode(context)
        val archive = ArchiveConfig(context)
        return JSONObject()
            .put("ok", true)
            .put("devMode", dev.enabled)
            .put("persistLogs", dev.persistLogs)
            .put("forceFullSync", dev.forceFullSync)
            .put("forceIncremental", dev.forceIncremental)
            .put("autoCleanArchive", archive.autoCleanOnStart)
    }

    override fun setConfig(key: String, value: String): JSONObject {
        val dev = DevMode(context)
        val bool = value.equals("true", true) || value == "1"
        when (key) {
            "devMode" -> dev.enabled = bool
            "persistLogs" -> {
                dev.persistLogs = bool
                DevLog.setPersistFile(if (bool) DevMode.logFile(context) else null)
            }
            "forceFullSync" -> {
                dev.forceFullSync = bool
                if (bool) dev.forceIncremental = false
            }
            "forceIncremental" -> {
                dev.forceIncremental = bool
                if (bool) dev.forceFullSync = false
            }
            "autoCleanArchive" -> ArchiveConfig(context).autoCleanOnStart = bool
            else -> return JSONObject().put("ok", false).put("error", "未知配置项 $key")
        }
        return config().put("updated", key).put("value", bool)
    }
}
