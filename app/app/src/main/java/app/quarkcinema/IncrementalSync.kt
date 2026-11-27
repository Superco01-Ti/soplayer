package app.quarkcinema

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 增量同步：只重列「指纹变了」的目录。
 *
 * ## 为什么单独一个类，不改 [DriveSync]
 *
 * 全量同步是一条**必须永远可用**的兜底路径：
 * 首次安装、快照损坏、距上次全量太久 —— 都得靠它。
 * 增量是叠在它上面的优化，出问题要能整个绕开。
 *
 * 分成两个类，职责也清楚：
 *
 * | | 什么时候跑 | 代价 |
 * |---|---|---|
 * | [DriveSync] | 首次 / 快照太旧 / 增量失败 | 列全部目录 |
 * | 本类 | 日常重刮 | 只列变了的 |
 *
 * ## 判据（两条一起看，缺一不可）
 *
 * 夸克目录有两个字段，刷新规则**互补**（实测见
 * `docs/STRM与增量扫描调研.md` §5.3）：
 *
 * | 操作 | updatedAt | itemCount |
 * |---|---|---|
 * | 新增 / 移入 | 刷新 | +1 |
 * | 改名 | 刷新 | **不变** |
 * | 删除 / 移出 | **不变** | −1 |
 *
 * 只看 `updatedAt` → 漏删除；只看 `itemCount` → 漏改名。
 *
 * ## 5.5 秒节流（实测存在）
 *
 * 父目录刷新后 5.5 秒内的**改名**不刷新 `updatedAt`，条数也不变 ——
 * 两个字段都看不出来。所以本轮因「变了」而重列的目录要记进
 * [recheck]，下一轮**无条件再列一次**。
 *
 * 不用比时钟：只用「上轮它刚变过」这个事实，隔一轮（≥60s ≫ 5.5s）
 * 再看就一定看全了。这比拿本机时间和服务器时间做差可靠得多。
 */
