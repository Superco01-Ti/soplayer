package app.quarkcinema

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 搜索结果的本地缓存。
 *
 * ## 两层用途
 *
 * 1. **进程恢复**：`remember` 的状态在 Activity 被 finish 或进程被
 *    回收后丢失，重进时要能还原上次结果
 * 2. **stale-while-revalidate**：同一个词再搜，先秒出旧结果，
 *    后台继续拉新 —— 上游热门片要 22 秒，这 22 秒不该让用户白等
 *
 * ## 为什么按关键词分文件
 *
 * 早先只存一份（`search_cache.json`），换词就覆盖。但真实使用中
 * 用户会在几个片名之间来回切（搜 A → 看详情 → 返回 → 搜 B →
 * 又回 A），单份缓存命中率太低。
 *
 * 用「关键词哈希」当文件名，每个词一份。上限 [MAX_ENTRIES] 份，
 * 按最后访问时间淘汰 —— 不做的话搜几十个词会攒一堆小文件。
 *
 * ## 为什么不用 SharedPreferences
 *
 * 一份结果序列化后约 100KB，SharedPreferences 是整份 XML 读写的，
 * 这个量级会明显拖慢主线程。所以用独立文件。
 *
 * ## 保留 36 小时
 *
 * 上游的分享链接会失效（被删、被改权限）。缓存放太久，用户点进去
 * 大概率报「分享失效」—— 那比重新搜一次还烦。
 *
 * 36 小时是 Master 定的线：覆盖「今天搜的明天还想看」，又不至于
 * 久到全是死链。
 *
 * **过期就是作废**，不是「标记一下但照样用」：早先那版把 TTL 只当
 * 新鲜度标记，结果一个月前的失效链接也会先显示出来。现在 [load]
 * 发现超时直接删文件返回 null，界面回到「正在搜索」，干净。
 */
object SearchCache {

    /** 缓存最长存活 36 小时。超过即作废并删除。 */
    private const val TTL_MS = 36 * 60 * 60 * 1000L

    /** 最多保留多少份。超出按最后访问时间淘汰。 */
    private const val MAX_ENTRIES = 20

    data class Snapshot(
        val keyword: String,
        val hits: List<SearchHit>,
        val at: Long,
    ) {
        val ageMs: Long get() = System.currentTimeMillis() - at
        val isExpired: Boolean get() = ageMs > TTL_MS
    }

    fun save(context: Context, keyword: String, hits: List<SearchHit>) {
        if (keyword.isBlank() || hits.isEmpty()) return
        try {
            val array = JSONArray()
            for (hit in hits) {
                array.put(
                    JSONObject()
                        .put("title", hit.title)
                        .put("url", hit.shareUrl)
                        .put("shareId", hit.shareId)
                        .put("curated", hit.curated),
                )
            }
            val root = JSONObject()
                .put("keyword", keyword)
                .put("at", System.currentTimeMillis())
                .put("hits", array)

            val target = fileFor(context, keyword)
            target.writeText(root.toString())

            evictIfNeeded(context)
        } catch (e: Exception) {
            /*
             * 不静默 —— 早先这里是个空 catch，结果写失败时一点线索都没有，
             * 排查花了很久。写缓存失败不影响主流程，但必须留下痕迹。
             */
            android.util.Log.w("SearchCache", "save 失败（$keyword）: ${e.javaClass.simpleName} ${e.message}", e)
        }
    }

    /**
     * 读某个词的结果。
     *
     * 超过 36 小时直接删文件、返回 null —— 过期缓存留着只会把
     * 失效链接摆到用户面前。删掉之后界面正常走「正在搜索」。
     */
    fun load(context: Context, keyword: String): Snapshot? {
        return try {
            val f = fileFor(context, keyword)
            if (!f.exists()) return null

            val snapshot = parse(f.readText())
            if (snapshot == null || snapshot.isExpired) {
                f.delete()
                return null
            }

            // touch 一下：淘汰按 lastModified，读过就算"还在用"
            f.setLastModified(System.currentTimeMillis())
            snapshot
        } catch (e: Exception) {
            android.util.Log.w("SearchCache", "load 异常: ${e.message}", e)
            null
        }
    }

