package app.quarkcinema

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * 把网盘整棵树同步进 [DriveIndex]。
 *
 * ## 和 LibraryScanner 的区别
 *
 * | | 做什么 | 结果 |
 * |---|---|---|
 * | [LibraryScanner] | 边遍历边识别 | 写 `ScrapeStore` |
 * | 本类 | **只遍历不识别** | 写 `DriveIndex` |
 *
 * 分开是刻意的：
 *
 * - 同步是「拉结构」，纯粹 IO，几秒到几十秒
 * - 识别是「问 TMDB」，慢且可能失败
 *
 * 混在一起的话，TMDB 挂了就什么都拿不到。分开后即使识别全失败，
 * 映射表也是完整的 —— AI 还能拿它做本地判断。
 *
 * ## 只读
 *
 * 这个类**绝不修改网盘**。它只是把目录结构读进本地。
 * 用户网盘里的文件一个字节都不动。
 */
class DriveSync(
    private val listDir: suspend (String) -> List<DriveEntry>,
    private val index: DriveIndex,
    /**
     * 日志出口。
     *
     * 默认打到 android.util.Log —— 但那个在 JVM 单测里是空桩，
     * 调用会抛 `Method w not mocked`。
     *
     * 所以留一个可注入的口子：测试里传空实现，
     * 生产代码用默认值。这比开 `unitTests.returnDefaultValues`
     * 好 —— 那个开关会把**所有** Android API 的异常变成静默 null，
     * 测试会假通过。
     */
    private val log: (String) -> Unit = { android.util.Log.w("Scrape", it) },
) {

    /** 同步进度。 */
    data class Progress(
        val dirsDone: Int,
        val dirsTotal: Int,
        val filesFound: Int,
        val currentName: String,
    ) {
        val fraction: Float
            get() = if (dirsTotal <= 0) 0f else (dirsDone.toFloat() / dirsTotal).coerceIn(0f, 1f)
    }

    /** 同步结果。 */
    data class Result(
        val dirs: Int,
        val files: Int,
        val cancelled: Boolean,
    )

    /**
     * 全量同步。
     *
     * ## 广度优先，分批并发
     *
     * 逐层往下拉。同一层的多个目录并发请求（[CONCURRENCY] 路），
     * 但**层与层之间必须串行** —— 不拿到父层就不知道有哪些子目录。
     *
     * ## 限量
     *
     * 网盘可能是几千个目录。限 [MAX_DEPTH] 层、[MAX_DIRS] 个目录：
     *   · 真实的影视组织很少超过 4 层
     *   · 无限深会让同步变成几分钟，用户等不了
     *
     * 超出的部分不报错，只是不进映射表。
     */
    suspend fun sync(
        onProgress: suspend (Progress) -> Unit = {},
    ): Result = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val gate = Semaphore(CONCURRENCY)
        val dirsDone = AtomicInteger(0)
        val filesFound = AtomicInteger(0)

        var level = listOf("0")
        var depth = 0
        var budget = MAX_DIRS
        var cancelled = false

        while (level.isNotEmpty() && depth <= MAX_DEPTH && budget > 0) {
            /*
             * ## 每层给一个配额，不要一次吃光
             *
             * 早先是 `level.take(budget)` —— 问题很隐蔽：
             *
             * 第 1 层是根目录的 19 个子目录，budget 600 → 581。
             * 第 2 层展开这 19 个目录，可能吐出**几百个**子目录，
             * 一次性把 581 全吃掉 —— 第 3 层一个都轮不到。
             *
             * 真机表现：映射表里「来自：云收藏」有节点但**零子项**，
             * 它下面 58 个视频一个都没拉下来。
             *
             * 所以按层切配额：浅层目录价值更高（离视频更近），
             * 每层最多吃掉剩余预算的一半，保证深层还有机会。
             */
            val perLevel = maxOf(MIN_PER_LEVEL, budget / 2)
            val batch = level.take(minOf(perLevel, budget))
            budget -= batch.size

            val next = java.util.Collections.synchronizedList(ArrayList<String>())

            val jobs = batch.map { fid ->
                async {
                    gate.withPermit {
                        try {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        } catch (e: CancellationException) {
                            cancelled = true
                            return@withPermit
                        }

                        val entries = try {
                            listDir(fid)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            /*
                             * 单个目录失败不该让整个同步停下来。
                             *
                             * 网盘里常有权限不足或已失效的目录 ——
                             * 一个失败就中止的话，用户永远同步不完。
                             */
                            log("同步「$fid」失败：${e.message}")
                            emptyList()
                        }

                        index.putReal(parentFid = fid, entries = entries, syncedAt = startedAt)

                        val subDirs = entries.filter { it.isDir }
                        val mediaCount = entries.count { it.isMedia }
                        filesFound.addAndGet(mediaCount)
                        next.addAll(subDirs.map { it.fid })

                        dirsDone.incrementAndGet()
                        onProgress(
                            Progress(
                                dirsDone = dirsDone.get(),
                                dirsTotal = dirsDone.get() + next.size,
                                filesFound = filesFound.get(),
                                currentName = subDirs.firstOrNull()?.name ?: "",
                            )
                        )
                    }
                }
            }

            try {
                jobs.awaitAll()
            } catch (e: CancellationException) {
                jobs.forEach { it.cancel() }
                cancelled = true
                break
            }

            if (cancelled) break

            level = next.toList()
            depth++
        }

        index.save()

        Result(
            dirs = dirsDone.get(),
            files = filesFound.get(),
            cancelled = cancelled,
        )
    }

    companion object {
        /**
         * 最多往下几层。
         *
         * 取 5 而不是 4 —— 真实网盘常见 `来源/分类/剧名/季/集` 五层。
         * 早先取 4 时，`来自：云收藏` 这类散装目录里的视频拉不到。
         */
        private const val MAX_DEPTH = 5

        /** 最多遍历多少个目录。控住耗时。 */
        private const val MAX_DIRS = 600

        /**
         * 每层至少处理多少个目录。
         *
         * 防止 `budget / 2` 在预算快用完时变成个位数 ——
         * 那样最后一层只能处理两三个目录，等于白跑。
         */
        private const val MIN_PER_LEVEL = 40

        /**
         * 并发度。
         *
         * 同步只打夸克接口（不像扫描还要打 TMDB），
         * 夸克对列表请求比 TMDB 宽容，可以开大一点。
         */
        private const val CONCURRENCY = 6
    }
}