class IncrementalSync(
    /** 批量取指纹。返回 path → 条目，没回来的路径表示不存在。 */
    private val pathList: suspend (List<String>) -> Map<String, DriveEntry>,
    /** 列单个目录。 */
    private val listDir: suspend (String) -> List<DriveEntry>,
    private val index: DriveIndex,
    private val log: (String) -> Unit = { android.util.Log.w("Scrape", it) },
) {

    /** 同步进度。 */
    data class Progress(
        val checked: Int,
        val checkedTotal: Int,
        val relisted: Int,
        val currentName: String,
    )

    /** 同步结果。 */
    data class Result(
        /** 这一轮问了多少个目录的指纹。 */
        val checked: Int,
        /** 实际重列了多少个目录（越少越好）。 */
        val relisted: Int,
        /** 结构变动。 */
        val changes: List<DriveIndex.Change>,
        val cancelled: Boolean,
        /**
         * 这一轮重列过的目录 fid。
         *
         * 交给识别层 —— 只有这些目录需要重新搜 TMDB。
         * 不传下去的话，索引同步省了列目录，识别仍会逐个搜
         * （真机：重列 25 个，识别还是 196 个）。
         */
        val relistedFids: Set<String> = emptySet(),
    ) {
        /**
         * 这一轮是不是「什么都没变」。
         *
         * ## 为什么看 changes 而不是 relisted
         *
         * 根目录每轮固定重列一次（见 [run] 的「③·五」），
         * 所以 `relisted` 永远 ≥ 1 —— 拿它判「有没有变动」会一直是 false，
         * 调用方再也不会走「无变动」的快路径。
         *
         * `changes` 是真正比对出来的结构变动，才是「变没变」的判据。
         */
        val isNoop: Boolean get() = changes.isEmpty()
    }

    /**
     * 跑一轮增量。
     *
     * ## 流程
     *
     * ```
     * 1. 从快照收集所有已知目录的路径
     * 2. 批量取指纹（50/批），比 (updatedAt, itemCount)
     * 3. 脏目录 = 指纹变了 ∪ 上轮标记 recheck ∪ 指纹没回来（可能被删/改名）
     * 4. 只列这些目录，写进索引
     * 5. diff 出变动
     * ```
     *
     * @param recheck 上一轮因变动而重列过的目录路径。这些本轮**无条件重列**。
     * @return 结果里带新的 recheck 集合
     */
    suspend fun run(
        recheck: Set<String> = emptySet(),
        onProgress: suspend (Progress) -> Unit = {},
    ): Result = withContext(Dispatchers.IO) {
        val before = index.snapshotForDiff()

        /*
         * ① 收集已知目录的路径。
         *
         * 只问**目录**：`path_list` 对文件路径不返回（实测）。
         */
        val knownDirs = index.allDirs().mapNotNull { node ->
            val p = index.pathOf(node.fid)
            if (p.isBlank() || p == "/") null else p to node
        }
        if (knownDirs.isEmpty()) {
            return@withContext Result(0, 0, emptyList(), false)
        }

        /*
         * ② 批量取指纹。
         *
         * 大平铺目录（子项 >100）不逐个问 —— 列一次比问一批便宜
         * （一页 100 条 vs 一批 50 个路径）。
         */
        val toCheck = knownDirs.filter { (_, n) -> n.items <= FLAT_THRESHOLD }
        val flat = knownDirs.filter { (_, n) -> n.items > FLAT_THRESHOLD }

        val fingerprints = HashMap<String, DriveEntry>()
        var checked = 0
        for (chunk in toCheck.chunked(PATH_LIST_BATCH)) {
            val paths = chunk.map { it.first }
            val got = try {
                pathList(paths)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                /*
                 * 取指纹失败 → 这批目录当「不知道」，本轮重列。
                 *
                 * 不能当「没变」—— 那会让用户以为同步成功、实际什么都没更新。
                 */
                log("取指纹失败（这批将重列）：${e.message}")
                emptyMap()
            }
            fingerprints.putAll(got)
            checked += paths.size
            onProgress(Progress(checked, toCheck.size, 0, "检查变动…"))
        }

        /*
         * ③ 判脏。
         */
        val dirty = LinkedHashSet<String>()
        for ((path, node) in toCheck) {
            val fp = fingerprints[path]
            val changed = when {
                // 指纹没回来 → 目录没了或被改名，必须列父目录确认
                fp == null -> true
                // fid 变了 → 同名顶替，也是脏
                fp.fid != node.fid -> true
                /*
                 * 比**网盘的** updated_at，不是本地的同步时刻。
                 *
                 * 早先错比 syncedAt（本地写索引的时间）—— 两者永不相等，
                 * 每个目录每轮都被判脏，增量退化成全量（真机：重列 854 个）。
                 */
                fp.updatedAt != node.fingerprintAt -> true
                fp.itemCount != node.items -> true
                // 上轮因变动重列过 → 无条件再看一次（躲 5.5s 节流）
                path in recheck -> true
                /*
                 * 目录声明有子项，但索引里一个子项都没有 → 必须列它。
                 *
                 * ## 真机缺口（真新增的目录要等下一轮才有内容）
                 *
                 * 全量同步 `putReal` 只把新目录**本身**写进索引，
                 * 不递归拉它的子项。而增量判脏靠指纹：新目录的指纹
                 * 和网盘一致 → 判「没变」→ 不重列 → 子项永远空着。
                 *
                 * 结果：用户刚转存进来的新文件夹，媒体库里显示成空壳，
                 * 要等它发生别的变动才补得上 —— 和「刷新」的预期相反。
                 *
                 * 补这条判据后，空壳目录每轮都会被列，直到子项补齐。
                 */
                node.items > 0 && index.children(node.fid).isEmpty() -> true
                else -> false
            }
            if (changed) dirty.add(path)
        }
        // 大平铺目录直接列
        flat.forEach { dirty.add(it.first) }

        /*
         * ④ 只列脏目录。
         */
        val nextRecheck = LinkedHashSet<String>()
        val relistedFids = LinkedHashSet<String>()
        var relisted = 0
        val now = System.currentTimeMillis()

        /*
         * ③·五 根层必须每轮重列。
         *
         * ## 为什么（真机 bug）
         *
         * 索引是个扁平节点表，根层子节点的 `parentFid` 是 `"0"`，
         * 而 `"0"` **本身不是一条节点**。于是 `allDirs()` 收不到「根」
         * 这一层，判脏流程永远轮不到它 ——
         * 用户删掉根目录下的文件夹后，索引里那条永远留着，
         * 媒体库对应的作品还在，点进去一个可播放文件都没有。
         *
         * 实测：「庆余年 (2019) 4K 高码」早就从网盘删了，
         * 索引里 `parentFid="0"` 那条纹丝不动，
         * 媒体库显示 83 集、`variantCount == 0`。
         *
         * 根层只有一层、列一次很便宜，每轮无条件重列。
         */
        run {
            val entries = try {
                listDir(ROOT_FID)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("列根目录失败，跳过（不当空）：${e.message}")
                null
            }
            if (entries != null) {
                index.replaceChildren(ROOT_FID, entries, now)
                relisted++
                relistedFids.add(ROOT_FID)
            }
        }

        for (path in dirty) {
            val node = index.nodeByPath(path) ?: continue
            val entries = try {
                listDir(node.fid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                /*
                 * 列失败**不能当空目录** —— 那会让调用方以为子项全被删了，
                 * 进而删掉用户的绑定。这里跳过，下一轮再试。
                 */
                log("列目录失败，跳过（不当空）：$path")
                nextRecheck.add(path)
                continue
            }
            /*
             * 用完整列表**替换**子项，不是只追加。
             *
             * `putReal` 只新增/覆盖，从不删除 —— 那样网盘里删掉的
             * 文件会永远留在索引里（媒体库照样显示、点进去播不了）。
             */
            index.replaceChildren(node.fid, entries, now)
            relisted++
            relistedFids.add(node.fid)
            /*
             * 记进 recheck：本轮刚动过，可能正好落在 5.5s 节流窗口里。
             * 下一轮无条件再看一次，确保改名被看见。
             */
            nextRecheck.add(path)
            onProgress(Progress(checked, toCheck.size, relisted, path.substringAfterLast('/')))
        }

        index.save()

        /*
         * ⑤ diff 出变动。
         */
        val after = index.snapshotForDiff()
        val changes = after.diffAgainst(before)

        if (changes.isNotEmpty()) {
            log("增量：重列 $relisted 个目录，变动 ${changes.size} 条")
        }

        Result(checked, relisted, changes, false, relistedFids).also {
            lastRecheck = nextRecheck
        }
    }

    /** 上一轮标记的 recheck 集合，调用方下一轮传回 [run]。 */
    var lastRecheck: Set<String> = emptySet()
        private set

    companion object {
        /**
         * 网盘根目录的 fid。
         *
         * 夸克的根就是 `"0"`（[QuarkApi.listDrive] 与 [DriveSync] 都这么用），
         * 但索引里**没有 `fid="0"` 这条节点** —— 根层子项只是
         * `parentFid="0"` 的节点，所以 `allDirs()` 收不到「根」这一层。
         * 增量同步必须显式重列它（见 [run]）。
         */
        const val ROOT_FID = "0"

        /** `path_list` 单次上限（实测 51 个报错）。 */
        private const val PATH_LIST_BATCH = 50

        /**
         * 子项超过这个数就当「大平铺目录」，直接列而不是问指纹。
         *
         * 一页列 100 条，比问一批 50 个路径便宜。
         */
        private const val FLAT_THRESHOLD = 100
    }
}
