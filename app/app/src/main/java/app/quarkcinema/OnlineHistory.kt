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
        val old = all.firstOrNull { it.optString("workId") == workId }
        /*
         * 空值不覆盖已有字段（关键）——
         * 切集/续播时可能只带部分元数据（如没带海报），
         * 直接 put 空串会把之前存好的海报/简介抹掉，历史卡片就空了。
         */
        fun keep(oldKey: String, fresh: String): String =
            fresh.ifBlank { old?.optString(oldKey).orEmpty() }
        fun keepInt(oldKey: String, fresh: Int): Int =
            if (fresh > 0) fresh else (old?.optInt(oldKey) ?: 0)
        fun keepArray(oldKey: String, fresh: JSONArray): JSONArray =
            if (fresh.length() > 0) fresh else (old?.optJSONArray(oldKey) ?: JSONArray())

        val updated = LinkedHashMap<String, JSONObject>().apply {
            all.forEach { put(it.optString("workId"), it) }
            put(workId, JSONObject().apply {
                put("workId", workId)
                put("title", title.ifBlank { old?.optString("title").orEmpty() }.ifBlank { workId })
                put("kind", kind.ifBlank { old?.optString("kind").orEmpty() }.ifBlank { "series" })
                put("year", keepInt("year", year))
                put("area", keep("area", area))
                put("posterUrl", keep("posterUrl", posterUrl))
                put("score", keepInt("score", score))
                put("language", keep("language", language))
                put("synopsis", keep("synopsis", synopsis))
                put("backdropUrl", keep("backdropUrl", backdropUrl))
                put("heatScore", keepInt("heatScore", heatScore))
                put("epTotal", keepInt("epTotal", epTotal))
                put("classes", keepArray("classes", JSONArray().also { a -> classes.forEach { a.put(it) } }))
                put("credits", keepArray("credits", JSONArray().also { a ->
                    credits.forEach { c ->
                        a.put(JSONObject().apply {
                            put("name", c.name)
                            put("role", c.role)
                            put("sortOrder", c.sortOrder)
                        })
                    }
                }))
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
