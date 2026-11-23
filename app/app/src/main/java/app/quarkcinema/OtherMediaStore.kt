package app.quarkcinema

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 「其他」视频：用户网盘里**不是影视**的媒体。
 *
 * ## 和影视绑定的区别
 *
 * | | 影视（series/files） | 其他（本类） |
 * |---|---|---|
 * | 元信息 | TMDB 提供（海报/简介/评分） | 没有，用缩略图 + 文件名 |
 * | 首页 | 海报墙 | **不显示**，只在「其他」分页里 |
 * | 识别 | 走 TMDB 匹配 | 不匹配，直接收 |
 *
 * ## 为什么要单独一张表
 *
 * 影视绑定的主键是 tmdbId —— 同一部剧多个目录会聚合在一起。
 * 「其他」根本没有 tmdbId，塞进同一张表会让所有聚合逻辑都要特判。
 * 分开存，各自的语义干净。
 *
 * ## 存放
 *
 * `scrape/other_media.json`。和 `scrape_bindings.json` 平级、独立 ——
 * 清掉识别结果不该丢「其他」列表，反之亦然。
 */
class OtherMediaStore(private val dir: File) {

    /**
     * 一条「其他」视频记录。
     *
     * ## 为什么这里不存缩略图路径
     *
     * 缩略图按 fid 存在 [ThumbStore] 里，文件名就是 `<fid>.webp` ——
     * 路径能算出来，没必要在数据库里再存一份。
     *
     * 存了反而有两个坑：
     * · 两份数据可能不一致（文件被清、记录还在）
     * · 早期版本存的是 CDN URL，那个带 auth_key、约 3 小时过期，
     *   三小时后整页裂图（这是真机验证过的事实）
     *
     * 用 `components.thumbs.has(fid)` 判存在，`fileOf(fid)` 取路径。
     *
     * @param fid 网盘 fid。文件就是文件 id，目录就是目录 id
     * @param name 文件名或目录名，列表上直接显示
     * @param parentFid 父目录 fid。播放/列目录要用
     * @param sourceId 来自哪个源（quark / webdav:1 / smb:1）
     * @param isDir 是目录（一整个文件夹的非影视）还是单个文件
     * @param size 字节数。目录为 0
     */
    data class Item(
        val fid: String,
        val name: String,
        val parentFid: String,
        val sourceId: String = SourceRegistry.QUARK_ID,
        val isDir: Boolean = false,
        val size: Long = 0L,
        val addedAt: Long = 0L,
    )

