package app.quarkcinema

import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * SMB 资源源。
 *
 * ## 列目录用 smbj，播放交给 LibVLC
 *
 * - 列目录：smbj 连 SMB 共享，`DiskShare.list()` 拿文件列表
 * - 播放：`smb://user:pass@host/share/path` URL 直接给 VLC，
 *   它内置的 smb2 access 模块自己解析（已验证 libvlc.so 里有此模块）
 *
 * 所以播放**不需要** smbj，也不用自己写 HTTP 代理 ——
 * 这是选 smb:// 直连而非本地代理的关键收益。
 *
 * ## baseUrl 格式
 *
 * `smb://host/share` 或 `smb://host:445/share` —— **必须含 share 名**。
 * 因为 smbj 0.13 没有便捷的「列所有共享」API，而实际用户也知道
 * 自己要连哪个共享。path 是 share 内的相对路径，根是空串。
 */
class SmbSource(
    private val account: ExternalSourceStore.Account,
) : MediaSource {

    override val id: String get() = account.id
    override val displayName: String get() = account.displayName
    override val kind: MediaSource.Kind get() = MediaSource.Kind.SMB

    /** baseUrl 解析出的 host、port、share。 */
    private val host: String
    private val port: Int
    private val share: String

    init {
        val uri = URI(account.baseUrl)
        host = uri.host ?: account.baseUrl.removePrefix("smb://").substringBefore('/').substringBefore(':')
        port = if (uri.port > 0) uri.port else 445
        share = uri.path.trim('/').substringBefore('/')
        require(share.isNotEmpty()) { "SMB 地址必须包含共享名，如 smb://host/share" }
    }

    override suspend fun listDir(path: String): List<DriveEntry> = withContext(Dispatchers.IO) {
        val inner = path.trim('/')
        val client = SMBClient()
        try {
            val connection = client.connect(host, port)
            val session = connection.authenticate(
                AuthenticationContext(account.username, account.password.toCharArray(), null)
            )
            val disk = session.connectShare(share) as? DiskShare
                ?: throw java.io.IOException("无法访问共享：$share")
            try {
                // smbj 的 list 路径用反斜杠，根目录传空串
                val listPath = if (inner.isEmpty()) "" else inner.replace('/', '\\')
                val prefix = if (inner.isEmpty()) "" else "$inner/"

                disk.list(listPath).map { info ->
                    val name = info.fileName
                    val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value.toLong()) != 0L
                    DriveEntry(
                        fid = "$prefix$name",   // 相对当前目录的路径
                        fidToken = "",
                        name = name,
                        size = info.endOfFile,
                        isDir = isDir,
                    )
                }.filter { it.name != "." && it.name != ".." }
            } finally {
                disk.close()
                session.close()
                connection.close()
            }
        } finally {
            client.close()
        }
    }

    /**
     * 拼 smb:// URL，凭据内嵌。
     *
     * 用户名密码做 percent-encode，避免特殊字符破坏 URL。
     */
    internal fun smbUrl(path: String): String {
        val user = encode(account.username)
        val pass = encode(account.password)
        val auth = if (user.isEmpty()) "" else "$user:$pass@"
        return "smb://$auth$host:$port/$share/${path.trimStart('/')}"
    }

    override suspend fun playOf(path: String, siblings: List<DriveEntry>?): PlaySession = PlaySession(
        mediaUrl = smbUrl(path),
        cookie = "",
        isHls = false,
        durationMs = 0L,
        width = 0,
        height = 0,
        fid = MediaSource.key(id, path),
        fileName = path.substringAfterLast('/'),
        directPlay = true,
        // smb:// 的凭据已内嵌在 URL 里，不需要额外 header
        directHeaders = emptyMap(),
        sourceId = id,
        // 列目录要用父目录，不是文件本身
        playlistFid = path.substringBeforeLast('/'),
    )

    override suspend fun displayNameOf(path: String): String = path.substringAfterLast('/')

    companion object {
        /** URL 组件 percent-encoding。 */
        internal fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")
    }
}
