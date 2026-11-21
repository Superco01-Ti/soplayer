package app.quarkcinema

import android.content.Context
import java.io.File

/**
 * 刮削相关组件的容器。
 *
 * ## 为什么要有这一层
 *
 * 刮削用到四个东西，它们的构造和生命周期是一致的：
 *
 * ```
 * ScrapeConfig   ← 凭证（SharedPreferences）
 * ScrapeStore    ← 绑定表（内存缓存 + 磁盘）
 * MediaLibrary   ← 聚合索引（内存缓存 + 磁盘）
 * TmdbClient     ← 网络（只在有凭证时才有）
 * ```
 *
 * 散着建会导致：
 *   · `ScrapeStore` 有内存缓存，多份实例互相看不见对方写的绑定
 *   · `MediaLibrary` 的元信息缓存有几十条，重建等于重拉 TMDB
 *   · `TmdbClient` 每次都要重新构造 OkHttp 连接池
 *
 * 收在一处，一处构造、全局共享。
 *
 * ## 为什么用 `by lazy`
 *
 * 没配 TMDB 凭证的用户完全不碰刮削 —— 那这些组件一个都不该建。
 * `lazy` 保证只有真正访问时才初始化。
 *
 * ## 零 Android 依赖的边界
 *
 * 这个类本身是 Android 的（收 `Context`），但它包着的东西
 * （`ScrapeStore` / `MediaLibrary` / `NameParser` / `TmdbClient`）
 * 全部是纯 Kotlin，PC 端可以单独复用。
 */
class ScrapeComponents(context: Context) {

    private val app: Context = context.applicationContext

    val config: ScrapeConfig by lazy { ScrapeConfig(app) }

    /**
     * TMDB 客户端。
     *
     * 没配凭证时是 null —— 调用方必须先判空。
     * 这也是为什么它不做成「空实现」：空实现会让「调了但没反应」
     * 这种 bug 变得极难发现。
     */
    val tmdb: TmdbClient? by lazy {
        val key = config.tmdbApiKey
        if (key.isBlank()) null else TmdbClient(key)
    }

    val store: ScrapeStore by lazy {
        ScrapeStore(
            dir = File(app.filesDir, "scrape"),
            log = { msg -> android.util.Log.w("Scrape", msg) },
        )
    }

    val library: MediaLibrary by lazy {
        MediaLibrary(
            store = store,
            dir = File(app.filesDir, "scrape"),
            log = { msg -> android.util.Log.w("Scrape", msg) },
        )
    }

    /**
     * 造一个刮削服务；没凭证或没客户端时返回 null。
     *
     * 每次调用都新建 Service 是刻意的 —— 它本身无状态
     * （状态都在 store 里），新建成本可以忽略。
     */
    fun serviceOrNull(): ScrapeService? {
        val client = tmdb ?: return null
        return ScrapeService(
            search = { query, tv, year -> client.searchBothLanguages(query, tv, year) },
            store = store,
        )
    }
}
