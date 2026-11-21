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
 * 递归往下看，**找到视频就算媒体，确认到底都没有才算非媒体**：
 *
 * | 遇到 | 结论 |
 * |---|---|
 * | 有视频文件 | 立即 true（短路，不再往下） |
 * | 只有子目录 | 往下钻，最多 [MAX_DEPTH] 层 |
 * | 到底都没有视频 | false |
 * | 读取失败 | true（保守，宁可多显示） |
 *
 * ## 早期版本的教训
 *
 * 第一版写的是「**有子目录就算媒体**」，想省请求。结果那 17 个
 * 文件夹**全部通过** —— 壁纸目录、备份目录、文档工具哪个没有子目录？
 * 等于没过滤。省下的是请求，丢掉的是功能本身。
 *
 * 现在会真往下看，代价是请求变多，用三层约束控住：
 *
 * 1. **短路**：一碰到视频立刻返回，剧集目录通常第 2 层就有视频
 * 2. **每层最多看 [MAX_DIRS_PER_LEVEL] 个子目录**：防止「分享」这种
 *    超大目录把请求数拉爆
 * 3. **全局信号量 [MAX_CONCURRENCY]**：限制同时在飞的请求数，
 *    不因为递归而指数膨胀
 *
 * ## 缓存
 *
 * 按 fid 缓存在内存里，活一个进程周期。用户点刷新时
 * `DrivePage` 会调 [invalidate] 清掉。
 */
object MediaScanner {

    private const val TAG = "MediaScanner"

    /** 往下钻几层。2 层足够区分「剧名/季/集」和「壁纸/分类」。 */
    private const val MAX_DEPTH = 2

    /** 每层最多检查多少个子目录。 */
    private const val MAX_DIRS_PER_LEVEL = 8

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
        api: QuarkApi,
        cookie: String,
        dirFid: String,
    ): Boolean {
        cache[dirFid]?.let { return it }
        val result = scan(api, cookie, dirFid, 0)
        cache[dirFid] = result
        return result
    }

    /**
     * 递归扫描。
     *
     * 注意信号量只包住**单次请求**，不包整个递归：
     * 包递归的话父子会互相持有 permit，直接死锁。
     */
    private suspend fun scan(
        api: QuarkApi,
        cookie: String,
        fid: String,
        depth: Int,
    ): Boolean {
        val children = gate.withPermit {
            try {
                withContext(Dispatchers.IO) { api.listDrive(cookie, fid) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                /*
                 * 取消必须原样抛出去。
                 *
                 * 早先这里用 `runCatching`，它会把 CancellationException
                 * 一起吞进 `getOrElse` —— 于是「页面被销毁、协程被取消」
                 * 被当成「网络读取失败」，然后返回 true 继续跑。
                 * 真机日志里那句 `扫描 xxx 失败（The coroutine scope
                 * left the composition）` 就是这么来的。
                 */
                throw e
            } catch (e: Exception) {
                /*
                 * 真失败 → 保守判为媒体。
                 *
                 * 「藏起来」是不可见的错误：用户只会觉得片子没了，
                 * 却说不出哪一步错了。宁可多显示一个空壳。
                 */
                android.util.Log.i(TAG, "扫描 $fid 失败（${e.message}），保守保留")
                return true
            }
        }

        // 第一层就找到视频 → 不用再往下
        if (children.any { it.isVideo }) return true

        if (depth >= MAX_DEPTH) return false

        val subDirs = children.filter { it.isDir }.take(MAX_DIRS_PER_LEVEL)
        if (subDirs.isEmpty()) return false

        /*
         * 并发查子目录，任一命中就整体返回 true。
         *
         * 用 chunked 而不是「全量 map + awaitAll」：后者会同时发起
         * 最多 8 个请求，虽然信号量兜住了实际并发，但协程数量和
         * 排队长度都白涨。
         */
        for (chunk in subDirs.chunked(MAX_CONCURRENCY)) {
            val hits = coroutineScope {
                chunk.map { d ->
                    async(Dispatchers.IO) { scan(api, cookie, d.fid, depth + 1) }
                }.awaitAll()
            }
            if (hits.any { it }) return true
        }
        return false
    }

    /**
     * 批量判定一批目录，逐个回调。
     *
     * 逐个回调是为了渐进式更新 UI：一次性 setState 会让列表
     * 「先全显示、再突然少一半」，看着像闪屏。
     */
    suspend fun detectAll(
        api: QuarkApi,
        cookie: String,
        dirFids: List<String>,
        onResult: suspend (String, Boolean) -> Unit,
    ) {
        if (dirFids.isEmpty()) return

        for (chunk in dirFids.chunked(MAX_CONCURRENCY)) {
            val results = coroutineScope {
                chunk.map { fid ->
                    async(Dispatchers.IO) { fid to detect(api, cookie, fid) }
                }.awaitAll()
            }
            results.forEach { (fid, ok) -> onResult(fid, ok) }
        }
    }
}
