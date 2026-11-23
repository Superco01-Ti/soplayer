package app.quarkcinema

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 媒体库聚合索引。
 *
 * ## 要解决什么
 *
 * 刮削结果散在网盘各处：`/来自：分享/谷雨`、`/私货/谷雨 4K` 可能是同一部剧。
 * 用户想看「我有什么片」，不该去翻目录树。
 *
 * 这个类把 `ScrapeStore` 里所有绑定按 **TMDB ID** 汇总成一个个作品：
 *
 * ```
 * 作品（tmdbId=12345，「谷雨」）
 *   ├── 资源 1：/来自：分享/谷雨        1080p  12 集
 *   └── 资源 2：/私货/谷雨 4K           2160p  12 集
 * ```
 *
 * 点开作品看到两条资源，可以选哪个版本播 —— 这就是「聚合」的意义。
 *
 * ## 为什么按 tmdbId 而不是按名字
 *
 * 同一个片子在不同目录里名字可能完全不同（`谷雨` / `谷雨 (2024)` /
 * `GUYU`）。按名字聚合会漏，按 TMDB ID 是唯一可靠的。
 *
 * 而没有 tmdbId 的（识别失败的）就不进媒体库 —— 它们本来就不知道是什么。
 *
 * ## 分类
 *
 * 三个分类，按 `mediaType` 分：
 *   · 电影 = 2
 *   · 剧集 = 3
 *   · 其他 = 都不是（理论上不该有，但留着兜底，防止某个字段坏掉时
 *     整条记录凭空消失）
 */
