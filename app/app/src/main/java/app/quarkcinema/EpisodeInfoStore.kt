package app.quarkcinema

import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * 每季集信息缓存（集名 + 剧照路径）。
 *
 * ## 为什么单独存，不塞进绑定表
 *
 * 绑定表（scrape_bindings.json）是**刮削的产物**：一集一条，
 * 圣女那种 337 集的作品已经让文件到了 279 KB。如果把 TMDB 的
 * 集名/剧照也写进去，等于把网络数据混进本地刮削结果 ——
 * 体积翻倍不说，刮削重跑还会把它覆盖掉。
 *
 * 而集信息是**按季**的：60 集的剧也只有 1~2 季，即 1~2 条记录。
 * 单独一个文件、按 `tvId:season` 索引，既省地方又互不干扰。
 *
 * ## 为什么不缓存图片字节
 *
 * 剧照字节由 Coil 的磁盘缓存管（实测 image_cache 10 MB）。
 * 这里只存**相对路径** —— 尺寸档位可以在代码里升级（w500→w780），
 * 不必让老缓存里的完整 URL 过期失效。
 *
 * ## TTL
 *
 * 和 Meta 一样 180 天（TMDB 条款要求缓存不超过 6 个月）。
 */
class EpisodeInfoStore(private val dir: File) {

    data class Entry(
        val number: Int,
        val name: String,
        val stillPath: String?,
        val cachedAt: Long,
    )

    private val cache = HashMap<String, List<Entry>>()
    private var loaded = false

    /** key = `tvId:season`，如 `106449:1`。 */
    private fun keyOf(tvId: Int, season: Int) = "$tvId:$season"

    fun get(tvId: Int, season: Int): List<Entry>? {
        ensureLoaded()
        val list = cache[keyOf(tvId, season)] ?: return null
        // 过期的不删，当没命中 —— 让调用方去重拉，同时不破坏已有数据
        if (list.isNotEmpty() &&
            System.currentTimeMillis() - list.first().cachedAt > TTL_MS
        ) return null
        return list
    }

    fun put(tvId: Int, season: Int, infos: List<Triple<Int, String, String?>>) {
        ensureLoaded()
        if (infos.isEmpty()) return
        val now = System.currentTimeMillis()
        cache[keyOf(tvId, season)] = infos.map { (num, name, still) ->
            Entry(num, name, still, now)
        }
        persist()
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            val f = File(dir, FILE_NAME)
            if (!f.exists()) return
            val root = JSONObject(f.readText())
            for (k in root.keys()) {
                val arr = root.optJSONArray(k) ?: continue
                val list = ArrayList<Entry>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    list.add(
                        Entry(
                            number = o.optInt("number", 0),
                            name = o.optString("name"),
                            stillPath = o.optString("stillPath").takeIf { it.isNotBlank() },
                            cachedAt = o.optLong("cachedAt", 0L),
                        )
                    )
                }
                if (list.isNotEmpty()) cache[k] = list
            }
        } catch (e: Exception) {
            Log.w("EpisodeInfo", "读缓存失败：${e.message}")
        }
    }

    private fun persist() {
        try {
            if (!dir.exists()) dir.mkdirs()
            val root = JSONObject()
            for ((k, list) in cache) {
                val arr = org.json.JSONArray()
                for (e in list) {
                    arr.put(
                        JSONObject()
                            .put("number", e.number)
                            .put("name", e.name)
                            .put("stillPath", e.stillPath ?: "")
                            .put("cachedAt", e.cachedAt),
                    )
                }
                root.put(k, arr)
            }
            File(dir, FILE_NAME).writeText(root.toString())
        } catch (e: Exception) {
            Log.w("EpisodeInfo", "写缓存失败：${e.message}")
        }
    }

    companion object {
        private const val FILE_NAME = "episode_info.json"
        private const val TTL_MS = 180L * 24 * 60 * 60 * 1000
    }
}
