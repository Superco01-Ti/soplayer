package app.quarkcinema

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

/**
 * 开发者模式的调试服务：把 App 内部能力暴露成 HTTP 接口。
 *
 * ## 为什么需要它
 *
 * 调试这个 App 的痛点是**改一行代码就要重装一次 APK**（编译 20 秒 +
 * 安装 10 秒 + 手动点击若干次）。一个「为什么走了全量」的问题，
 * 光靠加日志重装就要来回好几轮。
 *
 * 这个服务把状态读取、日志查看、刮削触发、配置修改都做成接口，
 * 调试时直接发请求就行 —— 不用重新编译，也不用在手机上点来点去。
 *
 * ## 安全边界
 *
 * **只绑定 127.0.0.1**，外部网络访问不到。要连它必须先
 * `adb forward tcp:18790 tcp:18790`，等于多了一道 adb 授权。
 *
 * 不开 0.0.0.0 是刻意的：同一 WiFi 下的任何设备都能扫到手机端口，
 * 而这里能触发刮削、改配置、读私有文件，不该让整个局域网都能碰。
 *
 * ## 为什么不用框架
 *
 * 只用 `ServerSocket` 手写。理由：
 * · 引入 Ktor/NanoHTTPD 会给生产包加依赖，而这功能只在开发者模式用
 * · 需要的 HTTP 子集极小（GET/POST + 查询参数 + JSON 响应）
 * · 手写约 200 行，比配一个框架的依赖和混淆规则省事
 */
class DevServer(
    private val port: Int = DEFAULT_PORT,
    private val handlers: Handlers,
) {

    /**
     * 服务要调用的 App 能力。
     *
     * 定义成接口而不是直接持有 ViewModel：服务只关心「能做什么」，
     * 不关心 App 内部怎么组织。测试里也能塞假实现。
     */
    interface Handlers {
        /** 运行时状态快照。 */
        fun state(): JSONObject

        /** 最近 n 行日志。 */
        fun logs(n: Int): JSONArray

        /** 上次同步走了哪条路。 */
        fun syncTrace(): JSONObject

        /**
         * 触发一次刮削。
         *
         * @param mode auto / full / incremental
         */
        fun scrape(mode: String): JSONObject

        /** 列目录。path 为 null 时列根。 */
        fun listFiles(path: String?): JSONArray

        /** 读文件内容。 */
        fun readFile(path: String): JSONObject

        /** 读配置。 */
        fun config(): JSONObject

        /** 改配置。 */
        fun setConfig(key: String, value: String): JSONObject
    }

    private var server: ServerSocket? = null

    @Volatile
    var running: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** 启动。已在运行则忽略。 */
    fun start(): Boolean {
        if (running) return true
        return try {
            /*
             * 绑 127.0.0.1 —— 不传 InetAddress 的话 ServerSocket
             * 会监听 0.0.0.0，整个局域网都能访问，那是安全问题。
             */
            val s = ServerSocket(port, BACKLOG, InetAddress.getByName("127.0.0.1"))
            server = s
            running = true
            lastError = null
            thread(name = "dev-server", isDaemon = true) { acceptLoop(s) }
            DevLog.i("DevServer", "调试服务已启动 http://127.0.0.1:$port")
            true
        } catch (e: Exception) {
            lastError = e.message
            DevLog.e("DevServer", "启动失败：${e.message}")
            false
        }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        DevLog.i("DevServer", "调试服务已停止")
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val conn = try {
                s.accept()
            } catch (e: Exception) {
                // close() 会让 accept 抛异常，那是正常退出
                if (running) DevLog.w("DevServer", "accept 失败：${e.message}")
                break
            }
            /*
             * 每个连接一个线程。
             *
             * 调试服务并发量极小（就一个人在发请求），不值得上线程池。
             * 但要保证一个慢请求不阻塞后续请求。
             */
            thread(isDaemon = true) { serve(conn) }
        }
    }

    private fun serve(conn: Socket) {
        try {
            conn.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(conn.getInputStream())
            val output = BufferedOutputStream(conn.getOutputStream())

            val req = readRequest(input) ?: run {
                writeResponse(output, 400, err("无法解析请求"))
                return
            }

            val (status, body) = route(req)
            writeResponse(output, status, body)
        } catch (e: Exception) {
            // 连接断了/超时都是常态，不吵
            runCatching {
                DevLog.w("DevServer", "处理请求失败：${e.message}")
            }
        } finally {
            runCatching { conn.close() }
        }
    }

    // ============================================================ HTTP 解析

    private data class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
    )

    /**
     * 读一个请求。
     *
     * 只解析需要的部分：请求行 + 查询参数。
     * Header 全读掉（要读到空行才知道 header 结束），但不使用。
     */
    private fun readRequest(input: InputStream): Request? {
        val line = readLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val fullPath = parts[1]

        // 读掉 headers 到空行
        var guard = 0
        while (guard++ < 100) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
        }

        val qIdx = fullPath.indexOf('?')
        val path = if (qIdx >= 0) fullPath.substring(0, qIdx) else fullPath
        val query = if (qIdx >= 0) parseQuery(fullPath.substring(qIdx + 1)) else emptyMap()
        return Request(method, path, query)
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (prev == '\r'.code && b == '\n'.code) {
                sb.setLength(sb.length - 1)   // 去掉 \r
                return sb.toString()
            }
            sb.append(b.toChar())
            prev = b
            if (sb.length > MAX_LINE) return null
        }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (kv in raw.split('&')) {
            if (kv.isEmpty()) continue
            val i = kv.indexOf('=')
            val k = if (i >= 0) kv.substring(0, i) else kv
            val v = if (i >= 0) kv.substring(i + 1) else ""
            out[decode(k)] = decode(v)
        }
        return out
    }

    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    // ============================================================ 路由

    private fun route(req: Request): Pair<Int, String> {
        val q = req.query
        return try {
            when {
                req.path == "/" || req.path == "/help" -> 200 to help()

                req.path == "/state" -> 200 to handlers.state().toString(2)

                req.path == "/logs" -> {
                    val n = q["n"]?.toIntOrNull() ?: 200
                    200 to handlers.logs(n).toString(2)
                }

                req.path == "/sync" -> 200 to handlers.syncTrace().toString(2)

                req.path == "/scrape" -> {
                    val mode = q["mode"] ?: "auto"
                    200 to handlers.scrape(mode).toString(2)
                }

                req.path == "/files" -> 200 to handlers.listFiles(q["path"]).toString(2)

                req.path == "/file" -> {
                    val p = q["path"]
                    if (p.isNullOrBlank()) 400 to err("缺少 path")
                    else 200 to handlers.readFile(p).toString(2)
                }

                req.path == "/config" -> {
                    if (req.method == "POST" || q.containsKey("key")) {
                        val k = q["key"]
                        val v = q["value"]
                        if (k.isNullOrBlank() || v == null) 400 to err("缺少 key 或 value")
                        else 200 to handlers.setConfig(k, v).toString(2)
                    } else {
                        200 to handlers.config().toString(2)
                    }
                }

                else -> 404 to err("未知路径 ${req.path}，看 / 有哪些接口")
            }
        } catch (e: Exception) {
            DevLog.e("DevServer", "${req.path} 出错：${e.message}")
            500 to err(e.message ?: "内部错误")
        }
    }

    private fun help(): String = JSONObject()
        .put("服务", "SoPlayer 开发者模式调试接口")
        .put(
            "接口",
            JSONArray().apply {
                put("GET  /state                 运行时状态（索引/绑定/同步方式）")
                put("GET  /logs?n=200            最近 n 行日志")
                put("GET  /sync                  上次同步走了哪条路")
                put("POST /scrape?mode=auto      触发刮削（auto/full/incremental）")
                put("GET  /files?path=...        列目录（不传 path 列根）")
                put("GET  /file?path=...         读文件内容")
                put("GET  /config                读配置")
                put("POST /config?key=k&value=v  改配置")
            },
        )
        .put("连接方式", "adb forward tcp:$port tcp:$port，然后 curl http://127.0.0.1:$port/state")
        .toString(2)

    private fun err(msg: String): String =
        JSONObject().put("ok", false).put("error", msg).toString(2)

    // ============================================================ 响应

    private fun writeResponse(out: OutputStream, status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $status ${statusText(status)}\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(head.toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        404 -> "Not Found"
        500 -> "Internal Server Error"
        else -> "Unknown"
    }

    companion object {
        /**
         * 默认端口。
         *
         * 取 18790：避开 8080/8888 这些常见开发端口，
         * 也不和 adb（5037）、AList（5244）撞。
         */
        const val DEFAULT_PORT = 18790

        private const val BACKLOG = 8
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_LINE = 8 * 1024
    }
}

