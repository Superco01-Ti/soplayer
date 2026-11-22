package app.quarkcinema

import android.content.Context

/**
 * 资源源注册表：sourceId → MediaSource。
 *
 * ## 为什么需要
 *
 * UI 里不该写 `if (id == quark) ... else if (kind == WEBDAV) ...` —
 * 那是每加一个源就要改十几处。统一在这里构建，UI 只管按 id 取。
 *
 * ## 夸克是特殊的
 *
 * 它要 cookie（每次可能刷新），不像外部源是静态账号。
 * 所以 QuarkSource 持有一个 `cookieProvider` 闭包，调用时才去
 * CookieStore 取最新 cookie。
 */
class SourceRegistry(
    private val context: Context,
    private val quark: QuarkApi,
    private val cookieOf: () -> String,
) {
    /** 夸克的固定 sourceId。 */
    companion object {
        const val QUARK_ID = "quark"
    }

    private val external = ExternalSourceStore(context)

    /** 构建一个源。夸克和外部源统一返回。 */
    fun get(sourceId: String): MediaSource? {
        if (sourceId == QUARK_ID) return quarkSource()
        val account = external.find(sourceId) ?: return null
        if (!account.enabled) return null
        return when (account.kind) {
            MediaSource.Kind.WEBDAV -> WebDavSource(account)
            MediaSource.Kind.SMB -> SmbSource(account)
            MediaSource.Kind.QUARK -> null
        }
    }

    /** 所有可用源，账号页/浏览页用。 */
    fun all(): List<MediaSource> {
        val list = mutableListOf<MediaSource>(quarkSource())
        external.enabled().forEach { account ->
            when (account.kind) {
                MediaSource.Kind.WEBDAV -> list.add(WebDavSource(account))
                MediaSource.Kind.SMB -> list.add(SmbSource(account))
                MediaSource.Kind.QUARK -> Unit
            }
        }
        return list
    }

    private fun quarkSource(): MediaSource = QuarkSource(quark, cookieOf)
}

/**
 * 把现有 QuarkApi 包装成 MediaSource。
 *
 * 关键：cookie 不缓存在这里，调用时通过 [cookieOf] 取最新的 ——
 * 夸克登录态会刷新，缓存旧 cookie 会 401。
 */
class QuarkSource(
    private val api: QuarkApi,
    private val cookieOf: () -> String,
) : MediaSource {
    override val id: String get() = SourceRegistry.QUARK_ID
    override val displayName: String get() = "夸克网盘"
    override val kind: MediaSource.Kind get() = MediaSource.Kind.QUARK

    override suspend fun listDir(path: String): List<DriveEntry> {
        val fid = if (path.isEmpty()) "0" else path
        return api.listDrive(cookieOf(), fid)
    }

    override suspend fun playOf(path: String, siblings: List<DriveEntry>?): PlaySession {
        val cookie = cookieOf()
        val session = api.createPlaySession(cookie, path)
        val name = siblings?.firstOrNull { it.fid == path }?.name
            ?: api.fileNameOf(cookie, path)
        /*
         * 字幕不在这里找 —— MainActivity.playVideo 里还会用
         * session.cookie（含 __puus）单独找一次并 copy 进去。
         * 这里重复找会用旧 cookie，反而可能 412。
         */
        return session.copy(fileName = name)
    }

    override suspend fun displayNameOf(path: String): String = api.fileNameOf(cookieOf(), path)

    override suspend fun findSubtitles(
        videoName: String,
        siblings: List<DriveEntry>,
        cacheDir: java.io.File,
    ): List<SubtitleTrack> = api.findSubtitlesFor(
        cookie = cookieOf(), videoName = videoName, siblings = siblings, cacheDir = cacheDir
    )
}
