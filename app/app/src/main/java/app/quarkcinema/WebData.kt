package app.quarkcinema

import org.json.JSONArray
import org.json.JSONObject

/**
 * Web 页面的数据供给。
 *
 * ## 为什么要单独一层
 *
 * 桥接方法（[WebBridge]）在 JS 线程被调用，返回的必须是基本类型；
 * 而页面要的是结构化数据（作品列表、目录条目）。把「查数据 + 拼 JSON」
 * 收在这里，[WebBridge] 只负责一次转发 —— 加新数据源时改这一个文件，
 * 不用再碰 WebView 那一坨。
 *
 * ## 协议
 *
 * 每个方法返回**一个 JSON 字符串**，页面侧 `JSON.parse` 后直接用。
 * 字段名用 camelCase，和设计稿里写的变量名对齐（`posterPath`、`voteAverage`…），
 * 这样页面里 `w.post` 就行，不用做名字转换。
 *
 * ## 失败怎么表达
 *
 * 不抛异常（异常跨 JS 桥会变成一句 "Error" 字符串，页面没法处理）。
 * 统一返回 `{"ok":false,"error":"…"}` —— 页面照常渲染空态。
 *
 * ## 为什么不像设计稿那样一次给全量
 *
 * 设计稿的卡片写死了 25 部。真实刮削结果可能上千条，
 * 一次性 JSON 化再跨桥传会卡主线程（桥接是同步的）。
 * 所以列表接口都带 `limit`，页面按需分页 —— 见 [catalog]。
 */
class WebData(
    private val viewModel: AppViewModel,
) {

    /**
     * 媒体库聚合结果。
     *
     * 构建方式照 `MediaLibraryPage` 的真实用法：
     * 绑定表来自 `ScrapeStore`，元信息由 `MediaLibrary` 自己补。
     * 这些是内存操作，几十~几百条不卡。
     *
     * @param limit 每类最多返回多少条（0 = 不限）。默认 200，
     *   超出部分的页面后续用 `?offset=` 拉，避免一次性把上千条塞进 JS。
     */
    fun catalog(limit: Int = 200): String = runCatching {
        val scrape = viewModel.scrape
        val cat = scrape.library.buildCatalog(
            bindings = scrape.store.allSeries(),
            files = scrape.store.allFiles(),
        )
        JSONObject().apply {
            put("ok", true)
            put("movies", cat.movies.take(limit).toJsonArray())
            put("tvShows", cat.tvShows.take(limit).toJsonArray())
            put("variety", cat.variety.take(limit).toJsonArray())
            put("others", cat.others.take(limit).toJsonArray())
            put("total", cat.total)
            put("movieTotal", cat.movies.size)
            put("tvTotal", cat.tvShows.size)
            put("varietyTotal", cat.variety.size)
            put("otherTotal", cat.others.size)
        }.toString()
    }.getOrElse { err(it) }

    /** 单个作品详情（带季/集）。`tmdbId` 是作品唯一标识。 */
    fun work(tmdbId: Int): String = runCatching {
        val scrape = viewModel.scrape
        val cat = scrape.library.buildCatalog(
            bindings = scrape.store.allSeries(),
            files = scrape.store.allFiles(),
        )
        val all = cat.movies + cat.tvShows + cat.variety + cat.others
        val w = all.firstOrNull { it.tmdbId == tmdbId }
        if (w == null) {
            JSONObject().apply {
                put("ok", false)
                put("error", "没找到这部作品")
            }.toString()
        } else {
            JSONObject().apply {
                put("ok", true)
                put("work", w.toJson())
            }.toString()
        }
    }.getOrElse { err(it) }

    /**
     * 账号状态 + 配额。
     *
     * 全部来自 [CookieStore]（登录时一次性存下的快照），
     * 不额外打网络请求 —— 网盘页每次进来都调配额接口是浪费。
     *
     * 容量为 0 表示「没探测过」而不是「真的 0 字节」，
     * 页面应该隐藏容量条而不是显示 0 B。
     */
    fun account(): String = runCatching {
        val store = CookieStore(viewModel.getApplication())
        JSONObject().apply {
            put("ok", true)
            put("loggedIn", store.hasCookie)
            put("nickname", store.nickname)
            put("memberType", store.memberType)
            put("uidTail", store.uidTail)
            put("displayLabel", store.displayLabel)
            put("usedBytes", store.usedBytes)
            put("totalBytes", store.totalBytes)
        }.toString()
    }.getOrElse { err(it) }

    /** 「其他」分页：非影视视频。 */
    fun others(limit: Int = 200): String = runCatching {
        val scrape = viewModel.scrape
        val cat = scrape.library.buildCatalog(
            bindings = scrape.store.allSeries(),
            files = scrape.store.allFiles(),
        )
        JSONObject().apply {
            put("ok", true)
            put("items", cat.others.take(limit).toJsonArray())
            put("total", cat.others.size)
        }.toString()
    }.getOrElse { err(it) }

    private fun err(t: Throwable): String = JSONObject().apply {
        put("ok", false)
        put("error", t.message ?: t::class.java.simpleName)
    }.toString()
}

/* ------------------------------------------------------------------ */
/*  模型 → JSON                                                       */
/* ------------------------------------------------------------------ */

private fun List<MediaLibrary.Work>.toJsonArray(): JSONArray =
    JSONArray().also { arr -> forEach { arr.put(it.toJson()) } }

private fun MediaLibrary.Work.toJson(): JSONObject = JSONObject().apply {
    put("tmdbId", meta.tmdbId)
    put("title", meta.title)
    put("originalTitle", meta.originalTitle)
    put("overview", meta.overview)
    put("posterPath", meta.posterPath ?: "")
    put("backdropPath", meta.backdropPath ?: "")
    put("year", meta.year ?: 0)
    put("voteAverage", meta.voteAverage)
    put("episodeCount", meta.episodeCount ?: 0)
    put("seasonCount", meta.seasonCount ?: 0)
    put("isMovie", isMovie)
    put("isTv", isTv)
    /* 设计稿卡片右上角「N 版」= 资源条数 */
    put("sourceCount", sources.size)
    put("sources", JSONArray().also { arr ->
        sources.forEach { s ->
            arr.put(JSONObject().apply {
                put("dirFid", s.dirFid)
                put("dirName", s.dirName)
                put("provider", s.provider)
                put("episodeCount", s.episodeCount)
                put("isFile", s.isFile)
            })
        }
    })
}
