package app.soplayer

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

    /**
     * Application context。
     *
     * 公开给 [ScrapeRunner] 用 —— 它要自己读 `AiConfig`，
     * 而 `AiConfig` 需要 `Context`。
     *
     * 是 applicationContext 不是 Activity context：刮削可能
     * 活到 Activity 销毁之后（这正是这次改造的目的），
     * 持有 Activity context 会泄漏。
     */
    val app: Context = context.applicationContext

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

    /**
     * AI 待确认提议的持久化队列。
     *
     * 和绑定表分开存：未勾选的提议下次刮削还要再提给用户看，
     * 不能只活在内存里（见 PendingProposalsStore）。
     */
    val pendingProposals: PendingProposalsStore by lazy {
        PendingProposalsStore(dir = File(app.filesDir, "scrape"))
    }

    val library: MediaLibrary by lazy {
        MediaLibrary(
            store = store,
            dir = File(app.filesDir, "scrape"),
            log = { msg -> android.util.Log.w("Scrape", msg) },
        ).also { lib ->
            /*
             * 注入「查目录下视频」的能力，用于剔除重复资源。
             *
             * 真机：复活男网盘里只有 1 个 mp4，却显示「2 版」——
             * 目录级绑定 + 文件级绑定指向同一个文件，算了两份。
             *
             * 查索引而不是再列一次网盘：索引是网盘的本地镜像，
             * 零网络开销，且 buildCatalog 会被频繁调用。
             */
            lib.fileFidsOfDir = { dirFid ->
                driveIndex.children(dirFid)
                    .asSequence()
                    .filter { it.kind == DriveIndex.NodeKind.File && it.isMedia }
                    .map { it.fid }
                    .toSet()
            }
        }
    }

    /**
     * 网盘映射表。
     *
     * ## 它是什么
     *
     * 本地缓存的完整目录树 —— 网盘里每个目录、每个文件、每个虚拟分组。
     *
     * ## 为什么要它
     *
     * 刮削现在每次都要问网盘 + 问 TMDB。有了映射表：
     *   · 判断「这几个目录是不是同一部剧」不用再请求网盘
     *   · AI 能一次看到整棵树（API 一次只能列一层）
     *
     * ## 和 ScrapeStore 的分工
     *
     * | | 存什么 |
     * |---|---|
     * | `ScrapeStore` | 识别**结果**（哪个 fid 是哪个 tmdbId） |
     * | `DriveIndex` | 网盘**结构**（有哪些目录、哪些文件） |
     *
     * 两者独立：清掉识别结果不该丢目录树，反之亦然。
     */
    val driveIndex: DriveIndex by lazy {
        DriveIndex(
            dir = File(app.filesDir, "scrape"),
            log = { msg -> android.util.Log.w("Scrape", msg) },
        )
    }

    /**
     * 「其他」视频（非影视）。
     *
     * 和 [store] 分开：那张表的主键是 tmdbId，这张根本没有 tmdbId。
     */
    val otherMedia: OtherMediaStore by lazy {
        OtherMediaStore(File(app.filesDir, "scrape"))
    }

    /**
     * 缩略图本地缓存。
     *
     * 落在 App 私有目录（不进相册），按 fid 存 WebP。
     * 为什么不存 CDN 地址：那个地址带 auth_key，约 3 小时过期，
     * 存下来三小时后就是一片裂图。见 [ThumbStore] 类注释。
     */
    /**
     * 每季集信息缓存（集名 + 剧照相对路径）。
     *
     * 详情页按季拉 TMDB 后存这里，第二次进同一部剧不用再走网络。
     * 和绑定表分开存：那是刮削产物，这是网络补充数据，生命周期不同。
     */
    val episodeInfos: EpisodeInfoStore by lazy {
        EpisodeInfoStore(File(app.filesDir, "scrape"))
    }

    val thumbs: ThumbStore by lazy {
        ThumbStore.underFiles(app.filesDir)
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
            // 同名候选消歧用：查详情拿集数
            detailOf = { id, mediaType -> client.detail(id, mediaType) },
            /*
             * 综艺按年份匹配季号要用它（真机：披荆斩棘2025 显示成第 1 季）。
             *
             * 这里漏注入的话 `resolveSeason` 会打印「seasonsOf 未注入」
             * 并静默退回 S1 —— 季号永远改不过来。
             */
            seasonsOf = { tvId -> client.tvSeasons(tvId) },
        )
    }
}
