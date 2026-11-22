package app.quarkcinema

import android.content.Context

/**
 * 刮削方式。
 *
 * ## 两种的本质区别
 *
 * | | 原生 | AI |
 * |---|---|---|
 * | 怎么判 | 正则 + 分数阈值 | 模型读目录树后判断 |
 * | 成本 | 只打 TMDB | TMDB + 模型 token |
 * | 擅长 | 名字规范、带季集标记 | 混装目录、盗版站污染名 |
 * | 速度 | 快（几分钟） | 慢（取决于模型） |
 *
 * 不是「AI 一定更好」—— 名字本来就规范的资源，原生更快更省。
 * 所以让用户选，而不是替他想。
 *
 * ## 为什么单独一个文件
 *
 * 早先它定义在 `MediaLibraryPage.kt` 里。但 [ScrapeRunner]
 * （非 UI 层）也要用它 —— 把数据类型和 UI 绑在一起，
 * 会让非 UI 代码被迫依赖 Compose 文件。
 */
enum class ScrapeMode(
    val id: String,
    val title: String,
    val hint: String,
    val detail: String,
) {
    NATIVE(
        id = "native",
        title = "原生刮削",
        hint = "按文件名和目录名识别",
        detail = "用规则解析文件名、搜 TMDB、按分数阈值判定。" +
            "快、省额度，适合名字规范的资源。",
    ),
    AI(
        id = "ai",
        title = "AI 刮削",
        hint = "AI 读目录树后判断",
        detail = "先跑规则识别打底，再让 AI 比较目录内容找需要合并的。" +
            "擅长混装目录和带推广词的文件名，但会消耗模型 token。",
    );

    companion object {
        fun of(id: String?): ScrapeMode = entries.firstOrNull { it.id == id } ?: NATIVE

        private const val PREFS = "scrape_mode"
        private const val KEY = "mode"

        /** 读用户上次选的方式。 */
        fun load(context: Context): ScrapeMode {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return of(prefs.getString(KEY, null))
        }

        /** 记住选择，下次进来还是这种。 */
        fun save(context: Context, mode: ScrapeMode) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY, mode.id)
                .apply()
        }
    }
}
