package app.soplayer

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
        /** 在线源（荐片）：不走 MediaSource，切集用 WebData.playOnline。 */
        const val ONLINE_ID = "online"
        /** 系统「用其他应用打开」传进来的外部媒体：没有网盘/列表上下文。 */
        const val EXTERNAL_ID = "external"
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
        /*
         * 外部源读不出来不能拖垮整个源列表。
         *
         * ## 真机 bug（2026-12-12）
         *
         * 加密存储的密钥失效时（换机、恢复备份、系统升级），
         * `external.enabled()` 抛 KeyStoreException，一路传到
         * `ScrapeRunner.countWorks()` → 整个刮削收尾崩掉，
         * 界面显示「刮削中断」。
         *
         * 外部源（WebDAV/SMB）是**可选功能**，没配也能用夸克。
         * 所以这里兜住：读失败就当没有外部源，夸克照常。
         *
         * ExternalSourceStore 内部已各自 catch 过一轮，
         * 这层是最后防线 —— 万一还有漏网的路径，不至于让刮削挂掉。
         */
        try {
            external.enabled().forEach { account ->
                when (account.kind) {
                    MediaSource.Kind.WEBDAV -> list.add(WebDavSource(account))
                    MediaSource.Kind.SMB -> list.add(SmbSource(account))
                    MediaSource.Kind.QUARK -> Unit
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("SourceRegistry", "读外部源失败，按空处理：${e.message}", e)
        }
        return list
    }

    private fun quarkSource(): MediaSource = QuarkSource(quark, cookieOf)

    /**
     * 源的展示标签，给详情页的横向源列表用。
     *
     * 用户要能一眼分清「哪个平台哪个账号的网盘」或「哪个 WebDAV/SMB 服务」：
     *
     * ```
     * 夸克 · 零一              ← 平台 + 登录账号昵称
     * WebDAV · 群晖 NAS        ← 类型 + 用户起的名字
     * SMB · 家里路由共享
     * ```
     *
     * 取不到账号信息时回落到 sourceId，不返回空串（空标签会让用户
     * 完全不知道那是什么源）。
     */
    fun labelOf(sourceId: String): String {
        if (sourceId == QUARK_ID) {
            val nick = quarkNickname()
            return if (nick.isNotBlank()) "夸克 · $nick" else "夸克网盘"
        }
        val account = external.find(sourceId)
            ?: return sourceId
        val kind = when (account.kind) {
            MediaSource.Kind.WEBDAV -> "WebDAV"
            MediaSource.Kind.SMB -> "SMB"
            MediaSource.Kind.QUARK -> "夸克"
        }
        val name = account.displayName.ifBlank { account.baseUrl }
        return "$kind · $name"
    }

    /**
     * 夸克登录账号昵称。
     *
     * 由 UI 层在启动时注入（registry 不持有 CookieStore）。
     * 没注入或未登录时返回空串，标签回落到「夸克网盘」。
     */
    private fun quarkNickname(): String = nicknameOf?.invoke().orEmpty()

    /** 昵称提供者。UI 注入，见 `MainActivity`。 */
    var nicknameOf: (() -> String)? = null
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
