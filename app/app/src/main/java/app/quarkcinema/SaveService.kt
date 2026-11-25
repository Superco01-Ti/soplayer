package app.quarkcinema

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * 转存业务流程：**解析分享 → 定位源条目 → 转存到目标文件夹**。
 *
 * ## 为什么单独一层
 *
 * [QuarkApi] 只提供原子操作（`resolveShare` / `listShareDir` / `saveToDrive`），
 * 而「转存」是一次多步编排：
 *
 * ```
 * shareUrl ──resolveShare──▶ DirListing（根目录内容）
 *                                │
 *                          选要转存的那个条目
 *                                │
 *           ──saveToDrive(listing, entry, toPdirFid)──▶ 目标文件夹
 * ```
 *
 * 早先这段编排写在 Compose 的 `FilesPage` 里，Web 化时随文件一起删掉了 ——
 * 于是 `pendingSave` 有数据、save 页能选文件夹，但**没有任何地方真正执行转存**。
 * 这层把它补回来，和 UI 解耦，谁都能调。
 */
class SaveService(
    private val quark: QuarkApi,
    private val viewModel: AppViewModel,
) {

    /**
     * 解析分享，挑出要转存的条目。
     *
     * ## 挑哪个
     *
     * 搜索结果给的是一整条分享，里面可能是：
     * · 单个文件（`某某剧.S01E01.mkv`）
     * · 一个文件夹（`某某剧 全60集`）
     * · 混装（几个不同片子）
     *
     * 优先取**文件夹**（剧集/合集通常是文件夹，转存整个才完整）；
     * 没有文件夹就取**最大的视频文件**（避免转存到预告片/花絮）。
     *
     * @return 解析出的 (listing, 选中的条目)，失败返回 null 并记日志。
     */
    suspend fun resolveSource(shareUrl: String, cookie: String): Pair<DirListing, DriveEntry>? =
        withContext(Dispatchers.IO) {
            if (shareUrl.isBlank()) return@withContext null
            if (cookie.isBlank()) return@withContext null

            val listing = try {
                /*
                 * 先看缓存 —— 用户可能刚在搜索页点进去看过目录，
                 * 再点转存不该重新解析一遍（多两次 HTTP）。
                 *
                 * stoken 直接从 DirListing 拿：`resolveShare` 返回的
                 * listing 自带 stoken，不需要另存一份（早先这里
                 * 绕了一圈去查缓存，查不到就存空串，等于白写）。
                 */
                viewModel.cachedShare(shareUrl) ?: run {
                    val fresh = quark.resolveShare(cookie, shareUrl)
                    viewModel.putShare(shareUrl, fresh, fresh.stoken)
                    fresh
                }
            } catch (e: Exception) {
                DevLog.w("Save", "解析分享失败：${e.message}")
                return@withContext null
            }

            val picked = pickEntry(listing) ?: run {
                DevLog.w("Save", "分享里没有可转存的条目")
                return@withContext null
            }
            listing to picked
        }

    /**
     * 从目录内容里挑要转存的条目。
     *
     * 优先级：文件夹 > 最大的视频 > 任意条目。
     */
    private fun pickEntry(listing: DirListing): DriveEntry? {
        listing.dirs.firstOrNull()?.let { return it }
        val videos = listing.entries.filter { it.isVideo }
        if (videos.isNotEmpty()) return videos.maxByOrNull { it.size }
        return listing.entries.firstOrNull()
    }

    /**
     * 执行转存。
     *
     * @param toPdirFid 目标文件夹 fid，`"0"` 是根目录。
     * @return 转存成功的条目名。
     */
    suspend fun save(cookie: String, toPdirFid: String): String =
        withContext(Dispatchers.IO) {
            val pending = viewModel.pendingSave
                ?: throw IOException("没有待转存的内容")

            if (cookie.isBlank()) throw IOException("请先连接夸克网盘")

            viewModel.savingText = "正在转存「${pending.entryName}」…"

            try {
                val resolved = resolveSource(pending.shareUrl, cookie)
                    ?: throw IOException("分享已失效或没有可转存的内容")
                val (listing, entry) = resolved

                viewModel.savingText = "正在转存到网盘…"
                val savedName = quark.saveToDrive(
                    cookie = cookie,
                    listing = listing,
                    entry = entry,
                    toPdirFid = toPdirFid,
                )

                viewModel.markSaved(savedName)
                /*
                 * 转存完清掉上下文 —— 留着的话下次进 save 页
                 * 还会显示上一部片子，用户以为没转成功。
                 * 但**目标目录要保留**：连着转几部同一部剧的不同集时，
                 * 每次都要重新选目录很烦。
                 */
                viewModel.clearSavePending()
                DevLog.i("Save", "转存成功：$savedName → fid=$toPdirFid")
                savedName
            } finally {
                viewModel.savingText = null
            }
        }
}
