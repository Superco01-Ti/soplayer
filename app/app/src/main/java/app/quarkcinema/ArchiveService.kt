package app.quarkcinema

import android.content.Context
import kotlinx.coroutines.delay

/**
 * 云解压服务：把压缩包变成可播放的网盘文件。
 *
 * ## 整体流程
 *
 * ```
 * ① 确保专用目录 /SoPlay云解压 存在（拿 fid）
 * ② 提交 unarchive，指定解压到该目录
 * ③ 轮询任务直到完成，拿到产出目录 fid
 * ④ **立刻记进账本**（清理的唯一依据）
 * ⑤ 列出产出目录里的视频，取第一个（或按集号挑）
 * ⑥ 交给现有播放链路
 * ```
 *
 * ## 安全边界（写死，不依赖调用方自觉）
 *
 * - 只往 `ArchiveConfig.DIR_NAME` 这个专用目录解压
 * - 账本只收 `unarchive_result` 返回的 fid
 * - 清理只删账本里的 fid，**绝不动目录本身**，也不碰任何用户文件
 *
 * ## 为什么要轮询而不是等回调
 *
 * 夸克这个接口是异步任务（返回 task_id），没有推送。
 * 轮询间隔取 2 秒、上限 [MAX_POLL]：4K 剧集解压通常 10~40 秒，
 * 太大的包会更久，超时后给用户明确提示而不是无限转圈。
 */
class ArchiveService(
    private val context: Context,
    private val api: QuarkApi,
    private val ledger: ArchiveLedger,
) {

    /**
     * 解压指定压缩包，返回可播放的视频条目。
     *
     * @param onProgress 阶段回调（给 UI 显示「正在解压…」）
     * @return 产出目录里的可播放视频；空表示解压成功但没找到视频
     */
    suspend fun extractAndFindVideo(
        cookie: String,
        archiveFid: String,
        archiveName: String,
        onProgress: (String) -> Unit = {},
    ): List<DriveEntry> {
        /*
         * ① 专用目录。
         *
         * 必须在根目录下 —— 这样"解压产物在哪"对用户是一目了然的。
         */
        onProgress("准备解压目录…")
        val targetDirFid = api.ensureDir(cookie, "0", ArchiveConfig.DIR_NAME)

        /*
         * ② 提交解压。
         *
         * 先查账本：同一个压缩包已经解压过且产物还在，直接复用。
         * 这能省掉一次 SVIP 解压额度，也避免重复占容量。
         */
        val reused = ledger.all().lastOrNull { it.sourceFid == archiveFid }
        if (reused != null) {
            onProgress("复用已解压的文件…")
            val vids = runCatching { listVideos(cookie, reused.fid) }.getOrDefault(emptyList())
            if (vids.isNotEmpty()) return vids
            // 产物已被用户删了 → 从账本清掉，重新解压
            ledger.forget(listOf(reused.fid))
        }

        onProgress("正在解压 $archiveName…")
        val taskId = api.unarchive(cookie, archiveFid, targetDirFid)

        /*
         * ③ 轮询。
         */
        var waited = 0L
        var task: UnarchiveTask? = null
        while (waited < MAX_POLL_MS) {
            delay(POLL_INTERVAL_MS)
            waited += POLL_INTERVAL_MS
            val t = api.pollUnarchive(cookie, taskId)
            if (t.isFailed) {
                throw java.io.IOException(t.message.ifEmpty { "云解压失败" })
            }
            if (t.isDone) {
                task = t
                break
            }
        }

        val done = task ?: throw java.io.IOException("解压超时（超过 ${MAX_POLL_MS / 1000} 秒）")

        /*
         * ④ 立刻记账。
         *
         * 这一步**不能省** —— 没有账本记录，产出的文件就永远
         * 清理不掉，会变成用户网盘里的垃圾。
         */
        for (p in done.produced) {
            ledger.record(
                fid = p.fid,
                name = p.name,
                sourceFid = archiveFid,
                sourceName = archiveName,
            )
        }

        /*
         * ⑤ 在产出目录里找视频。
         *
         * 用产出目录 fid 列目录，不按名字搜根目录 ——
         * 后者可能撞上用户自己的同名目录。
         */
        onProgress("读取解压结果…")
        val first = done.produced.firstOrNull() ?: return emptyList()
        return listVideos(cookie, first.fid)
    }

    /** 列目录并只留视频文件。 */
    private suspend fun listVideos(cookie: String, dirFid: String): List<DriveEntry> =
        api.listAll(cookie, dirFid).filter { it.isVideo }

    /**
     * 精准清理：删掉所有记在账本里的解压产物。
     *
     * ## 只在调用方确认开关已开后才会被调到
     *
     * ## 安全设计
     *
     * - 只删账本里的 fid（来自 unarchive_result）
     * - **不删** `SoPlay云解压` 目录本身（用户还要继续用）
     * - 不碰任何非账本文件
     * - 单批失败不影响其他批；失败的留在账本里下次再试
     *
     * @return 实际删掉的条数
     */
    suspend fun cleanAll(cookie: String): Int {
        val entries = ledger.all()
        if (entries.isEmpty()) return 0

        var deleted = 0
        // 分批删，避免一次请求里塞太多 fid
        for (batch in entries.chunked(DELETE_BATCH)) {
            val fids = batch.map { it.fid }
            val ok = runCatching { api.deleteFids(cookie, fids) }.getOrDefault(0)
            if (ok > 0) {
                /*
                 * 只从账本移除**确认删除成功**的。
                 *
                 * 夸克这个接口是整批返回的，成功就是全成功。
                 * 失败时一个都不移除，留到下次。
                 */
                ledger.forget(fids)
                deleted += fids.size
            }
        }
        return deleted
    }

    /** 账本里待清理的数量（UI 展示用）。 */
    fun pendingCount(): Int = ledger.count()

    companion object {
        /** 轮询间隔。 */
        private const val POLL_INTERVAL_MS = 2_000L

        /**
         * 轮询上限。
         *
         * 4K 剧集单集解压通常 10~40 秒；给到 3 分钟足够覆盖
         * 大部分包，再久就该告诉用户「太慢」而不是无限等。
         */
        private const val MAX_POLL_MS = 180_000L

        /** 单次删除请求最多带多少个 fid。 */
        private const val DELETE_BATCH = 20
    }
}
