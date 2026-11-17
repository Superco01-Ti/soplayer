package app.quarkcinema

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 搜索结果的本地快照。
 *
 * ## 解决什么
 *
 * `remember` 里的状态在两种情况下会丢：
 *   · 系统返回键 finish 掉 Activity 后重进
 *   · 进程被系统回收后重建
 *
 * 丢了就得重新搜，而上游一次要 20–40 秒。用户体感就是"白搜了"。
 *
 * ## 为什么不用 SharedPreferences
 *
 * 348 条结果序列化后约 100KB，SharedPreferences 是整份 XML 读写的，
 * 这个量级会明显拖慢主线程。所以用独立文件。
 *
 * ## TTL 为什么是 30 分钟
 *
 * 上游的分享链接会失效（被删、被改权限）。缓存太久的链接点进去
 * 大概率报"分享失效"，不如干脆重新搜。30 分钟是"够用户返回再看"
 * 与"链接还活着"之间的平衡点。
 */
object SearchCache {

    private const val FILE_NAME = "search_cache.json"
    private const val TTL_MS = 30 * 60 * 1000L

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

            file(context).writeText(root.toString())
        } catch (e: Exception) {
            // 缓存写失败不该影响主流程，静默即可
        }
    }

    fun load(context: Context): Snapshot? {
        return try {
            val f = file(context)
            if (!f.exists()) return null

            val root = JSONObject(f.readText())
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

            Snapshot(keyword, hits, at)
        } catch (e: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        try {
            file(context).delete()
        } catch (e: Exception) {
            // 忽略
        }
    }

    private fun file(context: Context): File =
        File(context.filesDir, FILE_NAME)
}