class MediaLibrary(
    private val store: ScrapeStore,
    private val dir: File,
    private val log: ((String) -> Unit)? = null,
) {

    /**
     * 当前仍然存在的源 id。
     *
     * ## 为什么在这里而不是每次传参
     *
     * `buildCatalog` 有四个调用点（页面首屏、刮削后重聚合、补元信息后、
     * 统计作品数）。每个都传一遍容易漏 —— 漏了就会在某个界面上
     * 看到已删除的源。
     *
     * 用可变属性 + 一次注入，所有调用点自动一致。
     *
     * null = 不过滤（单测、或源列表还没加载）。
     */
    var aliveSourceIds: Set<String>? = null

    // ============================================================ 数据模型

    /** 一部作品的元信息（来自 TMDB，缓存下来的）。 */
    data class Meta(
        val tmdbId: Int,
        val mediaType: Int,
        val title: String,
        /**
         * 原文名。
         *
         * 中文名和原文名常常差很远（`VisionQuest` ↔ `幻视任务`），
         * 详情页两个都显示 —— 用户靠原文名认得出这是不是他要的片子。
         */
        val originalTitle: String,
        val overview: String,
        val posterPath: String?,
        /** 背景大图。详情页头图用；没有时回落到海报。 */
        val backdropPath: String?,
        val year: Int?,
        val voteAverage: Double,
        val episodeCount: Int?,
        val seasonCount: Int?,
        /** 缓存时间，用于 6 个月清理（TMDB 条款要求）。 */
        val cachedAt: Long,
        /**
         * 是不是综艺（真人秀）。
         *
         * 来自 TMDB `type=Reality` 或 genre 10764。
         * 用于把综艺从剧集里分出来单独成一类。
         */
        val isVariety: Boolean = false,
        /**
         * 用户手动指定的分类。
         *
         * null = 用 TMDB 自动判断；非 null 覆盖自动结果 ——
         * 手动纠错「分类→其他/综艺/电影/剧集」写这里。
         */
        val manualCategory: String? = null,
        /**
         * 头图候选路径（最多 3 张）。详情页顶部轮换。
         * 来自 TMDB `/images`，按社区投票取前几张。
         */
        val galleryPaths: List<String> = emptyList(),
        /**
         * 演职员（头像 + 名字 + 角色）。详情页横滑列表。
         * 存摘要而不是整个 credits —— 避免几万条演员数据撑爆缓存。
         */
        val cast: List<TmdbClient.CastInfo> = emptyList(),
    ) {
        /*
         * 尺寸常量统一从 TmdbClient 拿 —— 两处各写一份 w500 时
         * 改了一处忘了另一处，头图明明改了 w1280 这里还是糊的。
         */
        val posterUrl: String? get() = posterPath?.let { "${TmdbClient.IMG_POSTER}$it" }
        val backdropUrl: String? get() = backdropPath?.let { "${TmdbClient.IMG_BACKDROP}$it" }
        val galleryUrls: List<String> get() = galleryPaths.mapNotNull { p ->
            p.takeIf { it.isNotBlank() }?.let { "${TmdbClient.IMG_BACKDROP}$it" }
        }
    }

    /**
     * 一份具体资源：网盘里某个真实的目录，或者单个文件。
     *
     * 同一部作品可能有多份 —— 不同清晰度、不同字幕组、不同网盘。
     *
     * ## `isFile` 的意义
     *
     * 两种资源的播放方式完全不同：
     *
     * | isFile | 来自 | 点播放后 |
     * |---|---|---|
     * | false | 目录级绑定 | 弹选集面板，让用户选第几集 |
     * | true | 单集级绑定 | 直接播这一个文件 |
     *
     * 混装目录（云收藏那种）里每个文件是独立的片，没有「集」的概念，
     * 所以必须区分。
     */
    data class Source(
        val dirFid: String,
        val dirName: String,
        /** 来源资源源 id（quark / webdav:1 / smb:1…）。海报墙播放靠它找回源。 */
        val provider: String,
        val episodeCount: Int,
        val confidence: Float,
        /** true = 这是单个文件，不是整个目录。 */
        val isFile: Boolean = false,
        /**
         * 这个目录下每个文件归到第几季第几集。
         *
         * 来自 `ScrapeStore.SeriesBinding.episodes`（刮削时算好并落盘）。
         * 详情页靠它把资源排成「季 → 集」。空表 = 旧绑定或单文件资源，
         * UI 回退到「按目录整体播放」。
         */
        val episodes: List<ScrapeStore.SeriesBinding.EpisodeAssignment> = emptyList(),
    )

    /** 一部作品 + 它下面所有资源。 */
    data class Work(
        val meta: Meta,
        val sources: List<Source>,
    ) {
        val tmdbId: Int get() = meta.tmdbId
        val title: String get() = meta.title
        val isMovie: Boolean get() = meta.mediaType == 2
        val isTv: Boolean get() = meta.mediaType == 3

        /** 资源份数。>1 说明有多版本可选。 */
        val sourceCount: Int get() = sources.size

        /**
         * 按「源 → 季 → 集」整理成详情页要的结构。
         *
         * ## 为什么在模型层算而不是 UI 里现拉
         *
         * 集的分配在**刮削时**就算好并随绑定落盘（
         * `SeriesBinding.episodes`）。UI 直接读，零网络请求 ——
         * 详情页点开立刻就有一集一集的列表。
         *
         * ## 按 provider 分组，不是按目录（真机 bug）
         *
         * 早先这里是 `sources.map {}`，一个资源目录一个 tab。但同一部剧
         * 在同一个源里常有多份目录 —— `HDR & DV`、`幻 VisionQuest…`、
         * `VisionQuest…SmartWeb` 全在夸克里 —— 结果源条上出现
         * 四个「夸克 · 零一」，用户根本分不清它们有什么区别。
         *
         * 正确的产品语义：**源条列的是「从哪个服务播」**，
         * 一个源只出现一次。同一源下多个目录的集合并到一套季集里，
         * 同集多份自然落进 [EpisodeGroup.variants] 变成「N 版本」。
         */
        fun seasonGroups(): List<SourceSeasons> {
            // provider → 该源下所有目录（保持首次出现顺序）
            val byProvider = LinkedHashMap<String, MutableList<Source>>()
            for (s in sources) {
                byProvider.getOrPut(s.provider) { ArrayList() }.add(s)
            }

            return byProvider.map { (provider, dirs) ->
                // season → episode → variants（跨目录合并）
                val bySeason = LinkedHashMap<Int, LinkedHashMap<Int, MutableList<EpisodeVariant>>>()
                for (src in dirs) {
                    for (e in src.episodes) {
                        val eps = bySeason.getOrPut(e.season) { LinkedHashMap() }
                        eps.getOrPut(e.episode) { ArrayList() }.add(
                            EpisodeVariant(
                                fileFid = e.fileFid,
                                fileName = e.fileName,
                                provider = provider,
                                quality = QualityTags.of(
                                    e.fileName,
                                    // 画质常只写在目录上（`4K SDR/02.mkv`），
                                    // 目录名优先用它自己那层，没有再退回源的根名
                                    e.dirHint.ifBlank { src.dirName },
                                ),
                                // 压缩包要标记出来：播放前先云解压
                                isArchive = e.fileName.substringAfterLast('.', "")
                                    .lowercase() in ARCHIVE_SUFFIX,
                            )
                        )
                    }
                }

                /*
                 * 代表这个源的 Source。
                 *
                 * 用第一个目录的 dirFid —— 电影/整目录播放时需要一个
                 * 可播的 fid。剧集走的是集条目自己的 fid，不受影响。
                 */
                val head = dirs.first()
                SourceSeasons(
                    source = head.copy(
                        // 集数改成该源全部目录合并后的真实集数
                        episodeCount = bySeason.values.sumOf { it.size },
                    ),
                    seasons = bySeason.map { (season, eps) ->
                        SeasonEpisodes(
                            season = season,
                            episodes = eps.map { (num, variants) ->
                                EpisodeGroup(
                                    season = season,
                                    episode = num,
                                    variants = variants
                                        // 同一份文件可能被两个目录重复收录，去重
                                        .distinctBy { it.fileFid }
                                        .sortedByDescending { it.quality.rank },
                                )
                            }.sortedBy { it.episode },
                        )
                    }.sortedBy { it.season },
                )
            }
        }
    }

    /**
     * 某一集的可选版本。
     *
     * 同一集在网盘里可能有多个画质（`4K EDR60fps` / `HDR 高码率`），
     * 聚合到一组让用户挑。
     */
    data class EpisodeVariant(
        val fileFid: String,
        val fileName: String,
        val provider: String,
        val quality: QualityTags,
        /**
         * true = 这是压缩包，播放前要先云解压。
         *
         * ## 为什么要在模型里标出来
         *
         * 压缩包不能直接播（VLC 不认 zip/rar 里的视频流），
         * 必须走 `ArchiveService.extractAndFindVideo` 解压成真实文件。
         * UI 和播放链路都靠这个字段分流 —— 不能靠后缀临时判断，
         * 那样每处调用都要重复一遍逻辑，漏一处就变成「点了没反应」。
         */
        val isArchive: Boolean = false,
    )

    /** 一集的聚合：多个画质版本。 */
    data class EpisodeGroup(
        val season: Int,
        val episode: Int,
        val variants: List<EpisodeVariant>,
        /**
         * TMDB 集名。异步补（详情页打开时按季拉），不落绑定表 ——
         * 几百集 × 标题会让 scrape_bindings.json 膨胀到几 MB。
         */
        val title: String? = null,
        /** TMDB 该集剧照相对路径。同样异步补。 */
        val stillPath: String? = null,
    ) {
        /** 有多个可播版本（UI 上标「N 个版本」）。 */
        val hasVariants: Boolean get() = variants.size > 1
        /** 默认播最好的那个。 */
        val best: EpisodeVariant get() = variants.first()
        val stillUrl: String? get() = stillPath?.let { "${TmdbClient.IMG_STILL}$it" }
    }

    /** 一季的集列表。 */
    data class SeasonEpisodes(
        val season: Int,
        val episodes: List<EpisodeGroup>,
    )

    /** 某个源下的全部季。 */
    data class SourceSeasons(
        val source: Source,
        val seasons: List<SeasonEpisodes>,
    )

    /** 全库内容。 */
    data class Catalog(
        val movies: List<Work>,
        val tvShows: List<Work>,
        /** 综艺（真人秀），从剧集里分出来。 */
        val variety: List<Work>,
        /** 非影视视频，不在首页显示。 */
        val others: List<Work>,
    ) {
        val total: Int get() = movies.size + tvShows.size + variety.size + others.size
        val isEmpty: Boolean get() = total == 0
    }

    // ============================================================ 元信息缓存

    private val metaCache = HashMap<Int, Meta>()
    private var metaLoaded = false

    /**
     * 读一条元信息。
     *
     * ## 为什么带 6 个月过期
     *
     * TMDB 条款要求缓存不超过 6 个月。过期的**不删**，
     * 而是返回 null 让调用方重新拉 —— 这样界面不会因为
     * 「刚好过期」突然变成空白。
     */
    fun meta(tmdbId: Int): Meta? {
        ensureMetaLoaded()
        val m = metaCache[tmdbId] ?: return null
        if (System.currentTimeMillis() - m.cachedAt > META_TTL_MS) return null
        return m
    }

    /** 读元信息，**不检查过期**。聚合页展示用（宁可显示旧的也别空着）。 */
    fun metaStale(tmdbId: Int): Meta? {
        ensureMetaLoaded()
        return metaCache[tmdbId]
    }

    fun putMeta(m: Meta) {
        ensureMetaLoaded()
        metaCache[m.tmdbId] = m
        persistMeta()
    }

    /**
     * 手动指定作品分类（纠错时用）。
     *
     * @param category "movie" / "tv" / "variety" / "other"；
     *        null = 回到 TMDB 自动判断
     *
     * ## 为什么存在元信息里
     *
     * 分类是**这部作品**的属性，不是某个目录的。同一部剧可能有
     * 三个目录（不同画质），用户纠错一次应该三个都变 ——
     * 存在 tmdbId 维度正好。
     */
    fun setManualCategory(tmdbId: Int, category: String?) {
        ensureMetaLoaded()
        val m = metaCache[tmdbId] ?: return
        metaCache[tmdbId] = m.copy(manualCategory = category)
        persistMeta()
    }

    // ============================================================ 聚合

    /**
     * 把绑定表汇总成媒体库。
     *
     * ## 为什么要传 entries 而不是自己去网盘拉
     *
     * 这个类**不该碰网络** —— 它只做纯数据聚合，这样能单测。
     * 集数等信息由调用方从 `ScrapeStore` 或网盘列表里取好传进来。
     *
     * @param bindings 目录级绑定（一部剧一个目录）
     * @param files 单集级绑定（混装目录里每个文件一条）
     * @param dirNameOf 目录 fid → 目录名。用于展示
     */
    fun buildCatalog(
        bindings: List<ScrapeStore.SeriesBinding>,
        files: List<ScrapeStore.FileBinding> = emptyList(),
        dirNameOf: (String) -> String = { fid -> bindings.firstOrNull { it.dirFid == fid }?.dirName ?: "" },
        episodeCountOf: (String) -> Int = { 0 },
        /**
         * 当前仍然存在的源 id 集合。
         *
         * ## 为什么必须过滤（真机 bug）
         *
         * 用户删掉一个源（比如移除配置的 WebDAV）之后，绑定表里的
         * `webdav:1` 记录还留着 —— 那是历史刮削结果，不该被删
         * （万一是临时断开，加回来还要用）。
         *
         * 但**媒体库不该继续显示它**：点进去播不了，源都没了。
         *
         * 默认取 [aliveSourceIds]，调用方一般不用传。
         * 显式传 null 才关闭过滤。
         */
        aliveSourceIds: Set<String>? = this.aliveSourceIds,
    ): Catalog {
        ensureMetaLoaded()

        // tmdbId → 该作品的资源列表
        val grouped = LinkedHashMap<Int, MutableList<Source>>()

        for (b in bindings) {
            /*
             * 只收有 tmdbId 的。
             *
             * tmdbId <= 0 说明识别失败（或被手工清空），
             * 这种进媒体库只会显示一个「未知」—— 没意义。
             */
            if (b.tmdbId <= 0) continue

            /*
             * 源已经被删掉 → 不进媒体库。
             *
             * 绑定保留（可能只是临时移除），但不显示 ——
             * 显示出来用户点了也播不了。
             */
            if (aliveSourceIds != null && b.sourceId !in aliveSourceIds) continue

            grouped.getOrPut(b.tmdbId) { ArrayList() }.add(
                Source(
                    dirFid = b.dirFid,
                    dirName = dirNameOf(b.dirFid).ifBlank { b.dirName },
                    provider = b.sourceId,
                    episodeCount = episodeCountOf(b.dirFid),
                    confidence = b.confidence,
                    episodes = b.episodes,
                )
            )
        }

        /*
         * 单集级绑定 —— 混装目录里每个文件一条。
         *
         * 它们和目录级绑定**可能指向同一个 tmdbId**
         * （比如某部剧既有整季目录、又有一个单集散落在收藏夹里），
         * 那时会合并成同一部作品的多个资源，这是对的。
         */
        for (f in files) {
            if (f.tmdbId <= 0) continue
            // 同目录级绑定：源已删除的不显示
            if (aliveSourceIds != null && f.sourceId !in aliveSourceIds) continue
            grouped.getOrPut(f.tmdbId) { ArrayList() }.add(
                Source(
                    dirFid = f.fileFid,
                    dirName = f.fileName,
                    provider = f.sourceId,
                    episodeCount = 1,
                    confidence = f.confidence,
                    isFile = true,
                    /*
                     * 文件级绑定也要有一条 episode 记录（真机「悬案」）。
                     *
                     * ## 不传会怎样
                     *
                     * `seasonGroups()` 全靠 `sources[].episodes` 聚合。
                     * 文件级绑定这里传空的话，整部剧算不出任何季集 →
                     * 详情页降级成「影片关系列表」，一个播放按钮一个文件，
                     * 选集功能完全失效。
                     *
                     * 「悬案」17 个散装文件手动升格成影视，绑定表里的
                     * season/episode 明明是对的，界面却看不到选集 ——
                     * 就是卡在这一步。
                     */
                    episodes = listOf(
                        ScrapeStore.SeriesBinding.EpisodeAssignment(
                            fileFid = f.fileFid,
                            fileName = f.fileName,
                            season = f.season,
                            episode = f.episode,
                            dirHint = "",
                        )
                    ),
                )
            )
        }

        val movies = ArrayList<Work>()
        val tv = ArrayList<Work>()
        val variety = ArrayList<Work>()
        val others = ArrayList<Work>()

        for ((tmdbId, sources) in grouped) {
            /*
             * 元信息拿不到时**先放进去**，用占位标题。
             *
             * ## 早先这里是 `?: continue`，被真机打了脸
             *
             * 扫描时进度显示「已识别 6 部」，海报墙却只有 3 张 ——
             * 因为另外 3 部刚识别出来，元信息（海报/标题）还没拉到，
             * 被这里直接跳过了。
             *
             * 用户看到的是：进度条说识别了 6 部，墙上只有 3 部。
             * 会以为丢数据。
             *
             * 正确做法是**先占位、后补图**：标题用识别时拿到的片名，
             * 海报先空着，等详情拉回来自然显示。
             *
             * ## 占位标题用什么（真机踩过）
             *
             * 第一版用了 `sources.first().dirName` —— 那是**网盘里的
             * 目录名或文件名**。真机上卡片标题变成：
             *
             * ```
             * 17 4k.mkv
             * 《偷窥者2021》恐怖片HD中字免费版高清 - 天天影视.mp4
             * ```
             *
             * 用户要看的是片名，不是文件名。
             *
             * 正确来源是**识别时存下的 `tmdbName`** —— 那是 TMDB 返回的
             * 本地化片名，识别成功时就已经有了。
             */
            val m = metaStale(tmdbId) ?: Meta(
                tmdbId = tmdbId,
                mediaType = sources.first().let { s ->
                    // 用绑定里带的类型；拿不到就当剧集（最常见）
                    bindings.firstOrNull { it.dirFid == s.dirFid }?.mediaType
                        ?: files.firstOrNull { it.fileFid == s.dirFid }?.mediaType
                        ?: 3
                },
                title = placeholderTitleOf(tmdbId, bindings, files),
                originalTitle = "",
                overview = "",
                posterPath = null,
                backdropPath = null,
                year = null,
                voteAverage = 0.0,
                episodeCount = null,
                seasonCount = null,
                /*
                 * cachedAt = 0 是关键标记：表示「这是占位，
                 * 还没真正拉过详情」。missingMeta 靠 metaCache
                 * 有没有键来判断，所以占位不能写进缓存 ——
                 * 这里只是临时对象，不 putMeta。
                 */
                cachedAt = 0L,
            )

            val work = Work(meta = m, sources = sources.sortedByDescending { it.episodeCount })
            /*
             * manualCategory 优先于自动判断 —— 手动纠错的结果要尊重。
             * 综艺从剧集里分出来（TMDB type=Reality 或 genre 10764）。
             */
            val category = m.manualCategory
            when {
                category == "movie" || (category == null && m.mediaType == 2) -> movies.add(work)
                category == "variety" || (category == null && m.mediaType == 3 && m.isVariety) ->
                    variety.add(work)
                (category == "tv" && m.mediaType == 3) ||
                    (category == null && m.mediaType == 3) -> tv.add(work)
                category == "other" || m.mediaType !in setOf(2, 3) -> others.add(work)
                else -> others.add(work)
            }
        }

        // 按年份倒序，新的在前；同年按标题
        val order = compareByDescending<Work> { it.meta.year ?: 0 }.thenBy { it.title }
        return Catalog(
            movies = movies.sortedWith(order),
            tvShows = tv.sortedWith(order),
            variety = variety.sortedWith(order),
            others = others.sortedWith(order),
        )
    }

    /**
     * 找出还缺元信息的 tmdbId。
     *
     * 调用方拿这个列表去请求 TMDB 详情，请求完 `putMeta` 回来。
     * 这样界面可以先显示已有海报的一部分，缺的慢慢补。
     *
     * @param files 单集级绑定也要算进来 —— 否则散装文件
     *        （云收藏那种）永远拿不到海报
     */
    fun missingMeta(
        bindings: List<ScrapeStore.SeriesBinding>,
        files: List<ScrapeStore.FileBinding> = emptyList(),
    ): List<Pair<Int, Int>> {
        ensureMetaLoaded()
        val out = LinkedHashSet<Pair<Int, Int>>()
        for (b in bindings) {
            if (b.tmdbId <= 0) continue
            if (metaCache.containsKey(b.tmdbId)) continue
            out.add(b.tmdbId to b.mediaType)
        }
        for (f in files) {
            if (f.tmdbId <= 0) continue
            if (metaCache.containsKey(f.tmdbId)) continue
            out.add(f.tmdbId to f.mediaType)
        }
        return out.toList()
    }

    /**
     * 占位标题：识别时拿到的片名。
     *
     * 优先目录级绑定（整部剧），其次单集级（散装文件），
     * 都取不到才退回一个明显是占位的字符串。
     */
    private fun placeholderTitleOf(
        tmdbId: Int,
        bindings: List<ScrapeStore.SeriesBinding>,
        files: List<ScrapeStore.FileBinding>,
    ): String {
        bindings.firstOrNull { it.tmdbId == tmdbId && it.tmdbName.isNotBlank() }
            ?.let { return it.tmdbName }
        files.firstOrNull { it.tmdbId == tmdbId && it.tmdbName.isNotBlank() }
            ?.let { return it.tmdbName }
        return "未识别 $tmdbId"
    }

    // ============================================================ 存储

    private fun ensureMetaLoaded() {
        if (metaLoaded) return
        metaLoaded = true
        try {
            val f = File(dir, "media_meta.json")
            if (!f.exists()) return
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("items") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optInt("tmdbId", 0)
                if (id <= 0) continue
                /*
                 * 旧缓存缺字段 → 当过期，不载入。
                 *
                 * 不这么做的话，新增的字段对老缓存全部失效：
                 * 读出来是默认值（false / 空列表），界面永远看不到
                 * 新能力 —— 而且缓存"看似有效"，180 天 TTL 内
                 * 永远不会被重拉。
                 *
                 * 踩过两次的坑：
                 * · 缺 isVariety → 综艺永远留在剧集里
                 *   （真机《你好，星期六》type=Reality 却分不出来）
                 * · 缺 galleryPaths → 头图永远 1 张、演职员永远空
                 *
                 * cast 也单独判：早期版本可能只写了 galleryPaths
                 * 没写 cast，那种"半新"的缓存同样得重拉。
                 *
                 * 代价是首次升级重拉一遍详情（25 部左右，有并发，可接受）。
                 */
                if (!o.has("isVariety") ||
                    !o.has("galleryPaths") ||
                    !o.has("cast")
                ) continue
                metaCache[id] = Meta(
                    tmdbId = id,
                    mediaType = o.optInt("mediaType", 3),
                    title = o.optString("title"),
                    originalTitle = o.optString("originalTitle"),
                    overview = o.optString("overview"),
                    posterPath = o.optString("posterPath").takeIf { it.isNotBlank() },
                    backdropPath = o.optString("backdropPath").takeIf { it.isNotBlank() },
                    year = o.optInt("year", 0).takeIf { it > 0 },
                    voteAverage = o.optDouble("voteAverage", 0.0),
                    episodeCount = o.optInt("episodeCount", 0).takeIf { it > 0 },
                    seasonCount = o.optInt("seasonCount", 0).takeIf { it > 0 },
                    cachedAt = o.optLong("cachedAt", 0L),
                    isVariety = o.optBoolean("isVariety", false),
                    manualCategory = o.optString("manualCategory").takeIf { it.isNotBlank() },
                    galleryPaths = parseStringArray(o.optJSONArray("galleryPaths")),
                    cast = parseCastArray(o.optJSONArray("cast")),
                )
            }
        } catch (e: Exception) {
            log?.invoke("读媒体元信息失败：${e.message}")
        }
    }

    private fun persistMeta() {
        try {
            if (!dir.exists()) dir.mkdirs()
            val arr = JSONArray()
            for (m in metaCache.values) {
                arr.put(
                    JSONObject()
                        .put("tmdbId", m.tmdbId)
                        .put("mediaType", m.mediaType)
                        .put("title", m.title)
                        .put("originalTitle", m.originalTitle)
                        .put("overview", m.overview)
                        .put("posterPath", m.posterPath ?: "")
                        .put("backdropPath", m.backdropPath ?: "")
                        .put("year", m.year ?: 0)
                        .put("voteAverage", m.voteAverage)
                        .put("episodeCount", m.episodeCount ?: 0)
                        .put("seasonCount", m.seasonCount ?: 0)
                        .put("cachedAt", m.cachedAt)
                        .put("isVariety", m.isVariety)
                        .put("manualCategory", m.manualCategory ?: "")
                        .put("galleryPaths", JSONArray().apply {
                            m.galleryPaths.forEach { put(it) }
                        })
                        .put("cast", JSONArray().apply {
                            m.cast.forEach { c ->
                                put(
                                    JSONObject()
                                        .put("id", c.id)
                                        .put("name", c.name)
                                        .put("character", c.character)
                                        .put("profilePath", c.profilePath ?: ""),
                                )
                            }
                        }),
                )
            }
            File(dir, "media_meta.json").writeText(
                JSONObject().put("items", arr).toString(),
            )
        } catch (e: Exception) {
            log?.invoke("写媒体元信息失败：${e.message}")
        }
    }

    companion object {
        /** JSON 字符串数组 → List。读缓存时用。 */
        private fun parseStringArray(arr: org.json.JSONArray?): List<String> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                arr.optString(i).takeIf { it.isNotBlank() }
            }
        }

        /** JSON 对象数组 → 演职员列表。读缓存时用。 */
        private fun parseCastArray(arr: org.json.JSONArray?): List<TmdbClient.CastInfo> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name")
                if (name.isBlank()) return@mapNotNull null
                TmdbClient.CastInfo(
                    id = o.optInt("id", 0),
                    name = name,
                    character = o.optString("character"),
                    profilePath = o.optString("profilePath").takeIf { it.isNotBlank() },
                )
            }
        }

        /**
         * 压缩包后缀。
         *
         * 和 `DriveEntry.ARCHIVE_EXT` 保持一致 —— 前者是「条目是不是压缩包」，
         * 这里是「变体要不要走云解压」，两处判据必须同源，
         * 否则会出现「列表认成压缩包、播放当成视频」的错位。
         */
        private val ARCHIVE_SUFFIX = setOf("zip", "rar", "7z", "zipx")

        /** 元信息缓存时长。TMDB 条款要求不超过 6 个月。 */
        private const val META_TTL_MS = 180L * 24 * 60 * 60 * 1000

        const val PROVIDER_QUARK = "quark"

        /** 从 TMDB Detail 造 Meta。 */
        fun metaOf(d: TmdbClient.Detail): Meta = Meta(
            tmdbId = d.id,
            mediaType = d.mediaType,
            title = d.title,
            originalTitle = d.originalTitle,
            overview = d.overview,
            posterPath = d.posterPath,
            backdropPath = d.backdropPath,
            year = d.year,
            voteAverage = d.voteAverage,
            episodeCount = d.episodeCount,
            seasonCount = d.seasonCount,
            cachedAt = System.currentTimeMillis(),
            isVariety = d.isVariety,
            galleryPaths = d.galleryPaths,
            cast = d.cast,
        )
    }
}
