package app.quarkcinema

/**
 * 播放列表。
 *
 * ## 规则（Master 定）
 *
 * **只映射网盘同目录下的视频文件**，不跨目录、不跨分享、不做剧集聚合。
 *
 * ```
 * /某剧/第01集.mp4   ← 同一目录
 * /某剧/第02集.mp4
 * /某剧/第03集.mp4
 * /某剧/字幕.srt     ← 不是视频，不进列表
 * /某剧/花絮/        ← 是目录，不进列表
 * ```
 *
 * ## 退化行为
 *
 * 拿不到目录、或目录里只有当前这一个视频时，列表就只含当前项 ——
 * 面板仍然能打开，只是没什么可切。**不报错、不弹提示**，
 * 因为「这部片没有同目录兄弟」是正常情况，不是异常。
 *
 * ## 为什么要带进度
 *
 * 预览栏要显示每一集的播放进度，用户才知道自己看到哪了。
 * 进度来自 `PlaybackProgress`，和续播用的是同一份数据。
 */
data class Playlist(
    /** 列表项，按文件名排序。 */
    val items: List<Item>,

    /** 当前播放项在 [items] 里的下标；-1 表示不在列表里（异常兜底）。 */
    val currentIndex: Int,
) {
    /** 是否只有当前一项（此时面板没有切换价值）。 */
    val isTrivial: Boolean
        get() = items.size <= 1

    /**
     * 一个列表项。
     *
     * @param fid 文件 id，切换播放时用它取新会话
     * @param name 文件名（已去掉扩展名，显示用）
     * @param progressMs 上次看到的位置，0 表示没看过
     * @param durationMs 上次记录的总时长，用来算进度百分比
     */
    data class Item(
        val fid: String,
        val name: String,
        val sizeBytes: Long = 0L,
        val progressMs: Long = 0L,
        val durationMs: Long = 0L,
        /**
         * 是否已看完。
         *
         * ## 为什么不靠 `progressMs >= durationMs - 30s` 算
         *
         * 因为看完时会把位置清成 0（让下次从头播）。那一刻之后
         * 位置和时长对不上，算出来永远是「没进度」——
         * 列表里那一集就会一直显示「未看」。
         *
         * 所以完成状态由 `PlaybackProgress` 单独打标记，这里透传。
         */
        val finished: Boolean = false,
    ) {
        /** 已看进度 0f~1f；看完恒为 1，没看过或时长未知返回 0。 */
        val progressFraction: Float
            get() = when {
                finished -> 1f
                durationMs > 0 -> (progressMs.toFloat() / durationMs).coerceIn(0f, 1f)
                else -> 0f
            }

        /** 是否已看完。 */
        val isFinished: Boolean
            get() = finished

        /** 是否看过但没看完。 */
        val isInProgress: Boolean
            get() = !finished && progressMs > 10_000L
    }
}

/**
 * 播放列表加载。
 *
 * 从网盘拉同目录文件，过滤出视频，附上各自的播放进度。
 */
object PlaylistLoader {

    private const val TAG = "Playlist"

