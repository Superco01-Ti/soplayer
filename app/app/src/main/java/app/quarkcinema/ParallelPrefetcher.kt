package app.quarkcinema

import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * 并行分块预取器 —— 代理的速度引擎。
 *
 * ## 为什么必须有它（这是整个方案的关键）
 *
 * 夸克 CDN **按连接限速**。同一个文件实测：
 *
 * | 连接数 | 速度 |
 * |---|---|
 * | 1 | 0.10 ~ 1.56 MB/s |
 * | 4 | 3.66 MB/s |
 * | 8 | 4.65 MB/s |
 * | 16 | 5.51 MB/s |
 *
 * 而 VLC 通过代理是**单连接顺序读**的 —— 如果代理只做单路转发，
 * 速度就只有 100KB/s。真机日志：
 *
 *   已传 1MB / 3109MB    （10.2 秒）
 *   已传 2MB / 3109MB    （10.3 秒）
 *
 * MP4 的 moov 有 9.16MB，单路要 92 秒才能读完，VLC 早超时了。
 * 所以代理内部必须**并行拉、按序给**。
 *
 * ## 设计要点
 *
 * - 块大小自适应：`请求长度 / 期望并发`，夹在 [128KB, 2MB]
 *   （太小建连开销占比高，太大并发不足）
 * - 并发 16 路，内存峰值 16 × 2MB = 32MB
 * - 严格按序交付：VLC 要的是有序字节流，块 5 先到也不能先给
 * - 后台预取：不阻塞当前读取，始终有几块在路上
 */
