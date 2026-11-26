package app.quarkcinema

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 刮削绑定表。
 *
 * ## 存什么
 *
 * 两级绑定，对应 [ScrapeService] 降级链的前两级：
 *
 * ```
 * SeriesBinding   目录级 —— 「这个文件夹是第 12345 号剧集」
 * FileBinding     单集级 —— 「这个文件是第 12345 号剧集的 S01E03」
 * ```
 *
 * ## 为什么同时存名字
 *
 * 用户改名后 fid 不变，但名字变了意味着**原来的识别可能已不成立**。
 *
 * 比如把「新建文件夹」改成「伟大的长征 (2024)」，fid 没变，但旧记录
 * 是「识别失败」，必须重新刮。存下当时的名字就能比对：名字变了 →
 * 该绑定作废 → 只重刮这一条，不用清空整库。
 *
 * 这正好支撑「改名后刷新可重刮」这个需求。
 *
 * ## 为什么用文件不用 SharedPreferences
 *
 * 和 [DriveCache] 同理：条目数会增长，SharedPreferences 是整份 XML
 * 读写的，攒多了明显拖慢主线程。
 *
 * ## 零 Android 依赖
 *
 * 构造函数只收一个 `File` 目录，调用方传 `context.filesDir`。
 * 这样 PC 端可以直接复用，JVM 单测也能跑。
 *
 * ## 为什么不直接用 android.util.Log
 *
 * `android.util.Log` 在 JVM 单测里是**桩**，调用会抛
 * `RuntimeException: Method w in android.util.Log not mocked`。
 *
 * 而这里恰恰是 catch 块里用日志 —— 如果日志本身抛异常，
 * 会把「读文件失败」升级成「整个构造失败」，比原来的问题更严重。
 *
 * 所以做成可注入的回调，默认什么都不做。
 */
