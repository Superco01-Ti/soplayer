package app.quarkcinema

/**
 * 资源源抽象：把「夸克 / WebDAV / SMB」统一成同一套能力。
 *
 * ## 为什么需要这一层
 *
 * 之前 UI 直接持有 `QuarkApi`，列目录、取播放地址、找字幕全走它，
 * cookie 一路透传。接第二个源时如果不抽象，就会在十几个调用点
 * 写 `if (source == quark) ... else ...`，改一处漏一处。
 *
 * ## 抽象到什么程度
 *
 * 只抽象**浏览和播放**两件确定的事，不抽象刮削（刮削通过
 * `AppViewModel.bindScrapeRunner` 注入当前源的 listDir 即可）。
 *
 * ## path 是 opaque string
 *
 * 不叫 fid —— 因为每种源的寻址方式不同：
 * - 夸克：文件 ID（`a3f7...`）
 * - WebDAV：URL path（`/dav/电影/xxx.mkv`）
 * - SMB：`smb://host/share/path`
 *
 * 调用方只把它当不透明句柄传递，不解析语义。
 * 所有持久化 key（进度、缓存、绑定）要加 [id] 前缀防跨源碰撞。
 */
interface MediaSource {
    /** 源的稳定标识，作为持久化 key 的前缀。如 `quark` / `webdav:1` / `smb:2`。 */
    val id: String

    /** 显示名，账号页/面包屑用。 */
    val displayName: String

    /** 源类型，UI 用来选图标。 */
    val kind: Kind

    enum class Kind { QUARK, WEBDAV, SMB }

    /**
     * 列目录。
     *
     * @param path 目录路径，根用 [ROOT]
     * @return 条目列表。实现方负责把本源的条目映射成统一的 [DriveEntry]。
     */
    suspend fun listDir(path: String): List<DriveEntry>

    /**
     * 构造播放会话。
     *
     * ## 返回值怎么交给 VLC
     *
     * - [PlaySession.mediaUrl] 以 `smb://` 开头，或无需 header 的 `http(s)://`
     *   → VLC 直连（VlcPlayerScreen 不走 LocalMediaProxy）
     * - 需要 header/cookie 的（夸克）→ 仍走 LocalMediaProxy 代带 header
     *
     * @param path 文件路径
     * @param siblings 同目录条目，用于找外挂字幕。null 表示实现方自己查
     */
    suspend fun playOf(path: String, siblings: List<DriveEntry>?): PlaySession

    /** 取条目的显示名（深链只有 path 时用）。 */
    suspend fun displayNameOf(path: String): String

    /** 找同目录的外挂字幕，下载到 cacheDir 后返回。失败返回空列表不影响播放。 */
    suspend fun findSubtitles(
        videoName: String,
        siblings: List<DriveEntry>,
        cacheDir: java.io.File,
    ): List<SubtitleTrack> = emptyList()

    companion object {
        /** 所有源的根目录哨兵。 */
        const val ROOT = ""

        /** 给持久化 key 加源前缀，防跨源碰撞。 */
        fun key(sourceId: String, path: String): String = "$sourceId:$path"
    }
}
