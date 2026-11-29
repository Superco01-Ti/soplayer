package app.quarkcinema

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HLS 在线源的本地代理：分片并发预取 + 磁盘缓存。
 *
 * ## 为什么不能复用 LocalMediaProxy / PlayCache
 *
 * 那套是给夸克网盘大文件设计的：`Range: bytes=N-` + SimpleCache 的
 * 绝对字节偏移 + ParallelPrefetcher 按块并发。HLS 是 m3u8 清单 +
 * 一堆**独立分片 URL**，没有统一字节偏移空间，硬套会把 ts 分片
 * 拼成虚拟大文件，seek / 过期 / 缓存全部别扭。
 *
 * 所以这里按"分片"为工作单元另写一层，但沿用同样的成熟套路：
 * 回环 ServerSocket + 线程池 + 本地文件缓存 + 后台预取。
 *
 * ## 并发与带宽目标
 *
 * 实测单条 CDN 连接约 6.7 MB/s（54 Mbps）。要吃满用户带宽的 60%
 * （500M 宽带 → 30 MB/s），需要约 5-8 路并发。这里设 [PREFETCH_CONCURRENCY]=8，
 * VLC 请求第 N 片时后台并发拉 N+1..N+8，后续请求直接命中缓存。
 *
 * ## 只绑回环
 *
 * 和 LocalMediaProxy 一样绑 127.0.0.1，外部设备访问不到。
 */
