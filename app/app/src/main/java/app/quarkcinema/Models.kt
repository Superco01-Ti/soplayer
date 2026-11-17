package app.quarkcinema

/**
 * 一条可播放的搜索结果。
 *
 * 来自上游的五元数组 [tag, title, link, netdisk, id]，
 * 但这里只保留我们真正要用的字段 —— 上游的 netdisk 标签不可信
 * （实测混进过别家域名），渠道判断改为校验 URL 的 host。
 */
data class SearchHit(
    val title: String,
    val shareUrl: String,
    val shareId: String,
    val curated: Boolean,
)

/** 分享里的一个文件（已展平，目录不单独存在）。 */
data class ShareFile(
    val fid: String,
    val fidToken: String,
    val name: String,
    val size: Long,
) {
    val isVideo: Boolean
        get() = VIDEO_EXT.containsMatchIn(name)

    val readableSize: String
        get() = when {
            size <= 0L -> ""
            size < 1024L * 1024L -> "${size / 1024} KB"
            size < 1024L * 1024L * 1024L -> "${size / 1024 / 1024} MB"
            else -> String.format("%.1f GB", size / 1024.0 / 1024.0 / 1024.0)
        }

    companion object {
        private val VIDEO_EXT =
            Regex("""\.(mkv|mp4|mov|avi|ts|m2ts|wmv|flv|webm|rmvb|m4v)$""", RegexOption.IGNORE_CASE)
    }
}

/** 解析出来的一个分享。 */
data class ResolvedShare(
    val pwdId: String,
    val stoken: String,
    val files: List<ShareFile>,
) {
    val videos: List<ShareFile> get() = files.filter { it.isVideo }
}

/** 播放会话：HLS 清单地址 + 能过 CDN 校验的完整 cookie。 */
data class PlaySession(
    val manifestUrl: String,
    val cookie: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
)

/** 搜索结果页要展示的状态。 */
sealed interface SearchState {
    data object Idle : SearchState
    data object Loading : SearchState
    data class Success(val hits: List<SearchHit>, val elapsedMs: Long) : SearchState
    data class Failure(val message: String) : SearchState
}

/**
 * 当前在哪一页。
 *
 * `Play` 里带 `from` 是刻意的：从播放页返回应该回到**文件列表**，
 * 而不是一路跳回搜索结果。之前没带来源，返回就直接跳到搜索页，
 * 用户还得重新点一次片子。
 */
sealed interface Screen {
    data object Search : Screen
    data class Files(val hit: SearchHit) : Screen
    data class Play(
        val session: PlaySession,
        val title: String,
        val from: SearchHit,
    ) : Screen
}
