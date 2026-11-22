package app.quarkcinema

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 网易爆米花刮削源（实验性，需 root）。
 *
 * ## 做什么
 *
 * 借爆米花的刮削结果，补我们识别不出的片子（色戒、莫比乌斯、
 * 火遮眼、毒液3、余红旧事、人生切割术……）。
 *
 * 关键是**匹配到我们自己的网盘文件并写绑定** —— 不是导入一堆
 * 播不了的元数据占位。用户看到一部片，点进去必须能播。
 *
 * ## 流程
 *
 * ```
 * ① 读爆米花本地数据库 → 作品列表（tmdb_id + 标题）
 * ② 用标题/别名匹配我们映射表里的文件路径
 * ③ 命中 → 写 FileBinding(tmdbId, tmdbName, manual=true)
 * ④ 媒体库按 tmdbId 聚合，作品带可播放来源
 * ```
 *
 * ## 为什么读本地库而不是调云 API
 *
 * 云 API 调通过，但签名绑定爆米花的 APK 证书，我们算不出；
 * 响应还是 AES-GCM 加密。而本地库**就是云端的同步副本**，
 * 数据一模一样 —— 读本地库 = 读云端，还不用碰防篡改。
 *
 * ## 为什么需要 root
 *
 * 数据库在 `/data/data/com.netease.filmlytv/`，Android 沙箱隔离。
 * root 后 `su cat` 可读。
 *
 * ## 手动刷新
 *
 * [sync] 每次重读数据库 + 重新匹配。用户在爆米花里同步完网盘、
 * 刮出新片后，点刷新就能同步过来。
 */
