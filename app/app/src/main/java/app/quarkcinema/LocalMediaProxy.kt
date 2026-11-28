package app.quarkcinema

import android.util.Log
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本地 HTTP 代理，把 VLC 的请求转发到夸克 CDN。
 *
 * ## 为什么必须要有它
 *
 * VLC 3.x 的 `:http-extra-header` 对超长值不可靠 —— 夸克的 cookie
 * 有 1791 字节，实测两轮都没能真正发出去：
 *
 * ```
 * VlcHeaders: cookie=1791字节 含__puus=true     ← 我们确实交出去了
 * VLC: GET ... Range: bytes=0-                  ← 但请求里没有 Cookie
 * VLC: HTTP/1.1 412 Precondition Failed
 * ```
 *
 * cookie-jar 也不行（同样 412）。这是 VLC 3.x 的已知短板，
 * 也是网易爆米花**自己接管 HTTP 层**（OkClient + OkHttp）的原因 ——
 * 不是炫技，是这条路走不通。
 *
 * ## 怎么绕
 *
 * 在本地起一个最小 HTTP 服务器，VLC 播 `http://127.0.0.1:PORT/media`，
 * 我们的代理带上正确的 cookie 去 CDN 取数据，原样转发回去。
 *
 * ```
 * VLC ──▶ 127.0.0.1:PORT ──▶ dl-pc-zb-j.drive.quark.cn
 *         (带完整 cookie)         (回 206 + 数据)
 * ```
 *
 * 好处不止「能播」：
 * - cookie / UA / referer 完全可控，不受 VLC option 限制
 * - 直链过期时能在这一层自动换新地址（VLC 无感）
 * - 将来要做并行加速，也在这里加，VLC 不用改
 *
 * ## 边界：只支持单客户端、顺序读
 *
 * 这是一个**给播放器用的专用代理**，不是通用服务器：
 * - 只服务 127.0.0.1 上的单个 VLC 实例
 * - 支持 Range（VLC 靠它 seek），但不支持并发分块
 * - 请求结束就断开，不做 keep-alive 复用
 *
 * 保持最小，出问题好查。
 */
