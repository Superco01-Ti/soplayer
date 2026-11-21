package app.quarkcinema

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 网盘映射表：本地缓存的完整目录树。
 *
 * ## 为什么需要它
 *
 * 现在的刮削是「每次进目录都问一遍网盘 + 问一遍 TMDB」。两个问题：
 *
 * 1. **慢** —— 每个目录两次网络往返，195 个目录要几分钟
 * 2. **AI 用不了** —— AI 需要「看到整个网盘」才能判断
 *    「这三个目录其实是同一部剧」，但 API 一次只能列一层
 *
 * 映射表把整棵树拉下来存本地，之后所有判断都在本地做。
 *
 * ## 关键：这是**只读镜像**，不碰用户的真实文件
 *
 * ```
 * 用户网盘（真实）          映射表（本地虚拟树）
 * ├─ 来自：分享/            ├─ 幻视任务 (2026)/
 * │   ├─ VisionQuest.../    │   ├─ VisionQuest... → 指向真实 fid
 * │   └─ 幻视...H(1).265/   │   ├─ HDR & DV       → 指向真实 fid
 * └─ 私货/                  │   └─ 幻视...H(1)    → 指向真实 fid
 *     └─ HDR & DV/          └─ 伟大的长征 (2026)/
 *                               ├─ 4K HDR 高码率/
 *                               └─ 4K SDR/
 * ```
 *
 * 「修改映射表的文件夹」= 改本地这棵树的分组和命名。
 * **网盘里一个字节都不会动** —— 那是用户的文件，我们没有权限替他整理。
 *
 * ## 三种节点
 *
 * | 类型 | 含义 | 来源 |
 * |---|---|---|
 * | [NodeKind.Dir] | 真实目录 | 夸克 API |
 * | [NodeKind.File] | 真实文件 | 夸克 API |
 * | [NodeKind.Group] | **虚拟分组** | 我们按 tmdbId 聚合出来的 |
 *
 * 虚拟分组是核心：它把散落各处的同一部剧收拢到一处。
 */
