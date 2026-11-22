package app.quarkcinema

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * WebDAV 资源源。
 *
 * ## 列目录：PROPFIND
 *
 * WebDAV 用 `PROPFIND` 方法列目录，Depth: 1 拿一层子项，
 * 服务端返回 XML（multistatus），每个 `<response>` 是一个条目。
 *
 * ## 播放：http(s) 直连
 *
 * WebDAV 的文件 URL 就是普通 http(s) 地址，Basic Auth 走 header。
 * VLC 3.x 传不出长 header，但 Basic Auth 很短（`Basic base64(user:pass)`），
 * 实测可以直接塞 `:http-header`。所以我们用 [PlaySession.directHeaders]
 * 带给 VLC，不走 LocalMediaProxy。
 *
 * ## 路径
 *
 * 用相对 baseUrl 的 path（如 `/电影/xxx.mkv`），根是空串。
 * 拼完整 URL 时处理 baseUrl 结尾斜杠。
 */
class WebDavSource(
    private val account: ExternalSourceStore.Account,
    private val client: OkHttpClient = defaultClient(),
) : MediaSource {

    override val id: String get() = account.id
    override val displayName: String get() = account.displayName
    override val kind: MediaSource.Kind get() = MediaSource.Kind.WEBDAV

    private val authHeader: String by lazy {
        Credentials.basic(account.username, account.password)
    }

    /** baseUrl 去掉结尾斜杠，方便拼路径。 */
    private val base: String get() = account.baseUrl.trimEnd('/')

    /** 相对 path → 完整 URL。 */
    private fun fullUrl(path: String): String {
        if (path.isEmpty()) return "$base/"
        return "$base/${path.trimStart('/')}"
    }

    override suspend fun listDir(path: String): List<DriveEntry> = withContext(Dispatchers.IO) {
        val url = fullUrl(path)
        val request = Request.Builder()
            .url(url)
            .method("PROPFIND", null)
            .header("Depth", "1")
            .header("Authorization", authHeader)
            .build()

        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw java.io.IOException("WebDAV 列目录失败：HTTP ${resp.code}")
            }
            val body = resp.body?.string().orEmpty()
            parsePropfind(body, path)
        }
    }

    /**
     * 解析 PROPFIND 的 multistatus XML。
     *
     * 抽成 internal 供单测喂固定 XML —— 不需要网络。
     *
     * @param basePath 当前目录的相对路径，用来算子项相对路径
     */
    internal fun parsePropfind(xml: String, basePath: String): List<DriveEntry> {
        val out = ArrayList<DriveEntry>()
        // 每个 <response>...</response> 是一个条目（DAV: 命名空间前缀不固定）
        val responses = regexFindAll(xml, "<(?:[\\w-]+:)?response[\\s>][\\s\\S]*?</(?:[\\w-]+:)?response>")
        for (resp in responses) {
            val href = regexGroup(resp, "<(?:[\\w-]+:)?href>([\\s\\S]*?)</(?:[\\w-]+:)?href>")
                ?.trim()?.let { decodeXml(it) } ?: continue
            val isDir = regexGroup(resp, "<(?:[\\w-]+:)?resourcetype>([\\s\\S]*?)</(?:[\\w-]+:)?resourcetype>")
                ?.contains("collection", ignoreCase = true) == true
            val size = regexGroup(resp, "<(?:[\\w-]+:)?getcontentlength>([\\s\\S]*?)</(?:[\\w-]+:)?getcontentlength>")
                ?.trim()?.toLongOrNull() ?: 0L

            // href 可能是完整 URL 或绝对路径，取 path 部分
            val relPath = relativeOf(href)
            // PROPFIND Depth:1 会包含目录自身，跳过
            if (relPath == normalizedBase(basePath)) continue

            val name = relPath.substringAfterLast('/').ifBlank { relPath }
            if (name.isEmpty()) continue

            out.add(DriveEntry(
                fid = relPath,          // WebDAV 用路径当 opaque id
                fidToken = "",
                name = name,
                size = size,
                isDir = isDir,
            ))
        }
        return out
    }

    /** 从 href 算出相对 baseUrl 的路径。 */
    internal fun relativeOf(href: String): String {
        val pathPart = try {
            URI(href).rawPath
        } catch (e: Exception) {
            href.substringBefore('?')
        } ?: href.substringBefore('?')

        // baseUrl 的 path 前缀要剥掉
        val basePath = try {
            URI(base).rawPath
        } catch (e: Exception) { "" }.orEmpty().trimEnd('/')

        var rel = pathPart
        if (basePath.isNotEmpty() && rel.startsWith(basePath)) {
            rel = rel.removePrefix(basePath)
        }
        /*
         * WebDAV 服务端（AList/群晖等）返回的 href 常是 URL-encoded，
         * 如 `%E5%A4%B8%E5%85%8B` = 「夸克」。不解码的话 fid 是编码串、
         * 目录名也乱码。解码成 UTF-8。
         *
         * 关键坑：URLDecoder 会把「+」当空格解码（application/x-www-form-urlencoded
         * 语义），但 WebDAV href 里的 + 是文件名里的字面加号（真机见过
         * `Disney+.WEB-DL`）。解码前先占位保护，解完再还原。
         */
        return java.net.URLDecoder.decode(
            rel.trim('/').replace("+", "%2B"), "UTF-8"
        )
    }

    private fun normalizedBase(path: String): String = path.trim('/')

    override suspend fun playOf(path: String, siblings: List<DriveEntry>?): PlaySession {
        /*
         * 凭据内嵌进 URL（http://user:pass@host/path）—— VLC 的 http
         * access 模块对 URL 内嵌凭据的支持比 `:http-extra-header` 可靠。
         *
         * 路径每段做 percent-encode，保留 "/" 分隔符。
         * 真机踩坑：路径含空格、括号、全角冒号时，明文 URL 直接失效
         * （空格破坏 HTTP 请求行，curl 返回 000）；编码后 206 正常。
         * 中文目录编码后 AList 也能正常鉴权（早先那次 401 是偶发误判）。
         */
        val user = java.net.URLEncoder.encode(account.username, "UTF-8").replace("+", "%20")
        val pass = java.net.URLEncoder.encode(account.password, "UTF-8").replace("+", "%20")
        val auth = if (account.username.isEmpty()) "" else "$user:$pass@"
        val baseWithAuth = account.baseUrl.trimEnd('/').replace("://", "://$auth", ignoreCase = true)
        val encodedPath = path.trim('/').split('/').joinToString("/") { seg ->
            java.net.URLEncoder.encode(seg, "UTF-8")
                .replace("+", "%20")
                .replace("%2F", "/")
        }
        val url = if (encodedPath.isEmpty()) "$baseWithAuth/" else "$baseWithAuth/$encodedPath"

        val subs = findSubtitles(path, siblings)

        /*
         * 元信息探测能力：用 OkHttp 发 Range 请求读文件头，
         * 让 VlcPlayerScreen 能识别分辨率/HDR/杜比。
         * 大小和读取器在这里就算好 —— 大小来自 siblings（列目录时
         * 已拿到 getcontentlength），没有再发一次 HEAD 补。
         */
        var probeSize = siblings?.firstOrNull { it.fid == path }?.size
            ?: siblings?.firstOrNull { it.name == path.substringAfterLast('/') }?.size
            ?: 0L
        // 单文件直播（siblings=null）时没有 size，发一次 HEAD 补
        if (probeSize <= 0L) {
            probeSize = runCatching {
                val head = Request.Builder().url(fullUrl(path))
                    .head().header("Authorization", authHeader).build()
                client.newCall(head).execute().use { it.header("Content-Length")?.toLongOrNull() ?: 0L }
            }.getOrDefault(0L)
        }
        val probeReader: ((Long, Int) -> ByteArray)? = if (probeSize > 0L) {
            { off, len -> readRange(encodedPath, authHeader, off, len) }
        } else null

        return PlaySession(
            mediaUrl = url,
            cookie = "",
            isHls = false,
            durationMs = 0L,
            width = 0,
            height = 0,
            fid = MediaSource.key(id, path),  // 加源前缀，防跨源进度碰撞
            subtitles = subs,
            fileName = path.substringAfterLast('/'),
            directPlay = true,
            directHeaders = emptyMap(),  // 凭据已内嵌 URL，不需要 header
            sourceId = id,
            // 列目录要用「当前文件所在目录」，不是文件本身（否则 404）
            playlistFid = path.substringBeforeLast('/'),
            probeSize = probeSize,
            probeReader = probeReader,
        )
    }

    /**
     * 读文件的一个字节区间（同步，调用方已切到 IO 线程）。
     *
     * @param encodedPath 已 percent-encode 的路径
     */
    private fun readRange(
        encodedPath: String,
        auth: String,
        offset: Long,
        length: Int,
    ): ByteArray {
        val url = "$base/$encodedPath"
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=$offset-${offset + length - 1}")
            .header("Authorization", auth)
            .build()
        return client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return ByteArray(0)
            resp.body?.bytes() ?: ByteArray(0)
        }
    }

    /**
     * WebDAV 外挂字幕：先返回空。
     *
     * ## 为什么不做
     *
     * `SubtitleTrack` 只有一个 url，没有 header 字段。WebDAV 字幕
     * 下载要带 Basic Auth，而播放器层是按裸 url 去拉的。要支持得给
     * SubtitleTrack 加 headers 字段并改字幕下载链路（Media3 遗留） ——
     * 超出本次「能浏览+播放」的范围。
     *
     * 升级路径：SubtitleTrack 加 `headers: Map<String,String>`，
     * 字幕下载处（QuarkApi.findSubtitlesFor 的对偶）透传即可。
     */
    private suspend fun findSubtitles(
        videoPath: String,
        siblings: List<DriveEntry>?,
    ): List<SubtitleTrack> = emptyList()

    override suspend fun displayNameOf(path: String): String = path.substringAfterLast('/')

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        // ---- 轻量 XML 工具（不引第三方解析库，WebDAV 响应结构简单）----

        internal fun regexFindAll(text: String, pattern: String): List<String> {
            val r = Regex(pattern, RegexOption.IGNORE_CASE)
            return r.findAll(text).map { it.value }.toList()
        }

        internal fun regexGroup(text: String, pattern: String): String? {
            val r = Regex(pattern, RegexOption.IGNORE_CASE)
            return r.find(text)?.groupValues?.getOrNull(1)
        }

        internal fun decodeXml(s: String): String = s
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&amp;", "&")
    }
}
