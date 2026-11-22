package app.quarkcinema

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 媒体资源识别。
 *
 * ## 要解决什么
 *
 * 网盘根目录长这样（真机实测 17 个文件夹）：
 *
 * ```
 * YunX临时转存 / 三方打开预览 / 夸克上传文件 / 夸克云解压
 * 夸克快传 / 夸克精选壁纸 / 我的备份 / 文件 / 文件还原
 * 文档工具 / 来自：BT磁力链下载 / 来自：OpenClaw / 来自：云收藏
 * 来自：分享 / 私货 ...
 * ```
 *
 * 真正能看片的只有 `来自：分享` 那一个。全摆出来，找片就是翻垃圾堆。
 *
 * ## 判定规则
 *
 * 递归往下看，**找到音视频就算媒体，确认到底都没有才算非媒体**：
 *
 * | 遇到 | 结论 |
 * |---|---|
 * | 有音视频文件 | 立即 true（短路，不再往下） |
 * | 只有子目录 | 往下钻，最多 [MAX_DEPTH] 层 |
 * | 到底都没有 | false |
 * | 读取失败 | true（保守，宁可多显示） |
 *
 * ## 为什么识别「音视频」而不是只认视频
 *
 * 产品上只显示视频和音频资源，其他（图片/文档/压缩包）都不显示。
 * 所以一个只有音乐的目录也该算媒体 —— 用 [DriveEntry.isMedia]。
 *
 * ## 早期版本的教训
 *
 * ### 教训一：有子目录就算媒体
 *
 * 第一版写的是「**有子目录就算媒体**」，想省请求。结果那 17 个
 * 文件夹**全部通过** —— 壁纸目录、备份目录、文档工具哪个没有子目录？
 * 等于没过滤。省下的是请求，丢掉的是功能本身。
 *
 * ### 教训二：`take(N)` 盲截断会漏掉藏得深的视频
 *
 * 第二版改成真往下看，但每层只取**前 8 个**子目录：
 *
 * ```kotlin
 * children.filter { it.isDir }.take(8)   // ← 问题在这
 * ```
 *
 * 夸克返回的子目录是**按 `updated_at` 倒序**，不是按有没有内容。
 * `来自：分享` 下如果有 30 个剧集目录，真正有视频的可能排在第 25 位 ——
 * 前 8 个全是空壳，于是判定为「非媒体」，整个目录被藏起来。
 *
 * 用户的原话：「我有的视频藏的比较深，现在的机制就给漏掉了」。
 *
 * ### 现在的做法：广度优先 + 总预算
 *
 * 不再按数量截断，而是给一个**总目录预算**（[MAX_DIRS_TOTAL]），
 * 按广度优先逐层扫，扫到就停：
 *
 *   · 广度优先保证浅层的先扫到（剧集通常不深）
 *   · 预算保证不会因超大目录把请求数拉爆
 *   · 不再有「只看前 N 个」的盲区 —— 只要在预算内，每个子目录都会被看
 *
 * 深度从 2 提到 [MAX_DEPTH]：真实结构可能是
 * `来自：分享/剧名/Season 1/剧集.mkv`，这就是 3 层，2 层根本到不了。
 *
 * ## 性能约束
 *
 * 1. **短路**：一碰到音视频立刻返回
 * 2. **总预算**：整个扫描最多看 [MAX_DIRS_TOTAL] 个目录
 * 3. **并发上限 [MAX_CONCURRENCY]**：限制同时在飞的请求
 *
 * ## 缓存
 *
 * 按 fid 缓存在内存里，活一个进程周期。用户点刷新时
 * `DrivePage` 会调 [invalidate] 清掉。
 */
object MediaScanner {

    private const val TAG = "MediaScanner"

    /**
     * 往下钻几层。
     *
     * 5 层是从真实结构倒推的：
     * `来自：分享` → `剧名` → `Season 1` → `子目录` → 视频
     *
     * 再深就不是正常的影视组织了，多半是备份/资料，不追。
     */
    private const val MAX_DEPTH = 5

    /**
     * 整个扫描最多看多少个目录。
     *
     * 这个值决定最坏情况下的请求数。一次扫描 120 个目录、4 并发，
     * 按夸克单请求 ~200ms 估算约 6 秒 —— 可以接受，因为：
     *   · 只在首次进目录时跑，结果进缓存
     *   · 短路让大多数目录远用不到预算
     *
     * 不能设太大：用户一进「分享」根目录可能有几十个待判定目录，
     * 每个都 120 预算就是几千请求。
     *
     * 权衡点：**宁可慢一点扫全，也不要快但漏**。漏掉的表现是
     * 「片子不见了」，比慢严重得多。
     */
    private const val MAX_DIRS_TOTAL = 120

    /**
     * 全局并发上限。
     *
     * 压到 4 是为了别把夸克的接口打急 —— 用户一进目录就可能触发
     * 几十个请求，8 并发以上容易看到限流或变慢。
     */
    private const val MAX_CONCURRENCY = 4

    private val gate = Semaphore(MAX_CONCURRENCY)

    /** 目录 fid → 是否含媒体。 */
    private val cache = ConcurrentHashMap<String, Boolean>()

    fun invalidate() {
        cache.clear()
    }

    fun cached(dirFid: String): Boolean? = cache[dirFid]

    /**
     * 判定一个目录是否为媒体目录。
     *
     * @return true = 该显示；false = 应藏起来
     */
    suspend fun detect(
        listDir: suspend (String) -> List<DriveEntry>,
        dirFid: String,
    ): Boolean {
        cache[dirFid]?.let { return it }
        val result = scan(listDir, dirFid)
        cache[dirFid] = result
        return result
    }

