package app.quarkcinema

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * 多连接并行下载的 DataSource —— 绕开夸克的单连接限速。
 *
 * ## 为什么必须这么做（这是本项目最重要的性能优化）
 *
 * 夸克 CDN **按连接限速**，不是按账号。同一条原片直链实测：
 *
 * | 连接数 | 速度 |
 * |---|---|
 * | 1 | 1.56 MB/s |
 * | 4 | 3.66 MB/s |
 * | 8 | 4.65 MB/s |
 *
 * 而 4K HDR 片源码率约 3.1 MB/s —— 单连接比码流还慢，必然卡。
 *
 * 这套做法和参数来自我们自己在手机端跑了很久的追剧插件
 * （`dsh-zhuiju/lib/parallel-stream.js`），不是拍脑袋定的。
 *
 * ## 关键设计：块大小必须自适应
 *
 * 那条代码里有一条血泪注释值得照抄：
 *
 * > 之前用固定 1MB 切块，结果播放器请求 8MB 就只能切出 8 块，
 * > 也就是只有 8 路并发 —— 并发数被请求长度锁死了。
 * > 把 CONCURRENCY 从 8 改成 32 完全没用。
 *
 * 所以块大小 = `请求长度 / 期望并发数`，并夹在 [128KB, 2MB]：
 *   · 太小 → 建连开销占比过高
 *   · 太大 → 并发不足，且内存峰值过高
 *
 * ## 为什么并发数取 16 而不是 32
 *
 * 手机插件的上限是 32 路 × 4MB = 128MB 内存峰值。
 * 那是 Node 进程在 PC/大内存机上跑的预算。
 *
 * Android 上我们是播放器进程内的缓冲，还要留给解码器（4K 硬解
 * 本身就要几十 MB）。取 16 路 × 2MB = 32MB 峰值，更保守但仍有
 * 4~8 倍提速 —— 实测 4 连接就有 2.3 倍。
 *
 * ## 内存模型
 *
 * 同时在飞的块数由 [concurrency] 限制，每块 fetch 完才放进
 * 待消费队列。`read()` 按序消费，旧块出队即可被 GC 回收。
 * 峰值 ≈ concurrency × chunkSize。
 *
 * ## 顺序保证
 *
 * 播放器需要的是**有序字节流**。块 1 比块 0 先下载完也没用，
 * 必须等块 0。——所以按索引顺序消费，不做乱序重组。
 */