class ParallelPrefetcher(
    /** 每个块的取数动作。参数是 (起点, 长度)，返回该块的字节。 */
    private val fetch: (start: Long, length: Long) -> ByteArray,
    /** 起始位置。 */
    private val startPosition: Long,
    /** 要取的总长度（从 startPosition 算起）。 */
    private val totalLength: Long,
    /**
     * 缓存键（媒体标识）。null 表示不缓存。
     *
     * ## 为什么把缓存放在这一层
     *
     * 预取器是**按块**工作的，而 Media3 的 `Cache` 接口也是**块级**的：
     *
     * ```java
     * isCached(key, position, length)   // 这段有了吗
     * startFile(key, position, length)  // 拿个文件写
     * commitFile(file, length)          // 提交
     * ```
     *
     * 两边粒度天然对齐 —— 块进来顺手存，下次同位置直接命中，
     * 零额外 IO 次数。
     *
     * 如果放到代理层整条流落盘，VLC 一 seek 就全 miss（4.4GB 的
     * 文件按顺序存，跳到 80% 时前面白存），那是浪费。
     */
    private val cacheKey: String? = null,
    /** 缓存实例。null 表示不缓存。 */
    private val cache: androidx.media3.datasource.cache.Cache? = null,
) {

    private companion object {
        const val TAG = "ParallelPrefetch"

        /** 期望并发数。16 路 × 2MB = 32MB 内存峰值，对手机合适。 */
        const val CONCURRENCY = 16

        /** 块大小下限：再小就全是建连开销。 */
        const val MIN_CHUNK = 128L * 1024

        /** 块大小上限：再大并发不足，内存也吃紧。 */
        const val MAX_CHUNK = 2L * 1024 * 1024

        /** 单块超时。慢节点一块可能几十秒。 */
        const val CHUNK_TIMEOUT_MS = 45_000L
    }

    /**
     * 块大小。
     *
     * ## 为什么必须自适应（踩过的坑）
     *
     * 早先写死 1MB，结果「请求 8MB → 只能切 8 块 → 只有 8 路并发」，
     * 并发数被请求长度锁死，调 CONCURRENCY 完全无效。
     *
     * 现在按 `总长 / 期望并发` 算，再夹到合理区间。
     */
    private val chunkSize: Long = run {
        val bySplit = totalLength / CONCURRENCY
        bySplit.coerceIn(MIN_CHUNK, MAX_CHUNK)
    }

    /**
     * 对齐后的第一个块起点。
     *
     * ## 为什么必须对齐（真机踩出来的）
     *
     * VLC 对同一个文件会发多个 Range 请求：
     *
     * ```
     * bytes=0-            ← 读文件头，找 ftyp
     * bytes=1162-         ← 读第一个视频帧
     * bytes=4664527074-   ← 跳到尾部读 moov
     * ```
     *
     * 如果块边界跟着 Range 起点走（`start = rangeStart + i*chunk`），
     * 同一段数据会算出**两套不同的块**：
     *
     * ```
     * 请求 A (bytes=0):     块 = 0, 2097152, 4194304 ...
     * 请求 B (bytes=1162):  块 = 1162, 2098314, 4195466 ...   ← 全错位
     * ```
     *
     * 缓存按绝对偏移存，两套边界互相重叠 → `IllegalStateException`
     * （`isFullyLocked` 检查失败）。真机日志里那串 `start=8389770`、
     * `start=6292618` 就是错位 1162 字节的产物。
     *
     * 所以块边界**固定按文件绝对偏移**切，交付时再裁掉前面多出来的
     * 那点字节。这样同一个文件的任何 Range 请求都共享同一批块，
     * 缓存能真正复用。
     */
    private val alignedStart: Long = (startPosition / chunkSize) * chunkSize

    /** 交付时要从第一个块跳过多少字节（= startPosition - alignedStart）。 */
    private val skipAtStart: Int = (startPosition - alignedStart).toInt()

    /** 对齐后要覆盖到的末尾（不含）。 */
    private val alignedEnd: Long = startPosition + totalLength

    /** 总块数（按对齐后的范围算）。 */
    private val totalChunks: Int = run {
        if (totalLength <= 0L) 0
        else ((alignedEnd - alignedStart + chunkSize - 1) / chunkSize).toInt()
    }

    private val executor = Executors.newFixedThreadPool(CONCURRENCY) { r ->
        Thread(r, "prefetch").apply { isDaemon = true }
    }

    /** 在飞的块：index → future。 */
    private val inFlight = LinkedHashMap<Int, Future<ByteArray>>()

    /** 已调度到的块号。 */
    private var nextToSchedule = 0

    /** 当前正在向 VLC 交付的块号。 */
    private var currentIndex = -1

    /** 当前块内的偏移。 */
    private var currentOffset = 0

    /** 当前块的数据。 */
    private var currentChunk: ByteArray? = null

    /** 已交付字节数。 */
    private var delivered = 0L

    @Volatile
    private var closed = false

    /**
     * 缓存统计。
     *
     * 打出来是为了回答一个具体问题：**缓存到底有没有用**。
     * 命中数远小于写入数，说明文件总在变（直链换了、key 算错了）；
     * 命中数接近总数，说明重看同一片段时确实走了本地。
     */
    private val cacheHits = java.util.concurrent.atomic.AtomicInteger()
    private val cacheWrites = java.util.concurrent.atomic.AtomicInteger()

    /**
     * 缓存写入线程 —— **必须单线程**。
     *
     * ## 为什么不能多线程写（真机 NPE 的根因）
     *
     * 反编译 `SimpleCache.startReadWriteNonBlocking` 看到它的锁是
     * **按 key** 而不是按 (key, position)：
     *
     * ```java
     * synchronized (lockedSpans) {
     *   CacheSpan span = getSpan(key, position, length);
     *   if (span.isFile) return span;
     *   else if (lockedSpans.put(key, span) == null) return span;  // 抢到了
     *   else return null;                    // ← 同 key 已被占用
     * }
     * ```
     *
     * 而 `startFile()` 内部紧接着 `Assertions.checkNotNull(span)` ——
     * 拿到 null 就抛 NPE。真机日志：
     *
     *   start=4194304 len=2097152: NullPointerException
     *     at SimpleCache.startFile(SimpleCache.java:376)
     *
     * 我们的 16 路并发全在写同一个 fid，第一个成功、其余 15 个
     * 全部拿到 null → 全失败。
     *
     * ## 所以分成两条线
     *
     * - **下载**：16 路并行（速度靠它）
     * - **写缓存**：单线程串行（协议要求）
     *
     * 写缓存是异步的、不阻塞数据交付 —— 它的价值只在于
     * 「下次看同一段能命中」，晚几十毫秒无所谓。
     */
    private val cacheWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cache-writer").apply { isDaemon = true }
    }

    init {
        Log.i(
            TAG,
            "预取器就绪 起点=$startPosition 总长=${totalLength / 1024 / 1024}MB " +
                "块=${chunkSize / 1024}KB 共${totalChunks}块 并发=$CONCURRENCY",
        )
    }

    /**
     * 把数据喂给 VLC。
     *
     * @param skipBytes 从流开头跳过多少字节（对应客户端的 Range 起点）。
     *   VLC 发 `bytes=1000000-` 时传 1000000，预取器内部跳过前
     *   这么多字节再交付 —— 这样即使 VLC 反复发 `bytes=0-`，
     *   预取器也不必重建。
     */
    fun pumpTo(out: OutputStream, skipBytes: Long = 0L) {
        val buf = ByteArray(64 * 1024)
        var loggedMb = 0L
        /*
         * 跳过量 = 调用方要的 + 块对齐多出来的那点。
         *
         * 块边界对齐到文件绝对偏移，所以第一个块可能比
         * `startPosition` 更靠前（最多差 chunkSize - 1 字节）。
         * 这部分要一起跳过，不能多发给客户端。
         */
        var toSkip = skipBytes + skipAtStart

        while (!closed && delivered < totalLength) {
            // 当前块用完就换下一块
            if (currentChunk == null || currentOffset >= (currentChunk?.size ?: 0)) {
                if (!advanceToNextChunk()) break
            }

            var chunk = currentChunk ?: break

            /*
             * 先消耗掉要跳过的部分。
             *
             * 可能跨多个块 —— 用 while 而不是 if，因为 skip 量
             * 可能比一个块还大（VLC seek 到影片中段时就是这样）。
             */
            while (toSkip > 0L) {
                val available = chunk.size - currentOffset
                if (available <= 0L) {
                    if (!advanceToNextChunk()) return
                    chunk = currentChunk ?: return
                    continue
                }
                val drop = minOf(toSkip, available.toLong()).toInt()
                currentOffset += drop
                toSkip -= drop
            }

            val n = minOf(buf.size, chunk.size - currentOffset)
            if (n <= 0) break

            System.arraycopy(chunk, currentOffset, buf, 0, n)
            currentOffset += n
            out.write(buf, 0, n)
            delivered += n

            // 每 4MB 报一次进度
            if (delivered - loggedMb >= 4L * 1024 * 1024) {
                loggedMb = delivered
                Log.i(TAG, "已交付 ${delivered / 1024 / 1024}MB / ${totalLength / 1024 / 1024}MB")
            }
        }

        runCatching { out.flush() }
        Log.i(
            TAG,
            "交付结束 ${delivered / 1024 / 1024}MB " +
                "缓存命中=${cacheHits.get()} 写入=${cacheWrites.get()}",
        )
    }

    /**
     * 切到下一块。
     *
     * 会**阻塞**直到那块下载完成 —— 播放器要的是有序流，
     * 块 5 先到也不能先给它。
     */
    private fun advanceToNextChunk(): Boolean {
        currentIndex += 1
        currentOffset = 0
        currentChunk = null

        if (currentIndex >= totalChunks) return false

        // 保持窗口里有足够多的块在飞
        scheduleAhead()

        val future = inFlight.remove(currentIndex) ?: return false

        return try {
            val data = future.get(CHUNK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (data.isEmpty()) {
                Log.w(TAG, "块 $currentIndex 为空，提前结束")
                false
            } else {
                /*
                 * 校验块长度与首块内容。
                 *
                 * ## 为什么必须验
                 *
                 * VLC 报过 `MP4 plugin discarded (no moov, foov, moof box)`
                 * 却同时显示数据在正常传输 —— 这只有一种解释：
                 * **交付的字节和真实文件对不上**。
                 *
                 * 两种可能：
                 *   ① 块长度不足（上游截断），导致后续所有偏移错位
                 *   ② 块的起点算错
                 *
                 * 首块打出前 16 字节就能立刻分辨：MP4 必须以
                 * `....ftyp` 开头。不是的话，问题在我们这边；
                 * 是的话，问题在 VLC 的读取逻辑。
                 */
                val expectLen = minOf(chunkSize, startPosition + totalLength -
                    (startPosition + currentIndex.toLong() * chunkSize))
                if (data.size.toLong() != expectLen) {
                    Log.w(
                        TAG,
                        "块 $currentIndex 长度不符：期望 ${expectLen}B 实得 ${data.size}B " +
                            "（起点=${startPosition + currentIndex.toLong() * chunkSize}）",
                    )
                }
                if (currentIndex == 0) {
                    val n = minOf(16, data.size)
                    val hex = (0 until n).joinToString(" ") { "%02x".format(data[it]) }
                    val ascii = (0 until n).joinToString("") { i ->
                        val c = data[i].toInt()
                        if (c in 32..126) c.toChar().toString() else "."
                    }
                    Log.i(TAG, "首块前16B: $hex | $ascii （长度=${data.size}B）")
                }
                currentChunk = data
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "块 $currentIndex 取数失败: ${e.javaClass.simpleName} ${e.message}")
            false
        }
    }

    /** 把待取的块塞进线程池，维持 [CONCURRENCY] 个在飞。 */
    private fun scheduleAhead() {
        while (!closed &&
            nextToSchedule < totalChunks &&
            inFlight.size < CONCURRENCY
        ) {
            val index = nextToSchedule
            nextToSchedule += 1

            /*
             * 块起点按**文件绝对偏移**算，不是按 Range 起点。
             *
             * 这样同一个文件的任何 Range 请求（`bytes=0-`、
             * `bytes=1162-`、`bytes=4664527074-`）都会落到同一批
             * 对齐块上，缓存能复用、也不会重叠。
             */
            val start = alignedStart + index.toLong() * chunkSize
            val len = minOf(chunkSize, alignedEnd - start).coerceAtLeast(0L)
            if (len <= 0L) continue

            inFlight[index] = executor.submit<ByteArray> {
                try {
                    fetchChunkWithCache(index, start, len)
                } catch (e: Exception) {
                    Log.w(TAG, "块 $index 下载异常: ${e.message}")
                    ByteArray(0)
                }
            }
        }
    }

    /**
     * 取一块，优先读缓存。
     *
     * ## 流程
     *
     * ```
     * ① 缓存里整块都在？ → 直接读文件返回，不碰网络
     * ② 不在 → 走 fetch 下载
     * ③ 下载完 → 写进缓存（失败不影响本次播放）
     * ```
     *
     * ## 为什么写缓存失败不能影响播放
     *
     * 缓存是**加速手段**，不是播放的前提。磁盘满、权限不足、
     * 缓存被清 —— 任何一种失败都不该让视频播不了。
     *
     * 所以写缓存全程 runCatching，出问题只记日志。
     */
    private fun fetchChunkWithCache(index: Int, start: Long, len: Long): ByteArray {
        val key = cacheKey
        val c = cache

        // ① 缓存命中
        if (key != null && c != null) {
            try {
                /*
                 * 只查不锁。
                 *
                 * ## 为什么不用 startReadWrite 读
                 *
                 * `startReadWrite` 会占住 `lockedSpans[key]`，和写缓存的
                 * 线程抢同一把锁。16 路读 + 1 路写全挤在同一个 key 上，
                 * 读的线程会把写的饿死。
                 *
                 * `isCached` 只是查 span 是否存在，不占锁；查到了
                 * 再用 `startReadWrite` 拿文件 —— 但那时它必然是
                 * `isFile` 分支，直接返回、同样不占锁。
                 */
                if (c.isCached(key, start, len)) {
                    val span = c.startReadWrite(key, start, len)
                    try {
                        val f = span.file
                        if (span.isCached && f != null && f.exists()) {
                            val data = f.readBytes()
                            if (data.size.toLong() == len) {
                                cacheHits.incrementAndGet()
                                return data
                            }
                            Log.w(TAG, "缓存块长度不符 ${data.size}/$len，重新下载")
                        }
                    } finally {
                        runCatching { c.releaseHoleSpan(span) }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "读缓存失败（忽略，走网络）: ${e.message}")
            }
        }

        // ② 下载
        val data = fetch(start, len)
        if (data.isEmpty()) return data

        // ③ 写缓存 —— 投给单线程队列，异步、不阻塞交付
        if (key != null && c != null && data.size.toLong() == len && !closed) {
            cacheWriter.execute {
                try {
                    if (c.isCached(key, start, len)) return@execute   // 别人写过了

                    /*
                     * 写缓存：startReadWrite → startFile → 写 → commitFile
                     * → releaseHoleSpan。**顺序不能乱。**
                     *
                     * ## 每一步为什么必须这样（反编译 + 真机三轮验证）
                     *
                     * **① `startReadWrite` 必须最先，且不能提前释放**
                     *
                     * 它是唯一会把 key 注册进 `contentIndex` 的入口。
                     * 而 `startFile()` 第一句就是：
                     *
                     * ```java
                     * CachedContent c = contentIndex.get(key);
                     * Assertions.checkNotNull(c);     // ← key 不在就 NPE
                     * ```
                     *
                     * 我一开始跳过了 ①，直接 startFile → NPE。
                     *
                     * **② 更不能「先用一下再 release」**
                     *
                     * `releaseHoleSpan()` 末尾有这句（反编译第 291 行）：
                     *
                     * ```java
                     * contentIndex.maybeRemove(cachedContent.key);
                     * ```
                     *
                     * `maybeRemove` 的语义是：**这个 key 如果没有任何已缓存
                     * 的 span，就把它从索引删掉**。此时我们还没 commit，
                     * 自然一个 span 都没有 —— key 被删，后面的 startFile
                     * 又撞 null。
                     *
                     * 我第二轮就是栽在这里，日志一模一样的两行 NPE。
                     *
                     * **③ `startFile` 和 `commitFile` 都要求 range 保持锁定**
                     *
                     * 两者内部都有：
                     * ```java
                     * checkState(cachedContent.isFullyLocked(position, length));
                     * ```
                     * 提前 release 会让这个检查失败。
                     *
                     * ## 所以正确流程
                     *
                     * ```
                     * hole = startReadWrite(key, pos, len)   注册 + 锁范围
                     * file = startFile(key, pos, len)        拿临时文件
                     * file.write(data)
                     * commitFile(file, len)                  转正 + 入索引
                     * releaseHoleSpan(hole)                  解锁（此时有 span，不会删 key）
                     * ```
                     *
                     * 和 `CacheDataSource` + `CacheDataSink` 的内部协议一致，
                     * 只是我们绕开 DataSource 自己走了一遍。
                     */
                    val hole = c.startReadWrite(key, start, len)
                    try {
                        val file = c.startFile(key, start, len)
                        if (file != null) {
                            file.writeBytes(data)
                            c.commitFile(file, len)
                            cacheWrites.incrementAndGet()
                        }
                    } finally {
                        runCatching { c.releaseHoleSpan(hole) }
                    }
                } catch (e: Exception) {
                    Log.d(
                        TAG,
                        "写缓存失败 key=$key start=$start len=$len: " +
                            "${e.javaClass.simpleName} ${e.message}",
                        e,
                    )
                }
            }
        }
        return data
    }

    /** 关闭，取消所有在飞的块。 */
    fun close() {
        closed = true
        inFlight.values.forEach { runCatching { it.cancel(true) } }
        inFlight.clear()
        executor.shutdownNow()
        /*
         * 缓存写入队列不立即强杀 —— 已经在写的块让它写完。
         *
         * `shutdown()`（不是 shutdownNow）表示「不再接受新任务，
         * 但把手上的做完」。强杀会让写到一半的临时文件留下，
         * SimpleCache 下次启动要清理。
         */
        cacheWriter.shutdown()
        Log.d(
            TAG,
            "预取器已关闭 缓存命中=${cacheHits.get()} 写入=${cacheWrites.get()}",
        )
    }
}
