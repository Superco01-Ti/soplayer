package app.soplayer

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * AI 待确认提议的持久化存储。
 *
 * ## 为什么需要它（Master 2026-12-12）
 *
 * 之前提议只活在内存里（`State.Proposing` + `ScrapeTools.proposals`）。
 * 用户没勾选就关掉面板，提议直接消失；下次刮削时 AI 重新跑一遍，
 * 候选集构成已经变了（原生打底写了新绑定、排序变了、截断丢了），
 * 结果就和上次对不上 —— 用户的体感是「我没勾的怎么不见了」。
 *
 * ## 语义（和绑定彻底分开）
 *
 * - **生成即落盘**：AI 每产生一组提议就写进 [pending_proposals.json]。
 * - **未勾选/全部忽略**：只清当前内存态，盘上记录保留，
 *   下次刮削启动时并回本轮提议一起展示。
 * - **勾选接受并落盘成功**：从盘上删掉对应组。
 * - **已落盘的自动过滤**：下次并回时，若成员目录已经绑到目标条目，
 *   该组自动丢弃，不重复提。
 *
 * 这份文件只是「待确认队列」，不是绑定表 ——
 * 它不会让任何作品进媒体库，只有用户勾选 + `acceptProposals` 写绑定后才生效。
 */
class PendingProposalsStore(private val dir: File) {

    /** 一条待确认提议（落盘字段全集，足够重建 GroupProposal）。 */
    data class Pending(
        val groupName: String,
        val memberFids: List<String>,
        val tmdbId: Int,
        val mediaType: Int,
        val reason: String,
        val confidence: Float,
        val kind: String,
        /** 首次生成时间（毫秒）。同组复现时沿用首次时间，不刷新。 */
        val createdAt: Long,
    ) {
        fun toProposal(): ScrapeTools.GroupProposal = ScrapeTools.GroupProposal(
            groupName = groupName,
            memberFids = memberFids,
            tmdbId = tmdbId,
            mediaType = mediaType,
            reason = reason,
            confidence = confidence,
            kind = runCatching { ScrapeTools.GroupProposal.Kind.valueOf(kind) }
                .getOrDefault(ScrapeTools.GroupProposal.Kind.MERGE),
        )

        /** 去重键：成员集合 + 目标条目 + 类型。内容变了（同组改目标）算新组。 */
        val key: String
            get() = kind + "|" + tmdbId + "|" + memberFids.sorted().joinToString(",")
    }

    private val file: File get() = File(dir, "pending_proposals.json")

    /** 读全部待确认（损坏时返回空，不抛）。 */
    fun loadAll(): List<Pending> {
        val f = file
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            val out = ArrayList<Pending>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val members = o.optJSONArray("memberFids") ?: JSONArray()
                val fids = ArrayList<String>(members.length())
                for (j in 0 until members.length()) {
                    members.optString(j).takeIf { it.isNotBlank() }?.let { fids.add(it) }
                }
                if (fids.isEmpty()) continue
                out.add(
                    Pending(
                        groupName = o.optString("groupName"),
                        memberFids = fids,
                        tmdbId = o.optInt("tmdbId", 0),
                        mediaType = o.optInt("mediaType", 3),
                        reason = o.optString("reason"),
                        confidence = o.optDouble("confidence", 0.6).toFloat(),
                        kind = o.optString("kind", ScrapeTools.GroupProposal.Kind.MERGE.name),
                        createdAt = o.optLong("createdAt", 0L),
                    )
                )
            }
            out
        } catch (e: Exception) {
            android.util.Log.w("PendingProposals", "读待确认提议失败：${e.message}")
            emptyList()
        }
    }

    /** 全量写回（调用方决定最终集合，本类只负责原子落盘）。 */
    fun saveAll(items: List<Pending>) {
        try {
            if (!dir.exists()) dir.mkdirs()
            val arr = JSONArray()
            for (p in items) {
                arr.put(
                    JSONObject()
                        .put("groupName", p.groupName)
                        .put("memberFids", JSONArray(p.memberFids))
                        .put("tmdbId", p.tmdbId)
                        .put("mediaType", p.mediaType)
                        .put("reason", p.reason)
                        .put("confidence", p.confidence.toDouble())
                        .put("kind", p.kind)
                        .put("createdAt", p.createdAt)
                )
            }
            val tmp = File(dir, "pending_proposals.json.tmp")
            tmp.writeText(arr.toString())
            // 原子替换：rename 失败时保留旧文件，不丢待确认记录
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString())
                tmp.delete()
            }
        } catch (e: Exception) {
            android.util.Log.w("PendingProposals", "写待确认提议失败：${e.message}", e)
        }
    }

    /** 并入新提议并落盘（按 key 去重，已存在的沿用首次创建时间）。 */
    fun mergeIn(newOnes: List<Pending>) {
        if (newOnes.isEmpty()) return
        val existing = loadAll().associateBy { it.key }
        val merged = ArrayList<Pending>()
        for (p in newOnes) {
            val old = existing[p.key]
            merged.add(if (old != null) old.copy(reason = p.reason, confidence = p.confidence) else p)
        }
        for ((k, v) in existing) {
            if (merged.none { it.key == k }) merged.add(v)
        }
        saveAll(merged)
    }

    /** 移除指定 key 的记录（用户已接受落盘后调用）。 */
    fun removeKeys(keys: Set<String>) {
        if (keys.isEmpty()) return
        val rest = loadAll().filter { it.key !in keys }
        saveAll(rest)
    }
}
