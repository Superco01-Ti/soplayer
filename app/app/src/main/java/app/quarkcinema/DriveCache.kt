package app.quarkcinema

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 网盘目录的本地缓存。
 *
 * ## 解决什么
 *
 * 早先每次进目录都是这个流程：
 *
 * ```
 * state = Loading              ← 界面闪一下白屏
 * listDrive()                  ← 等网络，几百毫秒到几秒
 * state = Ready(entries)       ← 列表出来
 * MediaScanner.detectAll()     ← 后台逐格扫描，可见项一个个收敛
 * ```
 *
 * 三个体感问题：
 *   1. **每次都要等网络**才有东西看，切来切去很难受
 *   2. **Loading 白屏**闪一下，进得越快闪得越明显
 *   3. 媒体标记每次重新扫，重启 App 就等于从头来过
 *
 * 现在改成「缓存先上屏 + 后台刷新」：
 *
 * ```
 * 读缓存 ──→ 立即显示（不闪 Loading）
 *            ↓
 *    后台 listDrive + 扫描
 *            ↓
 *    和缓存对比，有差异才更新 UI
 * ```
 *
 * ## 为什么把媒体标记和目录内容存在一起
 *
 * 两者是**同一次访问的产物**：拿到目录内容，才知道该扫哪些目录。
 * 分两处存会出现「内容是新的、标记是旧的」这种错配，
 * 表现为列表里冒出一个该藏起来的目录。
 *
 * 存在一起，原子读写，状态永远自洽。
 *
 * ## 为什么不用 SharedPreferences
 *
 * 一个目录的内容可能是几十条，序列化后几 KB 到几十 KB。
 * SharedPreferences 是整份 XML 读写的，攒十几个目录就明显拖慢主线程。
 *
 * ## 上限与淘汰
 *
 * 最多 [MAX_DIRS] 个目录，按最后访问时间淘汰。不做的话
 * 用户在网盘里翻几十个目录会攒一堆小文件。
 */
object DriveCache {

    private const val TAG = "DriveCache"

    /** 最多缓存多少个目录。 */
    private const val MAX_DIRS = 40

    /**
     * 一次目录访问的完整快照。
     *
     * @param entries    目录里的条目
     * @param mediaMarks 子目录 fid → 是否含音视频。只存已扫描过的
     * @param at         写入时间
     */
    data class DirSnapshot(
        val entries: List<DriveEntry>,
        val mediaMarks: Map<String, Boolean>,
        val at: Long,
    ) {
        val ageMs: Long get() = System.currentTimeMillis() - at
    }

    fun load(context: Context, fid: String): DirSnapshot? {
        return try {
            val f = fileFor(context, fid)
            if (!f.exists()) return null

            val root = JSONObject(f.readText())

            val arr = root.optJSONArray("entries") ?: return null
            val entries = ArrayList<DriveEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("fid")
                if (id.isEmpty()) continue
                entries.add(
                    DriveEntry(
                        fid = id,
                        fidToken = o.optString("fidToken"),
                        name = o.optString("name"),
                        size = o.optLong("size"),
                        isDir = o.optBoolean("isDir"),
                    )
                )
            }
            if (entries.isEmpty()) return null

            val marksObj = root.optJSONObject("mediaMarks")
            val marks = HashMap<String, Boolean>()
            if (marksObj != null) {
                for (key in marksObj.keys()) {
                    marks[key] = marksObj.optBoolean(key)
                }
            }

            // 顺手续命：淘汰按 mtime，读过就算还在用
            f.setLastModified(System.currentTimeMillis())

            DirSnapshot(entries, marks, root.optLong("at"))
        } catch (e: Exception) {
            android.util.Log.w(TAG, "读缓存失败（$fid）：${e.message}")
            null
        }
    }

    fun save(
        context: Context,
        fid: String,
        entries: List<DriveEntry>,
        mediaMarks: Map<String, Boolean>,
    ) {
        if (entries.isEmpty()) return
        try {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(
                    JSONObject()
                        .put("fid", e.fid)
                        .put("fidToken", e.fidToken)
                        .put("name", e.name)
                        .put("size", e.size)
                        .put("isDir", e.isDir),
                )
            }

            val marksObj = JSONObject()
            for ((k, v) in mediaMarks) marksObj.put(k, v)

            val root = JSONObject()
                .put("at", System.currentTimeMillis())
                .put("entries", arr)
                .put("mediaMarks", marksObj)

            fileFor(context, fid).writeText(root.toString())
            evictIfNeeded(context)
        } catch (e: Exception) {
            /*
             * 写失败不影响主流程，但要留痕。
             *
             * 早先 SearchCache 这里是个空 catch，排查「缓存永远不命中」
             * 花了大半天 —— 不留证据的错误最难查。
             */
            android.util.Log.w(TAG, "写缓存失败（$fid）：${e.message}")
        }
    }

    /** 清掉某个目录的缓存（比如用户点刷新时）。 */
    fun invalidate(context: Context, fid: String) {
        try {
            fileFor(context, fid).delete()
        } catch (e: Exception) {
            // 忽略
        }
    }

    fun clear(context: Context) {
        try {
            dir(context).listFiles()?.forEach { it.delete() }
        } catch (e: Exception) {
            // 忽略
        }
    }

    // ---------------------------------------------------------- 内部

    private fun evictIfNeeded(context: Context) {
        val files = dir(context).listFiles() ?: return
        if (files.size <= MAX_DIRS) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_DIRS)
            .forEach { it.delete() }
    }

    private fun dir(context: Context): File {
        val d = File(context.filesDir, "drive_cache").absoluteFile
        if (!d.exists()) d.mkdirs()
        return d
    }

    /**
     * fid → 文件名。
     *
     * 直接用 fid：夸克的 fid 是 32 位十六进制，天然安全。
     * 但加一层兜底 —— 万一哪天格式变了带出 `/` 之类，
     * 用哈希保证不会写穿目录。
     */
    private fun fileFor(context: Context, fid: String): File {
        val safe = fid.replace(Regex("[^A-Za-z0-9_-]"), "")
        val name = if (safe.length >= 8) safe else {
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(fid.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(16)
        }
        return File(dir(context), "$name.json")
    }
}
