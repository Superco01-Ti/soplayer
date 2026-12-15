package app.soplayer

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
    /** 在线源客户端（荐片）——懒加载，只有用户切到在线源才构造。 */
    private val jianPian by lazy { JianPianClient(viewModel.getApplication()) }

    /**
     * 外部源列表（WebDAV / SMB）。
     *
     * 网盘页的「存储源」区要列出夸克之外的源。夸克本身不在这里 ——
     * 它是内置的、永远在，单独由 [account] 描述。
     */
    fun sources(): String = runCatching {
        val store = ExternalSourceStore(viewModel.getApplication())
        val list = store.all()
        JSONObject().apply {
            put("ok", true)
            /*
             * 加密存储是否解不开。
             *
             * 换机 / 恢复备份 / 系统升级后 Keystore 密钥可能失效，
             * 那时账号配置读不出来。页面据此提示「配置读取失败，
             * 需要重新添加」，而不是让用户看到空列表以为配置丢了。
             */
            put("decryptFailed", store.decryptFailed)
            put("items", JSONArray().also { arr ->
                list.forEach { a ->
                    arr.put(JSONObject().apply {
                        put("id", a.id)
                        put("kind", a.kind.name.lowercase())
                        put("displayName", a.displayName)
                        put("baseUrl", a.baseUrl)
                        put("enabled", a.enabled)
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * TMDB 图片的完整地址。
     *
     * 页面拿到的是 `posterPath`（形如 `/abc.jpg`），要拼成完整 URL 才能当
     * `background-image`。尺寸按设计稿需要分两档：
     * 海报窄图 w342、详情页大图 w780。
     */
    fun imageUrl(path: String, size: String): String {
        if (path.isBlank()) return ""
        val s = when (size) {
            "big" -> "w780"
            "backdrop" -> "w1280"
            else -> "w342"
        }
        return "https://image.tmdb.org/t/p/$s${if (path.startsWith("/")) path else "/$path"}"
    }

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
            excludeSourceIds = hiddenSourceIds(),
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
            excludeSourceIds = hiddenSourceIds(),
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
                /*
                 * 季集列表：详情页的选集区靠它渲染。
                 *
                 * ## 为什么必须给
                 *
                 * 设计稿详情页的选集区是写死的假集数（「第 1 期 · 选人环节 上」）。
                 * 不给真实季集，用户看到的永远是设计稿那几条假数据 ——
                 * 而真实作品可能有 124 集。
                 *
                 * 结构：providers[] → seasons[] → episodes[]
                 * （provider 是「从哪个源播」，同一源多个目录已合并）
                 */
                put("providers", JSONArray().also { parr ->
                    w.seasonGroups().forEach { sg ->
                        parr.put(JSONObject().apply {
                            put("provider", sg.source.provider)
                            put("dirName", sg.source.dirName)
                            put("episodeCount", sg.source.episodeCount)
                            put("seasons", JSONArray().also { sarr ->
                                sg.seasons.forEach { se ->
                                    sarr.put(JSONObject().apply {
                                        put("season", se.season)
                                        put("episodes", JSONArray().also { earr ->
                                            se.episodes.forEach { ep ->
                                                earr.put(JSONObject().apply {
                                                    put("episode", ep.episode)
                                                    put("title", ep.title ?: "")
                                                    put("variants", JSONArray().also { varr ->
                                                        ep.variants.forEach { v ->
                                                            varr.put(JSONObject().apply {
                                                                put("fileFid", v.fileFid)
                                                                put("fileName", v.fileName)
                                                                /*
                                                                 * 质量标签要拼成人看的字符串。
                                                                 *
                                                                 * 不能直接 put(v.quality.toString()) ——
                                                                 * 那是 data class 的调试输出
                                                                 * （`QualityTags(resolution=4K, hdr=null, …)`），
                                                                 * 塞进界面就是一串代码。
                                                                 * 只取分辨率 + HDR，拼成「4K · 杜比视界」。
                                                                 */
                                                                val qParts = mutableListOf<String>()
                                                                v.quality.resolution?.let { qParts.add(it) }
                                                                v.quality.hdr?.let { qParts.add(it) }
                                                                put("quality", qParts.joinToString(" · "))
                                                                put("isArchive", v.isArchive)
                                                            })
                                                        }
                                                    })
                                                })
                                            }
                                        })
                                    })
                                }
                            })
                        })
                    }
                })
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
            excludeSourceIds = hiddenSourceIds(),
        )
        JSONObject().apply {
            put("ok", true)
            put("items", cat.others.take(limit).toJsonArray())
            put("total", cat.others.size)
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 本机音视频列表（MediaStore）。
     *
     * 未授权时返回 `needPermission: true` —— 页面据此显示「授权后才能列出」
     * 并调 `AndroidBridge.requestLocalMediaPermission()` 弹系统授权框。
     */
    fun localMedia(): String = runCatching {
        val ctx: android.content.Context = viewModel.getApplication()
        if (!LocalMedia.hasPermission(ctx)) {
            return@runCatching JSONObject().apply {
                put("ok", true)
                put("needPermission", true)
                put("items", JSONArray())
            }.toString()
        }
        val items = LocalMedia.list(ctx)
        JSONObject().apply {
            put("ok", true)
            put("needPermission", false)
            put("items", JSONArray().also { arr ->
                items.forEach { m ->
                    arr.put(JSONObject().apply {
                        put("uri", m.uri)
                        put("name", m.name)
                        put("durationMs", m.durationMs)
                        put("sizeBytes", m.sizeBytes)
                        put("mime", m.mime)
                        put("isVideo", m.isVideo)
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 「其他视频」里被用户降级过来的条目（[OtherMediaStore]）。
     *
     * 和 [others] 的区别：
     * · [others] 是聚合出来的「没认出来的影视」—— 刮削时就没匹配上
     * · 这个是**用户主动降级**的：作品页点「其他」剥掉影视信息挪过来
     *
     * 用户能在「其他视频」里长按某条 → 认领成影视（见 CorrectService.claimFromOther）。
     */
    fun otherMedia(): String = runCatching {
        val scrape = viewModel.scrape
        val store = scrape.otherMedia
        if (!store.hasPersistedFile() && !scrape.driveIndex.isEmpty()) {
            LibraryScanner.rebuildOtherFromIndex(
                idx = scrape.driveIndex,
                store = scrape.store,
                dest = store,
                sourceId = SourceRegistry.QUARK_ID,
            )
        }
        val alive = scrape.library.aliveSourceIds
        /*
         * 这个接口不走 buildCatalog，所以拿不到它的 excludeSourceIds ——
         * 这里得自己叠加同一份隐藏口径，否则首页「其他」rail 里的
         * 夸克条目在退出登录后照样显示（catalog 藏了、这里没藏）。
         * 数据一条不删，重新登录 visible 自然恢复。
         */
        val hidden = hiddenSourceIds()
        val visible = store.all().let { list ->
            list.filter { (alive == null || it.sourceId in alive) && it.sourceId !in hidden }
        }
        JSONObject().apply {
            put("ok", true)
            put("items", JSONArray().also { arr ->
                visible.forEach { it ->
                    arr.put(JSONObject().apply {
                        put("fid", it.fid)
                        put("name", it.name)
                        put("parentFid", it.parentFid)
                        put("sourceId", it.sourceId)
                        put("isDir", it.isDir)
                        put("size", it.size)
                        put("addedAt", it.addedAt)
                    })
                }
            })
            put("total", visible.size)
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 把目录条目包成列表响应的 JSON。
     *
     * 真正的 API 调用在 [WebBridge.listDir] 那边的协程里做 ——
     * 列目录是网络往返 + 挂起函数，而这层是同步的纯数据转换。
     */
    fun dirJson(fid: String, sourceId: String, entries: List<DriveEntry>): String =
        JSONObject().apply {
            put("ok", true)
            put("fid", fid)
            put("sourceId", sourceId)
            put("entries", JSONArray().also { arr ->
                entries.forEach { e -> arr.put(e.toJson()) }
            })
        }.toString()

    /**
     * 首页 hero「继续观看」。
     *
     * ## 怎么算出来的
     *
     * 没有专门的「最近观看」表，所以从现有数据推导：
     *   1. 遍历媒体库里所有作品的每一集，读 `PlaybackProgress` 的进度
     *   2. 挑「有进度、没看完」里最靠后的一集
     *   3. 一部都没看过时退回媒体库第一部剧集（让 hero 有内容，不是空白）
     *
     * ## 为什么不用「最近修改时间」
     *
     * `PlaybackProgress` 只存了 position/duration，没有时间戳。
     * 加时间戳要改它的存储格式（老用户的记录会读不出来），
     * 而这里的目的只是「给个接着看的入口」，按集号倒序挑一集就够用了。
     * 真要精确的「上次看到」，等以后给进度表加时间戳再做。
     */
    fun hero(): String = runCatching {
        val scrape = viewModel.scrape
        val cat = scrape.library.buildCatalog(
            bindings = scrape.store.allSeries(),
            files = scrape.store.allFiles(),
            excludeSourceIds = hiddenSourceIds(),
        )
        val app: android.content.Context = viewModel.getApplication()
        val all = cat.tvShows + cat.movies + cat.variety
        if (all.isEmpty()) {
            return@runCatching JSONObject().apply { put("ok", false) }.toString()
        }

        // 找出进度最多的那一集
        var bestWork: MediaLibrary.Work? = null
        var bestPos = 0L
        var bestDur = 0L
        var bestEp = 0

        for (w in all) {
            for (se in w.seasonGroups()) {
                for (ep in se.seasons.flatMap { it.episodes }) {
                    for (v in ep.variants) {
                        val pos = PlaybackProgress.positionOf(app, v.fileFid)
                        if (pos <= 0) continue
                        val dur = PlaybackProgress.durationOf(app, v.fileFid)
                        if (dur > 0 && PlaybackProgress.isFinished(app, v.fileFid)) continue
                        if (pos > bestPos) {
                            bestPos = pos
                            bestDur = dur
                            bestEp = ep.episode
                            bestWork = w
                        }
                    }
                }
            }
        }

        // 一部都没看过 → 用第一部剧集兜底（hero 不至于空）
        val work = bestWork ?: cat.tvShows.firstOrNull() ?: all.first()
        JSONObject().apply {
            put("ok", true)
            put("tmdbId", work.tmdbId)
            put("title", work.meta.title)
            put("originalTitle", work.meta.originalTitle)
            put("backdropPath", work.meta.backdropPath ?: work.meta.posterPath ?: "")
            put("year", work.meta.year ?: 0)
            put("episodeCount", work.meta.episodeCount ?: 0)
            put("voteAverage", work.meta.voteAverage)
            put("overview", work.meta.overview)
            put("resumeEpisode", bestEp)
            put("positionMs", bestPos)
            put("durationMs", bestDur)
            put("hasProgress", bestWork != null)
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 详情页选集的播放进度（按 fid 批量查）。
     *
     * 页面把当前作品所有集/版本的 fileFid 传进来，这里从
     * [PlaybackProgress] 读 position/duration/finished，返回百分比。
     * 剧集/综艺用它显示每集进度，电影不需要（页面不会调）。
     */
    fun progresses(fidsJson: String): String = runCatching {
        val app: android.content.Context = viewModel.getApplication()
        val arr = org.json.JSONArray(fidsJson)
        JSONObject().apply {
            put("ok", true)
            put("items", org.json.JSONArray().also { out ->
                for (i in 0 until arr.length()) {
                    val fid = arr.optString(i, "")
                    if (fid.isEmpty()) continue
                    val pos = PlaybackProgress.positionOf(app, fid)
                    val dur = PlaybackProgress.durationOf(app, fid)
                    val finished = PlaybackProgress.isFinished(app, fid)
                    val percent = when {
                        finished -> 100
                        dur > 0 -> ((pos * 100) / dur).toInt().coerceIn(0, 99)
                        else -> 0
                    }
                    out.put(JSONObject().apply {
                        put("fid", fid)
                        put("percent", percent)
                        put("positionMs", pos)
                        put("durationMs", dur)
                        put("finished", finished)
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 拉某一季的单集命名 + 剧照（**异步**）。
     *
     * ## 为什么必须单独拉
     *
     * `EpisodeGroup.title` / `stillPath` 在绑定表里是**空的** ——
     * 注释写得很清楚：「异步补（详情页打开时按季拉），不落绑定表，
     * 几百集 × 标题会让 scrape_bindings.json 膨胀到几 MB」。
     *
     * 所以直接读 catalog 拿到的集名永远是 null，不是数据没有，
     * 而是**还没补**。这里补上，流程和 `WorkDetailPage` 完全一致：
     *
     *   ① 先查 [EpisodeInfoStore] 缓存（磁盘，按 tmdbId+season）
     *   ② 没命中才走 `TmdbClient.seasonEpisodes` 网络
     *   ③ 拉到的三件套（集号/集名/剧照）写回缓存
     *
     * 只存三件套是有意的：整条 EpisodeInfo 序列化会让缓存涨好几倍。
     */
    suspend fun loadSeason(tmdbId: Int, season: Int): String = runCatching {
        val scrap = viewModel.scrape
        val cache = scrap.episodeInfos

        // ① 缓存命中直接用
        val cached = cache.get(tmdbId, season)
        if (cached != null) {
            return@runCatching JSONObject().apply {
                put("ok", true)
                put("tmdbId", tmdbId)
                put("season", season)
                put("source", "cache")
                put("episodes", JSONArray().also { arr ->
                    cached.forEach { e ->
                        arr.put(JSONObject().apply {
                            put("number", e.number)
                            put("name", e.name)
                            put("stillUrl", e.stillPath?.let { TmdbClient.IMG_STILL + it } ?: "")
                        })
                    }
                })
            }.toString()
        }

        // ② 走网络
        val tmdb = scrap.tmdb
            ?: return@runCatching JSONObject().apply {
                put("ok", false)
                put("error", "还没配置 TMDB 凭证")
            }.toString()

        val fresh = tmdb.seasonEpisodes(tmdbId, season)

        // ③ 写回缓存（只存三件套）
        runCatching {
            cache.put(tmdbId, season, fresh.map { Triple(it.number, it.name, it.stillPath) })
        }

        JSONObject().apply {
            put("ok", true)
            put("tmdbId", tmdbId)
            put("season", season)
            put("source", "network")
            put("episodes", JSONArray().also { arr ->
                fresh.forEach { e ->
                    arr.put(JSONObject().apply {
                        put("number", e.number)
                        put("name", e.name)
                        put("stillUrl", e.stillUrl ?: "")
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /** 列目录失败的响应。 */
    fun dirError(message: String): String = JSONObject().apply {
        put("ok", false)
        put("error", message)
    }.toString()

    /**
     * 转存页上下文（save.html）。
     *
     * ## 设计稿的问题
     *
     * 整页写死：「伟大的长征 2026 全60集 4K 珍藏版」「128.5 GB」
     * 「24 个文件夹」「38 个文件」「剧集/电影/纪录片」三个假文件夹。
     * 真机上转存任何东西都显示这部片子。
     *
     * ## 真实数据
     *
     * 文件来自 [AppViewModel.pendingSave]（用户点转存时写入），
     * 文件夹来自真实的 `quark.listAll`（和 FolderPickerSheet 同一个 API）。
     */
    fun saveContext(): String = runCatching {
        val p = viewModel.pendingSave
        JSONObject().apply {
            put("ok", true)
            if (p == null) {
                put("hasPending", false)
            } else {
                put("hasPending", true)
                put("entryName", p.entryName)
                put("sizeBytes", p.sizeBytes)
                put("originLabel", p.originLabel)
                /*
                 * 分享链接是转存的命根子：没有它就没法逐级浏览、
                 * 也没法转存。搜索结果里个别条目是无效的（上游给的
                 * 链接打不开），前端据此显示明确提示，不让用户
                 * 对着一个永远转不了的面板干瞪眼。
                 */
                put("shareUrl", p.shareUrl)
                put("sourceFid", p.sourceFid)
                put("valid", p.shareUrl.isNotBlank())
            }
            /*
             * 当前选中的目标目录。
             *
             * 页面底部「转存到 XX ›」要显示真实目录名，点它跳网盘那一层。
             * 早先页面只能拿到 entryName，目标路径是设计稿写死的假值。
             *
             * fid="0" 是网盘根目录，名字用「我的网盘」（夸克根目录本身没有名字）。
             */
            val targetFid = viewModel.saveTargetFid
            val targetName = viewModel.saveTargetName
            put("target", JSONObject().apply {
                put("fid", targetFid)
                put("name", targetName.ifBlank { if (targetFid == "0") "我的网盘" else targetFid })
                put("href", "drive-files.html?src=quark&fid=$targetFid")
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 转存目标：真实的网盘文件夹列表（只列目录）。
     *
     * 和 `FolderPickerSheet` 用同一个 API（`quark.listAll`），
     * 所以两个入口看到的是同一份目录。
     */
    suspend fun saveFolders(fid: String): String = runCatching {
        val store = CookieStore(viewModel.getApplication())
        val all = QuarkApi().listAll(store.cookie, fid)
        /*
         * 记录当前目标目录 —— 页面底部「转存到 XX ›」靠它显示真实路径，
         * 执行转存时也用它当 toPdirFid。
         */
        val dirs = all.filter { it.isDir }.sortedBy { it.name.lowercase() }
        JSONObject().apply {
            put("ok", true)
            put("fid", fid)
            put("items", JSONArray().also { arr ->
                dirs.forEach { e ->
                    arr.put(JSONObject().apply {
                        put("fid", e.fid)
                        put("name", e.name)
                        put("itemCount", e.itemCount)
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 转存结果 → JSON。
     *
     * 成功给 `savedName` + 目标路径（页面切 done 态显示「已存到 XX」）；
     * 失败给 `error`（页面切 failed 态显示真实原因）。
     */
    fun saveResult(savedName: String?, targetFid: String, targetName: String): String =
        JSONObject().apply {
            if (savedName != null) {
                put("ok", true)
                put("savedName", savedName)
                put("target", JSONObject().apply {
                    put("fid", targetFid)
                    put("name", targetName.ifBlank { if (targetFid == "0") "我的网盘" else targetFid })
                    put("href", "drive-files.html?src=quark&fid=$targetFid")
                })
            } else {
                put("ok", false)
                put("error", "转存失败")
            }
        }.toString()

    fun saveError(message: String): String = JSONObject().apply {
        put("ok", false)
        put("error", message)
    }.toString()

    /**
     * 分享目录内容 → JSON（分享浏览页用）。
     *
     * ## 这页和「我的网盘」差在哪
     *
     * 分享里的东西不属于用户：不能改名、不能删，视频要**先转存**
     * 才能正常播（直接拿分享里的 fid 取播放地址，服务端会回 500）。
     *
     * 所以每项都带 `savable`，页面据此决定显示「转存」还是「不可转存」。
     *
     * @param listing 分享某一层的目录内容
     * @param crumbs  当前路径（fid → 名字），页面顶栏显示、点上层能回退
     */
    fun shareListing(
        listing: DirListing,
        crumbs: List<Pair<String, String>>,
    ): String = JSONObject().apply {
        put("ok", true)
        put("fid", listing.parentFid)
        put("stoken", listing.stoken)
        put("items", JSONArray().also { arr ->
            listing.entries.forEach { e ->
                arr.put(JSONObject().apply {
                    put("fid", e.fid)
                    /*
                     * 转存凭证：多选框选中的条目要带着 fidToken 提交给
                     * saveShareEntries —— 缺它夸克会报「token校验异常」。
                     * 旧版只传 fid，单选走 onSaveShareEntry 时由原生
                     * 从 listing 反查所以没暴露；批量提交必须前端带上。
                     */
                    put("fidToken", e.fidToken)
                    put("name", e.name)
                    put("isDir", e.isDir)
                    put("isVideo", e.isVideo)
                    put("sizeBytes", e.size)
                    put("itemCount", e.itemCount)
                    /*
                     * 分享里的东西都要先转存才能用 —— 这是夸克的硬约束
                     * （直接拿分享 fid 取播放地址回 500，见 QuarkApi 注释）。
                     */
                    put("savable", true)
                })
            }
        })
        put("crumbs", JSONArray().also { arr ->
            crumbs.forEach { (fid, name) ->
                arr.put(JSONObject().apply {
                    put("fid", fid)
                    put("name", name)
                })
            }
        })
    }.toString()

    /** 重命名成功。 */
    fun renameResult(fid: String, newName: String): String = JSONObject().apply {
        put("ok", true)
        put("fid", fid)
        put("name", newName)
    }.toString()

    /** 重命名失败（弹层里显示原因，不关弹窗让用户能改）。 */
    fun renameError(message: String): String = JSONObject().apply {
        put("ok", false)
        put("error", message)
    }.toString()

    /**
     * 当前目录的面包屑（真实导航路径）。
     *
     * ## 为什么要单独给
     *
     * 设计稿的目录页把面包屑**写死**成「我的网盘 › 影视 › 伟大的长征
     * › 4K HDR 高码率」，靠 radio 切四档假路径（qv-root/movies/show/sub）。
     * 真实进哪个目录、路径有几级，只有 ViewModel 的 `driveCrumbs` 知道。
     *
     * 每项是 (fid, 名字)：页面点某一级能跳回那一层。
     */
    fun crumbs(): String = runCatching {
        JSONObject().apply {
            put("ok", true)
            put("items", JSONArray().also { arr ->
                viewModel.driveCrumbs.forEach { (fid, name) ->
                    arr.put(JSONObject().apply {
                        put("fid", fid)
                        put("name", name)
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 开发者模式：运行时快照 + 日志。
     *
     * ## 全部来自真实存储
     *
     * 设计稿 dev.html 预置了 6 条日志（`smb://nas.local/guest`、
     * `deepseek-chat`、`prefetch hit ratio=94.`）—— 全是编的。
     * 真实数据在 [DevMode] / [DevLog]：
     *   · 索引节点数、目录数、媒体文件数、索引文件大小
     *   · 上次同步距今多久、走的是全量还是增量
     *   · 绑定表条数、文件大小
     *   · 运行时日志（环形缓冲，最多 200 行）
     *
     * ## 采集是纯本地读
     *
     * `RuntimeSnapshot.capture` 只读本地文件与内存，不发网络 ——
     * 用户可能反复点刷新，诊断动作不能有副作用。
     */
    fun dev(): String = runCatching {
        val ctx: android.content.Context = viewModel.getApplication()
        val snap = RuntimeSnapshot.capture(ctx, viewModel.scrape)
        JSONObject().apply {
            put("ok", true)
            put("snapshot", JSONObject().apply {
                put("indexNodes", snap.indexNodes)
                put("indexDirs", snap.indexDirs)
                put("indexMediaFiles", snap.indexMediaFiles)
                put("indexBytes", snap.indexBytes)
                put("lastSyncedLabel", snap.lastSyncedLabel)
                put("seriesBindings", snap.seriesBindings)
                put("fileBindings", snap.fileBindings)
                put("bindingsBytes", snap.bindingsBytes)
                put("devMode", snap.devMode)
                put("persistLogs", snap.persistLogs)
                put("forceFull", snap.forceFull)
                put("forceIncremental", snap.forceIncremental)
                put("lastSyncMode", snap.lastSyncMode)
                put("lastSyncDetail", snap.lastSyncDetail)
            })
            put("logs", JSONArray().also { arr ->
                DevLog.tail(200).forEach { arr.put(it) }
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 开发者模式开关（写，通用）。
     *
     * ## 为什么必须有这条写通道（真机 bug）
     *
     * 设计稿 dev.html 用纯 CSS `:has(#xxx:checked)` 切换界面 ——
     * 点开关只是改了 DOM 里 checkbox 的 checked，从不通知原生。
     * 于是用户看着「开了」，返回主界面 WebView 重载 dev.html，
     * checkbox 回到未选中 —— 表现为「开了又自动关、状态存不住」。
     *
     * `DevHandlers.setConfig` 虽有写能力，但那是给 HTTP 调试接口用的，
     * 页面侧拿不到。这里补一条 JS → AndroidBridge → prefs 的写通道。
     *
     * ## 写口径只有一份
     *
     * 具体每个键怎么落盘（强制全量/增量互斥、关总开关时停日志落盘）
     * 全在 [DevMode.applySwitch]，和 HTTP 接口共用 ——
     * 这里只负责「把页面传来的 key 转给权威分派 + 回读最新快照」。
     *
     * @param key devMode / persistLogs / forceFullSync / forceIncremental
     */
    fun setDevSwitch(key: String, enabled: Boolean): String = runCatching {
        val ctx: android.content.Context = viewModel.getApplication()
        if (!DevMode.applySwitch(ctx, key, enabled)) {
            return JSONObject().put("ok", false).put("error", "未知配置项 $key").toString()
        }
        /* 回读最新值，让页面能确认互斥后的真实状态 */
        val dev = DevMode(ctx)
        JSONObject().apply {
            put("ok", true)
            put("updated", key)
            put("devMode", dev.enabled)
            put("persistLogs", dev.persistLogs)
            put("forceFullSync", dev.forceFullSync)
            put("forceIncremental", dev.forceIncremental)
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 设置页的全部状态。
     *
     * ## 每一项都对应真实存储，没有默认假值
     *
     * 设计稿设置页写死了「已用 128 MB · 上限 1.0 GB」「已配置 · 上次测试通过」
     * 「SoPlayer 1.8.0」—— 全是占位。这里逐项换成真值：
     *
     * | 界面项 | 真实来源 |
     * |---|---|
     * | 版本号 | `BuildConfig.VERSION_NAME` |
     * | 播放缓存 | `PlayCache.usedBytes` / `capacityBytes` |
     * | TMDB 凭证 | `ScrapeConfig.authKind()`（null=未配）|
     * | AI 功能 | `AiConfig.isReady` / `lastTestOk` / `lastTestAt` |
     * | 云解压自动清理 | `ArchiveConfig.autoCleanOnStart` |
     *
     * ## 为什么把「上次测试」也带上
     *
     * 光有「已配置」不够 —— 用户配错了 key 也是「已配置」。
     * `lastTestOk` 才是「真的能用」的证据。
     */
    fun settings(): String = runCatching {
        val ctx: android.content.Context = viewModel.getApplication()
        val scrapeCfg = ScrapeConfig(ctx)
        val aiCfg = AiConfig(ctx)
        val archiveCfg = ArchiveConfig(ctx)
        val authKind = scrapeCfg.authKind()

        JSONObject().apply {
            put("ok", true)

            put("version", BuildConfig.VERSION_NAME)
            put("debug", BuildConfig.DEBUG)

            put("cache", JSONObject().apply {
                /* 网盘 Range 缓存 + 在线 HLS 分片缓存，用户清缓存时一起清 */
                val used = PlayCache.usedBytes(ctx) + HlsProxy.usedBytes(ctx)
                put("usedBytes", used)
                put("capacityBytes", PlayCache.capacityBytes(ctx))
                put("usedText", PlayCache.formatSize(used))
                put("capacityText", PlayCache.formatSize(PlayCache.capacityBytes(ctx)))
            })

            put("tmdb", JSONObject().apply {
                put("configured", authKind != null)
                put("kind", authKind?.name?.lowercase() ?: "")
                put("kindLabel", authKind?.label ?: "")
            })

            put("ai", JSONObject().apply {
                put("ready", aiCfg.isReady)
                put("provider", aiCfg.currentProvider.name.lowercase())
                put("protocol", aiCfg.protocol.name.lowercase())
                put("model", aiCfg.model)
                put("lastTestOk", aiCfg.lastTestOk)
                put("lastTestMessage", aiCfg.lastTestMessage)
                put("lastTestAt", aiCfg.lastTestAt)
            })

            put("archive", JSONObject().apply {
                put("autoCleanOnStart", archiveCfg.autoCleanOnStart)
                put("dirName", ArchiveConfig.DIR_NAME)
            })

            /*
             * 识别方式（原生 / AI）。
             *
             * 从媒体库刮削面板搬到设置页后，这里是它的权威读数。
             * 媒体库点刮削时读同一个持久化值（ScrapeMode.load），
             * 两处不会出现"设置选了 AI、刮削还是原生"的错位。
             */
            put("scrapeMode", ScrapeMode.load(ctx).id)
        }.toString()
    }.getOrElse { err(it) }

    /** 设置识别方式（原生 native / AI ai）。设置页单选调用。 */
    fun saveScrapeMode(id: String): String = runCatching {
        val mode = ScrapeMode.of(id)
        ScrapeMode.save(viewModel.getApplication(), mode)
        JSONObject().apply {
            put("ok", true)
            put("mode", mode.id)
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 设置「启动时清理旧解压副本」。
     *
     * ## 为什么必须能写（真机缺陷）
     *
     * 开关状态早就通过 [settings] 读出来了，页面也把它画成了开关 ——
     * **但切了不保存**：`#sw-clean` 只有回显、没有 change 监听，
     * 用户以为开了，重启后还是旧值。
     *
     * ## 清理的是哪些文件
     *
     * 只删账本里记录的、由本 App 云解压产生的那批
     * （见 [ArchiveService.cleanAll]）——
     * 不删 `SoPlay云解压` 目录本身，不碰任何用户自己的文件。
     *
     * @param enabled 开 / 关
     */
    fun saveAutoClean(enabled: Boolean): String = runCatching {
        ArchiveConfig(viewModel.getApplication()).autoCleanOnStart = enabled
        JSONObject().apply {
            put("ok", true)
            put("autoCleanOnStart", enabled)
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 搜索结果 → JSON。
     *
     * 字段对齐真实的 [SearchHit]（title / shareUrl / shareId / curated）。
     * 设计稿里的 `.hit` 还有「62 个文件 · 218 GB」这类副信息 ——
     * 那是打开分享之后才知道的，搜索结果里没有，页面按需隐藏。
     */
    // ---------------------------------------------------------------- 在线源（荐片）

    /** 在线源搜索：返回作品列表（不带画质字段——该站数据层没有）。 */
    suspend fun onlineSearch(keyword: String): String = runCatching {
        val works = jianPian.search(keyword)
        JSONObject().apply {
            put("ok", true)
            put("keyword", keyword)
            put("works", JSONArray().also { arr ->
                works.forEach { w ->
                    arr.put(JSONObject().apply {
                        put("id", w.id)
                        put("title", w.title)
                        put("kind", w.kind)
                        put("year", w.year)
                        put("area", w.area)
                        put("language", w.language)
                        put("score", w.score)
                        put("posterUrl", w.posterUrl)
                        put("backdropUrl", w.backdropUrl)
                        put("remarks", w.remarks)
                        put("synopsis", w.synopsis)
                        put("heatScore", w.heatScore)
                        put("classes", JSONArray().also { a -> w.classes.forEach { a.put(it) } })
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 取作品的**完整**集列表。
     *
     * `playback-manifest` 会把集列表截断（实测：204 集的剧只给 100 条，
     * 同时带 `episodes_truncated=true` 与 `episode_total`）。截断时改用
     * `episodes` 分页接口按首条线路拉全 —— 两边的 key/index/name 语义一致
     * （实测 index 都是 0 基、key 都是 1 基字符串），合并后可直接用于播放。
     *
     * 三处调用（选集面板 / 播放器内切集 / 详情页集名）必须共用这一份，
     * 各写一遍必然有地方忘了补全。
     */
    private suspend fun fullEpisodes(workId: String, m: JSONObject): List<JSONObject> {
        val eps = m.optJSONArray("episodes")
        val epList = mutableListOf<JSONObject>()
        if (eps != null) for (i in 0 until eps.length()) epList.add(eps.getJSONObject(i))
        val total = m.optInt("episode_total", epList.size)
        val lines = m.optJSONArray("lines")
        if (total <= epList.size || lines == null || lines.length() == 0) return epList
        val lineKey = lines.optJSONObject(0)?.optString("key").orEmpty()
        if (lineKey.isBlank()) return epList
        val pageSize = 200
        val full = mutableListOf<JSONObject>()
        var page = 1
        /* 安全闸门：单作品最多拉 20 页（约 4000 集），防异常响应导致死循环 */
        while (page <= 20) {
            val batch = jianPian.episodes(workId, lineKey, page, pageSize)
            if (batch.isEmpty()) break
            batch.forEach { e ->
                full.add(JSONObject().apply {
                    put("key", e.key)
                    put("index", e.index)
                    put("name", e.name)
                })
            }
            if (full.size >= total || batch.size < pageSize) break
            page += 1
        }
        return if (full.size > epList.size) full else epList
    }

    /** 在线源作品详情：剧集列表 + 线路列表（电影集数为 1）。 */
    suspend fun onlineManifest(workId: String): String = runCatching {
        val m = jianPian.manifest(workId)
        val lines = m.optJSONArray("lines")
        val lineList = mutableListOf<JSONObject>()
        if (lines != null) for (i in 0 until lines.length()) lineList.add(lines.getJSONObject(i))
        val epList = fullEpisodes(workId, m)
        val total = m.optInt("episode_total", epList.size)
        JSONObject().apply {
            put("ok", true)
            put("workId", workId)
            put("episodeTotal", if (total > 0) total else epList.size)
            put("lines", JSONArray().also { arr -> lineList.forEach { arr.put(it) } })
            put("episodes", JSONArray().also { arr -> epList.forEach { arr.put(it) } })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 在线源播放：取直链并构造 PlaySession 交给统一播放器。
     *
     * 同时写一条个人观看记录（[OnlineHistory]）—— 这是「在线播放历史」页的
     * 数据来源。只记用户自己播过的作品元数据，不碰任何推荐内容。
     */
    suspend fun playOnline(
        workId: String, episodeIndex: Int, lineKey: String, title: String,
        kind: String = "series", year: Int = 0, area: String = "",
        posterUrl: String = "", score: Int = 0,
        language: String = "", synopsis: String = "", backdropUrl: String = "",
        heatScore: Int = 0, classes: List<String> = emptyList(),
        credits: List<OnlineCredit> = emptyList(), epTotal: Int = 0,
        /** 整部剧的集列表 JSON（[{index,name}]），用于播放器内切集。空则不带列表。 */
        episodesJson: String = "[]",
        /** 从详情页进播放：返回时要退回详情而不是搜索页。 */
        fromDetail: Boolean = false,
    ): String = runCatching {
        val pb = jianPian.mediaAccess(workId, episodeIndex, lineKey)
        if (pb.url.isBlank()) throw IllegalStateException("没拿到播放地址")
        val isHls = pb.url.contains(".m3u8", true) || pb.protocol.equals("hls", true)
        val app: android.content.Context = viewModel.getApplication()
        /* 整部剧的集列表 → 播放器选集面板（在线源没有网盘目录可列） */
        val embedded = runCatching {
            val arr = org.json.JSONArray(episodesJson)
            (0 until arr.length()).mapNotNull { i ->
                val e = arr.optJSONObject(i) ?: return@mapNotNull null
                val idx = e.optInt("index")
                val epFid = "jp:$workId:$idx"
                Playlist.Item(
                    fid = epFid,
                    name = e.optString("name").ifBlank { "第${idx + 1}集" },
                    progressMs = PlaybackProgress.positionOf(app, epFid),
                    durationMs = PlaybackProgress.durationOf(app, epFid),
                    finished = PlaybackProgress.isFinished(app, epFid),
                )
            }.ifEmpty { null }
        }.getOrNull()
        val session = PlaySession(
            mediaUrl = pb.url,
            cookie = "",
            isHls = isHls,
            durationMs = 0L,
            width = 0,
            height = 0,
            fid = "jp:$workId:$episodeIndex",
            /* 在线源直连 m3u8，不能走为夸克设计的 LocalMediaProxy。 */
            directPlay = true,
            fileName = title,
            sourceId = SourceRegistry.ONLINE_ID,
            embeddedPlaylist = embedded,
            /* 在线源海报完整 URL：通知/灵动岛要用，绑定表里查不到。 */
            posterUrl = posterUrl,
        )
        /* 记一条个人历史（按 workId 去重，保留最新元数据） */
        OnlineHistory.record(
            viewModel.getApplication(), workId, title, kind, year, area, posterUrl, score,
            language, synopsis, backdropUrl, heatScore, classes, credits, epTotal,
        )
        viewModel.goPlay(
            session, title,
            PlayOrigin.FromOnline(
                workId = workId,
                back = if (fromDetail) Screen.OnlineDetail(workId) else null,
            ),
        )
        JSONObject().put("ok", true).toString()
    }.getOrElse { err(it) }

    /**
     * 播放器内切集：给定 workId + 集号，重建一个完整的在线播放会话。
     *
     * 元数据从本地观看记录读（不联网补），集列表和线路从 manifest 拿 ——
     * 全程匿名，不碰用户个人信息。
     */
    suspend fun playOnlineByIndex(workId: String, episodeIndex: Int): String = runCatching {
        val app: android.content.Context = viewModel.getApplication()
        val w = OnlineHistory.find(app, workId)
            ?: return@runCatching JSONObject().put("ok", false).put("error", "没有这条记录").toString()
        val m = jianPian.manifest(workId)
        val line = m.optJSONArray("lines")?.optJSONObject(0)?.optString("key").orEmpty()
            .ifBlank { "default" }
        /* 用补全后的集列表：manifest 会截断，切集后面板否则又只剩前 100 集 */
        val arr = org.json.JSONArray()
        fullEpisodes(workId, m).forEach { e ->
            arr.put(org.json.JSONObject().apply {
                put("index", e.optInt("index"))
                put("name", e.optString("name"))
            })
        }
        val classes = w.optJSONArray("classes")?.let { a ->
            (0 until a.length()).map { a.optString(it) }
        }.orEmpty()
        val credits = w.optJSONArray("credits")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val c = a.optJSONObject(i) ?: return@mapNotNull null
                OnlineCredit(c.optString("name"), c.optString("role"), c.optInt("sortOrder"))
            }
        }.orEmpty()
        playOnline(
            workId = workId, episodeIndex = episodeIndex, lineKey = line,
            title = w.optString("title"), kind = w.optString("kind"),
            year = w.optInt("year"), area = w.optString("area"),
            posterUrl = w.optString("posterUrl"), score = w.optInt("score"),
            language = w.optString("language"), synopsis = w.optString("synopsis"),
            backdropUrl = w.optString("backdropUrl"), heatScore = w.optInt("heatScore"),
            classes = classes, credits = credits,
            epTotal = w.optInt("epTotal"), episodesJson = arr.toString(),
            fromDetail = true,
        )
    }.getOrElse { err(it) }

    /**
     * 在线播放历史列表（个人观看记录）。
     *
     * 只从 [OnlineHistory] 读用户播过的作品；每集进度从 [PlaybackProgress]
     * 按 `jp:{workId}:` 前缀汇总，不另存副本。
     */
    fun onlineHistory(): String = runCatching {
        val app: android.content.Context = viewModel.getApplication()
        val works = OnlineHistory.load(app)
        JSONObject().apply {
            put("ok", true)
            put("works", JSONArray().also { arr ->
                works.forEach { w ->
                    val workId = w.optString("workId")
                    val eps = PlaybackProgress.onlineWorkProgress(app, workId)
                    val watched = eps.filter { it.finished || it.positionMs > 0L }
                    val totalMin = watched.sumOf {
                        (if (it.finished) it.durationMs else it.positionMs) / 60_000L
                    }
                    arr.put(JSONObject().apply {
                        put("workId", workId)
                        put("title", w.optString("title"))
                        put("kind", w.optString("kind"))
                        put("year", w.optInt("year"))
                        put("area", w.optString("area"))
                        put("posterUrl", w.optString("posterUrl"))
                        put("score", w.optInt("score"))
                        /* 真实总集数取播放时存下的 manifest 集数；没存过才退化成已看集数 */
                        put("epTotal", w.optInt("epTotal").takeIf { it > 0 } ?: eps.size)
                        put("epWatched", watched.size)
                        put("minutes", totalMin)
                        put("hasProgress", watched.isNotEmpty())
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /** 在线详情的 TMDB 匹配缓存（按 workId，进程内即可）。 */
    private val onlineTmdbCache = java.util.concurrent.ConcurrentHashMap<String, TmdbClient.Detail?>()

    /**
     * 用 jianpian 的片名/年份去匹配 TMDB，取回海报墙/多张头图/演职员头像。
     *
     * ## 为什么匹配要严
     *
     * 错配比不配更糟 —— 海报张冠李戴，用户一眼就看出不对。
     * 判据：中文/原文标题归一后相等（或包含），且年份差 ≤1。
     * 没配 TMDB 凭证 / 没匹配上 → 返回 null，页面用 jianpian 自己的图兜底。
     */
    private suspend fun resolveTmdbDetail(
        workId: String, title: String, year: Int, kind: String,
    ): TmdbClient.Detail? {
        if (onlineTmdbCache.containsKey(workId)) return onlineTmdbCache[workId]
        val tmdb = viewModel.scrape.tmdb ?: return null
        val isTv = kind != "movie"
        val candidates = runCatching {
            tmdb.searchBothLanguages(query = title, tv = isTv, year = year.takeIf { it > 0 })
        }.getOrDefault(emptyList())
        if (candidates.isEmpty()) {
            onlineTmdbCache[workId] = null
            return null
        }
        fun normalize(s: String) = s.trim().lowercase()
            .replace(Regex("[\\s:：·・\\-—_（）()《》]"), "")
        val wanted = normalize(title)
        val best = candidates.firstOrNull { c ->
            val nameOk = normalize(c.localizedName) == wanted ||
                normalize(c.originalName) == wanted ||
                normalize(c.originalName).contains(wanted) ||
                wanted.contains(normalize(c.originalName))
            val yearOk = c.year == null || year <= 0 || kotlin.math.abs(c.year - year) <= 1
            nameOk && yearOk
        }
        val detail = if (best != null) {
            runCatching { tmdb.detail(best.id, best.mediaType) }.getOrNull()
        } else null
        onlineTmdbCache[workId] = detail
        return detail
    }

    /**
     * 在线作品详情：作品元数据（本地记录）+ 每集进度（精确到分钟）。
     * 集名从 jianpian manifest 取 —— 只有用户点进详情时才调，低频。
     */
    suspend fun onlineWorkDetail(workId: String): String = runCatching {
        val app: android.content.Context = viewModel.getApplication()
        val w = OnlineHistory.find(app, workId)
            ?: return@runCatching JSONObject().put("ok", false).put("error", "没有这条观看记录").toString()
        val progress = PlaybackProgress.onlineWorkProgress(app, workId).associateBy { it.index }
        /*
         * 详情字段（演职员/标签/横版剧照/热度/简介）只在作品详情接口给，
         * 搜索结果里是 null。这里是匿名端点，不碰登录、不上传个人信息。
         * 取不到就退化用本地记录里播放时存的字段。
         */
        val detail = runCatching { jianPian.workDetail(workId) }.onFailure {
            android.util.Log.w("WebData", "在线详情补全失败 workId=$workId: ${it.message}")
        }.getOrNull()
        /* TMDB 匹配：海报墙/多张头图/演职员头像，与媒体库详情页一致 */
        val tmdb = resolveTmdbDetail(
            workId = workId,
            title = detail?.title?.ifBlank { null } ?: w.optString("title"),
            year = detail?.year?.takeIf { it > 0 } ?: w.optInt("year"),
            kind = detail?.kind?.ifBlank { null } ?: w.optString("kind"),
        )
        /* 集名从上游取（含被截断的长剧）；取不到就退化成「第 N 集」，不影响进度展示 */
        val names = runCatching {
            val m = jianPian.manifest(workId)
            fullEpisodes(workId, m).associate { e ->
                e.optInt("index") to e.optString("name").ifBlank { "第${e.optInt("index") + 1}集" }
            }
        }.getOrDefault(emptyMap())

        /*
         * 存量数据自愈：历史里海报为空（旧版本被空值覆盖过），
         * 进详情页拿到正确海报后写回去，历史卡片就恢复了。
         */
        val resolvedPoster = tmdb?.posterUrl?.ifBlank { null }
            ?: detail?.posterUrl?.ifBlank { null } ?: w.optString("posterUrl")
        if (resolvedPoster.isNotBlank() && w.optString("posterUrl").isBlank()) {
            OnlineHistory.record(
                app, workId, w.optString("title"), w.optString("kind"),
                w.optInt("year"), w.optString("area"), resolvedPoster, w.optInt("score"),
                w.optString("language"), w.optString("synopsis"),
                w.optString("backdropUrl"), w.optInt("heatScore"),
                w.optJSONArray("classes")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(),
                w.optJSONArray("credits")?.let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        val c = a.optJSONObject(i) ?: return@mapNotNull null
                        OnlineCredit(c.optString("name"), c.optString("role"), c.optInt("sortOrder"))
                    }
                }.orEmpty(),
                w.optInt("epTotal"),
            )
        }

        JSONObject().apply {
            put("ok", true)
            put("workId", workId)
            put("title", detail?.title?.ifBlank { null } ?: w.optString("title"))
            put("kind", detail?.kind?.ifBlank { null } ?: w.optString("kind"))
            put("year", detail?.year?.takeIf { it > 0 } ?: w.optInt("year"))
            put("area", detail?.area?.ifBlank { null } ?: w.optString("area"))
            put("language", detail?.language?.ifBlank { null } ?: w.optString("language"))
            /* 匹配到 TMDB 就用它的海报墙（与媒体库详情页一致），否则 jianpian 兜底 */
            put("tmdbId", tmdb?.id ?: 0)
            put("posterUrl", resolvedPoster)
            /* 头图轮换：TMDB 的 images（多张），退化到 jianpian 的横版剧照 */
            put("gallery", JSONArray().also { a ->
                val urls = tmdb?.galleryUrls?.filter { it.isNotBlank() }.orEmpty().ifEmpty {
                    listOfNotNull(detail?.backdropUrl?.ifBlank { null }
                        ?: w.optString("backdropUrl").ifBlank { null })
                }
                urls.forEach { a.put(it) }
            })
            put("backdropUrl", tmdb?.backdropUrl?.ifBlank { null }
                ?: detail?.backdropUrl?.ifBlank { null }
                ?: w.optString("backdropUrl").ifBlank { w.optString("posterUrl") })
            put("score", tmdb?.voteAverage?.takeIf { it > 0 }?.toString()
                ?: detail?.score?.takeIf { it > 0 }?.toString()
                ?: w.optString("score"))
            put("heatScore", detail?.heatScore?.takeIf { it > 0 } ?: w.optInt("heatScore"))
            /* 简介用 jianpian 自己的（Master 定）；TMDB overview 仅兜底 */
            put("synopsis", detail?.synopsis?.ifBlank { null }
                ?: w.optString("synopsis").ifBlank { null }
                ?: tmdb?.overview.orEmpty())
            put("classes", JSONArray().also { a ->
                (detail?.classes?.ifEmpty { null }
                    ?: w.optJSONArray("classes")?.let { arr ->
                        (0 until arr.length()).map { arr.optString(it) }
                    }.orEmpty()).forEach { a.put(it) }
            })
            put("credits", JSONArray().also { a ->
                /*
                 * 名单以 jianpian 为准（它给的演职员更全），TMDB 只用来补头像：
                 * 按名字匹配 TMDB cast，命中就带上 avatarUrl。导演用 TMDB.director
                 * 的名字匹配补头像。没匹配上 TMDB 时头像留空，前端回落首字。
                 */
                /* TMDB cast 是演员表（含头像路径），按名字建索引 */
                val avatarByName = tmdb?.cast?.associate { c -> c.name.trim() to (c.avatarUrl ?: "") }
                    .orEmpty().filter { it.value.isNotBlank() }
                (detail?.credits?.ifEmpty { null }
                    ?: w.optJSONArray("credits")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i ->
                            val c = arr.optJSONObject(i) ?: return@mapNotNull null
                            OnlineCredit(c.optString("name"), c.optString("role"), c.optInt("sortOrder"))
                        }
                    }.orEmpty()).forEach { c ->
                    a.put(JSONObject().apply {
                        put("name", c.name)
                        put("role", c.role)
                        put("sortOrder", c.sortOrder)
                        /* jianpian 名字 → TMDB cast 头像；导演 TMDB 没存头像，留空回落首字 */
                        put("avatarUrl", avatarByName[c.name.trim()].orEmpty())
                        put("character", "")
                    })
                }
            })
            put("episodes", JSONArray().also { arr ->
                progress.values.sortedBy { it.index }.forEach { ep ->
                    arr.put(JSONObject().apply {
                        put("index", ep.index)
                        put("name", names[ep.index] ?: "第${ep.index + 1}集")
                        put("positionMs", ep.positionMs)
                        put("durationMs", ep.durationMs)
                        put("finished", ep.finished)
                        put("watchedMinutes",
                            (if (ep.finished) ep.durationMs else ep.positionMs) / 60_000L)
                        put("totalMinutes", ep.durationMs / 60_000L)
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    fun searchJson(keyword: String, hits: List<SearchHit>): String =
        JSONObject().apply {
            put("ok", true)
            put("keyword", keyword)
            put("count", hits.size)
            put("hits", JSONArray().also { arr ->
                hits.forEach { h ->
                    arr.put(JSONObject().apply {
                        put("title", h.title)
                        put("shareUrl", h.shareUrl)
                        put("shareId", h.shareId)
                        put("curated", h.curated)
                    })
                }
            })
        }.toString()

    /**
     * 页面重建后主动取「当前搜索状态」。
     *
     * 搜索只由原生发一次（Master：来回切页不能反复搜）——
     * 切走时搜索照跑，结果/进行中状态都存在这里；新页面就绪时
     * 调一次 attachSearch，把当前状态推给它，界面无缝接上。
     */
    fun attachSearch(): String {
        val st = viewModel.searchState
        val kw = viewModel.keyword
        return when (st) {
            is SearchState.Idle -> JSONObject().apply { put("ok", false) }.toString()
            is SearchState.Loading -> JSONObject().apply {
                put("ok", true)
                put("keyword", kw)
                put("searching", true)
                put("hits", org.json.JSONArray())
            }.toString()
            is SearchState.Success -> JSONObject().apply {
                put("ok", true)
                put("keyword", kw)
                put("searching", st.streaming)
                put("hits", org.json.JSONArray().also { arr ->
                    st.hits.forEach { h ->
                        arr.put(JSONObject().apply {
                            put("title", h.title)
                            put("shareUrl", h.shareUrl)
                            put("shareId", h.shareId)
                            put("curated", h.curated)
                        })
                    }
                })
            }.toString()
            is SearchState.Failure -> searchError(st.message)
        }
    }

    /** 搜索失败的响应。 */
    fun searchError(message: String): String = JSONObject().apply {
        put("ok", false)
        put("error", message)
    }.toString()

    /**
     * 保存 TMDB 凭证（设置页输入框提交时调）。
     *
     * 刮削要查 TMDB 才能拿到海报/集数/演职员 —— 没凭证时
     * `ScrapeRunner` 会直接失败（"还没配置 TMDB 凭证"）。
     * 清数据后这条配置也一起丢了，所以设置页必须能重新填。
     *
     * @return `{"ok":true,"valid":true}` 或 `{"ok":false,"error":…}`
     */
    fun saveTmdbKey(key: String): String = runCatching {
        val trimmed = key.trim()
        if (trimmed.isBlank()) {
            return@runCatching JSONObject().apply {
                put("ok", false)
                put("error", "凭证不能为空")
            }.toString()
        }
        val cfg = ScrapeConfig(viewModel.getApplication())
        if (!cfg.looksValid(trimmed)) {
            return@runCatching JSONObject().apply {
                put("ok", false)
                put("error", "格式不对：v3 是 32 位十六进制，v4 是长串 JWT")
            }.toString()
        }
        cfg.tmdbApiKey = trimmed
        JSONObject().apply {
            put("ok", true)
            put("kindLabel", cfg.authKind()?.label ?: "")
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 主动读一次当前刮削状态。
     *
     * 页面初始化完成后调，补上「订阅推送在 __onScrapeState 定义前
     * 就发出、结果静默丢失」的那个缺口。语义与推送完全一致，
     * 前端复用同一个处理函数即可。
     */
    fun scrapeStateNow(): String =
        scrapeState(viewModel.scrapeRunner.state.value)

    /**
     * 刮削状态 → JSON（推给 pages/home.js 的进度面板）。
     *
     * 设计稿的刮削弹层有 setup / running / done 三个态，
     * 页面按这里的 `phase` 切；`percent` 只在有明确进度时给。
     */
    fun scrapeState(state: ScrapeRunner.State): String {
        /* 提议序列化要查目录名和当前绑定，先把这两样取到手 */
        val scrape = viewModel.scrape
        val index = scrape.driveIndex
        val store = scrape.store
        return JSONObject().apply {
        put("ok", true)
        when (state) {
            is ScrapeRunner.State.Idle -> {
                put("phase", "idle")
                put("text", "")
            }
            is ScrapeRunner.State.Syncing -> {
                put("phase", "running")
                put("label", "同步网盘")
                put("done", state.progress.dirsDone)
                put("total", state.progress.dirsTotal)
                put("percent", (state.progress.fraction * 100).toInt())
                put("text", "${state.progress.dirsDone}/${state.progress.dirsTotal} 个目录")
            }
            is ScrapeRunner.State.Scanning -> {
                put("phase", "running")
                put("label", "识别影视")
                put("done", state.progress.scanned)
                put("total", state.progress.total)
                put("matched", state.progress.matched)
                put("percent", (state.progress.fraction * 100).toInt())
                put("text", "${state.progress.scanned}/${state.progress.total} · 已识别 ${state.progress.matched}")
            }
            is ScrapeRunner.State.Thinking -> {
                put("phase", "running")
                put("label", "AI 判断")
                put("done", state.done)
                put("total", state.total)
                put("text", state.note)
            }
            is ScrapeRunner.State.Proposing -> {
                put("phase", "proposing")
                put("count", state.proposals.size)
                put("text", "有 ${state.proposals.size} 组需要确认")
                /*
                 * 提议的**完整内容**必须传给页面。
                 *
                 * ## 为什么（真机缺口）
                 *
                 * 早先这里只传 count + 一句话，页面拿不到任何细节，
                 * 用户看到的就是「AI 跑完了、面板弹回来」——
                 * 不知道 AI 想干什么，自然无从判断该不该接受。
                 * 提议只活在内存里，下次刮削就被清掉，等于白跑。
                 *
                 * 每条带上：组名 / tmdbId / 是否验证 / 理由 / 置信度 /
                 * 成员（fid + 目录名 + 当前绑定情况）。
                 *
                 * 「当前绑定情况」是关键：用户要能看出这条提议
                 * 是**新增**（目录还没绑）、**改绑**（已绑到别的作品）、
                 * 还是**合并**（几个目录各绑各的）。没有它就只能盲接受。
                 */
                put("proposals", JSONArray().also { arr ->
                    state.proposals.forEach { p ->
                        arr.put(JSONObject().apply {
                            put("groupName", p.groupName)
                            put("tmdbId", p.tmdbId)
                            put("mediaType", p.mediaType)
                            put("verified", p.isVerified)
                            put("reason", p.reason)
                            put("confidence", p.confidence.toDouble())
                            /*
                             * 提议类型：merge 合并 / ungroup 拆开 / rebind 改绑。
                             * 界面要按它分组显示并说清「这一步会做什么」——
                             * 拆开和改绑都是破坏性的，用户必须看得出区别。
                             */
                            put("kind", when (p.kind) {
                                ScrapeTools.GroupProposal.Kind.MERGE -> "merge"
                                ScrapeTools.GroupProposal.Kind.UNGROUP -> "ungroup"
                                ScrapeTools.GroupProposal.Kind.REBIND -> "rebind"
                            })
                            put("members", JSONArray().also { ma ->
                                p.memberFids.forEach { fid ->
                                    val node = index.node(fid)
                                    val bound = store.loadSeries(fid)
                                    ma.put(JSONObject().apply {
                                        put("fid", fid)
                                        put("name", node?.name ?: bound?.dirName ?: fid)
                                        /* 当前已绑到哪部作品（0 = 还没绑） */
                                        put("currentTmdbId", bound?.tmdbId ?: 0)
                                        put("currentTitle", bound?.tmdbName ?: "")
                                    })
                                }
                            })
                        })
                    }
                })
            }
            is ScrapeRunner.State.Done -> {
                put("phase", "done")
                put("works", state.works)
                put("dirs", state.dirs)
                put("text", state.message)
            }
            is ScrapeRunner.State.Failed -> {
                put("phase", "failed")
                put("text", state.message)
            }
            is ScrapeRunner.State.Cancelled -> {
                put("phase", "cancelled")
                put("text", "已取消")
            }
        }
        }.toString()
    }

    /**
     * 应用 AI 提议：把选中的组写成真实绑定。
     *
     * ## 为什么必须走 ScrapeStore，不是 DriveIndex.rebuildGroups
     *
     * 媒体库的聚合口径是 `buildCatalog(bindings = store.allSeries())` ——
     * 按 **tmdbId** 把多个目录并成一部作品。`DriveIndex` 里那套虚拟
     * 分组（Group 节点）只服务文件浏览页，**不参与媒体库聚合**，
     * 而且 `rebuildGroups` 全仓零调用方。
     *
     * 所以要让 AI 的合并真正出现在海报墙上，唯一正确的做法是：
     * 把成员目录都写成同一个 tmdbId 的 SeriesBinding ——
     * buildCatalog 自然会把它们聚成一部作品、多个资源。
     *
     * ## 已有绑定怎么办
     *
     * · 目录还没绑 → 新建
     * · 已绑到同一部 → 跳过（无变化）
     * · 已绑到别的作品 → **改绑**，并把原 tmdbId/title 记进结果里，
     *   让页面能显示「从 X 改成 Y」，用户才知道自己改了什么
     *
     * 只动绑定表，不删网盘、不动文件、不清索引。
     *
     * @param indices 用户勾选的提议序号，逗号分隔（对应 proposals 数组下标）
     * @return JSON：applied / skipped / changed 明细
     */
    fun acceptProposals(indices: String): String = runCatching {
        val picked = indices.split(',')
            .mapNotNull { it.trim().toIntOrNull() }
        val scrape = viewModel.scrape
        val store = scrape.store
        val state = viewModel.scrapeRunner.state.value
        val pending = (state as? ScrapeRunner.State.Proposing)?.proposals
            ?: return@runCatching JSONObject().apply {
                put("ok", false)
                put("error", "没有待确认的提议")
            }.toString()

        var applied = 0
        var skippedUnverified = 0
        val changed = JSONArray()
        val now = System.currentTimeMillis()
        /*
         * 这次接受动作新绑定到的 tmdbId。
         *
         * 它们在整轮刮削的 fillMissingMeta 之后才写进绑定表 ——
         * 当时没有绑定所以没人给它们拉过 TMDB 详情。
         * 接受完要立刻补（见下方 fillMetaForIds），否则新作品
         * 只有占位无海报，要等下次整轮刮削才出现。
         */
        val touchedTmdbIds = LinkedHashSet<Int>()

        for (i in picked) {
            val p = pending.getOrNull(i) ?: continue

            when (p.kind) {
                /*
                 * 拆开：把成员目录的绑定删掉。
                 *
                 * 这是破坏性的 —— 删了之后这些目录要重新识别。
                 * 所以只在用户逐条勾选确认后才走到这里，
                 * 并且返回里如实记录删了哪几个，供界面回显。
                 */
                ScrapeTools.GroupProposal.Kind.UNGROUP -> {
                    for (fid in p.memberFids) {
                        /*
                         * 目录级和文件级都拆。
                         *
                         * ## 为什么必须两个都删（真机踩到）
                         *
                         * 集号命名的压缩文件是文件级绑定（`files` 表里那条），
                         * 只删目录级 `loadSeries` 永远删不到它 ——
                         * AI 提了拆开、用户勾了，库里还躺着假片。
                         */
                        val oldSeries = store.loadSeries(fid)
                        if (oldSeries != null) {
                            store.removeSeries(fid)
                            applied++
                            changed.put(JSONObject().apply {
                                put("fid", fid)
                                put("action", "ungroup")
                                put("from", oldSeries.tmdbName)
                                put("to", "")
                            })
                            continue
                        }
                        val oldFile = store.loadFile(fid)
                        if (oldFile != null) {
                            store.removeFile(fid)
                            applied++
                            changed.put(JSONObject().apply {
                                put("fid", fid)
                                put("action", "ungroup")
                                put("from", oldFile.tmdbName)
                                put("to", "")
                            })
                        }
                    }
                }

                /*
                 * 合并 / 改绑：两者落盘动作相同（把目录写到目标 tmdbId），
                 * 差别只在语义与界面展示 —— merge 是新建聚合，
                 * rebind 是从别处改过来。
                 */
                ScrapeTools.GroupProposal.Kind.MERGE,
                ScrapeTools.GroupProposal.Kind.REBIND -> {
                    if (p.tmdbId <= 0) {
                        /*
                         * 未验证不能落盘 —— 全库约定 tmdbId<=0 = 未识别。
                         * 前端已禁用勾选，这里是第二道防线；
                         * 必须记账返回，不能静默跳过让用户以为接受了。
                         */
                        skippedUnverified++
                        continue
                    }
                    for (fid in p.memberFids) {
                        val old = store.loadSeries(fid)
                        if (old != null && old.tmdbId == p.tmdbId) continue   /* 已经是它 */
                        store.saveSeries(
                            ScrapeStore.SeriesBinding(
                                dirFid = fid,
                                dirName = old?.dirName ?: (scrape.driveIndex.node(fid)?.name ?: fid),
                                mediaType = p.mediaType,
                                tmdbId = p.tmdbId,
                                tmdbName = p.groupName,
                                season = old?.season,
                                confidence = p.confidence,
                                manual = true,   /* 用户确认过 = 手动绑定，别被自动流程覆盖 */
                                updatedAt = now,
                                sourceId = old?.sourceId ?: SourceRegistry.QUARK_ID,
                                episodes = old?.episodes ?: emptyList(),
                            )
                        )
                        applied++
                        touchedTmdbIds.add(p.tmdbId)
                        changed.put(JSONObject().apply {
                            put("fid", fid)
                            put("action", if (p.kind == ScrapeTools.GroupProposal.Kind.REBIND) "rebind" else "merge")
                            put("to", p.groupName)
                            put("from", old?.tmdbName ?: "")
                        })
                    }
                }
            }
        }

        /*
         * 应用后清掉提议态，回到完成态。
         *
         * 注意位置：只在**成功路径**走到这里。上面任何一步抛异常会
         * 走 getOrElse 返回错误，提议原样保留，用户可以重试 ——
         * 不能让一次失败把 AI 这一轮的成果丢掉。
         *
         * 已接受的组同时从待确认盘上删掉；
         * 未勾选的组只清内存态，盘上保留下次再提。
         */
        val acceptedProps = picked.mapNotNull { pending.getOrNull(it) }
        viewModel.scrapeRunner.forgetAcceptedProposals(acceptedProps)
        viewModel.scrapeRunner.clearProposals()
        /*
         * 新绑定 / 改绑到的作品立刻补元信息（海报 / 简介）。
         *
         * fillMissingMeta 在整轮刮削里跑在用户确认之前，新 tmdbId 那时
         * 还没绑定所以没被补过。这里后台补并在每条完成后推进度，
         * 页面照常节流重绘，海报会一张张出现。
         */
        if (touchedTmdbIds.isNotEmpty()) {
            viewModel.scrapeRunner.fillMetaForIds(touchedTmdbIds)
        }

        JSONObject().apply {
            put("ok", true)
            put("applied", applied)
            put("changed", changed)
            put("skippedUnverified", skippedUnverified)
            /*
             * 未勾选的组数。用户只勾了一部分时，剩下这些随提议一起
             * 被清掉 —— 如实告诉前端，免得他以为「全部都处理了」。
             */
            put("ignored", (pending.size - picked.size).coerceAtLeast(0))
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 忽略当前这批提议：只丢内存态，盘上待确认记录保留，
     * 下次 AI 刮削时会并回来再提给用户看。
     *
     * （用户关掉面板和点「全部忽略」走同一条路径。）
     */
    fun rejectProposals(): String = runCatching {
        viewModel.scrapeRunner.clearProposals()
        JSONObject().apply {
            put("ok", true)
            put("keptPending", true)
        }.toString()
    }.getOrElse { err(it) }

    private fun err(t: Throwable): String = JSONObject().apply {
        put("ok", false)
        put("error", t.message ?: t::class.java.simpleName)
    }.toString()

    /**
     * 当前登录态下，展示层要额外隐藏哪些源的作品。
     *
     * ## 为什么在这里算（真实运行时判据，不靠事件回调）
     *
     * Master 需求：退出网盘登录后，媒体库不显示对应网盘的作品；
     * 不删数据，重新登录后自动恢复。
     *
     * 判据取 CookieStore.hasCookie —— 那是登录态的唯一权威快照
     * （account() 也读它）。**每次调用现算**，不用事件回调维护：
     * App 冷启动、系统回收、cookie 过期都会让内存态丢失，
     * 只有"读的时候现看 login 态"不会漏。
     *
     * ## 为什么只排除 quark，不是清空集合
     *
     * 需求是"对应网盘"（退出的是夸克）不显示，WebDAV/SMB 是
     * 独立账号，不受夸克登录态影响，必须照常显示。
     * 所以返回 setOf(quark) 而不是全部源。
     *
     * ## 这是展示层口径，不碰持久数据
     *
     * 只传给 buildCatalog 的 excludeSourceIds，不写 aliveSourceIds、
     * 不动刮削计数 —— 数据一条没删，重新登录自然全部回来。
     */
    private fun hiddenSourceIds(): Set<String> {
        val store = CookieStore(viewModel.getApplication())
        return if (store.hasCookie) emptySet() else setOf(SourceRegistry.QUARK_ID)
    }
}

/** 目录条目 → JSON。字段名对齐 `drive-files.html` 里用到的那些。 */
/**
 * 目录条目 → JSON（网盘页 / 文件浏览共用）。
 *
 * ## 必须带 `isVideo`（真机 bug）
 *
 * 早先这里漏了这个字段，前端只能自己写正则判视频 ——
 * 两套口径一分裂就出事：
 *
 * ```
 * 100_MiU_Bubble_Gum_1080p.mp4 | Bunkr
 * ```
 *
 * 后端 [VideoGuard] 认得这是视频，前端按「最后一个点之后」判成
 * 「其他文件」：用户看到 172 个文件里 112 个视频、60 个判错分类。
 *
 * 判据只留后端一处，前端照字段展示。
 */
private fun DriveEntry.toJson(): JSONObject = JSONObject().apply {
    put("fid", fid)
    put("name", name)
    put("isDir", isDir)
    put("isVideo", isVideo)
    put("size", size)
    put("updatedAt", updatedAt)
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
    /* 综艺是 isTv 的子集（真人秀），详情页要靠它切 variety 那套布局 */
    put("isVariety", isVariety)
    /*
     * 演职员（头像 + 名字 + 角色）。
     *
     * 来自 `Meta.cast`（TMDB `append_to_response=credits` 已解析并落盘）。
     * 头像用 TMDB 的 w185，够横滑小圆用；没有头像时页面回落成首字。
     */
    put("cast", JSONArray().also { arr ->
        meta.cast.forEach { c ->
            arr.put(JSONObject().apply {
                put("id", c.id)
                put("name", c.name)
                put("character", c.character)
                put("avatarUrl", c.avatarUrl ?: "")
            })
        }
    })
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
