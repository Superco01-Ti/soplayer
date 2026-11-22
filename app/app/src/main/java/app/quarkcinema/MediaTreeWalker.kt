package app.quarkcinema

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 把一个目录（含所有子目录）里的音视频文件收集出来。
 *
 * ## 为什么需要这个
 *
 * 真机上「伟大的长征」的结构是：
 *
 * ```
 * 伟大的长征/
 *   ├── 4K HDR 高码率 60帧/
 *   │     ├── 01.mkv
 *   │     └── ...
 *   └── 4K SDR/
 *         ├── 01.mkv
 *         └── ...
 * ```
 *
 * 直接看第一层只有 2 个**子目录**、0 个视频。刮削拿不到任何文件名，
 * 判成「无法识别」。
 *
 * 而如果用户一路点进 `4K SDR`，那时目录名变成「4K SDR」——
 * 拿它去搜 TMDB 只会得到噪音。**剧名信息留在了上层，文件留在了下层**。
 *
 * 所以必须在进入上层目录时就把深层文件收集起来，两者才配得上。
 *
 * ## 和 MediaScanner 的区别
 *
 * | | MediaScanner | 这个 |
 * |---|---|---|
 * | 目的 | 判断「有没有内容」 | 拿到「具体是哪些文件」 |
 * | 方式 | 短路，找到一个就停 | 走完，要尽量全 |
 * | 成本 | 低（提前退出） | 高（要遍历） |
 *
 * 不能合并：一个是判定，一个是收集，短路策略完全相反。
 *
 * ## 预算
 *
 * 用 [MAX_DIRS] 和 [MAX_DEPTH] 控住。刮削只需要知道「有哪些集」，
 * 不需要完整清单 —— 集数分配靠文件名，20 个就够判断了。
 */
object MediaTreeWalker {

    /** 最多遍历多少个目录。 */
    private const val MAX_DIRS = 30

    /** 最多往下几层。 */
    private const val MAX_DEPTH = 4

    /** 最多收集多少个文件 —— 只用于识别集数，不需要全量。 */
    private const val MAX_FILES = 60

    private const val MAX_CONCURRENCY = 4

    private val gate = Semaphore(MAX_CONCURRENCY)

    /**
     * 收集目录下的音视频文件（含子目录）。
     *
     * @param listDir 列目录。传 `api::listDrive` 的适配
     * @return 按「路径顺序」返回 —— 依赖网盘返回的顺序（通常已排好）
     */
    suspend fun collect(
        rootFid: String,
        listDir: suspend (String) -> List<DriveEntry>,
    ): List<ScrapeService.FileInput> {
        val out = ArrayList<ScrapeService.FileInput>()
        var level = listOf(rootFid)
        var depth = 0
        var budget = MAX_DIRS

        /*
         * fid → 目录名。
         *
         * `listDir(fid)` 只返回**子项**，不含目录自己的名字。
         * 而画质标签常写在目录上，所以要边下钻边记名字。
         */
        val nameOf = HashMap<String, String>()

        while (level.isNotEmpty() && depth <= MAX_DEPTH && budget > 0 && out.size < MAX_FILES) {
            val batch = level.take(budget)
            budget -= batch.size

            val nextLevel = ArrayList<String>()

            for (chunk in batch.chunked(MAX_CONCURRENCY)) {
                val listings = coroutineScope {
                    chunk.map { fid ->
                        async(Dispatchers.IO) {
                            try {
                                gate.withPermit { listDir(fid) }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // 单个目录读失败不该让整个收集失败
                                emptyList<DriveEntry>()
                            }
                        }
                    }.awaitAll()
                }

                for ((i, children) in listings.withIndex()) {
                    /*
                     * 这一层目录的名字。
                     *
                     * 画质标签常只写在目录上（`4K SDR/02.mkv`），
                     * 带下去给解析器用 —— 否则详情页的多版本弹窗
                     * 全是「未知画质」，用户分不清该选哪个。
                     */
                    val dirName = children.firstOrNull()?.let { _ ->
                        // 目录自身名字不在子项里，用上一层记录的名字
                        nameOf[chunk.getOrNull(i)] ?: ""
                    }.orEmpty()

                    for (e in children) {
                        if (e.isDir) {
                            nameOf[e.fid] = e.name
                            nextLevel.add(e.fid)
                        } else if ((e.isMedia || e.isArchive) && out.size < MAX_FILES) {
                            out.add(
                                ScrapeService.FileInput(
                                    fid = e.fid,
                                    name = e.name,
                                    dirHint = dirName,
                                )
                            )
                        }
                    }
                }
            }

            level = nextLevel
            depth++
        }

        return out
    }
}