class ScrapeStore(
    private val dir: File,
    /** 出错时的回调。调用方传 `android.util.Log::w` 之类；单测可不传。 */
    private val log: ((String) -> Unit)? = null,
) {

    // ============================================================ 数据模型

    /**
     * 目录级绑定。
     *
     * @param season 目录本身指向某个季时才有值（`某剧 S02`）。
     *        多数情况为 null —— 一个目录对应整部剧。
     */
    data class SeriesBinding(
        val dirFid: String,
        val dirName: String,
        val mediaType: Int,
        val tmdbId: Int,
        val tmdbName: String,
        val season: Int?,
        val confidence: Float,
        val manual: Boolean,
        val updatedAt: Long,
        /**
         * 来源资源源 id（quark / webdav:1 / smb:1…）。
         * 默认 quark 保持旧绑定兼容。媒体库海报墙点播放时要靠它
         * 找回正确的源 —— 否则外部源的绑定会错误地走夸克链路。
         */
        val sourceId: String = SourceRegistry.QUARK_ID,
        /**
         * 目录下每个文件归到第几季第几集。
         *
         * ## 为什么要持久化（详情页按集展示的前提）
         *
         * 早先这份分配只活在**当次刮削结果**（`Outcome.Matched.episodes`）
         * 里，绑定表只存「这个目录属于哪部剧」。后果是详情页拿不到
         * 集号 —— 想按「季 → 集」展示只能重新列目录猜一遍。
         *
         * 现在随绑定一起落盘：详情页直接读，不用发网络请求。
         * 空表表示旧绑定（尚未补分配），UI 回退到目录级展示。
         */
        val episodes: List<EpisodeAssignment> = emptyList(),
    ) {
        /** 集分配的轻量快照，落 JSON 用。 */
        data class EpisodeAssignment(
            val fileFid: String,
            val fileName: String,
            val season: Int,
            val episode: Int,
            /** 文件所在目录名（画质标签常写在这里，详情页要用）。 */
            val dirHint: String = "",
            /**
             * 综艺分段标记（上/中/下/纯享版/花絮…）。
             *
             * 同一期里的不同片段，内容完全不同。有它时详情页要显示
             * 成独立条目，不能并成同一集的多个画质版本。
             */
            val partHint: String? = null,
        )
    }

    /** 单集级绑定。目录级识别失败时逐集识别出来的结果。 */
    data class FileBinding(
        val fileFid: String,
        val fileName: String,
        val mediaType: Int,
        val tmdbId: Int,
        val tmdbName: String,
        val season: Int,
        val episode: Int,
        val confidence: Float,
        val manual: Boolean,
        val updatedAt: Long,
        /** 来源资源源 id。默认 quark 保持旧绑定兼容。 */
        val sourceId: String = SourceRegistry.QUARK_ID,
    )

    // ============================================================ 读写

    fun loadSeries(dirFid: String): SeriesBinding? = series[dirFid]

    fun loadFile(fileFid: String): FileBinding? = files[fileFid]

    /**
     * 全部目录级绑定。
     *
     * 媒体库聚合要遍历全部 —— 按 fid 单查是给「进目录时查缓存」用的，
     * 两种用途不能共用一个接口。
     *
     * 返回的是不可变副本：调用方拿去遍历时不该被后续写入影响。
     */
    fun allSeries(): List<SeriesBinding> = series.values.toList()

    /**
     * 全部单集级绑定。
     *
     * ## 什么时候会有
     *
     * 「散装文件」场景：一个目录里平铺着几十个**互不相关**的视频
     * （云收藏就是这样，58 个文件来自 58 部不同的片）。
     *
     * 这种不能用目录级绑定 —— 一级绑定只能记一个 tmdbId，
     * 会把 58 部片全挂到第一部名下。所以每个文件单独一条。
     */
    fun allFiles(): List<FileBinding> = files.values.toList()

    /**
     * 保存目录级绑定。
     *
     * 会**清掉该目录下所有单集绑定** —— 目录级一旦确认，单集级
     * 那些零散结果就作废了（它们可能是错的不说，还会和目录级冲突）。
     * 不清的话，用户先逐集识别、后来改名成功，会同时存在两套结论。
     */
    fun saveSeries(binding: SeriesBinding) {
        series[binding.dirFid] = binding
        files.keys
            .filter { it.startsWith("${binding.dirFid}/") }
            .forEach { files.remove(it) }
        persist()
    }

    /**
     * 手动纠错：只改 tmdb 归属，保留其它所有信息。
     *
     * ## 为什么要单独一个方法而不是 saveSeries(binding.copy(...))
     *
     * 纠错只该动「这部作品是哪部 TMDB 条目」。 episodes/sourceId/
     * confidence 这些是刮削或用户其它操作的结果，不该被覆盖 ——
     * 调用方一个 copy 漏了字段就会把它们带丢。
     *
     * @param manual true 表示用户手工指定，后续缓存命中会尊重它
     */
    fun correctSeries(
        dirFid: String,
        tmdbId: Int,
        tmdbName: String,
        mediaType: Int,
    ): Boolean {
        val old = series[dirFid] ?: return false
        series[dirFid] = old.copy(
            tmdbId = tmdbId,
            tmdbName = tmdbName,
            mediaType = mediaType,
            manual = true,
            confidence = 1f,
            updatedAt = System.currentTimeMillis(),
        )
        persist()
        return true
    }

    /**
     * 手动纠错：改**文件级**绑定的 tmdb 归属。
     *
     * ## 为什么必须和 [correctSeries] 分开（真机 bug）
     *
     * 「伟大的秀」在网盘里是几百个散装 `01.mkv`/`02.mkv`，
     * 刮削后落的是 **files 表**（每条一个文件），series 表里没有它。
     *
     * 用户纠错点「伟大的长征」时，旧代码只调 `correctSeries` ——
     * 查 series 查不到，返回 false，界面**毫无反应**。
     *
     * ## 改完之后为什么就自动合并了
     *
     * `buildCatalog` 是按 tmdbId 分组的。几百条 files 的 tmdbId
     * 一改成 297253，就和「伟大的长征」的两个目录级绑定同组，
     * 集数自然并到一起 —— 不需要额外的合并动作。
     */
    fun correctFile(
        fileFid: String,
        tmdbId: Int,
        tmdbName: String,
        mediaType: Int,
    ): Boolean {
        val old = files[fileFid] ?: return false
        files[fileFid] = old.copy(
            tmdbId = tmdbId,
            tmdbName = tmdbName,
            mediaType = mediaType,
            manual = true,
            confidence = 1f,
            updatedAt = System.currentTimeMillis(),
        )
        persist()
        return true
    }

    fun saveFile(binding: FileBinding) {
        files[binding.fileFid] = binding
        persist()
    }

    /** 删掉某条绑定（用户手动纠正、或名字变了要重刮时）。 */
    fun removeSeries(dirFid: String) {
        series.remove(dirFid)
        persist()
    }

    fun removeFile(fileFid: String) {
        files.remove(fileFid)
        persist()
    }

    fun clear() {
        series.clear()
        files.clear()
        persist()
    }

    /**
     * 清掉网盘里已经不存在的绑定。
     *
     * ## 为什么必须有这一步（真机 bug）
     *
     * 网盘里的文件被删掉后，索引会跟着更新（[DriveIndex.replaceChildren]
     * 用完整列表替换子项，删掉的不再出现），但**绑定表从来没人清理** ——
     * 于是媒体库里那些作品还在，点进去一个可播放文件都没有。
     *
     * 实测：用户删了一批文件后，「庆余年」仍显示 83 集，
     * 但打开后 `variantCount == 0`，一集都播不了。
     *
     * 根因是 `Change.Remove` 只有产生方（[DriveIndex.diffAgainst]），
     * 全项目没有任何消费方 —— 索引知道文件没了，绑定层不知道。
     *
     * ## 为什么按「存活集合」清，而不是逐条处理 Remove
     *
     * `Change.Remove` 只覆盖**这一轮**新删的。历史遗留（早先删掉的）
     * 永远不会再出现在 changes 里，逐条处理修不干净。
     *
     * 按索引的存活 fid 反查，一次把陈年旧账一起清了。
     *
     * ## 安全边界
     *
     * · 只清「索引里确实没有」的条目 —— 索引为空时**直接返回**，
     *   不给「索引没同步成功」的情况造成误删
     * · 只清绑定，不碰 [MediaLibrary] 的元信息缓存（那是 TMDB 数据，
     *   重新绑定时还能复用，不占用户容量）
     * · 外部源（WebDAV/SMB）的条目不在索引里，按 sourceId 跳过 ——
     *   索引只反映夸克
     *
     * @param aliveFids 索引里还活着的 fid 集合
     * @param sourceId 只清这个源的绑定（索引只覆盖夸克）
     * @return 清掉的条数（series + files）
     */
    fun pruneMissing(aliveFids: Set<String>, sourceId: String = SourceRegistry.QUARK_ID): Int {
        ensureLoaded()
        /*
         * 索引为空 → 不解绑任何东西。
         *
         * 「一个文件都没有了」和「索引还没同步」从数据上分不出来，
         * 前者概率极低，后者一旦误判就把用户所有绑定清光 ——
         * 取小：宁可不删。
         */
        if (aliveFids.isEmpty()) return 0

        val deadSeries = series.entries.filter { (fid, b) ->
            b.sourceId == sourceId && fid !in aliveFids
        }
        val deadFiles = files.entries.filter { (fid, b) ->
            b.sourceId == sourceId && fid !in aliveFids
        }
        if (deadSeries.isEmpty() && deadFiles.isEmpty()) return 0

        deadSeries.forEach { series.remove(it.key) }
        deadFiles.forEach { files.remove(it.key) }
        persist()
        return deadSeries.size + deadFiles.size
    }

    // ============================================================ 内部

    private val series = HashMap<String, SeriesBinding>()
    private val files = HashMap<String, FileBinding>()
    private var loaded = false

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            val f = File(dir, "scrape_bindings.json")
            if (!f.exists()) return
            val root = JSONObject(f.readText())

            root.optJSONArray("series")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val fid = o.optString("dirFid")
                    if (fid.isEmpty()) continue
                    series[fid] = SeriesBinding(
                        dirFid = fid,
                        dirName = o.optString("dirName"),
                        mediaType = o.optInt("mediaType", 3),
                        tmdbId = o.optInt("tmdbId", 0),
                        tmdbName = o.optString("tmdbName"),
                        season = if (o.has("season") && !o.isNull("season")) o.optInt("season") else null,
                        confidence = o.optDouble("confidence", 0.0).toFloat(),
                        manual = o.optBoolean("manual", false),
                        updatedAt = o.optLong("updatedAt", 0L),
                        sourceId = o.optString("sourceId", SourceRegistry.QUARK_ID),
                        episodes = o.optJSONArray("episodes")?.let { ea ->
                            (0 until ea.length()).mapNotNull { j ->
                                val e = ea.optJSONObject(j) ?: return@mapNotNull null
                                val efid = e.optString("fileFid")
                                if (efid.isEmpty()) return@mapNotNull null
                                SeriesBinding.EpisodeAssignment(
                                    fileFid = efid,
                                    fileName = e.optString("fileName"),
                                    season = e.optInt("season", 1),
                                    episode = e.optInt("episode", 0),
                                    dirHint = e.optString("dirHint"),
                                    partHint = e.optString("partHint").takeIf { it.isNotBlank() },
                                )
                            }
                        } ?: emptyList(),
                    )
                }
            }

            root.optJSONArray("files")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val fid = o.optString("fileFid")
                    if (fid.isEmpty()) continue
                    files[fid] = FileBinding(
                        fileFid = fid,
                        fileName = o.optString("fileName"),
                        mediaType = o.optInt("mediaType", 3),
                        tmdbId = o.optInt("tmdbId", 0),
                        tmdbName = o.optString("tmdbName"),
                        season = o.optInt("season", 1),
                        episode = o.optInt("episode", 0),
                        confidence = o.optDouble("confidence", 0.0).toFloat(),
                        manual = o.optBoolean("manual", false),
                        updatedAt = o.optLong("updatedAt", 0L),
                        sourceId = o.optString("sourceId", SourceRegistry.QUARK_ID),
                    )
                }
            }
        } catch (e: Exception) {
            /*
             * 读失败就从空表开始，不抛。
             *
             * 绑定表丢了只是「要重刮一遍」，不该让整个刮削功能不可用。
             * 但要留痕 —— 静默失败的缓存问题（SearchCache 那次）
             * 排查了大半天。
             */
            log?.invoke("读绑定表失败：${e.message}")
        }
    }

    /*
     * 批量提交：把连续的写操作攒成一次落盘。
     *
     * ## 为什么必须有（真机 ANR）
     *
     * 纠错「伟大的秀」时要把 336 条 files 绑定全改成同一个 tmdbId。
     * 早先每个 `correctFile` 内部都调 persist() —— 也就是 336 次
     * 完整序列化（每次要约 750 条记录）+ 336 次写盘，全在主线程：
     *
     * ```
     * ANR in app.quarkcinema
     *   ScrapeStore.persist -> JSONObject.put -> HashMap.putVal
     *   Input dispatching timed out (Waited XXms for MotionEvent)
     * ```
     *
     * 用户看到的是「点一下卡住然后闪退」，而数据其实已经写进去了。
     */
    private var batchDepth = 0
    private var batchDirty = false

    /**
     * 在这个块里做的所有修改只落盘一次。
     *
     * ```kotlin
     * store.batch {
     *     for (src in work.sources) store.correctFile(...)   // 336 次改内存
     * }                                                       // 1 次写盘
     * ```
     *
     * 嵌套调用安全：只有最外层结束时才写。
     */
    fun <T> batch(block: () -> T): T {
        batchDepth++
        try {
            return block()
        } finally {
            batchDepth--
            if (batchDepth == 0 && batchDirty) {
                batchDirty = false
                persist()
            }
        }
    }

    private fun persist() {
        // 批次内先攒着，由 batch() 收尾时统一写
        if (batchDepth > 0) {
            batchDirty = true
            return
        }
        try {
            if (!dir.exists()) dir.mkdirs()

            val seriesArr = JSONArray()
            for (b in series.values) {
                val epArr = JSONArray()
                for (e in b.episodes) {
                    epArr.put(
                        JSONObject()
                            .put("fileFid", e.fileFid)
                            .put("fileName", e.fileName)
                            .put("season", e.season)
                            .put("episode", e.episode)
                            .put("dirHint", e.dirHint)
                            .put("partHint", e.partHint ?: ""),
                    )
                }
                seriesArr.put(
                    JSONObject()
                        .put("dirFid", b.dirFid)
                        .put("dirName", b.dirName)
                        .put("mediaType", b.mediaType)
                        .put("tmdbId", b.tmdbId)
                        .put("tmdbName", b.tmdbName)
                        .put("season", b.season ?: JSONObject.NULL)
                        .put("confidence", b.confidence.toDouble())
                        .put("manual", b.manual)
                        .put("updatedAt", b.updatedAt)
                        .put("sourceId", b.sourceId)
                        .put("episodes", epArr),
                )
            }

            val filesArr = JSONArray()
            for (b in files.values) {
                filesArr.put(
                    JSONObject()
                        .put("fileFid", b.fileFid)
                        .put("fileName", b.fileName)
                        .put("mediaType", b.mediaType)
                        .put("tmdbId", b.tmdbId)
                        .put("tmdbName", b.tmdbName)
                        .put("season", b.season)
                        .put("episode", b.episode)
                        .put("confidence", b.confidence.toDouble())
                        .put("manual", b.manual)
                        .put("updatedAt", b.updatedAt)
                        .put("sourceId", b.sourceId),
                )
            }

            val root = JSONObject()
                .put("series", seriesArr)
                .put("files", filesArr)

            File(dir, "scrape_bindings.json").writeText(root.toString())
        } catch (e: Exception) {
            log?.invoke("写绑定表失败：${e.message}")
        }
    }

    /** 初始化时加载一次。 */
    init {
        ensureLoaded()
    }
}