    private val items = LinkedHashMap<String, Item>()
    private var loaded = false

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            val f = File(dir, "other_media.json")
            if (!f.exists()) return
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("items") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val fid = o.optString("fid")
                if (fid.isEmpty()) continue
                items[fid] = Item(
                    fid = fid,
                    name = o.optString("name"),
                    parentFid = o.optString("parentFid"),
                    sourceId = o.optString("sourceId", SourceRegistry.QUARK_ID),
                    isDir = o.optBoolean("isDir", false),
                    size = o.optLong("size", 0L),
                    addedAt = o.optLong("addedAt", 0L),
                )
            }
        } catch (e: Exception) {
            Log.w("Scrape", "读「其他」列表失败：${e.message}")
        }
    }

    private fun persist() {
        try {
            if (!dir.exists()) dir.mkdirs()
            val arr = JSONArray()
            for (it in items.values) {
                arr.put(
                    JSONObject()
                        .put("fid", it.fid)
                        .put("name", it.name)
                        .put("parentFid", it.parentFid)
                        .put("sourceId", it.sourceId)
                        .put("isDir", it.isDir)
                        .put("size", it.size)
                        .put("addedAt", it.addedAt),
                )
            }
            File(dir, "other_media.json").writeText(
                JSONObject().put("items", arr).toString(),
            )
        } catch (e: Exception) {
            Log.w("Scrape", "写「其他」列表失败：${e.message}")
        }
    }

    fun all(): List<Item> {
        ensureLoaded()
        return items.values.sortedByDescending { it.addedAt }
    }

    fun count(): Int {
        ensureLoaded()
        return items.size
    }

    fun get(fid: String): Item? {
        ensureLoaded()
        return items[fid]
    }

    /**
     * 加一条（已存在则更新）。
     *
     * ## 已存在的条目保留原 [Item.addedAt]（真机 bug）
     *
     * 早先无条件用新时间戳 —— 每次刮削，被重新扫到的条目时间都刷新，
     * 列表按时间倒序排，用户看到的是**顺序乱跳**：
     * 昨天在第三位的「来自：云收藏」今天跑到第一位。
     *
     * 这看起来就像「刮削把我的列表清空重建了」，其实数据一条没少。
     *
     * `addedAt` 的语义是「它**第一次**被我收进来」，
     * 不是「最后一次扫到」。重复扫到不该改变这个事实。
     */
    fun put(item: Item) {
        ensureLoaded()
        /*
         * 最后一道闸门：单个文件必须是视频。
         *
         * 前面（扫描、手动降级）已经各校验过一次，这里再挡一次是
         * 为了**关掉所有后门** —— 任何新的调用方忘了校验，也不会
         * 把 .zip/.apk 写进「其他视频」。
         *
         * 目录型这里放行：name 是目录名，看不出内容，
         * 由调用方用 [VideoGuard.looksLikeVideoDir] 负责（它有 entries）。
         */
        if (!item.isDir && !VideoGuard.looksLikeVideoFile(item.name)) {
            Log.w("Scrape", "拒绝收录非视频文件：${item.name}")
            return
        }
        val old = items[item.fid]
        val effective = when {
            // 已存在：沿用原始时间，不被本轮刷新
            old != null && old.addedAt > 0 -> item.copy(addedAt = old.addedAt)
            item.addedAt > 0 -> item
            else -> item.copy(addedAt = System.currentTimeMillis())
        }
        items[item.fid] = effective
        persist()
    }

    fun putAll(list: List<Item>) {
        if (list.isEmpty()) return
        ensureLoaded()
        val now = System.currentTimeMillis()
        var changed = false
        for (it in list) {
            val old = items[it.fid]
            val effective = when {
                old != null && old.addedAt > 0 -> it.copy(addedAt = old.addedAt)
                it.addedAt > 0 -> it
                else -> it.copy(addedAt = now)
            }
            // 内容没变就不写盘，避免无谓 IO
            if (old != effective) {
                items[it.fid] = effective
                changed = true
            }
        }
        if (changed) persist()
    }

    /** 删一条（用户纠错把它变成影视时用）。 */
    fun remove(fid: String): Boolean {
        ensureLoaded()
        val ok = items.remove(fid) != null
        if (ok) persist()
        return ok
    }

    fun clear() {
        ensureLoaded()
        items.clear()
        persist()
    }

    /**
     * 清理历史脏数据（早期版本没校验就写进来的）。
     *
     * ## 为什么需要它
     *
     * 判据是后来才加的。在那之前已经落盘的条目（安装包目录、
     * 压缩包）不会因为代码改了而消失 —— 用户打开「其他视频」
     * 依然看到一堆播不了的东西。
     *
     * ## 判据
     *
     * 用 [VideoGuard]。文件按扩展名；目录按名字粗筛
     * （拿不到内容时只能这样，调用方还可以用 [pruneBy] 复核）。
     *
     * @return 删掉几条
     */
    fun pruneInvalid(): Int {
        ensureLoaded()
        val bad = items.values.filter { !VideoGuard.isPlausible(it) }
        if (bad.isEmpty()) return 0
        for (b in bad) {
            items.remove(b.fid)
            Log.i("Scrape", "清理无效「其他」条目：${b.name}")
        }
        persist()
        return bad.size
    }

    /**
     * 用外部判据再筛一遍。
     *
     * 目录型条目光看名字会漏（`某某合集` 里其实全是安装包），
     * 调用方能 listDir 时用它复核。
     *
     * @param keep 返回 true 表示保留
     */
    fun pruneBy(keep: (Item) -> Boolean): Int {
        ensureLoaded()
        val bad = items.values.filter { !keep(it) }
        if (bad.isEmpty()) return 0
        for (b in bad) items.remove(b.fid)
        persist()
        return bad.size
    }
}
