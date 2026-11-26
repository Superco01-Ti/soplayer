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
        /**
         * 这个节点最后一次被网盘确认存在的时刻（整轮同步的起始时间）。
         *
         * 用于判断「快照有多旧」（[lastSyncedAt]），**不参与指纹比对**。
         * 指纹比对看 [fingerprintAt] 和 [items]。
         */
        val syncedAt: Long = 0,
        /**
         * 网盘的 `updated_at` —— 增量扫描的**指纹字段**。
         *
         * ## 为什么不能拿 [syncedAt] 比（真机 bug）
         *
         * 早先把 `syncedAt`（本地同步时刻）和网盘的 `updatedAt` 比，
         * 两个根本不是一个东西：
         *
         * ```
         * syncedAt   = 1795377972554   本地写索引的时间
         * updatedAt  = 1795367466115   网盘改文件的时间
         * ```
         *
         * 永远不相等 → 每个目录每轮都被判「脏」→ 增量退化成全量。
         * 真机表现：重列 854 个（等于全部目录），变动 1588 条全是假的。
         *
         * 必须存网盘自己给的值，下一轮才能和它比。
         *
         * 0 = 这个源不提供（WebDAV/SMB），或旧快照没存过。
         */
        val fingerprintAt: Long = 0,
        /**
         * 目录的直接子项数（网盘的 `include_items`）。
         *
         * ## 增量扫描的第二个判据
         *
         * `updated_at` 在**删除/移出**时不刷新，只有本字段会 −1。
         * 两个一起比才不漏：
         *
         * | 操作 | updatedAt | itemCount |
         * |---|---|---|
         * | 新增/移入 | 刷新 | +1 |
         * | 改名 | 刷新 | **不变** |
         * | 删除/移出 | **不变** | −1 |
         *
         * -1 = 这个源不提供（WebDAV/SMB），或旧快照没存过。
         */
        val items: Int = -1,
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
                        fingerprintAt = o.optLong("fingerprintAt", 0L),
                        items = o.optInt("items", -1),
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
                    .put("fingerprintAt", n.fingerprintAt)
                    .put("items", n.items)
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
                    fingerprintAt = e.updatedAt,
                    items = e.itemCount,
                )
            )
        }
    }

    /**
     * 用一份**完整**的子项列表替换某目录的内容（会删掉不在列表里的）。
     *
     * ## 为什么需要它（增量扫描的必需项）
     *
     * [putReal] 只做「新增或覆盖」，**从不删除**。在增量场景里这会让
     * 已删除的文件永远留在索引里 —— 表现是：网盘里删了一集，
     * 媒体库照样显示、点进去播不了。
     *
     * 所以增量重列某个目录时用这个方法：新列表里没有的子项，
     * 从索引里摘掉。
     *
     * ## 只摘「父节点是它」的子项
     *
     * 子项可能因为移动而换了父（`parentFid` 已经变了），
     * 那种不该在这里删 —— 它在新父目录下会被重新收录。
     *
     * @return 被摘掉的 fid（调用方据此判断删除了什么）
     */
    fun replaceChildren(
        parentFid: String,
        entries: List<DriveEntry>,
        syncedAt: Long,
    ): List<String> {
        ensureLoaded()
        val keep = entries.map { it.fid }.toHashSet()
        val removed = ArrayList<String>()

        val oldKids = childrenOf[parentFid]?.toList().orEmpty()
        for (oldFid in oldKids) {
            if (oldFid in keep) continue
            val node = nodes[oldFid] ?: continue
            // 已经搬到别处了 → 不在这里删
            if (node.parentFid != parentFid) continue
            /*
             * 级联删子孙。
             *
             * 只删自己会留下一堆「孤儿」—— 它们的 `parentFid` 指向
             * 一个已经不存在的节点，但**仍在 nodes 里**：
             *
             * · `allMediaFiles()` 照样把它们当活文件（「其他」里显示删掉的视频）
             * · `pathOf()` 只能走到断链处，拼出残缺路径
             * · `diffAgainst` 也发现不了（快照里两边都有）
             *
             * 真机表现：网盘里整个目录删掉了，索引里它的子视频还在，
             * 「其他」一栏显示一堆点开就报错的文件。
             */
            removeSubtree(oldFid, removed)
        }
        childrenOf[parentFid]?.removeAll(removed.toSet())

        putReal(parentFid, entries, syncedAt)
        return removed
    }

    /** 递归删掉一棵子树，把删掉的 fid 都收进 [into]。 */
    private fun removeSubtree(fid: String, into: MutableList<String>) {
        childrenOf[fid]?.toList()?.forEach { kid -> removeSubtree(kid, into) }
        childrenOf.remove(fid)
        nodes.remove(fid)
        into.add(fid)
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
    /**
     * 索引里的全部媒体文件。
     *
     * ## 为什么用实时判定而不是缓存的 `isMedia`
     *
     * `isMedia` 是同步时写进节点的快照。判定口径改过之后
     * （比如放宽到「文件名任意位置出现视频扩展名」），
     * 老索引里那些字段还是旧结论 —— 得等对应目录重新列过才刷新。
     *
     * 而「其他视频」正是靠这个方法取数据的，靠缓存会让刚修好的
     * 判定对存量数据**完全不生效**（用户看到「改了但没变化」）。
     *
     * 这里用 [VideoGuard.isVideoName] 实时算：口径永远和权威判据一致。
     * 节点数在几千这个量级，一次遍历可忽略。
     */
    fun allMediaFiles(): List<Node> {
        ensureLoaded()
        return nodes.values.filter {
            it.kind == NodeKind.File && VideoGuard.isVideoName(it.name)
        }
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

    // ============================================================ 增量 diff

    /**
     * 一次结构变动。
     *
     * 按 **fid 为身份**比对 —— fid 是网盘给的稳定 id，
     * 名字会变、位置会变，fid 不会。
     */
    sealed interface Change {
        val fid: String
        val path: String

        /** 新增（新文件/新目录）。 */
        data class Create(
            override val fid: String,
            override val path: String,
            val isDir: Boolean,
        ) : Change

        /** 改名或移动（fid 不变、位置或名字变了）。 */
        data class Rename(
            override val fid: String,
            override val path: String,
            val oldPath: String,
            val oldName: String,
            val newName: String,
        ) : Change

        /** 删除或移出。 */
        data class Remove(
            override val fid: String,
            override val path: String,
            val isDir: Boolean,
        ) : Change
    }

    /**
     * 与本快照的另一份索引做 diff。
     *
     * ## 用途
     *
     * 增量扫描拿到新结构后，先和旧快照比一遍，就知道**哪些目录需要
     * 重新搜 TMDB**（新增/改名的），哪些绑定要作废（删除的）。
     * 这让 TMDB 请求数等于「变动数」而不是「目录总数」。
     *
     * ## 纯内存，可单测
     *
     * 不碰网络、不碰磁盘 —— 两边都是已经加载好的 [DriveIndex]。
     * 测试形状照 `DriveIndexTest`。
     *
     * ## 只比真实节点
     *
     * 虚拟分组（[NodeKind.Group]）是我们自己算出来的派生数据，
     * 不参与 diff —— 否则每次都会报一堆假变动。
     *
     * @param old 上一轮的快照
     * @return 按「删除 → 改名 → 新增」排序的变动列表
     */
    fun diffAgainst(old: DriveIndex): List<Change> {
        ensureLoaded()
        old.ensureLoaded()

        val oldReal = old.nodes.values.filter { it.kind != NodeKind.Group }.associateBy { it.fid }
        val newReal = nodes.values.filter { it.kind != NodeKind.Group }.associateBy { it.fid }

        val removes = ArrayList<Change>()
        val renames = ArrayList<Change>()
        val creates = ArrayList<Change>()

        for ((fid, o) in oldReal) {
            val n = newReal[fid]
            if (n == null) {
                /*
                 * 新快照里没有 → 删除或移出。
                 *
                 * 路径用**旧**路径：用户要按它去找「哪个绑定失效了」。
                 */
                removes.add(Change.Remove(fid, old.pathOf(fid), o.kind == NodeKind.Dir))
                continue
            }
            /*
             * fid 还在：比对「父 + 名字」。
             *
             * 父变了 = 移动，名字变了 = 改名。两者都算 Rename ——
             * 对调用方来说处理方式一样（重算路径、重刮）。
             */
            if (n.parentFid != o.parentFid || n.name != o.name) {
                renames.add(
                    Change.Rename(
                        fid = fid,
                        path = pathOf(fid),
                        oldPath = old.pathOf(fid),
                        oldName = o.name,
                        newName = n.name,
                    )
                )
            }
        }

        for ((fid, n) in newReal) {
            if (fid !in oldReal) {
                creates.add(Change.Create(fid, pathOf(fid), n.kind == NodeKind.Dir))
            }
        }

        return removes + renames + creates
    }

    /**
     * 所有含媒体的目录（增量扫描的候选集）。
     *
     * ## 为什么不能只扫「这一轮列出来的目录」
     *
     * 早先候选集来自「本轮 BFS 走到的目录」。增量模式下大部分目录
     * 这一轮**根本没列**（指纹没变），于是它们全都不进候选 ——
     * 刮削会以为它们消失了。
     *
     * 正确做法：候选集来自**快照**，不来自本轮遍历。
     */
    fun dirsWithMedia(): List<Node> {
        ensureLoaded()
        val out = ArrayList<Node>()
        for (n in nodes.values) {
            if (n.kind != NodeKind.Dir) continue
            val hasMedia = children(n.fid).any { it.kind == NodeKind.File && it.isMedia }
            if (hasMedia) out.add(n)
        }
        return out
    }

    /** 所有真实目录（不含虚拟分组、不含文件）。 */
    fun allDirs(): List<Node> {
        ensureLoaded()
        return nodes.values.filter { it.kind == NodeKind.Dir }
    }

    /**
     * 快照最后一次被更新的时刻（所有节点 `syncedAt` 的最大值）。
     *
     * ## 为什么需要它
     *
     * `DriveSync` 的「距上次全量太久就强制全量」判断，如果用进程内变量，
     * **App 重启就归零** —— 每次启动后的第一次刮削都变成全量，
     * 增量的意义全没了（真机踩过：重启后又是 195 个目录）。
     *
     * 从索引里读，才能跨进程记住「上次是什么时候同步的」。
     */
    fun lastSyncedAt(): Long {
        ensureLoaded()
        var max = 0L
        for (n in nodes.values) {
            if (n.syncedAt > max) max = n.syncedAt
        }
        return max
    }

    /** 按路径找节点（`/来自：分享/伟大的长征`）。找不到返回 null。 */
    fun nodeByPath(path: String): Node? {
        ensureLoaded()
        if (path.isBlank() || path == "/") return null
        var cur: Node? = null
        var guard = 0
        for (seg in path.trim('/').split('/')) {
            if (guard++ > 64) return null
            val parentFid = cur?.fid ?: "0"
            cur = children(parentFid).firstOrNull { it.name == seg } ?: return null
        }
        return cur
    }

    /**
     * 复制一份「只含结构」的快照，用于 [diffAgainst]。
     *
     * ## 为什么要复制
     *
     * `putReal` 是原地改写同一个索引。要在改写**之后**和改写**之前**比，
     * 就必须在改写前留一份。复制是纯内存操作，几千个节点也就几毫秒。
     *
     * 只带 diff 用得到的字段（fid/parentFid/name/kind），
     * 省掉 members 之类不影响结构判定的东西。
     */
    fun snapshotForDiff(): DriveIndex {
        ensureLoaded()
        val copy = DriveIndex(File(dir, ".diff_snapshot"))
        copy.nodes.putAll(nodes)
        for ((parent, kids) in childrenOf) {
            copy.childrenOf[parent] = ArrayList(kids)
        }
        copy.loaded = true
        return copy
    }
}