class FilmlySource(
    private val context: Context,
    private val index: DriveIndex,
    private val store: ScrapeStore,
) {

    /** 一部爆米花作品。 */
    data class Work(
        val tmdbId: Int,
        val title: String,
        /** 2 = 电影，3 = 剧集 */
        val mediaType: Int,
        val vote: Double,
        val releaseYear: String,
        val posterUrl: String?,
    )

    /** 同步结果。 */
    data class Result(
        val works: Int,
        val matched: Int,
        val success: Boolean,
        val message: String,
        val syncedAt: Long,
    )

    /**
     * 别名表：爆米花标题里的特殊写法 → 我们网盘文件名里的常见写法。
     *
     * 匹配用的是标题前几字，中文标点/地区差异会让直匹配失效。
     * 这里只列真机上确认需要的，不臆造。
     */
    private val aliases = mapOf(
        "色‧戒" to "色戒",
        "幻视任务" to "VisionQuest",
        "你不知道关于伊莎贝尔阿佳妮的二三事" to "伊莎贝尔",
    )

    /**
     * 从爆米花数据库同步：读作品 → 匹配文件 → 写绑定。
     */
    fun sync(): Result {
        val dbPath = "/data/data/com.netease.filmlytv/databases/filmly_database"

        /*
         * 不能用 File(dbPath).exists() 判断 —— 普通 App 身份无权访问
         * /data/data/别的app，永远返回 false，会误报「没安装」。
         * 同理 packageManager.getPackageInfo 受 package visibility
         * 限制（targetSdk 35 要 <queries>）也查不到别的 App。
         *
         * 所以一切探测都走 su：先确认 root 可用，再看库在不在。
         */
        if (!suAvailable()) {
            return Result(0, 0, false, "device 没有 root 权限，无法读取爆米花数据库", 0L)
        }

        val raw = readViaSu(dbPath) ?: run {
            // root 有，但读不到库 —— 用 su 列 /data/app 判断装没装
            val installed = suOutput("ls /data/app").contains("com.netease.filmlytv")
            return Result(0, 0, false,
                if (installed) "读不到爆米花数据库，可能还没登录刮削过"
                else "没检测到网易爆米花，请先安装并登录", 0L)
        }

        val works = parseAlbumsImpl(raw)
        if (works.isEmpty()) {
            return Result(0, 0, false, "爆米花库里没有作品，先在爆米花里刮削一批", 0L)
        }

        // 匹配并写绑定
        val (hits, written) = applyToBindings(works)
        val now = System.currentTimeMillis()
        persistIndex(works, now)

        val message = when {
            written > 0 -> "爆米花 ${works.size} 部作品，已为 $written 个文件写入识别结果"
            hits > 0 -> "爆米花 ${works.size} 部作品，$hits 个文件已有正确绑定，无需更新"
            else -> "爆米花 ${works.size} 部作品，暂无可匹配的网盘文件"
        }

        return Result(
            works = works.size,
            matched = written,
            success = true,
            message = message,
            syncedAt = now,
        )
    }

    /** 上次同步时间。 */
    val lastSyncAt: Long
        get() {
            val f = File(context.filesDir, "scrape/filmly_meta.json")
            if (!f.exists()) return 0L
            return try { JSONObject(f.readText()).optLong("syncedAt", 0L) } catch (e: Exception) { 0L }
        }

    /**
     * 把作品匹配到我们的网盘文件，写 FileBinding。
     *
     * ## 匹配策略
     *
     * 用标题前 3 字在**完整路径**（含父目录）里搜。
     * 命中就写绑定，一部作品可命中多个文件（多版本）。
     *
     * ## 为什么用 manual=true
     *
     * 这是外部源给的结论，不该被自动重刮覆盖。
     * manual 标记让原生刮削跳过这些条目。
     *
     * @return 命中文件数（含已有绑定的）和新增写入数
     */
    private fun applyToBindings(works: List<Work>): Pair<Int, Int> {
        val media = index.allMediaFiles()
        var hits = 0
        var written = 0
        val now = System.currentTimeMillis()

        for (w in works) {
            val keys = listOf(w.title, aliases[w.title].orEmpty())
                .filter { it.length >= 2 }
                .map { it.take(3) }
                .distinct()
            if (keys.isEmpty()) continue

            for (node in media) {
                val path = index.pathOf(node.fid)
                if (keys.none { path.contains(it, ignoreCase = true) }) continue
                hits++

                // 已经有绑定的不覆盖（尊重已有结论）
                if (store.loadFile(node.fid) != null) continue

                store.saveFile(
                    ScrapeStore.FileBinding(
                        fileFid = node.fid,
                        fileName = node.name,
                        mediaType = w.mediaType,
                        tmdbId = w.tmdbId,
                        tmdbName = w.title,
                        season = 1,
                        episode = 0,
                        confidence = 0.75f,
                        manual = true,
                        updatedAt = now,
                    )
                )
                written++
            }
        }
        return hits to written
    }

    /** 持久化作品元数据（含海报），供媒体库补图。 */
    private fun persistIndex(works: List<Work>, now: Long) {
        val root = JSONObject()
        root.put("syncedAt", now)
        val arr = JSONArray()
        for (w in works) {
            val o = JSONObject()
            o.put("tmdbId", w.tmdbId)
            o.put("title", w.title)
            o.put("mediaType", w.mediaType)
            o.put("vote", w.vote)
            o.put("releaseYear", w.releaseYear)
            o.put("posterUrl", w.posterUrl ?: "")
            arr.put(o)
        }
        root.put("works", arr)
        val f = File(context.filesDir, "scrape/filmly_meta.json")
        f.parentFile?.mkdirs()
        f.writeText(root.toString())
    }

    /** 读缓存的作品元数据（补海报用）。 */
    fun cachedWorks(): List<Work> {
        val f = File(context.filesDir, "scrape/filmly_meta.json")
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONObject(f.readText()).optJSONArray("works") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optInt("tmdbId", 0)
                if (id <= 0) return@mapNotNull null
                Work(id, o.optString("title"), o.optInt("mediaType", 3),
                    o.optDouble("vote", 0.0), o.optString("releaseYear"),
                    o.optString("posterUrl").ifBlank { null })
            }
        } catch (e: Exception) { emptyList() }
    }

    // ------------------------------------------------------------ su 工具

    /** su 是否可用（设备已 root 且授权给了本 App）。 */
    private fun suAvailable(): Boolean = try {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id -u"))
        val out = p.inputStream.bufferedReader().readLine()?.trim()
        p.waitFor()
        out == "0"
    } catch (e: Exception) { false }

    /** 用 su 执行命令，拿文本输出。 */
    private fun suOutput(cmd: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        val out = p.inputStream.use { it.bufferedReader().readText() }
        p.waitFor()
        out
    } catch (e: Exception) { "" }

    /**
     * 通过 su 读数据库字节。
     *
     * ## 为什么必须用 nsenter
     *
     * App 进程的 su 跑在 App 自己的 mount namespace 里，
     * `/data/data` 被 overlay 成只看得到自己目录的视图，
     * 直接 `cat` 别的 App 的私有路径会报 No such file。
     *
     * PID 1（init）的命名空间是全局的，路径都可见。
     * `nsenter -t 1 -m` 进那个命名空间读，才能拿到数据。
     */
    private fun readViaSu(path: String): ByteArray? = try {
        val p = Runtime.getRuntime().exec(
            arrayOf("su", "-c", "nsenter -t 1 -m -- cat '$path'")
        )
        val bytes = p.inputStream.use { it.readBytes() }
        p.waitFor()
        if (bytes.size > 100) bytes else null
    } catch (e: Exception) {
        null
    }

    companion object {
        /**
         * 从数据库二进制解析作品。
         *
         * SQLite 文本裸存，直接搜平衡的 {...} 块再解析 JSON。
         * 放 companion 是为了 JVM 单测能直接调 —— 不需要 Context 实例。
         */
        internal fun parseAlbumsImpl(dbBytes: ByteArray): List<Work> {
            val text = String(dbBytes, Charsets.UTF_8)
            val out = LinkedHashMap<Int, Work>()
            for (block in extractJsonObjectsImpl(text)) {
                if (!block.contains("tmdb_id") || !block.contains("title")) continue
                try {
                    val o = JSONObject(block)
                    val id = o.optString("tmdb_id").toIntOrNull() ?: continue
                    if (id <= 0) continue
                    val title = o.optString("title").ifBlank { continue }
                    val type = o.optInt("type", 3)
                    if (type != 2 && type != 3) continue
                    if (out.containsKey(id)) continue
                    out[id] = Work(
                        tmdbId = id,
                        title = title,
                        mediaType = type,
                        vote = o.optString("vote").toDoubleOrNull() ?: 0.0,
                        releaseYear = o.optString("release_year"),
                        posterUrl = o.optString("background_image")
                            .ifBlank { o.optString("background_image_fallback") }
                            .ifBlank { null },
                    )
                } catch (e: Exception) { /* 单条坏不影响其他 */ }
            }
            return out.values.toList()
        }

        /**
         * 提取文本里所有平衡的 {...} 块。
         *
         * 不能用正则 `\{.*\}`（贪婪会跨多条），要数括号深度，
         * 且跳过字符串里的花括号和转义引号。
         */
        internal fun extractJsonObjectsImpl(text: String): List<String> {
            val out = ArrayList<String>()
            var i = 0
            while (i < text.length) {
                if (text[i] != '{') { i++; continue }
                val start = i
                var depth = 0
                var inStr = false
                var esc = false
                var end = -1
                while (i < text.length) {
                    val ch = text[i]
                    if (inStr) {
                        if (esc) esc = false
                        else if (ch == '\\') esc = true
                        else if (ch == '"') inStr = false
                    } else when (ch) {
                        '"' -> inStr = true
                        '{' -> depth++
                        '}' -> { depth--; if (depth == 0) { end = i; break } }
                    }
                    i++
                }
                if (end > start) { out.add(text.substring(start, end + 1)); i = end + 1 }
                else i = start + 1
            }
            return out
        }
    }
}