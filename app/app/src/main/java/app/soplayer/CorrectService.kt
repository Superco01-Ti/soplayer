package app.soplayer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 手动纠错的业务逻辑（**纯 Kotlin，不依赖 Compose**）。
 *
 * ## 为什么从 Composable 里抽出来
 *
 * 纠错最早写在一个 `@Composable` 弹窗里 —— 逻辑和 UI 缠在一起，
 * 只能被 Compose 调用。
 *
 * 但现在 UI 在 WebView 里（设计台是唯一 UI 源码），
 * Compose 那套弹窗已经不承载界面了。要让网页能纠错，
 * 业务逻辑必须能脱离 Compose 调用 —— 这就是本类。
 *
 * 那套 Compose 弹窗已随重构删除（无人调用 = 死代码），
 * 逻辑全部收在这里，Web 与原生共用同一份实现，不会走偏。
 */
class CorrectService(
    private val components: ScrapeComponents,
    /**
     * 列目录。降级到「其他」前必须复核目录内容 ——
     * 安装包目录里没有视频，不该进「其他视频」。
     */
    private val listDir: (suspend (String) -> List<DriveEntry>)? = null,
    /** 按源列目录。认领「其他」目录或多源降级时按 sourceId 分流。 */
    private val listSourceDir: (suspend (sourceId: String, fid: String) -> List<DriveEntry>)? = null,
) {

    private suspend fun listEntries(sourceId: String, fid: String): List<DriveEntry> {
        if (listSourceDir != null) return listSourceDir.invoke(sourceId, fid)
        if (sourceId == SourceRegistry.QUARK_ID && listDir != null) return listDir.invoke(fid)
        if (sourceId == SourceRegistry.QUARK_ID) {
            return components.driveIndex.children(fid).map { n ->
                DriveEntry(
                    fid = n.fid,
                    fidToken = "",
                    name = n.name,
                    size = n.size,
                    isDir = n.kind == DriveIndex.NodeKind.Dir,
                )
            }
        }
        return emptyList()
    }

    /**
     * 搜 TMDB 候选 → JSON。
     *
     * 两种都搜（电影 + 剧集）：用户可能把电影错认成剧集。
     */
    suspend fun search(keyword: String): String = withContext(Dispatchers.IO) {
        runCatching {
            val client = components.tmdb
                ?: return@runCatching fail("TMDB 没配置")
            if (keyword.isBlank()) return@runCatching fail("输入片名")
            /*
             * 剧集和电影**并行**搜。
             *
             * 早先是串行两次 await，前面的返回值到手才发后一个 ——
             * 在 TMDB 这种要跨境访问的服务上，一次 300~800ms，
             * 串起来用户就要多等一轮。两个查询互不依赖，没理由排队。
             */
            val t0 = System.currentTimeMillis()
            val (tv, movie) = coroutineScope {
                val a = async { client.searchBothLanguages(keyword, true, null) }
                val b = async { client.searchBothLanguages(keyword, false, null) }
                a.await() to b.await()
            }
            val results = (tv + movie).distinctBy { it.id }
            android.util.Log.i(
                "CorrectSearch",
                "搜索 $keyword -> ${results.size} 条，耗时 ${System.currentTimeMillis() - t0}ms",
            )

            /*
             * 海报零成本：搜索响应自带 poster_path，Candidate 已存。
             *
             * 导演要额外查详情，而搜索结果可能有十几条 —— 全查太慢。
             * 只查前 8 条，并发 4 路，失败就留空（不阻断认领）。
             * 这 8 条通常是 TMDB 按热度排的最相关结果，
             * 同名作品（如《奥德赛》电影 vs 剧集）基本都在里面。
             */
            val top = results.take(DIRECTOR_LOOKUP_LIMIT)
            val gate = Semaphore(DIRECTOR_LOOKUP_CONCURRENCY)
            val directors = coroutineScope {
                top.map { c ->
                    async {
                        gate.withPermit {
                            runCatching {
                                client.detail(c.id, c.mediaType)?.director
                            }.getOrNull()
                        }
                    }
                }.awaitAll()
            }

            JSONObject().apply {
                put("ok", true)
                put("items", JSONArray().also { arr ->
                    results.forEachIndexed { idx, c ->
                        arr.put(JSONObject().apply {
                            put("id", c.id)
                            put("title", c.localizedName.ifEmpty { c.originalName })
                            put("typeLabel", c.typeLabel)
                            put("year", c.year ?: 0)
                            put("mediaType", c.mediaType)
                            /* 海报相对路径，前端拼 imageUrl 拿缩略图 */
                            put("posterPath", c.posterPath.orEmpty())
                            /* 导演只有前若干条查过，其余为空字符串 */
                            put("director", directors.getOrNull(idx).orEmpty())
                        })
                    }
                })
            }.toString()
        }.getOrElse { fail(it.message ?: "搜索失败") }
    }

    /**
     * 换 TMDB 归属（认错片了 → 改成正确的）。
     *
     * ## 为什么要 batch + IO 线程（真机 ANR）
     *
     * 336 条绑定逐个调 `correctFile` 时，每个都会 persist() 一次 ——
     * 336 次完整序列化 + 写盘，原本还在主线程，直接把 UI 锁死：
     * 「点一下卡住然后闪退」（数据其实写进去了）。
     *
     * batch 把它们攒成一次落盘；Dispatchers.IO 让落盘不占主线程。
     *
     * ## 为什么要按绑定类型分流
     *
     * 目录级走 `correctSeries`，文件级走 `correctFile` ——
     * 两者是不同的表（真机：伟大的秀是几百条 files 绑定，
     * 只调 correctSeries 会全盘失败）。
     *
     * 改完不需要额外「合并」动作：`buildCatalog` 按 tmdbId 分组，
     * 同 id 的资源自动并到一部作品下。
     */
    suspend fun rebind(work: MediaLibrary.Work, tmdbId: Int, title: String, mediaType: Int): String =
        withContext(Dispatchers.IO) {
            runCatching {
                var n = 0
                components.store.batch {
                    for (src in work.sources) {
                        val done = if (src.isFile) {
                            components.store.correctFile(
                                fileFid = src.dirFid,
                                tmdbId = tmdbId,
                                tmdbName = title,
                                mediaType = mediaType,
                            )
                        } else {
                            components.store.correctSeries(
                                dirFid = src.dirFid,
                                tmdbId = tmdbId,
                                tmdbName = title,
                                mediaType = mediaType,
                            )
                        }
                        if (done) n++
                    }
                }
                if (n > 0) {
                    /*
                     * 绑定改对了，元信息也得跟着补 —— 否则列表里只剩空壳。
                     *
                     * ## 这是个真坑（Master 报「棋士海报半天不出来」）
                     *
                     * rebind 早先只改绑定表。列表重绘时调的是
                     * AndroidBridge.catalog()，那是**同步** bridge，只能返回
                     * 已缓存的 meta —— 它不可能现场去 TMDB 请求。
                     *
                     * 于是手动纠错之后：归属对了、剧集能播、详情页有数据，
                     * 但媒体库里那张卡片永远没有海报（连图片请求都不会发）。
                     *
                     * 这里复用 ScrapeRunner 那套补全的核心：
                     * 拉一次 detail，写回 MediaLibrary 的 meta 缓存（会落盘）。
                     * 失败不影响纠错本身 —— 归属已经改好，图下次刮削也能补上。
                     */
                    runCatching {
                        val tmdb = components.tmdb
                        if (tmdb != null && tmdbId > 0) {
                            val detail = tmdb.detail(tmdbId, if (mediaType == 3) 3 else 2)
                            if (detail != null) {
                                components.library.putMeta(MediaLibrary.metaOf(detail))
                                DevLog.i("Correct", "补全元信息：$title 图${detail.galleryPaths.size}")
                            }
                        }
                    }.onFailure {
                        DevLog.w("Correct", "补全元信息失败（不影响绑定）：${it.message}")
                    }

                    JSONObject().apply {
                        put("ok", true)
                        put("changed", n)
                    }.toString()
                } else {
                    /*
                     * 一条都没改成功 —— 绑定表里找不到这些 fid。
                     * 不能静默失败（用户以为点了没反应）。
                     */
                    fail("${work.sources.size} 个资源在绑定表里都找不到")
                }
            }.getOrElse { fail(it.message ?: "改绑定失败") }
        }

    /**
     * 改分类（电影 / 剧集 / 综艺）。
     *
     * 只是给这部作品打一个手动分类标记，海报和简介都留着。
     */
    fun setCategory(work: MediaLibrary.Work, category: String): String = runCatching {
        components.library.setManualCategory(work.tmdbId, category)
        JSONObject().apply {
            put("ok", true)
            put("category", category)
        }.toString()
    }.getOrElse { fail(it.message ?: "改分类失败") }

    /**
     * 降级成「其他视频」。
     *
     * 删掉所有影视绑定，写进 other_media —— 首页不再显示，
     * 「其他视频」分页里出现。
     *
     * ## 必须先校验目录内容（真机踩坑）
     *
     * 用户把某个被 TMDB 错认的**安装包目录**（`PR 2026 安装包`）
     * 点「其他」降到「其他视频」，那个目录里其实只有 zip 和子目录，
     * 一个视频都没有 —— 降进去就成了「其他视频」里播不了的垃圾。
     *
     * 所以落盘前先 listDir 看一眼：没有视频就只删绑定、不写 other。
     * 那等于「这部作品我认不出来，也不该占着位置」，符合直觉。
     */
    suspend fun moveToOther(work: MediaLibrary.Work): String = withContext(Dispatchers.IO) {
        runCatching {
            /*
             * 分两步：先在 suspend 环境里把「目录该不该收」算完
             * （listDir 是挂起函数，不能进 batch 这种普通 inline 块），
             * 再进 batch 做纯同步写。
             */
            val decisions = withContext(Dispatchers.IO) {
                work.sources.map { src ->
                    val keep = if (src.isFile) {
                        VideoGuard.looksLikeVideoFile(src.dirName)
                    } else {
                        val entries = try {
                            listEntries(src.provider, src.dirFid)
                        } catch (e: Exception) {
                            null
                        }
                        entries != null && VideoGuard.looksLikeVideoDir(entries)
                    }
                    src to keep
                }
            }

            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                components.store.batch {
                    for ((src, keep) in decisions) {
                        if (src.isFile) components.store.removeFile(src.dirFid)
                        else components.store.removeSeries(src.dirFid)

                        if (keep) {
                            /*
                             * parentFid 留空：这里只知道作品级信息，
                             * 不知道网盘父目录。「其他视频」播放走
                             * fid 本身，不依赖 parentFid。
                             */
                            components.otherMedia.put(
                                OtherMediaStore.Item(
                                    fid = src.dirFid,
                                    name = src.dirName,
                                    parentFid = "",
                                    sourceId = src.provider,
                                    isDir = !src.isFile,
                                    addedAt = now,
                                )
                            )
                        }
                    }
                }
            }
            JSONObject().apply {
                put("ok", true)
                put("moved", decisions.count { it.second })
                put("dropped", decisions.count { !it.second })
            }.toString()
        }.getOrElse { fail(it.message ?: "降级失败") }
    }

    /**
     * 把「其他视频」里的一条纠成影视（反向操作）。
     *
     * 支持两类条目：
     * · 单个文件（!isDir）→ 若已在文件绑定表则改归属，否则新建 FileBinding
     * · 聚拢目录（isDir）→ 收集目录下视频分配集号并写入 SeriesBinding
     *
     * 认领成功后从 [OtherMediaStore] 移除，并在缺少 TMDB 元信息时主动补齐。
     */
    suspend fun claimFromOther(item: OtherMediaStore.Item, tmdbId: Int, title: String, mediaType: Int): String =
        withContext(Dispatchers.IO) {
            runCatching {
                val res = Companion.claimFromOther(
                    item = item,
                    tmdbId = tmdbId,
                    title = title,
                    mediaType = mediaType,
                    store = components.store,
                    otherMedia = components.otherMedia,
                    svc = components.serviceOrNull(),
                    listDirFn = { fid -> runCatching { listEntries(item.sourceId, fid) }.getOrDefault(emptyList()) },
                )
                if (tmdbId > 0 && title.isNotBlank() && components.library.metaStale(tmdbId) == null) {
                    components.tmdb?.let { tmdb ->
                        runCatching {
                            tmdb.detail(tmdbId, mediaType)?.let { detail ->
                                components.library.putMeta(MediaLibrary.metaOf(detail))
                            }
                        }
                    }
                }
                res
            }.getOrElse { fail(it.message ?: "认领失败") }
        }

    private fun fail(message: String): String = Companion.fail(message)

    companion object {
        /**
         * 认领时把文件列表转成集条目。
         *
         * ## 电影必须当 ep=1 的多版本（真机 bug）
         *
         * 电影没有「第几集」，一个目录下常是同一部片的多个版本
         * （2160p / iMAX / HDR…）。`assignEpisodes` 从这种文件名里
         * 解析不出集号 → 返回空 → 认领后 episodes=0 → 不可播。
         *
         * 电影统一当 ep=1 的多个变体：详情页显示「N 个版本」，
         * 进播放器后再选 —— 这正是多版本片该有的样子。
         */
        internal fun episodesForClaim(
            inputs: List<ScrapeService.FileInput>,
            mediaType: Int,
            svc: ScrapeService?,
            seasonNum: Int,
        ): List<ScrapeStore.SeriesBinding.EpisodeAssignment> {
            if (mediaType == 2) {
                return inputs.map {
                    ScrapeStore.SeriesBinding.EpisodeAssignment(
                        fileFid = it.fid,
                        fileName = it.name,
                        season = 1,
                        episode = 1,
                        dirHint = it.dirHint,
                    )
                }
            }
            val assigned = svc?.assignEpisodes(inputs, seasonNum)?.map {
                ScrapeStore.SeriesBinding.EpisodeAssignment(
                    fileFid = it.fileFid,
                    fileName = it.fileName,
                    season = it.season,
                    episode = it.episode,
                    dirHint = it.dirHint,
                    partHint = it.partHint,
                )
            }
            if (assigned != null) return assigned
            return inputs.mapNotNull { fi ->
                val parsed = NameParser.parseFile(fi.name)
                val ep = parsed.episode ?: parsed.bareNumber ?: return@mapNotNull null
                ScrapeStore.SeriesBinding.EpisodeAssignment(
                    fileFid = fi.fid,
                    fileName = fi.name,
                    season = parsed.season ?: seasonNum,
                    episode = ep,
                    dirHint = fi.dirHint,
                    partHint = parsed.partHint,
                )
            }
        }

        /** 手动认领面板里，最多为前几条候选查导演（其余只显示海报）。 */
        private const val DIRECTOR_LOOKUP_LIMIT = 8

        /** 查导演的并发度：TMDB 免费额度对突发请求不友好。 */
        private const val DIRECTOR_LOOKUP_CONCURRENCY = 8

        internal suspend fun claimFromOther(
            item: OtherMediaStore.Item,
            tmdbId: Int,
            title: String,
            mediaType: Int,
            store: ScrapeStore,
            otherMedia: OtherMediaStore,
            svc: ScrapeService? = null,
            listDirFn: suspend (String) -> List<DriveEntry> = { emptyList() },
        ): String {
            if (tmdbId <= 0 || title.isBlank()) return fail("请选择有效的影视作品")
            val now = System.currentTimeMillis()
            val claimedFileFids = ArrayList<String>()

            if (!item.isDir) {
                val updated = store.correctFile(
                    fileFid = item.fid,
                    tmdbId = tmdbId,
                    tmdbName = title,
                    mediaType = mediaType,
                )
                if (!updated) {
                    val parsed = NameParser.parseFile(item.name)
                    store.saveFile(
                        ScrapeStore.FileBinding(
                            fileFid = item.fid,
                            fileName = item.name,
                            mediaType = mediaType,
                            tmdbId = tmdbId,
                            tmdbName = title,
                            season = parsed.season ?: 1,
                            episode = parsed.episode ?: 1,
                            confidence = 1f,
                            manual = true,
                            updatedAt = now,
                            sourceId = item.sourceId,
                        )
                    )
                }
                claimedFileFids.add(item.fid)
            } else {
                val existing = store.loadSeries(item.fid)
                if (existing != null) {
                    store.correctSeries(item.fid, tmdbId, title, mediaType)
                    existing.episodes.forEach { claimedFileFids.add(it.fileFid) }
                    /*
                     * 已有绑定但 episodes=0 → 必须补集，否则作品不可播。
                     *
                     * 真机 bug：认领「奥德赛」（11 个不同版本，没有集号）
                     * 从 1997 剧集改成 2026 电影时，只改了 tmdbId/mediaType，
                     * episodes 还是 0 —— 媒体库里这部电影存在但点不开、
                     * 没有可播文件。
                     *
                     * 补法按类型分流：
                     * · 电影（mediaType=2）：所有文件都当 ep=1 的**多版本**，
                     *   进播放器后再选 —— 这正是多版本电影该有的样子
                     * · 剧集：交给 assignEpisodes 按文件名解析集号
                     */
                    if (existing.episodes.isEmpty()) {
                        val inputs = listDirFn(item.fid)
                            .filter { it.isMedia || it.isArchive }
                            .map {
                                ScrapeService.FileInput(
                                    fid = it.fid,
                                    name = it.name,
                                    dirHint = item.name,
                                )
                            }
                        val fresh = episodesForClaim(inputs, mediaType, svc, 1)
                        /*
                         * 列不到文件 / 分不出集 → **必须报错，不能谎报成功**。
                         *
                         * ## 真机 bug（Master 报「火旺认领成剧集但没有集信息」）
                         *
                         * 这里原来什么都不做、直接往下走，最后统一 return ok:true。
                         * 用户看到「认领成功」，实际拿到一个 episodes=[] 的空壳：
                         * 详情页没有选集、点播放也播不了。
                         *
                         * 火旺的目录里明明有 S01E01/E02/E03 三个 mp4，
                         * 说明认领那一刻 listDirFn 抛了（网络抖动）——
                         * 抛出的异常被上层 runCatching 兜住，只是没人检查返回值。
                         *
                         * 现在：分不出集就 fail，前端会把错误显示给用户，
                         * 用户重试一次即可（而不是得到一个看起来成功、其实废掉的绑定）。
                         */
                        if (fresh.isEmpty()) {
                            val hint = if (inputs.isEmpty()) {
                                "没列到可播放的文件（可能是网络问题），请重试"
                            } else {
                                "列到 ${inputs.size} 个文件但分不出集号，请检查文件名"
                            }
                            return fail(hint)
                        }
                        /* 走到这里 fresh 一定非空（上面空就直接 fail 了） */
                        store.saveSeries(
                            existing.copy(
                                tmdbId = tmdbId,
                                tmdbName = title,
                                mediaType = mediaType,
                                episodes = fresh,
                            )
                        )
                        fresh.forEach { claimedFileFids.add(it.fileFid) }
                    }
                } else {
                    val topFiles = listDirFn(item.fid)
                        .filter { it.isMedia || it.isArchive }
                        .map {
                            ScrapeService.FileInput(
                                fid = it.fid,
                                name = it.name,
                                dirHint = item.name,
                            )
                        }
                    val subFiles = MediaTreeWalker.collect(item.fid, listDirFn)
                    val inputs = (topFiles + subFiles).distinctBy { it.fid }
                    val seasonNum = svc?.resolveSeason(item.name, tmdbId, mediaType) ?: 1
                    val storedEps = episodesForClaim(inputs, mediaType, svc, seasonNum)
                    store.saveSeries(
                        ScrapeStore.SeriesBinding(
                            dirFid = item.fid,
                            dirName = item.name,
                            mediaType = mediaType,
                            tmdbId = tmdbId,
                            tmdbName = title,
                            season = if (seasonNum != 1) seasonNum else null,
                            confidence = 1f,
                            manual = true,
                            updatedAt = now,
                            sourceId = item.sourceId,
                            episodes = storedEps,
                        )
                    )
                    inputs.forEach { claimedFileFids.add(it.fid) }
                }
            }

            otherMedia.remove(item.fid)
            claimedFileFids.forEach { otherMedia.remove(it) }

            return JSONObject().apply {
                put("ok", true)
            }.toString()
        }

        private fun fail(message: String): String = JSONObject().apply {
            put("ok", false)
            put("error", message)
        }.toString()
    }
}
