package app.quarkcinema

import android.content.Context

/**
 * 只记「当前在哪一页」。
 *
 * ## 为什么单独存
 *
 * 搜索结果本身由 [SearchCache] 存（数据量大，走单独文件）。
 * 页面位置只是一个 shareUrl 字符串，用 SharedPreferences 足够。
 *
 * ## 为什么不恢复播放页
 *
 * `PlaySession` 里带着 CDN 校验用的 cookie，而且 m3u8 地址有时效。
 * 持久化它等于把凭据落盘、还会恢复出一个必然失效的播放器。
 * 所以播放页被回收后回到上层的文件列表，重新点一次才播 —— 这是对的。
 */
object NavSnapshot {

    private const val PREFS = "nav_state"
    private const val KEY_ROUTE = "route"

    fun save(context: Context, shareUrl: String) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ROUTE, shareUrl)
                .apply()
        } catch (e: Exception) {
            // 忽略：记不住页面不该影响主流程
        }
    }

    /** 返回上次停留的 shareUrl；在搜索页则返回 null。 */
    fun load(context: Context): String? {
        return try {
            cursor(context).takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    private fun cursor(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ROUTE, "")
            .orEmpty()
}