class LocalMediaProxy(
    /** 上游直链，可随时换新（直链会过期）。 */
    @Volatile private var upstreamUrl: String,
    /** 转发给 CDN 的请求头。 */
    @Volatile private var headers: Map<String, String>,
    /**
     * 文件总字节数（来自 `/file/download` 的响应，不是猜的）。
     *
     * ## 为什么必须提前知道
     *
     * VLC 的响应头等待超时只有几十毫秒，而连夸克 CDN 要 500~900ms。
     * 想让它不超时，就只能**先回响应头、再连上游** —— 那就必须
     * 在连上游之前就知道 Content-Length。这个值在建代理时已经有。
     *
     * 0 表示未知（这时只能退回「先连上游再回头」的老路）。
     */
    private val totalBytes: Long = 0L,
    /** 媒体 MIME，默认 video/mp4。 */
    private val contentType: String = "video/mp4",
    /**
     * 缓存键（用 fid）。null 表示不缓存。
     *
     * 传 fid 而不是直链 —— 直链每次都换（`auth_key` 不同），
     * 拿它当 key 等于永远不命中。
     */
    private val cacheKey: String? = null,
    /** 缓存实例。 */
    private val cache: androidx.media3.datasource.cache.Cache? = null,
) : MediaProxy {

    private companion object {
        const val TAG = "LocalMediaProxy"

        /** 每块读多少。64KB 是 TCP 窗口和内存占用的平衡点。 */
        const val BUFFER_SIZE = 64 * 1024
    }

    private var server: ServerSocket? = null
    private var executor: ExecutorService? = null
    private val running = AtomicBoolean(false)

    /** 实际监听的端口，0 表示还没起。 */
    @Volatile
    override var port: Int = 0
        private set

    /** 本代理对应的播放地址，直接交给 VLC。 */
    override val localUrl: String
        get() = "http://127.0.0.1:$port/media.mp4"

    /**
     * 起服务。
     *
     * 用 0 端口让系统挑一个空闲端口 —— 写死端口会在多实例或
     * 端口被占时失败，而用户完全无从知道自己该改什么。
     */
    override fun start(): Boolean {
        if (running.get()) return true

        return try {
            /*
             * 绑定 127.0.0.1 而不是 0.0.0.0。
             *
             * 绑所有网卡意味着同一 Wi-Fi 下别人也能访问这个代理、
             * 借我们的 cookie 拿夸克数据。只绑回环，外部不可见。
             */
            val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            server = socket
            port = socket.localPort
            running.set(true)

            /*
             * 连接处理线程池。
             *
             * ## 为什么是 8 而不是 2
             *
             * VLC 会**同时**开多个连接：一个顺序读、一个读尾部 moov、
             * seek 时再加一个。而每个连接的 `pumpTo` 是阻塞的 ——
             * 它要等并行预取器把数据喂出来。
             *
             * 早先给 2 个线程，结果：顺序读那个占住一个，VLC 再开
             * 一个探测连接就满了，第三个请求排队等着 —— 表现是
             * 「画面停在 1 秒、网速几乎为零」：连接建了但没人处理。
             *
             * 8 个够覆盖 VLC 实际会开的连接数，且都是阻塞 IO、
             * 不占 CPU。
             */
            executor = Executors.newFixedThreadPool(8) { r ->
                Thread(r, "local-proxy").apply { isDaemon = true }
            }

            executor?.execute {
                while (running.get()) {
                    try {
                        val client = socket.accept()
                        executor?.execute { handleClient(client) }
                    } catch (e: Exception) {
                        if (running.get()) {
                            Log.w(TAG, "accept 异常: ${e.message}")
                        }
                        // socket 被 close 时 accept 会抛，正常退出
                        if (!running.get()) break
                    }
                }
            }

            Log.i(TAG, "代理已启动 http://127.0.0.1:$port")
            true
        } catch (e: Exception) {
            Log.e(TAG, "代理启动失败: ${e.message}")
            running.set(false)
            false
        }
    }

    /** 换上游直链（直链过期时用）。 */
    fun updateUpstream(url: String, newHeaders: Map<String, String>? = null) {
        upstreamUrl = url
        newHeaders?.let { headers = it }
        Log.i(TAG, "上游已更新: ${url.take(60)}")
    }

    override fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        executor?.shutdownNow()
        executor = null
        port = 0
        Log.i(TAG, "代理已停止")
    }

    // ------------------------------------------------------------------
    // 请求处理
    // ------------------------------------------------------------------

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30_000

            val requestLine = readRequestHead(client.getInputStream()) ?: return
            val clientRange = requestLine.rangeHeader

            /*
             * 转发 Range。
             *
             * VLC 靠 Range 做 seek：读文件头时发 `bytes=0-`，
             * 拖进度条时发 `bytes=X-`。不转发的话 seek 会拿到
             * 整个文件从头开始的数据，表现为拖动后回到开头。
             */
            val range = clientRange ?: "bytes=0-"

            /*
             * **先发响应头，再去连上游。**
             *
             * ## 为什么顺序必须是这样（真机铁证）
             *
             * VLC 的 http access 模块有很短的**响应头等待超时**。
             * 早先的实现是先 `openUpstream()` 拿状态码和长度、
             * 再发响应头 —— 而连夸克 CDN 要 500~900ms，VLC 等不到：
             *
             *   13.699  代理收到请求 1
             *   13.709  VLC: libvlc stream: HTTP connection failure
             *           ↑ 只等了 10 毫秒就放弃
             *
             * 所以改成：立刻用**已知的**元信息回响应头，
             * 让 VLC 先把连接认下来，然后我们再去慢慢连上游。
             *
             * 这里能用已知信息是因为 `totalBytes` 在建代理时就有了
             * （来自 `/file/download` 的响应，不是猜的）。
             */
            val knownLength = totalBytes
            val clientWantsWhole = range == "bytes=0-"
            val rangeStart = parseRangeStart(range)

            val out = BufferedOutputStream(client.getOutputStream(), BUFFER_SIZE)

            val headHdrs = mutableMapOf<String, String>()
            headHdrs["Content-Type"] = contentType
            headHdrs["Accept-Ranges"] = "bytes"

            /*
             * Content-Length 必须**按实际要发的字节数**算。
             *
             * ## 为什么不能直接报文件总长
             *
             * VLC 发 `bytes=1000000-` 时，我们实际只发
             * 「总长 - 1000000」那么多。如果 Content-Length 报的是
             * 文件总长，VLC 会一直等最后那 1000000 字节，
             * 而连接早就在数据发完后关闭了 —— 它把这当成截断错误。
             *
             * 真机表现就是反复重连、每轮都从头读。
             */
            if (knownLength > 0L) {
                headHdrs["Content-Length"] = (knownLength - rangeStart).coerceAtLeast(0L).toString()
            }

            val headStatus = if (clientWantsWhole) 200 else 206
            if (!clientWantsWhole) {
                // 206 必须带 Content-Range，VLC 靠它算总长
                headHdrs["Content-Range"] =
                    "bytes $rangeStart-${knownLength - 1}/$knownLength"
            }
            writeHeaders(out, headStatus, headHdrs)
            Log.d(
                TAG,
                "响应头已发（先于上游）status=$headStatus " +
                    "长度=$knownLength range=$range",
            )

            // 现在才去连上游 —— VLC 那边已经拿到响应头，在等数据了
            /*
             * **并行取数**，从 Range 起点开始。
             *
             * ## 为什么必须按 rangeStart 起拉
             *
             * 早先为了「省事」总是从 0 起拉、由预取器跳过前 N 字节。
             * 结果 VLC 每轮都白读一大段：
             *
             *   首块前16B: ...ftypisom....  ← 第 1 轮
             *   首块前16B: ...ftypisom....  ← 第 2 轮
             *   首块前16B: ...ftypisom....  ← 第 3 轮（共 5 次）
             *   VLC-std: moov atom not found
             *
             * VLC 的 ffmpeg 后端要读 moov（9.16MB），它按需 seek。
             * 如果每次都从头给，它永远到不了 moov 的尾部 ——
             * 而且 16 路并发白铺了好几遍，带宽全浪费。
             *
             * 现在严格按客户端要的区间取：`bytes=N-` 就从 N 开始。
             */
            val prefetchLen = if (knownLength > 0L) {
                (knownLength - rangeStart).coerceAtLeast(0L)
            } else {
                0L
            }

            val prefetcher = ParallelPrefetcher(
                fetch = { start, length -> fetchRange(start, length) },
                startPosition = rangeStart,
                totalLength = prefetchLen,
                cacheKey = cacheKey,
                cache = cache,
            )

            try {
                /*
                 * 不要传 skipBytes。
                 *
                 * `startPosition = rangeStart` 已经表达了「从哪开始交付」，
                 * 预取器内部会自己算对齐偏移。
                 *
                 * 早先在外面又传一次 `skipBytes = rangeStart`，
                 * 等于跳了两遍 —— 第一批数据会被吞掉，
                 * VLC 读到的字节从中间开始，MP4 解析直接失败。
                 */
                prefetcher.pumpTo(out)
            } finally {
                prefetcher.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "处理请求失败: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            /*
             * 收尾：只 close，**不要** shutdownOutput。
             *
             * ## 为什么不能 shutdownOutput
             *
             * `shutdownOutput()` 会给对端发一个 TCP FIN，语义是
             * 「我这边数据发完了」。VLC 收到 FIN 就认为**整个媒体流
             * 结束**，于是断开、重开、从 `Range: bytes=0-` 重新来：
             *
             *   传输中断 64177 字节
             *   客户端请求: Range: bytes=0-     ← 永远重来
             *
             * 而 64177 恰好是 VLC 一轮读到的量 —— 我们主动发 FIN
             * 反而制造了「每轮都被截断」的假象。
             *
             * 正确做法：让 close() 自己处理。它发 RST 而不是 FIN，
             * 对端看到的是连接异常而非流结束，会按 Range 续传。
             */
            runCatching { client.close() }
        }
    }

    /** 请求头里我们只关心 Range。 */
    private data class RequestHead(val rangeHeader: String?)

    private fun readRequestHead(input: InputStream): RequestHead? {
        val sb = StringBuilder()
        val buf = ByteArray(1)
        // 逐字节读到空行为止 —— 请求头很短，不用优化
        while (true) {
            val n = input.read(buf)
            if (n < 0) return null
            sb.append(buf[0].toInt().toChar())
            if (sb.endsWith("\r\n\r\n")) break
            if (sb.length > 8192) return null   // 防御：异常客户端
        }

        var range: String? = null
        val raw = sb.toString()
        /*
         * 打印原始请求头。
         *
         * 这是排查代理问题的**唯一可靠依据** —— VLC 到底要了哪个
         * 区间、带了什么头，全在这几行里。猜是没用的。
         */
        Log.d(TAG, "客户端请求: " + raw.replace("\r\n", " | "))
        raw.lineSequence().forEach { line ->
            val lower = line.lowercase()
            if (lower.startsWith("range:")) {
                range = line.substringAfter(':').trim()
            }
        }
        return RequestHead(range)
    }

    /** 打开上游，返回状态码 + 响应头 + 数据流。 */
    private fun openUpstream(range: String): Triple<Int, Map<String, String>, InputStream?> {
        return try {
            val conn = java.net.URL(upstreamUrl).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true

            headers.forEach { (k, v) ->
                runCatching { conn.setRequestProperty(k, v) }
            }
            conn.setRequestProperty("Range", range)

            /*
             * 上游状态码。
             *
             * 上游永远回 206（我们总是带 Range 请求），这个值只用来
             * 判断「有没有拿到数据」。回给客户端的状态码单独算。
             */
            val upstreamStatus = conn.responseCode
            val out = if (upstreamStatus in 200..299) conn.inputStream else null

            val hdrs = mutableMapOf<String, String>()
            /*
             * 透传关键响应头。
             *
             * ## 为什么 Content-Length 必须补
             *
             * 上游返回 206 时带的是 `Content-Range`（形如
             * `bytes 0-4669221775/4669221776`），**不一定带
             * Content-Length**。VLC 拿不到长度就无法建立
             * 完整的 seek 表，表现是：读 64KB 就断开重试、
             * 每次都从 bytes=0- 开始，永远读不完 MOOV。
             *
             * 所以这里从 Content-Range 反算长度补上。
             */
            listOf("Content-Type", "Content-Range", "Accept-Ranges", "Content-Length")
                .forEach { name ->
                    conn.getHeaderField(name)?.let { hdrs[name] = it }
                }

            // 补 Content-Length：优先用实际要传的字节数
            val contentRange = hdrs["Content-Range"]
            val totalLen = contentRange?.substringAfter('/')?.toLongOrNull()
            if (hdrs["Content-Length"] == null) {
                val n = conn.contentLengthLong
                if (n > 0) {
                    hdrs["Content-Length"] = n.toString()
                } else if (totalLen != null && totalLen > 0) {
                    hdrs["Content-Length"] = totalLen.toString()
                }
            }

            // 让 VLC 知道这是可 seek 的媒体，且支持断点续传
            hdrs.putIfAbsent("Accept-Ranges", "bytes")

            /*
             * **状态码要按客户端的请求形态决定**。
             *
             * ## 踩过的坑（真机，绕了很久）
             *
             * VLC 第一轮请求 `Range: bytes=0-`（要整个文件），
             * 我们照上游原样回 `206 Partial Content`。
             *
             * 语义上没错 —— `bytes=0-` 确实是一个范围请求。
             * 但部分 HTTP 客户端看到「我要全部，你却回 206」时，
             * 会判定服务端**不支持 Range**，于是放弃 seek 能力，
             * 每次只读一小段就重来：
             *
             *   客户端请求: Range: bytes=0-
             *   响应头: 206 Content-Range=bytes 0-4669221775/4669221776
             *   首包(16B): ...ftypisom....          ← 数据是对的
             *   传输中断 64177 字节
             *   客户端请求: Range: bytes=0-         ← 又从零开始，死循环
             *
             * 改成：请求覆盖整个文件 → 回 `200 OK` 且不带 Content-Range；
             * 真正要中间片段（如 `bytes=1000-2000`）才回 `206`。
             * 这样 VLC 才能正确判断「这个源既支持整体读、也支持 seek」。
             */
            val clientWantsWhole = range == "bytes=0-"
            val status = if (clientWantsWhole) 200 else 206

            if (clientWantsWhole) {
                // 200 的响应不能带 Content-Range，否则客户端会困惑
                hdrs.remove("Content-Range")
            }

            /*
             * 打完整响应头。
             *
             * VLC 每轮只读 64KB 就断开重来（`Range: bytes=0-`），
             * 只有两种可能：
             *   ① 它没读到文件总长（不知道还能读多久）
             *   ② 它觉得响应不合法
             *
             * 这两者都要看**我们实际发出去的字节**才能分辨。
             * 只打变量值不够 —— 必须看最终的 HTTP 报文。
             */
            Log.i(
                TAG,
                "响应头: status=$status " +
                    hdrs.entries.joinToString(" ") { "${it.key}=${it.value}" },
            )

            Log.d(
                TAG,
                "上游 $upstreamStatus range=$range 长度=${hdrs["Content-Length"]} " +
                    "回客户端=$status",
            )
            Triple(status, hdrs, out)
        } catch (e: Exception) {
            Log.w(TAG, "连上游失败: ${e.message}")
            Triple(502, emptyMap(), null)
        }
    }

    private fun writeHeaders(
        out: java.io.OutputStream,
        status: Int,
        hdrs: Map<String, String>,
    ) {
        val reason = when (status) {
            200 -> "OK"
            206 -> "Partial Content"
            else -> "Error"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status $reason\r\n")
        hdrs.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        /*
         * 用 keep-alive，不要 close。
         *
         * ## 为什么
         *
         * 早先写死 `Connection: close`，VLC 每读一小段就必须断开重连，
         * 重连后它不保留读取位置，又从 `Range: bytes=0-` 开始 ——
         * 死循环，永远读不完 4.6GB 的 MOOV。
         *
         * 真机日志：
         *   传输中断 64177 字节 (SocketException)
         *   客户端请求: Range: bytes=0-      ← 又从头
         *
         * HTTP/1.1 默认就是 keep-alive，显式写 close 反而破坏了
         * 顺序读的语义。
         */
        sb.append("Connection: keep-alive\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray())
        out.flush()
    }

    private fun writeSimple(client: Socket, status: Int, body: String) {
        runCatching {
            val out = BufferedOutputStream(client.getOutputStream())
            val bytes = body.toByteArray()
            val head = "HTTP/1.1 $status Error\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray())
            out.write(bytes)
            out.flush()
        }
    }

    /** 把上游数据搬到客户端。 */
    private fun pump(from: InputStream, to: java.io.OutputStream) {
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        var loggedHead = false
        var lastLog = 0L
        try {
            while (true) {
                val n = from.read(buf)
                if (n < 0) break

                /*
                 * 第一包打出前 16 字节。
                 *
                 * 这是判断「我们到底把什么喂给了 VLC」的唯一直接证据 ——
                 * MP4 的开头必须是 `....ftyp`。如果不是，说明上游
                 * 返回的根本不是视频（比如错误页），那就不是 VLC 的问题。
                 */
                if (!loggedHead && n >= 16) {
                    loggedHead = true
                    val hex = (0 until 16).joinToString(" ") { "%02x".format(buf[it]) }
                    val ascii = (0 until 16).joinToString("") { i ->
                        val c = buf[i].toInt()
                        if (c in 32..126) c.toChar().toString() else "."
                    }
                    Log.i(TAG, "首包(16B): $hex | $ascii")
                }

                to.write(buf, 0, n)
                total += n

                /*
                 * 每 1MB 报一次进度。
                 *
                 * ## 为什么必须有
                 *
                 * MP4 的 moov 有 9.16MB，VLC 必须**连续读完**才能
                 * 解析出轨道。如果传输卡在某处，没有进度日志就完全
                 * 看不出「是慢、是停、还是根本没开始」——
                 * 上一轮就因为这个多花了一小时。
                 */
                if (total - lastLog >= 1024 * 1024) {
                    lastLog = total
                    Log.i(TAG, "已传 ${total / 1024 / 1024}MB / ${contentLengthHint()}")
                }
            }
            to.flush()
            Log.d(TAG, "传输完成 $total 字节")
        } catch (e: Exception) {
            /*
             * 播放器 seek 时会主动断开旧连接 —— 这**是正常的**。
             *
             * VLC 探测 MP4 的 moov atom 时会连续发多个 Range 请求，
             * 每发一个新的就断掉上一个。所以这里打 debug 而不是 warn，
             * 并且把已传字节数记下来 —— 它说明这一轮到底有没有
             * 真的送出过数据。0 字节才是真问题。
             */
            Log.d(TAG, "传输中断 $total 字节 (${e.javaClass.simpleName})")
        }
    }

    /** 给日志用的总长度提示。 */
    private fun contentLengthHint(): String =
        if (totalBytes > 0) "${totalBytes / 1024 / 1024}MB" else "未知"

    /**
     * 从 `Range: bytes=123-` 里取起点。
     *
     * 只处理 VLC 实际会发的两种形态：`bytes=0-` 和 `bytes=N-`。
     * 更复杂的多区间请求（`bytes=0-100,200-300`）VLC 不用，
     * 遇到就当从头开始，不假装支持。
     */
    private fun parseRangeStart(range: String): Long {
        val spec = range.removePrefix("bytes=").trim()
        if (spec.isEmpty()) return 0L
        val startStr = spec.substringBefore('-').trim()
        return startStr.toLongOrNull() ?: 0L
    }

    /**
     * 取一段字节。
     *
     * 这是并行预取器的工作单元 —— 每次调用独立建连、独立 Range，
     * 所以能被 16 个线程同时跑。
     */
    /**
     * 供元数据探测用：按区间从上游取一段字节。
     *
     * ## 为什么不走本地 HTTP 代理
     *
     * 代理是给播放器用的（它要的是连续流）。
     * 元数据探测只需要「给我 offset..offset+N 这段」，
     * 直接调上游更直接，也避免和一个正在播的流抢连接。
     *
     * 异常一律返回空数组 —— 探测失败不该影响播放。
     */
    fun readRange(offset: Long, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        return try {
            fetchRange(offset, length.toLong())
        } catch (e: Exception) {
            Log.w(TAG, "readRange($offset, $length) 失败: ${e.message}")
            ByteArray(0)
        }
    }

    private fun fetchRange(start: Long, length: Long): ByteArray {
        val conn = java.net.URL(upstreamUrl).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true

        headers.forEach { (k, v) ->
            runCatching { conn.setRequestProperty(k, v) }
        }
        conn.setRequestProperty("Range", "bytes=$start-${start + length - 1}")

        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "取块 $start 上游返回 $code")
                ByteArray(0)
            } else {
                conn.inputStream.use { it.readBytes() }
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