class DriveIndex(
    private val dir: File,
    private val log: ((String) -> Unit)? = null,
) {

    // ============================================================ 数据模型

    enum class NodeKind { Dir, File, Group }

    /**
     * 树上的一个节点。
     *
     * @param fid 真实网盘 fid。虚拟分组（[NodeKind.Group]）为空
     * @param parentFid 父节点 fid。根是 "0"
     * @param size 文件字节数。目录和分组为 0
     * @param media 是否音视频（目录为 false）
     */
    data class Node(
        val fid: String,
        val parentFid: String,
        val name: String,
        val kind: NodeKind,
        val size: Long = 0,
        val isMedia: Boolean = false,
        /**
         * 虚拟分组下的真实节点 fid 列表。
         *
         * 只有 [NodeKind.Group] 用。比如「幻视任务」分组下挂着
         * 三个真实目录的 fid —— 它们分散在网盘不同位置。
         */
        val members: List<String> = emptyList(),
        /** 这个节点最后确认存在的时间。用于增量同步。 */
        val syncedAt: Long = 0,
    ) {
        /** 虚拟分组没有真实 fid，用这个当键。 */
        val key: String get() = if (kind == NodeKind.Group) "g:$name" else fid
    }

    // ============================================================ 存储

    private val nodes = LinkedHashMap<String, Node>()
    /** 按父节点索引，方便取子项。 */
    private val childrenOf = HashMap<String, MutableList<String>>()
    private var loaded = false

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            val f = File(dir, "drive_index.json")
            if (!f.exists()) return
            val root = JSONObject(f.readText())
            root.optJSONArray("nodes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val fid = o.optString("fid")
                    if (fid.isEmpty()) continue
                    val members = ArrayList<String>()
                    o.optJSONArray("members")?.let { m ->
                        for (j in 0 until m.length()) members.add(m.optString(j))
                    }
                    val node = Node(
                        fid = fid,
                        parentFid = o.optString("parentFid", "0"),
                        name = o.optString("name"),
                        kind = when (o.optString("kind")) {
                            "File" -> NodeKind.File
                            "Group" -> NodeKind.Group
                            else -> NodeKind.Dir
                        },
                        size = o.optLong("size", 0L),
                        isMedia = o.optBoolean("isMedia", false),
                        members = members,
                        syncedAt = o.optLong("syncedAt", 0L),
                    )
                    put(node)
                }
            }
        } catch (e: Exception) {
            log?.invoke("读映射表失败：${e.message}")
        }
    }

    private fun put(node: Node) {
        nodes[node.fid] = node
        val list = childrenOf.getOrPut(node.parentFid) { ArrayList() }
        if (!list.contains(node.fid)) list.add(node.fid)
    }

    fun save() {
        try {
            if (!dir.exists()) dir.mkdirs()
            val arr = JSONArray()
            for (n in nodes.values) {
                val o = JSONObject()
                    .put("fid", n.fid)
                    .put("parentFid", n.parentFid)
                    .put("name", n.name)
                    .put("kind", n.kind.name)
                    .put("size", n.size)
                    .put("isMedia", n.isMedia)
                    .put("syncedAt", n.syncedAt)
                if (n.members.isNotEmpty()) {
                    o.put("members", JSONArray(n.members))
                }
                arr.put(o)
            }
            File(dir, "drive_index.json").writeText(
                JSONObject().put("nodes", arr).toString(),
            )
        } catch (e: Exception) {
            log?.invoke("写映射表失败：${e.message}")
        }
    }

    // ============================================================ 读写

    fun node(fid: String): Node? {
        ensureLoaded()
        return nodes[fid]
    }

    /** 某节点的直接子项，目录在前、文件在后，各自按名字排。 */
    fun children(fid: String): List<Node> {
        ensureLoaded()
        val ids = childrenOf[fid] ?: return emptyList()
        return ids.mapNotNull { nodes[it] }
            .sortedWith(compareBy({ it.kind != NodeKind.Dir && it.kind != NodeKind.Group }, { it.name }))
    }

    /** 全部节点（含虚拟分组）。 */
    fun all(): List<Node> {
        ensureLoaded()
        return nodes.values.toList()
    }

    fun isEmpty(): Boolean {
        ensureLoaded()
        return nodes.isEmpty()
    }

    fun count(): Int {
        ensureLoaded()
        return nodes.size
    }

    fun clear() {
        ensureLoaded()
        nodes.clear()
        childrenOf.clear()
        save()
    }

    /**
     * 写入一批真实节点（来自网盘 API）。
     *
     * 幂等：同一个 fid 重复写入会覆盖，不会重复挂到父节点下。
     */
    fun putReal(parentFid: String, entries: List<DriveEntry>, syncedAt: Long) {
        ensureLoaded()
        for (e in entries) {
            put(
                Node(
                    fid = e.fid,
                    parentFid = parentFid,
                    name = e.name,
                    kind = if (e.isDir) NodeKind.Dir else NodeKind.File,
                    size = e.size,
                    isMedia = e.isMedia,
                    syncedAt = syncedAt,
                )
            )
        }
    }

    // ============================================================ 虚拟分组

    /**
     * 重建虚拟分组。
     *
     * ## 做什么
     *
     * 把散落各处的真实节点，按 [groups] 的描述收拢成虚拟分组节点。
     *
     * ```
     * groups = mapOf(
     *   "幻视任务 (2026)" to listOf("dirA", "dirB", "dirC"),
     *   "伟大的长征 (2026)" to listOf("dirD"),
     * )
     * ```
     *
     * 结果：根下多出两个 [NodeKind.Group] 节点，各自挂着成员。
     *
     * ## 为什么成员是「引用」而不是「移动」
     *
     * 真实节点必须留在原地 —— 播放时要拿它的 fid 去网盘取地址，
     * 那个 fid 依赖真实的父目录路径。移动会破坏它。
     *
     * 所以分组只是**另建一条索引**指向同一批 fid。
     * 同一个真实目录可以同时出现在「原始位置」和「分组里」。
     *
     * ## 重建而不是增量
     *
     * 分组的依据（tmdbId）可能变（用户改了识别结果），
     * 增量维护容易留下孤儿。每次全量重建，成本是纯内存操作。
     */
    fun rebuildGroups(groups: Map<String, List<String>>, syncedAt: Long) {
        ensureLoaded()

        // 先摘掉所有旧分组
        val oldGroups = nodes.values.filter { it.kind == NodeKind.Group }.map { it.fid }
        for (gid in oldGroups) {
            nodes.remove(gid)
            childrenOf.remove(gid)
            childrenOf["0"]?.remove(gid)
        }

        // 再建新的
        for ((name, memberFids) in groups) {
            if (memberFids.isEmpty()) continue
            val gid = "g:$name"
            put(
                Node(
                    fid = gid,
                    parentFid = "0",
                    name = name,
                    kind = NodeKind.Group,
                    members = memberFids,
                    syncedAt = syncedAt,
                )
            )
        }
    }

    /** 分组里的成员节点。 */
    fun membersOf(groupFid: String): List<Node> {
        ensureLoaded()
        val g = nodes[groupFid] ?: return emptyList()
        if (g.kind != NodeKind.Group) return emptyList()
        return g.members.mapNotNull { nodes[it] }
    }

    // ============================================================ 统计

    /**
     * 整棵树里所有音视频文件（递归）。
     *
     * 给 AI 用的：它需要「这个网盘里到底有哪些视频」这个全集。
     */
    fun allMediaFiles(): List<Node> {
        ensureLoaded()
        return nodes.values.filter { it.kind == NodeKind.File && it.isMedia }
    }

    /**
     * 从某节点往下的完整路径（`/a/b/c`）。给展示和调试用。
     */
    fun pathOf(fid: String): String {
        ensureLoaded()
        val parts = ArrayList<String>()
        var cur = nodes[fid]
        var guard = 0
        while (cur != null && guard++ < 64) {
            parts.add(cur.name)
            if (cur.parentFid == "0") break
            cur = nodes[cur.parentFid]
        }
        return "/" + parts.reversed().joinToString("/")
    }
}
