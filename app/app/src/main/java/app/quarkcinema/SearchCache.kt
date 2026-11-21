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
 * ## TTL 为什么是 30 分钟
 *
 * 上游的分享链接会失效（被删、被改权限）。缓存太久的链接点进去
 * 大概率报"分享失效"。但**过期不等于不能用** —— 见 [loadAny]，
 * 过期结果照样先显示，只是标记成「可能已失效」。
 */
object SearchCache {

    /** 判定「新鲜」的时长；超过仍会返回，只是标记为 stale。 */
    private const val TTL_MS = 30 * 60 * 1000L

    /** 最多保留多少份。超出按最后访问时间淘汰。 */
    private const val MAX_ENTRIES = 20

    data class Snapshot(
        val keyword: String,
        val hits: List<SearchHit>,
        val at: Long,
    ) {
        val ageMs: Long get() = System.currentTimeMillis() - at
        val isFresh: Boolean get() = ageMs in 0..TTL_MS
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
     * **不检查 TTL** —— 调用方需要区分「有没有」和「新不新」：
     * 旧结果先显示（总比空白好），后台刷新拿到新的再替换。
     */
    fun load(context: Context, keyword: String): Snapshot? {
        return try {
            val f = fileFor(context, keyword)
            if (!f.exists()) return null
            // touch 一下：淘汰按 lastModified，读过就算"还在用"
            f.setLastModified(System.currentTimeMillis())
            parse(f.readText())
        } catch (e: Exception) {
            android.util.Log.w("SearchCache", "load 异常: ${e.message}", e)
            null
        }
    }

    /**
     * 读「任意一份」缓存（不看关键词）。
     *
     * 只在进程恢复时用：那时不知道上次搜的是什么词，但需要把
     * 界面还原成用户离开时的样子。
     */
    fun loadAny(context: Context): Snapshot? {
        return try {
            val files = cacheDir(context).listFiles()?.sortedByDescending {
                it.lastModified()
            } ?: return null
            files.firstOrNull()?.let { parse(it.readText()) }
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
     * 超过 [MAX_ENTRIES] 份就淘汰最旧的。
     *
     * 用 `lastModified` 而不是记录里的 `at`：`at` 是**写入**时间，
     * 而用户可能反复搜旧词 —— 那种情况下应该续命，不该被当成旧的。
     * 读的时候会 touch 一下文件时间（见 [load]）。
     */
    private fun evictIfNeeded(context: Context) {
        val dir = cacheDir(context)
        val files = dir.listFiles() ?: return
        if (files.size <= MAX_ENTRIES) return

        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_ENTRIES)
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
