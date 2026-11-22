package app.quarkcinema

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 云解压任务的状态。
 */
data class UnarchiveTask(
    val status: Status,
    /** 解压产出的目录（完成时才有）。**清理的唯一依据**。 */
    val produced: List<DriveEntry> = emptyList(),
    val message: String = "",
) {
    enum class Status { RUNNING, DONE, FAILED }

    val isDone: Boolean get() = status == Status.DONE
    val isFailed: Boolean get() = status == Status.FAILED
}

/**
 * 云解压账本：记录**我们自己解压出来**的产物 fid。
 *
 * ## 为什么必须记账（安全底线）
 *
 * 清理时唯一可靠的依据是「这个 fid 是不是我解压出来的」。
 * 网盘里可能有用户自己的同名目录（他自己解压的、或本来就叫这个名），
 * 按名字匹配删除会**误删用户文件** —— 那是不可逆的损害。
 *
 * 所以：
 * - 只有解压任务返回的 `unarchive_result.fid` 才进账本
 * - 清理只删账本里的 fid
 * - 删成功的从账本移除；失败的留着下次再试
 *
 * ## 为什么存盘
 *
 * 清理发生在**下次 App 启动**时（用户勾选了清理开关才会跑），
 * 那时进程已经重启过，内存里的记录早没了。
 */
class ArchiveLedger(context: Context) {

    /** 一条解压记录。 */
    data class Entry(
        /** 解压产出的目录 fid。**唯一删除依据**。 */
        val fid: String,
        /** 产出目录名（仅用于日志与 UI 展示，不参与删除判据）。 */
        val name: String,
        /** 源压缩包 fid（便于排查；不参与删除）。 */
        val sourceFid: String,
        /** 源压缩包名。 */
        val sourceName: String,
        val createdAt: Long,
    )

    private val dir = File(context.filesDir, "scrape")
    private val file = File(dir, "archive_ledger.json")

    private val entries = LinkedHashMap<String, Entry>()
    private var loaded = false

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            if (!file.exists()) return
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("entries") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val fid = o.optString("fid")
                if (fid.isEmpty()) continue
                entries[fid] = Entry(
                    fid = fid,
                    name = o.optString("name"),
                    sourceFid = o.optString("sourceFid"),
                    sourceName = o.optString("sourceName"),
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }
    }

    /** 记一笔。解压成功后调用。 */
    fun record(fid: String, name: String, sourceFid: String, sourceName: String) {
        ensureLoaded()
        if (fid.isEmpty()) return
        entries[fid] = Entry(
            fid = fid,
            name = name,
            sourceFid = sourceFid,
            sourceName = sourceName,
            createdAt = System.currentTimeMillis(),
        )
        persist()
    }

    /** 全部记录（最旧的在前，清理按这个顺序）。 */
    fun all(): List<Entry> {
        ensureLoaded()
        return entries.values.sortedBy { it.createdAt }
    }

    fun count(): Int {
        ensureLoaded()
        return entries.size
    }

    /** 删除成功后移除记录。 */
    fun forget(fids: Collection<String>) {
        ensureLoaded()
        var changed = false
        for (f in fids) {
            if (entries.remove(f) != null) changed = true
        }
        if (changed) persist()
    }

    private fun persist() {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val arr = JSONArray()
            for (e in entries.values) {
                arr.put(
                    JSONObject()
                        .put("fid", e.fid)
                        .put("name", e.name)
                        .put("sourceFid", e.sourceFid)
                        .put("sourceName", e.sourceName)
                        .put("createdAt", e.createdAt),
                )
            }
            file.writeText(JSONObject().put("entries", arr).toString())
        }
    }
}

/**
 * 云解压配置。
 *
 * ## 默认全关（安全）
 *
 * 解压会占用用户的网盘容量，清理会删除网盘文件 ——
 * 两件事都不该在用户不知情时发生。所以：
 * - 清理开关默认 **false**
 * - 只有用户明确勾选后，启动时才跑清理
 */
class ArchiveConfig(context: Context) {

    private val prefs = context.getSharedPreferences("archive_config", Context.MODE_PRIVATE)

    /**
     * 是否在启动时自动清理云解压产物。
     *
     * 默认关闭。用户勾选后才会唤醒清理机制。
     */
    var autoCleanOnStart: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CLEAN, false)
        set(v) = prefs.edit().putBoolean(KEY_AUTO_CLEAN, v).apply()

    companion object {
        private const val KEY_AUTO_CLEAN = "auto_clean_on_start"

        /**
         * 专用解压目录名。
         *
         * ## 为什么固定在根目录下的独立目录
         *
         * 所有解压产物都落在这里，好处：
         * - 用户一眼能看出「这些是 SoPlay 产生的」
         * - 清理范围天然收敛（不会散落在各个业务目录里）
         * - 即使账本丢了，用户也能自己进去手动清
         *
         * **清理时只删这个目录里的账本条目，绝不删目录本身** ——
         * 目录留着，下次解压继续用，也不影响用户对它的认知。
         */
        const val DIR_NAME = "SoPlay云解压"
    }
}