class HlsProxy(
    private val context: Context,
    /** 原始 m3u8 直链（来自 jianpian media/access）。 */
    private val masterUrl: String,
    /** 缓存键（稳定 fid，如 jp:272408:0），用于隔离不同作品/集。 */
    private val cacheKey: String,
) : MediaProxy {
    companion object {
        private const val TAG = "HlsProxy"
        /** 并发预取的分片数。见类注释带宽测算。 */
        const val PREFETCH_CONCURRENCY = 8
        /** 缓存根目录名。独立于 play-cache，设置页清缓存会一起清（见 clearAll）。 */
        const val CACHE_DIR = "hls-cache"

        /** 单个分片体积上限（正常 1~3MB；BYTERANGE 解析错时靠它挡住整文件）。 */
        private const val MAX_SEG_BYTES = 32L * 1024 * 1024
        /** 初始化段/密钥上限，它们本该是几 KB。 */
        private const val MAX_RES_BYTES = 8L * 1024 * 1024

        /** hls-cache 当前占用字节（设置页显示用）。 */
        fun usedBytes(context: Context): Long = try {
            val dir = File(context.cacheDir, CACHE_DIR)
            if (dir.exists()) dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
        } catch (e: Exception) {
            0L
        }

        /** 设置页「清空缓存」用：连整个 hls-cache 目录一起清。 */
        fun clearAll(context: Context): Long {
            return try {
                val bytes = usedBytes(context)
                val dir = File(context.cacheDir, CACHE_DIR)
                if (dir.exists()) dir.deleteRecursively()
                bytes
            } catch (e: Exception) {
                Log.w(TAG, "clearAll: ${e.message}")
                0L
            }
        }
    }

    @Volatile
    override var port: Int = 0
        private set

    /** 交给 VLC 的播放地址：本地代理上的 m3u8。 */
    override val localUrl: String get() = "http://127.0.0.1:$port/master.m3u8"

    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private var acceptExecutor: java.util.concurrent.ExecutorService? = null
    private val http = OkHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 分片下载线程池（并发预取）。 */
    private val fetchExecutor = Executors.newFixedThreadPool(PREFETCH_CONCURRENCY) { r ->
        Thread(r, "hls-fetch").apply { isDaemon = true }
    }

    /** 原始分片 URL 列表（解析 m3u8 后填充），下标 = 集内序号。 */
    /**
     * 一个待拉资源。
     *
     * fMP4 的 HLS 用「单文件 + BYTERANGE」：所有分片都是同一个 mp4 的
     * 不同字节区间（实测 Apple 示例流是 150MB 单文件切 100 段）。
     * 不按区间取就只能整文件下载 —— 那是 150MB/片，必然 OOM。
     */
    private data class ResRef(val url: String, val range: String? = null)

    @Volatile
    private var segmentRefs: List<ResRef> = emptyList()

    /** 原始 m3u8 文本（已重写分片 URL 指向本地）。 */
    @Volatile
    private var rewrittenPlaylist: String = ""

    /** 附属资源（EXT-X-MAP 初始化段 / EXT-X-KEY 密钥）：本地名 → 远端引用。 */
    @Volatile
    private var resourceRefs: Map<String, ResRef> = emptyMap()

    /** 缓存目录：cacheDir/hls-cache/<cacheKey 摘要>/。 */
    private val cacheDir: File by lazy {
        File(File(context.cacheDir, CACHE_DIR), md5(cacheKey)).apply { mkdirs() }
    }

    /** 分片缓存文件：<序号>.ts。 */
    private fun segFile(index: Int) = File(cacheDir, "$index.ts")

    /**
     * 正在下载中的分片：index -> 完成信号。
     *
     * 关键：VLC 同步请求某片时，若该片正被预取线程下载，必须**等待完成**
     * 而不是直接返回 —— 早先用 Set 去重时直接 return，VLC 拿到 404 卡死。
     */
    private val inFlight = ConcurrentHashMap<Int, java.util.concurrent.CompletableFuture<Void>>()

    override fun start(): Boolean {
        if (running.get()) return true
        return try {
            val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            server = socket
            port = socket.localPort
            running.set(true)
            /*
             * accept 线程要够多：handleClient 里 VLC 请求的缺失分片是
             * **同步下载**的，会占住 accept 线程。给 8 个时，8 个下载
             * 占满 → 没人 accept 新连接 → VLC 每片干等十几秒卡死。
             * 32 个留足余量（下载慢时仍有线程服务新连接）。
             */
            acceptExecutor = Executors.newFixedThreadPool(32) { r ->
                Thread(r, "hls-accept").apply { isDaemon = true }
            }
            acceptExecutor?.execute {
                while (running.get()) {
                    try {
                        val client = socket.accept()
                        acceptExecutor?.execute { handleClient(client) }
                    } catch (e: Exception) {
                        if (running.get()) Log.w(TAG, "accept: ${e.message}")
                    }
                }
            }
            /*
             * playlist 不在 start() 里拉 —— start() 跑在主线程（DisposableEffect），
             * 同步网络会抛 NetworkOnMainThreadException（message=null 的坑）。
             * 改成 VLC 请求 /master.m3u8 时在 accept 后台线程懒加载。
             */
            true
        } catch (e: Exception) {
            Log.e(TAG, "start 失败: ${e.message}")
            false
        }
    }

    /** 拉原始 m3u8，把分片/初始化段重写成本地路径（含 BYTERANGE 区间）。 */
    private fun preparePlaylist() {
        try {
            var base = masterUrl
            var text = fetchText(masterUrl)
            if (text.isBlank()) { Log.e(TAG, "m3u8 为空"); return }
            /*
             * 多码率 master playlist：每个 #EXT-X-STREAM-INF 下面跟的是**子清单**，
             * 不是分片。直接把它当分片重写，VLC 会拿 m3u8 当 ts 解 → demux 失败。
             * 这里扁平化：选一个码率，用它的媒体清单当主清单。
             */
            if (text.contains("#EXT-X-STREAM-INF")) {
                val variant = pickVariant(text, base)
                if (variant != null) {
                    val sub = fetchText(variant)
                    if (sub.isNotBlank()) {
                        base = variant
                        text = sub
                        Log.i(TAG, "master → 选码率 ${variant.take(80)}")
                    }
                }
            }
            val lines = text.lines().toMutableList()
            val segs = mutableListOf<ResRef>()
            val res = LinkedHashMap<String, ResRef>()
            /* #EXT-X-BYTERANGE 作用于**紧随其后的分片行**，要先记下来 */
            var pendingRange: String? = null
            for (i in lines.indices) {
                val line = lines[i].trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXT-X-BYTERANGE")) {
                    pendingRange = parseRange(line.substringAfter(':', ""))
                    continue
                }
                if (line.startsWith("#")) {
                    lines[i] = rewriteTag(line, base, res)
                    continue
                }
                val ref = ResRef(absolute(line, base), pendingRange)
                pendingRange = null
                lines[i] = "/seg/${segs.size}"
                segs.add(ref)
            }
            segmentRefs = segs
            resourceRefs = res
            rewrittenPlaylist = lines.joinToString("\n")
            Log.i(TAG, "playlist 就绪: ${segs.size} 分片 ${res.size} 附属资源")
        } catch (e: Exception) {
            Log.e(TAG, "preparePlaylist 失败 url=${masterUrl.take(100)}", e)
        }
    }

    /**
     * `1508000@719` → `bytes=719-1508718`。
     * 不带 `@offset` 时表示「接在上一个区间后面」，这种极少见，按无区间处理。
     */
    private fun parseRange(spec: String): String? {
        val m = Regex("""(\d+)@(\d+)""").find(spec) ?: return null
        val len = m.groupValues[1].toLongOrNull() ?: return null
        val off = m.groupValues[2].toLongOrNull() ?: return null
        if (len <= 0) return null
        return "bytes=$off-${off + len - 1}"
    }

    private fun fetchText(url: String): String = try {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (r.isSuccessful) r.body?.string().orEmpty() else ""
        }
    } catch (e: Exception) {
        Log.w(TAG, "fetch $url: ${e.message}")
        ""
    }

    /** 取 master 里第一个子清单 URL（绝对化）。 */
    private fun pickVariant(text: String, base: String): String? {
        var pending = false
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF")) { pending = true; continue }
            if (line.startsWith("#")) continue
            if (pending) return absolute(line, base)
        }
        return null
    }

    /**
     * `#EXT-X-MAP:URI="x"[,BYTERANGE="len@off"]` / `#EXT-X-KEY:URI="x"`
     * → URI 指向 `/res/<name>`，区间记进引用。
     */
    private fun rewriteTag(
        line: String,
        base: String,
        resources: MutableMap<String, ResRef>,
    ): String {
        val marker = "URI=\""
        val at = line.indexOf(marker)
        if (at < 0) return line
        val start = at + marker.length
        val end = line.indexOf('"', start)
        if (end <= start) return line
        val remote = absolute(line.substring(start, end), base)
        val prefix = if (line.startsWith("#EXT-X-MAP")) "map" else "key"
        val name = prefix + resources.size
        /* MAP 自带 BYTERANGE 属性；没有就是整文件（init 段通常很小） */
        val br = Regex("""BYTERANGE="([^"]*)"""").find(line)?.groupValues?.get(1)
        resources[name] = ResRef(remote, br?.let { parseRange(it) })
        return line.substring(0, start) + "/res/$name" + line.substring(end)
    }

    private fun absolute(ref: String, base: String): String = when {
        ref.startsWith("http") -> ref
        ref.startsWith("//") -> "https:$ref"
        else -> base.substringBeforeLast('/') + "/" + ref
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30_000
            val path = readRequestPath(client.getInputStream()) ?: return
            when {
                path.startsWith("/master.m3u8") -> {
                    /* 懒加载：在 accept 后台线程拉并重写 m3u8（只做一次） */
                    if (rewrittenPlaylist.isEmpty()) preparePlaylist()
                    val body = rewrittenPlaylist.toByteArray(Charsets.UTF_8)
                    writeResponse(client, 200, "application/vnd.apple.mpegurl", body)
                }
                path.startsWith("/seg/") -> {
                    val idx = path.removePrefix("/seg/").substringBefore('?').toIntOrNull() ?: return
                    Log.d(TAG, "请求分片 $idx / 共 ${segmentRefs.size}")
                    val file = segFile(idx)
                    if (!file.exists() || file.length() == 0L) {
                        /* 同步等这一片（VLC 正等着），同时后台预取后续片 */
                        fetchSegment(idx)
                        prefetchAhead(idx)
                    } else {
                        prefetchAhead(idx)
                    }
                    if (file.exists()) {
                        writeResponse(client, 200, "video/mp2t", file.readBytes())
                    } else {
                        writeResponse(client, 404, "text/plain", "segment missing".toByteArray())
                    }
                }
                path.startsWith("/res/") -> {
                    /*
                     * 附属资源：EXT-X-MAP 初始化段（fMP4 必需）/ EXT-X-KEY 密钥。
                     * 不缓存到磁盘 —— 它们很小，且 VLC 只在起播要一次。
                     */
                    val name = path.removePrefix("/res/").substringBefore('?')
                    val ref = resourceRefs[name]
                    if (ref == null) {
                        writeResponse(client, 404, "text/plain", "res missing".toByteArray())
                    } else {
                        val bytes = fetchBytes(ref, MAX_RES_BYTES)
                        if (bytes != null) {
                            writeResponse(client, 200, "application/octet-stream", bytes)
                        } else {
                            writeResponse(client, 404, "text/plain", "res fetch failed".toByteArray())
                        }
                    }
                }
                else -> writeResponse(client, 404, "text/plain", "not found".toByteArray())
            }
        } catch (e: Exception) {
            Log.w(TAG, "handleClient: ${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    /**
     * 按引用拉一次（带 Range），并带单次体积闸门。
     *
     * 闸门是防 OOM 的硬保险：BYTERANGE 解析错时曾把 150MB 整文件
     * 当分片读进来直接崩掉进程。分片不该这么大，超限宁可当失败。
     */
    private fun fetchBytes(ref: ResRef, maxBytes: Long): ByteArray? = try {
        val b = Request.Builder().url(ref.url)
        ref.range?.let { b.header("Range", it) }
        http.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful && r.code != 206) return null
            val body = r.body ?: return null
            val len = body.contentLength()
            if (len < 0 || len > maxBytes) {
                Log.w(TAG, "拒绝超额资源 len=$len max=$maxBytes ${ref.url.take(80)}")
                return null
            }
            body.bytes()
        }
    } catch (e: Exception) {
        Log.w(TAG, "fetchBytes: ${e.message}")
        null
    }

    /** 下载单个分片到缓存（已缓存/下载中则跳过）。 */
    private fun fetchSegment(index: Int) {
        if (index < 0 || index >= segmentRefs.size) return
        val file = segFile(index)
        if (file.exists() && file.length() > 0) return
        /* 已在下载：等它完成，不能直接返回（否则 VLC 拿到 404 卡死） */
        val existing = inFlight[index]
        if (existing != null) {
            existing.join()
            return
        }
        val future = java.util.concurrent.CompletableFuture<Void>()
        if (inFlight.putIfAbsent(index, future) != null) {
            future.join()
            return
        }
        try {
            val bytes = fetchBytes(segmentRefs[index], MAX_SEG_BYTES)
            Log.d(TAG, "fetchSegment[$index] bytes=${bytes?.size ?: -1}")
            if (bytes != null && bytes.isNotEmpty()) {
                val tmp = File(cacheDir, "$index.ts.tmp")
                tmp.writeBytes(bytes)
                runCatching { if (file.exists()) file.delete() }
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchSegment[$index]: ${e.message}")
        } finally {
            inFlight.remove(index)
            future.complete(null)
        }
    }

    /** 后台并发预取后续 [PREFETCH_CONCURRENCY] 片。 */
    private fun prefetchAhead(current: Int) {
        scope.launch {
            for (i in (current + 1)..(current + PREFETCH_CONCURRENCY)) {
                if (i >= segmentRefs.size) break
                val f = segFile(i)
                if (f.exists() && f.length() > 0) continue
                fetchExecutor.execute { fetchSegment(i) }
            }
        }
    }

    private fun readRequestPath(input: java.io.InputStream): String? {
        val sb = StringBuilder()
        val buf = ByteArray(1)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return null
            sb.append(buf[0].toInt().toChar())
            if (sb.endsWith("\r\n\r\n")) break
            if (sb.length > 8192) return null
        }
        return sb.toString().lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)
    }

    private fun writeResponse(client: Socket, status: Int, contentType: String, body: ByteArray) {
        val reason = if (status == 200) "OK" else "Not Found"
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        val out = client.getOutputStream()
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    override fun stop() {
        running.set(false)
        runCatching { server?.close() }
        runCatching { acceptExecutor?.shutdownNow() }
        runCatching { fetchExecutor.shutdownNow() }
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
