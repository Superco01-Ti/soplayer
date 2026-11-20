package app.quarkcinema

import android.content.Context
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

/**
 * 播放缓存：边播边缓存，看过的片段重看秒开。
 *
 * ## 为什么值得做
 *
 * 网盘播放的痛点是「每次都要重新拉」。看完一集退出，过几天想回看
 * 某个片段，又要从 0 开始等缓冲 —— 哪怕那个片段上次已经播过。
 *
 * 缓存之后：看过的部分命中本地，秒开；没看过的才走网络。
 *
 * ## 为什么用 Media3 自带的 SimpleCache 而不是自己写
 *
 * 这里有个血泪教训来自手机端追剧插件（`play-cache.js`）：
 *
 * > 最早按 1MB **固定块**缓存 + 位图标记，实测有结构性缺陷：
 * > 播放器的 Range 请求是任意区间（如 bytes=1000000-4999999），
 * > 跨 5 个块时首尾两块各只有部分覆盖，**永远凑不满整块**。
 * > 实测：一个 6GB 文件写满 3.69GB 磁盘，位图只记 6.3%
 * > —— 3.31GB 白写。
 *
 * 那个插件后来自己改成了 Span 模型（一段缓存 = 一个独立文件，
 * 名字带 position/length）。**而 Media3 的 SimpleCache 本来就是
 * Span 语义** —— 所以这里直接用官方的，不重写一遍。
 *
 * ## 容量策略
 *
 * 按可用空间算，而不是写死一个数：
 *   · 取可用空间的 5%
 *   · 夹在 [1GB, 8GB]
 *   · 淘汰按 LRU，整文件淘汰
 *
 * 为什么不是手机插件的 60GB：那是 PC/大内存机的预算。
 * 手机 1TB 还要装别的东西，写死 60GB 等于吃满用户空间 ——
 * 用户提的第一个要求就是「要能清空，否则占用系统空间」。
 */
@UnstableApi
object PlayCache {

    private const val TAG = "PlayCache"

    /** 缓存目录名。放在 cacheDir 下，系统空间告急时可被清理。 */
    private const val DIR_NAME = "play-cache"

    /**
     * 容量：可用空间的这个比例。
     *
     * ## 为什么是 10%
     *
     * 手机 data 分区动不动几百 GB，10% 是几十 GB 量级 ——
     * 刚好装得下一部蓝光原盘，又不至于让用户哪天想拍照时发现空间没了。
     *
     * 取 5% 太小：一部 4K 原盘 40~60GB，5% 在很多机器上只够 3~5GB，
     * 边播边缓存等于白做（永远存不下一整部）。
     */
    private const val CAPACITY_RATIO = 0.10

    /**
     * 容量下限。
     *
     * 保证小容量机器也能缓存下一部普通 1080p 电影（2~4GB）。
     * 低于这个值缓存基本没有意义 —— 用户看到的永远是「没缓存完」。
     */
    private const val MIN_CAPACITY = 2L * 1024 * 1024 * 1024    // 2GB

    /**
     * 容量上限：30GB。
     *
     * ## 为什么定 30 而不是无限
     *
     * 蓝光原盘常见 20~60GB。30GB 能装下绝大多数 1080p 原盘和一多半
     * 4K 原盘 —— 超过这个量级再往上加，命中率提升很有限（用户看过的
     * 片段本来就不会重看那么多次），但占用的空间是实打实的。
     *
     * 而且 LRU 会整文件淘汰：一个 40GB 的片子存不完整，
     * 下次还得从头拉，不如把预算留给更多完整的中小文件。
     *
     * 用户要清空时可以一次释放这么多，所以这个上限也意味着
     * 「最多可能占 30GB」，必须在界面上如实告知。
     */
    private const val MAX_CAPACITY = 30L * 1024 * 1024 * 1024   // 30GB

    /**
     * 留白：可用空间至少保留这么多，不参与缓存预算。
     *
     * 不设留白的话，一次缓存就把空间吃到 0，系统会开始清理其他
     * 应用的缓存、甚至杀掉后台进程。
     */
    private const val RESERVED_SPACE = 2L * 1024 * 1024 * 1024   // 2GB

    @Volatile
    private var cache: SimpleCache? = null

    @Volatile
    private var cacheDir: File? = null

    /**
     * 拿缓存实例，首次调用时创建。
     *
     * ## 为什么必须单例
     *
     * SimpleCache 会对目录加锁（目录下有个锁文件）。同一目录开两个
     * 实例，第二个直接抛异常。
     *
     * 播放器每次进播放页都新建，所以缓存必须活在播放器之外 ——
     * 这也是它做成 object 的原因。
     */
    @Synchronized
    fun get(context: Context): SimpleCache {
        cache?.let { return it }

        val dir = File(context.cacheDir, DIR_NAME).apply { mkdirs() }
        cacheDir = dir

        val capacity = computeCapacity(dir)
        Log.i(
            TAG,
            "缓存初始化 ${dir.name} 上限=${capacity / 1024 / 1024}MB",
        )

        return SimpleCache(dir, LeastRecentlyUsedCacheEvictor(capacity))
            .also { cache = it }
    }