/**
 * 调试服务的持有者。
 *
 * ## 为什么单独一个单例
 *
 * 服务要跨页面存活（在开发者模式打开，去别处操作，回来还在），
 * 所以不能放在 Composable 的 `remember` 里 —— 离开页面就被回收了。
 *
 * 也不放 Application：它需要 ViewModel，而 ViewModel 由 Activity 持有，
 * 放 Application 会造成生命周期倒挂。用单例 + 显式 attach 最省事。
 */
object DevServerHolder {

    private var server: DevServer? = null

    val isRunning: Boolean get() = server?.running == true

    val lastError: String? get() = server?.lastError

    /** 是否已启用（用户开关状态）。 */
    fun isEnabled(ctx: android.content.Context): Boolean =
        ctx.getSharedPreferences("dev_mode", android.content.Context.MODE_PRIVATE)
            .getBoolean("server_enabled", false)

    private fun saveEnabled(ctx: android.content.Context, on: Boolean) {
        ctx.getSharedPreferences("dev_mode", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("server_enabled", on).apply()
    }

    /**
     * 开关服务。
     *
     * @return 是否处于运行状态
     */
    fun setEnabled(ctx: android.content.Context, on: Boolean): Boolean {
        saveEnabled(ctx, on)
        if (!on) {
            server?.stop()
            server = null
            return false
        }
        val handlers = pendingHandlers
        if (handlers == null) {
            DevLog.w("DevServer", "还没绑定 handlers，先打开一次开发者模式")
            return false
        }
        val s = DevServer(handlers = handlers)
        return if (s.start()) {
            server = s
            true
        } else {
            server = s   // 保留实例以便 UI 显示错误
            false
        }
    }

    private var pendingHandlers: DevServer.Handlers? = null

    /**
     * 绑定能力实现。
     *
     * 在进入开发者模式时调用 —— 那时 ViewModel 和 components 都已就绪。
     * 如果服务已经开着（比如上次会话留下的开关），顺带启动它。
     */
    fun attach(ctx: android.content.Context, handlers: DevServer.Handlers) {
        pendingHandlers = handlers
        if (isEnabled(ctx) && server?.running != true) {
            val s = DevServer(handlers = handlers)
            if (s.start()) server = s else server = s
        }
    }
}
