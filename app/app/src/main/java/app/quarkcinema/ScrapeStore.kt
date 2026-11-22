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

    private fun persist() {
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
                            .put("dirHint", e.dirHint),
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