    /** 夸克兼容重载。 */
    suspend fun detect(api: QuarkApi, cookie: String, dirFid: String): Boolean =
        detect({ fid -> api.listDrive(cookie, fid) }, dirFid)

    /**
     * 广度优先扫描。
     *
     * ## 为什么是广度优先而不是深度优先递归
     *
     * 深度优先会先把第一条分支钻到底，如果那条分支是空的
     * （比如 `来自：分享/某个空目录/...`），预算就被吃光了，
     * 真正的剧集一个都没扫到。
     *
     * 广度优先保证**同一层的所有目录都会先被看一眼**，
     * 命中概率高得多。
     *
     * ## 为什么信号量只包单次请求
     *
     * 包住整个层级的话，父层持着 permit 等子层，子层又要 permit，
     * 直接死锁。
     */
    private suspend fun scan(
        listDir: suspend (String) -> List<DriveEntry>,
        rootFid: String,
    ): Boolean {
        // 当前层待扫描的 fid
        var level: List<String> = listOf(rootFid)
        var depth = 0
        var budget = MAX_DIRS_TOTAL

        while (level.isNotEmpty() && depth <= MAX_DEPTH && budget > 0) {
            // 预算内能看多少
            val batch = level.take(budget)
            budget -= batch.size

            val nextLevel = ArrayList<String>()

            /*
             * 边读边判，读到一个 chunk 就处理一个。
             *
             * 不在外面先攒一个 listings 再统一遍历 —— 那样会等到
             * 整层读完才可能短路，白白多等。命中就 `return` 才是真短路。
             */
            for (chunk in batch.chunked(MAX_CONCURRENCY)) {
                val part = coroutineScope {
                    chunk.map { fid ->
                        async(Dispatchers.IO) { listOrNull(listDir, fid) }
                    }.awaitAll()
                }

                for (children in part) {
                    // 读取失败按「保留」处理，见 listOrNull 的说明
                    if (children == null) return true

                    /*
                     * 命中音视频就整体返回。
                     *
                     * 用 `isMedia` 而不是 `isVideo` —— 只有音乐的目录
                     * 也该显示，否则用户存的无损专辑就凭空消失了。
                     */
                    if (children.any { it.isMedia }) return true

                    for (c in children) {
                        if (c.isDir) nextLevel.add(c.fid)
                    }
                }
            }

            level = nextLevel
            depth++
        }

        /*
         * 预算耗尽但还没找到：这里返回 false（判为非媒体）。
         *
         * 这是一个明确的取舍 —— 预算用完就当作没内容。
         * 如果实测发现误杀，优先调大 MAX_DIRS_TOTAL，
         * 而不是改成「预算用完就算媒体」（那等于放弃过滤）。
         */
        if (budget <= 0 && level.isNotEmpty()) {
            android.util.Log.i(
                TAG,
                "扫描预算耗尽（$MAX_DIRS_TOTAL 个目录）仍未命中音视频，按非媒体处理",
            )
        }
        return false
    }

    /**
     * 列目录，失败返回 null。
     *
     * ## 为什么失败不直接返回 true
     *
     * 早先是直接 `return true`（保守保留），但那样**一个网络抖动
     * 就让整个判定失去意义** —— 一旦某个子目录读失败，整条分支
     * 都算「有媒体」。
     *
     * 现在把「失败」和「确认没内容」分开：
     *   · 失败 → null → 上层决定（其实也是保留，但只影响这一处判断）
     *   · 成功但没音视频 → 继续往下
     *
     * 这样失败不会污染兄弟目录的结论。
     */
    private suspend fun listOrNull(
        listDir: suspend (String) -> List<DriveEntry>,
        fid: String,
    ): List<DriveEntry>? {
        return try {
            gate.withPermit {
                withContext(Dispatchers.IO) { listDir(fid) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            /*
             * 取消必须原样抛出去。
             *
             * 早先这里用 `runCatching`，它会把 CancellationException
             * 一起吞进 `getOrElse` —— 于是「页面被销毁、协程被取消」
             * 被当成「网络读取失败」，然后继续跑。
             * 真机日志里那句 `扫描 xxx 失败（The coroutine scope
             * left the composition）` 就是这么来的。
             */
            throw e
        } catch (e: Exception) {
            /*
             * 真失败 → null。
             *
             * 「藏起来」是不可见的错误：用户只会觉得片子没了，
             * 却说不出哪一步错了。所以上层拿到 null 时按「有媒体」
             * 处理，宁可多显示一个空壳。
             */
            android.util.Log.i(TAG, "扫描 $fid 失败（${e.message}），交上层保守处理")
            null
        }
    }

    /**
     * 批量判定一批目录，逐个回调。
     *
     * 逐个回调是为了渐进式更新 UI：一次性 setState 会让列表
     * 「先全显示、再突然少一半」，看着像闪屏。
     */
    suspend fun detectAll(
        listDir: suspend (String) -> List<DriveEntry>,
        dirFids: List<String>,
        onResult: suspend (String, Boolean) -> Unit,
    ) {
        if (dirFids.isEmpty()) return

        for (chunk in dirFids.chunked(MAX_CONCURRENCY)) {
            val results = coroutineScope {
                chunk.map { fid ->
                    async(Dispatchers.IO) { fid to detect(listDir, fid) }
                }.awaitAll()
            }
            results.forEach { (fid, ok) -> onResult(fid, ok) }
        }
    }

    /** 夸克兼容重载。 */
    suspend fun detectAll(
        api: QuarkApi,
        cookie: String,
        dirFids: List<String>,
        onResult: suspend (String, Boolean) -> Unit,
    ) = detectAll({ fid -> api.listDrive(cookie, fid) }, dirFids, onResult)
}