@UnstableApi
class ParallelDataSource(
    private val upstreamFactory: HttpDataSource.Factory,
    /** 文件总字节数。由 PlaySession 探测得到，避免这里再发一次请求。 */
    private val totalBytes: Long,
    /** 并发连接数。 */
    private val concurrency: Int = DEFAULT_CONCURRENCY,
) : BaseDataSource(true) {

    private var uri: Uri? = null
    /** 本次 open 请求的起始绝对位置。 */
    private var basePosition = 0L
    /** 本次 open 请求的总长度。 */
    private var requestedLength = 0L
    private var bytesRemaining = 0L
    private var opened = false

    /** 每块字节数，open 时按长度算出来。 */
    private var chunkSize = 0L
    private var totalChunks = 0

    /** 当前正在消费的块。 */
    private var currentChunk: ByteArray? = null
    private var currentChunkOffset = 0
    private var currentChunkIndex = -1

    /** 已提交未消费的块。key 是块索引。 */
    private val chunkFutures = HashMap<Int, Future<ByteArray>>()
    private var nextChunkToSchedule = 0

    /**
     * 线程池。
     *
     * 用固定大小：并发数就是上限，任务排队不会无限膨胀。
     * `daemon` 线程 —— 播放器被回收时不该拖着进程不退。
     */
    private var pool: java.util.concurrent.ExecutorService? = null

    /** open 的时刻，用于算吞吐。 */
    private var openAtMs = 0L

    /** 本次 open 至今消费的字节数，用于算吞吐。 */
    private var totalTransferred = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        Log.i(TAG, "open: pos=${dataSpec.position} len=${dataSpec.length}")

        /*
         * 先关掉上一轮的线程池。
         *
         * ## 为什么必须关
         *
         * Media3 探测容器（比如 MP4 找 moov）会先 open 一个小范围、
         * 读完就 seek 到别处、再 open。如果不 shutdown 旧池，
         * 上一轮提交的块下载任务会继续跑完 —— 它们占着 CDN 连接，
         * 新一轮又铺开 16 个，同一个客户端瞬间几十个并发连接。
         *
         * 真机实测后果：媒体请求被拖到 17~26 秒 0 字节
         *   video.read -> 1 (位置=48)
         *   本次拉流 0KB / 17712ms = 0.00 MB/s
         *
         * 而正常情况（无字幕、一次 open 到位）是 5.84 MB/s。
         *
         * shutdownNow 会中断正在阻塞的读线程，它们的块任务直接作废 ——
         * 这正是我们要的，旧范围的数据本来就不需要了。
         */
        shutdownPool()

        uri = dataSpec.uri
        basePosition = dataSpec.position

        /*
         * 请求长度。
         *
         * Media3 对「读到结尾」的请求会传 C.LENGTH_UNSET，
         * 这时用已知总大小减去起始位置。
         */
        requestedLength = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            (totalBytes - basePosition).coerceAtLeast(0L)
        }

        if (requestedLength <= 0L) {
            throw IOException("请求长度为 0（position=$basePosition total=$totalBytes）")
        }

        /*
         * 长度太小时不值得并行。
         *
         * 建连本身的成本（DNS + TLS + 首字节）在 100~300ms 量级，
         * 小于 2MB 的请求单连接反而更快，也省内存。
         *
         * ## 探测请求也走这里
         *
         * `length == C.LENGTH_UNSET`（Media3 探测容器）时 requestedLength
         * 会算出「剩余全部」，通常远超 2MB —— 但那不重要，因为
         * Media3 探测完就会 seek，真正的顺序读会带着明确 length 重新
         * open，那时才走并行。
         *
         * 早先试过「探测单独走单连接」，引入了一个更严重的 bug：
         * Media3 探测后会**复用同一个 DataSource 实例**继续读，
         * 而我把它固定成单连接，位置算错直接抛
         * `ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE`。
         * 那个改法已回退。
         */
        if (requestedLength < MIN_PARALLEL_BYTES || totalBytes <= 0L) {
            return openSingleConnection(dataSpec)
        }

        chunkSize = (requestedLength / concurrency)
            .coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES)
        totalChunks = ((requestedLength + chunkSize - 1) / chunkSize).toInt()

        bytesRemaining = requestedLength
        currentChunk = null
        currentChunkOffset = 0
        currentChunkIndex = -1
        nextChunkToSchedule = 0
        chunkFutures.clear()

        /*
         * 用 daemon 线程池。
         *
         * 播放器被回收时，卡在 CDN 上的块下载不该拖住进程退出 ——
         * 非 daemon 线程会让 JVM 等它们，表现是「退出播放页后
         * 进程迟迟不退」，用户看到的是耗电。
         */
        pool = Executors.newFixedThreadPool(concurrency) { runnable ->
            Thread(runnable, "parallel-fetch").apply { isDaemon = true }
        }

        opened = true
        openAtMs = System.currentTimeMillis()
        totalTransferred = 0L

        /*
         * 这里**不能**立刻预取。
         *
         * ## 踩过的坑（真机实测）
         *
         * 早先在 open() 末尾直接 scheduleMoreChunks()，16 路连接
         * 立刻铺开。结果 MP4 探测 moov 时（它在文件末尾）：
         *
         *   video.read -> RESULT_SEEK (位置=48)
         *   ParallelDataSource: 本次拉流 0KB / 26194ms = 0.00 MB/s
         *   ParallelDataSource: 本次拉流 0KB / 20147ms = 0.00 MB/s
         *
         * 46 秒里一个字节都没读到 —— 因为 Media3 只需要几百字节
         * 就决定 seek 到别处，而我们已经为「几 GB 的顺序读」
         * 铺开了 16 个连接，全部白建、全部超时。
         *
         * ## 改成懒启动
         *
         * 第一次 read() 才真正取数据。探测阶段的 open 不会有任何
         * 网络动作，Media3 seek 走时也就没有浪费。
         */
        transferStarted(dataSpec)
        android.util.Log.i(
            TAG,
            "并行拉流就绪（懒启动）：${uri?.host} " +
                "长度=${requestedLength / 1024}KB 块=${chunkSize / 1024}KB " +
                "共${totalChunks}块 并发=$concurrency",
        )
        return requestedLength
    }

    /**
     * 单连接兜底。
     *
     * 走原来那条路：直接透传给 upstream，不做任何切分。
     * 小于 2MB 的请求、或总大小未知时都走这里。
     */
    private var singleSource: HttpDataSource? = null

    private fun openSingleConnection(dataSpec: DataSpec): Long {
        /*
         * 先把上一轮的单连接关掉。
         *
         * 不关的话 nextXxx 会拿到旧的 DataSource —— 它指向已过期的
         * 签名地址或已经 EOF，read 立刻返回 -1，Media3 以为流结束，
         * 表现就是「一直缓冲、0 字节」。真机日志：
         *
         *   本次拉流 0KB / 14549ms
         *   本次拉流 0KB / 21014ms
         */
        runCatching { singleSource?.close() }
        singleSource = null

        val source = upstreamFactory.createDataSource()
        val length = source.open(dataSpec)
        singleSource = source

        /*
         * 单连接也要重置计时基准。
         *
         * 不重置的话，`openAtMs` 还停在很早以前的值，吞吐日志会
         * 算成天文数字（实测 1795087220829ms），完全失去参考价值。
         */
        openAtMs = System.currentTimeMillis()
        totalTransferred = 0L

        bytesRemaining = if (length != C.LENGTH_UNSET.toLong()) length else requestedLength
        opened = true
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        // 单连接模式
        singleSource?.let { source ->
            val n = source.read(buffer, offset, length)
            if (n > 0) {
                bytesRemaining -= n
                bytesTransferred(n)
                totalTransferred += n
            }
            return n
        }

        // 并行模式：当前块读完就换下一块
        if (currentChunk == null || currentChunkOffset >= currentChunk!!.size) {
            /*
             * 懒启动：第一次真的要数据时才铺开 16 路连接。
             *
             * 探测阶段（Media3 找 moov / 判格式）也会 open() 并 read
             * 少量字节，这时才建连不算浪费 —— 流量是真的要用的。
             * 而 open() 阶段就预取则是纯浪费（见 open 的注释）。
             */
            if (nextChunkToSchedule == 0 && chunkFutures.isEmpty() && totalChunks > 0) {
                scheduleMoreChunks()
            }

            advanceToNextChunk()
            if (currentChunk == null) return C.RESULT_END_OF_INPUT
        }

        val chunk = currentChunk!!
        val n = min(length, chunk.size - currentChunkOffset)
        System.arraycopy(chunk, currentChunkOffset, buffer, offset, n)
        currentChunkOffset += n
        bytesRemaining -= n
        bytesTransferred(n)
        totalTransferred += n
        return n
    }

    /**
     * 切到下一块。会**阻塞**直到那块下载完成。
     *
     * 阻塞是必要的：播放器要的是有序流，块 1 先到也不能先给它。
     * ExoPlayer 在独立加载线程调用 read()，阻塞不影响 UI。
     */
    private fun advanceToNextChunk() {
        currentChunkIndex += 1

        if (currentChunkIndex >= totalChunks) {
            currentChunk = null
            return
        }

        val future = synchronized(chunkFutures) {
            chunkFutures.remove(currentChunkIndex)
        }

        if (future == null) {
            throw IOException("块 $currentChunkIndex 未被调度（total=$totalChunks）")
        }

        currentChunk = try {
            future.get(CHUNK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            throw IOException("第 $currentChunkIndex 块下载失败", e)
        }
        currentChunkOffset = 0

        // 消费掉一块，补一个新的进来，保持流水线满载
        scheduleMoreChunks()
    }

    /**
     * 按需提交块下载任务。
     *
     * 保持「已提交未消费」的块数不超过 [concurrency] ——
     * 这是内存上限的保证：峰值 ≈ concurrency × chunkSize。
     */
    private fun scheduleMoreChunks() {
        val executor = pool ?: return

        synchronized(chunkFutures) {
            while (
                nextChunkToSchedule < totalChunks &&
                nextChunkToSchedule - currentChunkIndex <= concurrency
            ) {
                val index = nextChunkToSchedule
                nextChunkToSchedule += 1

                chunkFutures[index] = try {
                    executor.submit(java.util.concurrent.Callable { fetchChunk(index) })
                } catch (e: Exception) {
                    throw IOException("提交第 $index 块失败", e)
                }
            }
        }
    }

    /** 真正下载一块。 */
    private fun fetchChunk(index: Int): ByteArray {
        val start = basePosition + index.toLong() * chunkSize
        val length = min(chunkSize, basePosition + requestedLength - start)
        if (length <= 0L) return ByteArray(0)
        android.util.Log.d(TAG, "取块 $index/$totalChunks start=$start len=${length / 1024}KB")

        val spec = DataSpec.Builder()
            .setUri(uri!!)
            .setPosition(start)
            .setLength(length)
            .build()

        val source = upstreamFactory.createDataSource()
        try {
            source.open(spec)
            val out = ByteArrayOutputStream(length.toInt().coerceAtMost(4 * 1024 * 1024))
            val buf = ByteArray(READ_BUFFER_SIZE)
            var filled = 0L
            while (filled < length) {
                val n = source.read(buf, 0, min(buf.size.toLong(), length - filled).toInt())
                if (n == C.RESULT_END_OF_INPUT) break
                out.write(buf, 0, n)
                filled += n
            }
            return out.toByteArray()
        } finally {
            try {
                source.close()
            } catch (ignored: Exception) {
                // 关闭失败不影响已拿到的数据
            }
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val wasOpened = opened
        opened = false

        /*
         * 报告实际吞吐。
         *
         * 这是验证「并行到底有没有用」的唯一硬指标 ——
         * 没有它就只能靠肉眼看「好像快了点」，那不叫验证。
         */
        val elapsedMs = System.currentTimeMillis() - openAtMs
        if (elapsedMs > 500 && totalTransferred > 0) {
            val mbps = totalTransferred / 1024.0 / 1024.0 / (elapsedMs / 1000.0)
            android.util.Log.i(
                TAG,
                "本次拉流 ${totalTransferred / 1024}KB / ${elapsedMs}ms = " +
                    "%.2f MB/s".format(mbps),
            )
        }

        // 取消所有在飞的块
        synchronized(chunkFutures) {
            chunkFutures.values.forEach { it.cancel(true) }
            chunkFutures.clear()
        }
        shutdownPool()

        try {
            singleSource?.close()
        } catch (ignored: Exception) {
            // 忽略
        }
        singleSource = null

        currentChunk = null
        currentChunkOffset = 0
        currentChunkIndex = -1
        nextChunkToSchedule = 0

        if (wasOpened) {
            transferEnded()
        }
    }

    /**
     * 关掉块下载线程池并取消在飞任务。
     *
     * `open()` 和 `close()` 都要调：open 时关旧一轮（Media3 探测容器
     * 会反复 open/seek，不关就会积压几十个并发连接），
     * close 时收尾。
     */
    private fun shutdownPool() {
        synchronized(chunkFutures) {
            chunkFutures.values.forEach { it.cancel(true) }
            chunkFutures.clear()
        }
        pool?.shutdownNow()
        pool = null
    }

    /** 让 DefaultMediaSourceFactory 能批量创建。 */
    class Factory(
        private val upstreamFactory: HttpDataSource.Factory,
        private val totalBytes: Long,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ParallelDataSource(upstreamFactory, totalBytes)
    }

    companion object {
        private const val TAG = "ParallelDataSource"

        /**
         * 并发连接数。
         *
         * 16 而不是手机插件的 32：那个跑在 Node 进程里，内存预算 128MB；
         * 我们在播放器进程内，还要留给 4K 硬解。16 路仍有 4 倍以上提速。
         */
        private const val DEFAULT_CONCURRENCY = 16

        /** 块下限：再小就是建连开销占主导。 */
        private const val MIN_CHUNK_BYTES = 128L * 1024

        /** 块上限：太大则并发不足，内存峰值也高。 */
        private const val MAX_CHUNK_BYTES = 2L * 1024 * 1024

        /** 小于这个长度不值得并行（建连成本盖过收益）。 */
        private const val MIN_PARALLEL_BYTES = 2L * 1024 * 1024

        /** 单块超时。CDN 中段回源可能慢，给足。 */
        private const val CHUNK_TIMEOUT_MS = 45_000L

        /** 每块内部读取的缓冲大小。 */
        private const val READ_BUFFER_SIZE = 64 * 1024
    }
}