    /**
     * 读「任意一份」缓存（不看关键词）。
     *
     * 只在进程恢复时用：那时不知道上次搜的是什么词，但需要把
     * 界面还原成用户离开时的样子。同样遵守 36 小时限制。
     */
    fun loadAny(context: Context): Snapshot? {
        return try {
            val files = cacheDir(context).listFiles()?.sortedByDescending {
                it.lastModified()
            } ?: return null

            for (f in files) {
                val snapshot = parse(f.readText())
                if (snapshot == null || snapshot.isExpired) {
                    f.delete()
                    continue
                }
                return snapshot
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        try {
            cacheDir(context).listFiles()?.forEach { it.delete() }
        } catch (e: Exception) {
            // 忽略
        }
    }

    // ---------------------------------------------------------- 内部

    private fun parse(text: String): Snapshot? {
        val root = JSONObject(text)
        val keyword = root.optString("keyword")
        val at = root.optLong("at")
        if (keyword.isEmpty()) return null

        val array = root.optJSONArray("hits") ?: return null
        val hits = ArrayList<SearchHit>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val url = obj.optString("url")
            if (url.isEmpty()) continue
            hits.add(
                SearchHit(
                    title = obj.optString("title"),
                    shareUrl = url,
                    shareId = obj.optString("shareId"),
                    curated = obj.optBoolean("curated"),
                )
            )
        }
        if (hits.isEmpty()) return null

        return Snapshot(keyword, hits, at)
    }

    /**
     * 淘汰：先清过期的，再按数量砍。
     *
     * ## 为什么要主动清过期
     *
     * `load` 只在用户搜到**同一个词**时才会发现那份过期。用户不搜
     * 那个词，过期文件就永远躺在磁盘上占空间。写入时顺手扫一遍，
     * 成本可忽略（一次 listFiles），能把垃圾收干净。
     *
     * ## 为什么用 lastModified 而不是记录里的 at
     *
     * `at` 是**写入**时间，而用户可能反复搜旧词 —— 那种情况下应该
     * 续命，不该被当成旧的。读的时候会 touch 文件时间（见 [load]）。
     */
    private fun evictIfNeeded(context: Context) {
        val dir = cacheDir(context)
        val files = dir.listFiles() ?: return
        val now = System.currentTimeMillis()

        // ① 清过期（按文件 mtime 算，与 load 的口径一致）
        val alive = files.filter { f ->
            if (now - f.lastModified() > TTL_MS) {
                f.delete()
                false
            } else {
                true
            }
        }

        // ② 还是太多就砍最旧的
        if (alive.size <= MAX_ENTRIES) return
        alive.sortedBy { it.lastModified() }
            .take(alive.size - MAX_ENTRIES)
            .forEach { it.delete() }
    }

    /**
     * 缓存目录。
     *
     * ## 为什么要写 `absoluteFile`
     *
     * `File(context.filesDir, "search_cache")` 里的 `filesDir` 在某些
     * 设备上是相对路径的 File 对象。`mkdirs()` + `listFiles()` 在
     * 这种对象上会各自解析一次，出现「写进去了但读不到」的怪状。
     * 统一转成绝对路径，让两条路走同一个解析结果。
     *
     * `mkdirs()` 只在目录不存在时调一次 —— 每次都调会刷新目录 mtime，
     * 影响淘汰逻辑（虽然那里用的是文件 mtime，但少一次 IO 也好）。
     */
    private fun cacheDir(context: Context): File {
        val dir = File(context.filesDir, "search_cache").absoluteFile
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * 关键词 → 文件名。
     *
     * 用哈希而不是原文：关键词可能含 `/`、空格、emoji，
     * 直接当文件名在部分文件系统上会失败。sha256 前 16 位够区分。
     */
    private fun fileFor(context: Context, keyword: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(keyword.trim().lowercase().toByteArray())
        val name = digest.joinToString("") { "%02x".format(it) }.take(16)
        return File(cacheDir(context), "$name.json")
    }
}
