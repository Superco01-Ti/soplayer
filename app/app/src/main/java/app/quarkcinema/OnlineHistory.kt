package app.quarkcinema

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 在线源（荐片）的**个人观看记录**。
 *
 * ## 合规边界
 *
 * 这里只存用户**自己播放过**的作品元数据，用于「在线播放历史」页。
 * 不接、不缓存、不展示任何推荐/热门/发现内容 —— 那不是历史，是分发。
 *
 * ## 和 PlaybackProgress 的分工
 *
 * · [PlaybackProgress] 存每集进度，key = `jp:{workId}:{epIndex}`
 * · 本类存作品级元数据（标题/海报/类型/最后观看），按 workId 去重
 *
 * 播放时由 WebData.playOnline 写一条，历史页读回来拼列表。
 * 进度不在这里重复存 —— 那会导致两份数据打架。
 */
object OnlineHistory {

    private const val PREFS = "online_history"
    private const val KEY_WORKS = "works"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 播放一部作品时记一条（按 workId 覆盖，保留最新元数据）。 */
    fun record(
        context: Context,
        workId: String,
        title: String,
        kind: String,
        year: Int,
        area: String,
        posterUrl: String,
        score: Int,
        language: String = "",
        synopsis: String = "",
        backdropUrl: String = "",
        heatScore: Int = 0,
        classes: List<String> = emptyList(),
        credits: List<OnlineCredit> = emptyList(),
        epTotal: Int = 0,
    ) {
        if (workId.isBlank()) return
        val all = load(context)
        val oldTotal = all.firstOrNull { it.optString("workId") == workId }?.optInt("epTotal") ?: 0
        val updated = LinkedHashMap<String, JSONObject>().apply {
            all.forEach { put(it.optString("workId"), it) }
            put(workId, JSONObject().apply {
                /* 总集数只在本次有值时更新，避免旧调用方传 0 抹掉已有数据 */
                put("epTotal", if (epTotal > 0) epTotal else oldTotal)
                put("workId", workId)
                put("title", title.ifBlank { workId })
                put("kind", kind.ifBlank { "series" })
                put("year", year)
                put("area", area)
                put("posterUrl", posterUrl)
                put("score", score)
                put("language", language)
                put("synopsis", synopsis)
                put("backdropUrl", backdropUrl)
                put("heatScore", heatScore)
                put("classes", JSONArray().also { a -> classes.forEach { a.put(it) } })
                put("credits", JSONArray().also { a ->
                    credits.forEach { c ->
                        a.put(JSONObject().apply {
                            put("name", c.name)
                            put("role", c.role)
                            put("sortOrder", c.sortOrder)
                        })
                    }
                })
                put("lastPlayed", System.currentTimeMillis())
            })
        }
        prefs(context).edit()
            .putString(KEY_WORKS, JSONArray().also { arr ->
                updated.values.forEach { arr.put(it) }
            }.toString())
            .apply()
    }

    /** 全部记录，按最后观看时间倒序。 */
    fun load(context: Context): List<JSONObject> = runCatching {
        val raw = prefs(context).getString(KEY_WORKS, "") ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val arr = JSONArray(raw)
        (0 until arr.length()).map { arr.getJSONObject(it) }
            .sortedByDescending { it.optLong("lastPlayed") }
    }.getOrDefault(emptyList())

    /** 指定作品的记录（详情页用）。 */
    fun find(context: Context, workId: String): JSONObject? =
        load(context).firstOrNull { it.optString("workId") == workId }
}