    /**
     * 算缓存上限。
     *
     * 用 cacheDir 所在分区（data 分区）的可用空间，而不是整个设备
     * 的 —— 两个数字可能差很多。
     *
     * 公式：`(可用 - 留白) × 10%`，夹在 [2GB, 30GB]。
     *
     * 减去留白再算比例，这样「可用空间越少，缓存越小」是平滑的，
     * 不会在临界点上突然从 30GB 掉到 2GB。
     */
    private fun computeCapacity(dir: File): Long {
        val usable = try {
            dir.usableSpace
        } catch (e: Exception) {
            0L
        }

        /*
         * 记下原始数字。
         *
         * 这个值决定「能不能缓存」，出问题时日志是唯一线索 ——
         * 之前没有它，只能从「文件 XGB 超过缓存预算」反推，
         * 完全看不出到底是空间不够还是读错了。
         */
        android.util.Log.i(
            TAG,
            "容量计算：dir=${dir.absolutePath} 存在=${dir.exists()} " +
                "可用=${usable / 1024 / 1024}MB",
        )

        if (usable <= 0L) {
            android.util.Log.w(TAG, "可用空间读不到，退回下限 ${MIN_CAPACITY / 1024 / 1024}MB")
            return MIN_CAPACITY
        }

        val disposable = (usable - RESERVED_SPACE).coerceAtLeast(0L)
        val byRatio = (disposable * CAPACITY_RATIO).toLong()
        val result = byRatio.coerceIn(MIN_CAPACITY, MAX_CAPACITY)

        android.util.Log.i(
            TAG,
            "容量计算：可用=${usable / 1024 / 1024}MB " +
                "可支配=${disposable / 1024 / 1024}MB " +
                "按比例=${byRatio / 1024 / 1024}MB → 最终=${result / 1024 / 1024}MB",
        )
        return result
    }

    /**
     * 当前已用字节数。
     *
     * 缓存没初始化（还没播过）时直接量目录 —— 那里可能有上次遗留的文件。
     */
    fun usedBytes(): Long = try {
        cache?.cacheSpace ?: directoryBytes()
    } catch (e: Exception) {
        directoryBytes()
    }

    /**
     * 量已用空间，**不初始化缓存**。
     *
     * ## 为什么单独一个方法
     *
     * 首页要显示「缓存占了多少」，但那时代码还没进过播放器 ——
     * SimpleCache 从未创建，`cacheDir` 也是 null。
     *
     * 如果为了量个大小去调 `get(context)`，会顺带创建 SimpleCache
     * 并锁住目录。虽然不算错，但「只是看一眼」就占住资源不合理，
     * 尤其用户可能根本不打算播放。
     *
     * 所以这里直接按约定路径算目录大小。
     */
    fun usedBytes(context: Context): Long {
        cache?.let { return it.cacheSpace }

        val dir = File(context.cacheDir, DIR_NAME)
        if (!dir.exists()) return 0L
        return try {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } catch (e: Exception) {
            0L
        }
    }

    /** 缓存上限，不初始化缓存。 */
    fun capacityBytes(context: Context): Long {
        val dir = File(context.cacheDir, DIR_NAME)
        /*
         * 目录不存在时 `usableSpace` 可能返回 0。
         *
         * 真机踩过：`cache/play-cache` 从没建过（用户第一次播放、
         * 或刚清过缓存），`File.usableSpace` 读成 0，于是容量退回
         * 下限 2GB，`shouldCache` 算出 1.6GB —— 任何 4GB 的电影
         * 都会被判定「超过缓存预算」而不缓存，速度直接掉到单连接。
         *
         * 建一下目录（不写任何东西）就能拿到真实可用空间。
         */
        if (!dir.exists()) {
            runCatching { dir.mkdirs() }
        }
        return computeCapacity(dir)
    }

    /**
     * 这个文件值不值得缓存。
     *
     * ## 为什么必须判断
     *
     * Media3 的 `LeastRecentlyUsedCacheEvictor` 是**整段淘汰**：
     * 每次写入后检查 `currentSize > maxBytes`，超了就从最旧的 span 开始删。
     *
     * 如果**单个文件本身就超过上限**，会出现恶性循环：
     *   写入 2MB 块 → 总量超限 → 淘汰器把这块删掉 → 再写 → 再删
     *
     * 结果是一边播一边疯狂无效读写，耗电、伤闪存、缓存命中率还是 0。
     *
     * 所以超限的文件直接不缓存，老老实实走网络。
     *
     * ## 8 折余量
     *
     * 不要求 `fileBytes <= capacity` 这么严 —— 留 20% 给别的文件。
     * 否则一个 29GB 的文件会把 30GB 预算吃干，其他片子一点缓存
     * 都留不下（每次都要淘汰整个 29GB 才能给新文件腾位置）。
     *
     * @param fileBytes 文件总大小。未知（0）时不缓存 —— 无法判断是否安全。
     */
    fun shouldCache(context: Context, fileBytes: Long): Boolean {
        if (fileBytes <= 0L) return false
        val capacity = capacityBytes(context)
        return fileBytes <= (capacity * 0.8).toLong()
    }

