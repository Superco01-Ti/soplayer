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
            val batch = level.take(budget)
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
                            android.util.Log.w("Scrape", "同步「$fid」失败：${e.message}")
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
        /** 最多往下几层。真实影视组织很少超过 4 层。 */
        private const val MAX_DEPTH = 4

        /** 最多遍历多少个目录。控住耗时。 */
        private const val MAX_DIRS = 600

        /**
         * 并发度。
         *
         * 同步只打夸克接口（不像扫描还要打 TMDB），
         * 夸克对列表请求比 TMDB 宽容，可以开大一点。
         */
        private const val CONCURRENCY = 6
    }
}