    /**
     * 加载 [currentFid] 所在目录的播放列表。
     *
     * @return 永远返回非空结果 —— 任何一步失败都退化成「只有当前项」
     */
    suspend fun load(
        api: QuarkApi,
        context: android.content.Context,
        cookie: String,
        currentFid: String,
        currentName: String,
        currentSize: Long = 0L,
        /**
         * 可选的列目录闭包。外部源（WebDAV/SMB）传入自己的 listDir，
         * 绕开 api.siblingsOf 的夸克专属调用。null 时用夸克 api（兼容）。
         */
        listDir: (suspend (String) -> List<DriveEntry>)? = null,
    ): Playlist {
        val fallback = Playlist(
            items = listOf(
                Playlist.Item(
                    fid = currentFid,
                    name = displayName(currentName),
                    sizeBytes = currentSize,
                    progressMs = PlaybackProgress.positionOf(context, currentFid),
                    durationMs = PlaybackProgress.durationOf(context, currentFid),
                    finished = PlaybackProgress.isFinished(context, currentFid),
                )
            ),
            currentIndex = 0,
        )

        /*
         * 复用 `siblingsOf` —— 它内部已经做了「查 pdir_fid → 列目录」，
         * 而且异常时返回空表而不是抛，正好符合播放列表的退化要求。
         *
         * 不自己再写一遍 `/file/info` + `/file/sort`：
         * 那会是同一段逻辑的第二份实现，改一处忘一处就出 bug。
         */
        val siblings = runCatching {
            if (listDir != null) listDir(currentFid) else api.siblingsOf(cookie, currentFid)
        }.getOrElse {
            android.util.Log.i(TAG, "列目录失败（${it.message}），退化为单项")
            return fallback
        }

        /*
         * 只留视频文件。
         *
         * `isVideo` 用扩展名判断（mp4/mkv/avi/mov/ts/m2ts…），
         * 目录和字幕自然被排除。
         */
        val videos = siblings.filter { it.isVideo }
        if (videos.isEmpty()) {
            android.util.Log.i(TAG, "目录里没有视频，退化为单项")
            return fallback
        }

        /*
         * 按文件名排序。
         *
         * 剧集命名通常是 `S01E01` / `第01集` / `01.mp4`，字典序刚好对。
         * 不用自然排序是因为夸克返回的顺序本身不稳定（按 file_type +
         * updated_at 排），而文件名里的序号才是用户认知的顺序。
         */
        val sorted = videos.sortedBy { it.name.lowercase() }

        val items = sorted.map { e ->
            /*
             * 三样都从 `PlaybackProgress` 读。
             *
             * 早先这里写的是 `durationMs = if (...) 0L else 0L` ——
             * 三元两边都是 0，等于永远读不到时长，于是进度条一帧都
             * 没画过、百分比恒为 0%。这次一并修正。
             */
            Playlist.Item(
                fid = e.fid,
                name = displayName(e.name),
                sizeBytes = e.size,
                progressMs = PlaybackProgress.positionOf(context, e.fid),
                durationMs = PlaybackProgress.durationOf(context, e.fid),
                finished = PlaybackProgress.isFinished(context, e.fid),
            )
        }

        val idx = items.indexOfFirst { it.fid == currentFid }
        android.util.Log.i(
            TAG,
            "同目录 ${items.size} 个视频，当前在 ${if (idx >= 0) idx else -1}",
        )

        return if (idx >= 0) {
            Playlist(items, idx)
        } else {
            /*
             * 当前文件不在列表里（极少见：列目录和取会话之间文件被移走）。
             * 把当前项插到最前面，保证用户能看到自己在播什么。
             */
            Playlist(
                items = listOf(
                    Playlist.Item(
                        fid = currentFid,
                        name = displayName(currentName),
                        sizeBytes = currentSize,
                        progressMs = PlaybackProgress.positionOf(context, currentFid),
                        durationMs = PlaybackProgress.durationOf(context, currentFid),
                        finished = PlaybackProgress.isFinished(context, currentFid),
                    )
                ) + items,
                currentIndex = 0,
            )
        }
    }

    /**
     * 文件名 → 显示名。
     *
     * 去掉扩展名，并把常见的技术标记去掉一部分，让列表更好读：
     *
     * ```
     * Reawakened.Man.2026.1080p.WEB-DL.FHD.H.264.AAC2.0-HamiltonShare.mp4
     *   → Reawakened.Man.2026.1080p.WEB-DL.FHD.H.264.AAC2.0-HamiltonShare
     * ```
     *
     * 注意**不去掉分辨率/编码** —— 同名剧集不同版本靠这些区分，
     * 去掉了反而分不清。只去扩展名。
     */
    private fun displayName(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }
}