    /**
     * 清空**播放缓存**。
     *
     * ## 边界：只删 play-cache 这一个子目录
     *
     * 这是本方法最重要的约束，写死在代码里：
     *
     *   ✅ 删：cacheDir/play-cache/     ← 视频分片缓存
     *   ❌ 不删：cacheDir/subtitles/    ← 字幕转码结果（重新生成要再下载一次）
     *   ❌ 不删：cacheDir 下的任何其他文件
     *   ❌ 不删：cacheDir 本身
     *
     * 清播放缓存是为了省空间，但**不该顺带把用户的字幕缓存、
     * 登录态、搜索缓存一起清掉** —— 那些重新生成的代价比几 GB
     * 空间更让用户难受（字幕要重新匹配+下载+转码，登录要重新扫码）。
     *
     * 下面 `assertSafeTarget()` 会校验目标路径确实是 play-cache，
     * 校验不过就拒绝执行并抛异常 —— 宁可清不掉，也不能误删。
     *
     * ## 为什么必须先 release
     *
     * SimpleCache 在目录上持有锁并保持文件句柄。不 release 直接删目录：
     *   ① 正在播的数据写不进去，抛 IOException
     *   ② 部分文件删不掉（被句柄占用），留下垃圾
     *
     * release 之后再删，下次 get() 会重新建。
     *
     * @return 释放的字节数（估算），供 UI 显示「已清理 xxx」
     */
    @Synchronized
    fun clear(context: Context): Long {
        /*
         * 目标目录从 context 算，而不是依赖 cacheDir 字段 ——
         * 用户可能在还没播放过的时候就点「清空」，那时 cacheDir 是 null，
         * 但我们仍然应该清掉上次运行遗留的文件。
         */
        val dir = File(context.cacheDir, DIR_NAME)

        // 硬校验：路径不对就什么都不做
        assertSafeTarget(dir)

        val before = usedBytes(context)

        try {
            cache?.release()
        } catch (e: Exception) {
            Log.w(TAG, "release 失败（继续删目录）：${e.message}")
        }
        cache = null
        cacheDir = dir

        if (dir.exists()) {
            val deleted = dir.deleteRecursively()
            Log.i(TAG, "删除 ${dir.name} 结果=$deleted")
            dir.mkdirs()
        }

        Log.i(TAG, "播放缓存已清空，释放约 ${before / 1024 / 1024}MB")
        return before
    }

    /**
     * 校验清空目标确实是播放缓存目录。
     *
     * ## 为什么需要这个
     *
     * 「清缓存」是很危险的操作：一句 `context.cacheDir.deleteRecursively()`
     * 就能把字幕、登录态、搜索缓存全带走。这种错误一旦写进去，
     * 在测试时往往看不出来（缓存清空后功能照常，只是慢了一点），
     * 用户用一阵子才发现「怎么字幕每次都要重新加载」。
     *
     * 所以把判据写成代码里的断言，而不是依赖注释提醒。
     *
     * ## 目录结构（实测，别猜）
     *
     * ```
     * /data/data/app.quarkcinema/
     * ├── shared_prefs/          ← 登录态在这里，**永远不碰**
     * │   ├── quark_session.xml
     * │   ├── playback_progress.xml
     * │   └── subtitle_delay.xml
     * ├── cache/
     * │   ├── Crash Reports/    ← 不碰
     * │   ├── WebView/          ← 不碰（登录页的 WebView 数据）
     * │   └── play-cache/       ← ✅ 只删这一个
     * └── files/
     * ```
     *
     * 关键认知：登录态在 `shared_prefs`，**根本不在 cache 下**。
     * 所以哪怕真的误删了整个 cacheDir，登录也不会丢 —— 但字幕缓存、
     * WebView 数据会丢，那些同样不该清。
     */
    private fun assertSafeTarget(dir: File) {
        // ① 目录名必须是 play-cache
        if (dir.name != DIR_NAME) {
            throw IllegalStateException(
                "拒绝清空：目标目录名是 '${dir.name}'，不是 '$DIR_NAME'"
            )
        }

        // ② 必须是 cacheDir 的直接子目录，不能是任意路径
        val parent = dir.parentFile
        if (parent == null || !parent.name.equals("cache", ignoreCase = true)) {
            throw IllegalStateException(
                "拒绝清空：父目录是 '${parent?.name}'，不像应用缓存目录"
            )
        }

        // ③ 不能是符号链接（防止被诱导指向别处）
        if (java.nio.file.Files.isSymbolicLink(dir.toPath())) {
            throw IllegalStateException("拒绝清空：目标是符号链接")
        }
    }

    /**
     * 直接量目录大小。
     *
     * 缓存没初始化时用它 —— 此时 SimpleCache 不存在，
     * 但目录里可能有上次遗留的文件。
     */
    private fun directoryBytes(): Long {
        val dir = cacheDir ?: return 0L
        if (!dir.exists()) return 0L
        return try {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } catch (e: Exception) {
            0L
        }
    }

    /** 把字节数格式化成好读的形式。 */
    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> "%.0f MB".format(bytes / 1024.0 / 1024)
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
