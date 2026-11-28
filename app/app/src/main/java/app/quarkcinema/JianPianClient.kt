package app.quarkcinema

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 荐片（h5.jianpian.tv）在线资源客户端。
 *
 * ## 这是在线源，和夸克网盘源完全分开
 *
 * 网盘源返回的是「分享链接」——下载到网盘才能播；在线源返回的是
 * **可直接播放的 m3u8 直链**（media/access），不用转存。
 *
 * ## 加密协议（站点 business_api_requires_crypto=true）
 *
 * 身份本地生成，不需要注册（status 里 device_enrollment_required=false）：
 * · installationId = UUID，存 SharedPreferences
 * · credential = 32 随机字节 base64url，存 SharedPreferences
 *
 * 密钥派生（全 HMAC-SHA256）：
 *   root = HMAC(SHA256("jp-api-v1\0" + installationId), credential)
 *   requestAuth / requestBody / responseBody = HMAC(root, label + 0x01)
 *
 * 请求：GET+h5 时 URL 追加 __jp_crypto_request=<hex(12随机)>；
 * POST body 用 AES-GCM(requestBody, nonce, body, AAD=jp-api-request-v1\n...)；
 * 签名 = base64url(HMAC(requestAuth, method\nuri\nts\nnonce\nhex(sha256(body))))。
 * 响应是 AES-GCM 信封，用 responseBody 解密，AAD 含 method/uri/status/ts/nonce/installationId。
 *
 * 协议细节来自站点 /assets/index-*.js 的实测复刻（2026-11-28 验证通过）。
 */
class JianPianClient(private val context: Context) {

    private val prefs = context.getSharedPreferences("jp_identity", Context.MODE_PRIVATE)
    private val random = SecureRandom()

    private val installationId: String by lazy {
        var v = prefs.getString(KEY_INSTALL, "") ?: ""
        if (v.length < 16) {
            v = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_INSTALL, v).apply()
        }
        v
    }
    private val credential: String by lazy {
        var v = prefs.getString(KEY_CRED, "") ?: ""
        if (v.isEmpty()) {
            v = b64Url(randomBytes(32))
            prefs.edit().putString(KEY_CRED, v).apply()
        }
        v
    }

    private val keys: Keys by lazy { deriveKeys() }
    private data class Keys(val requestAuth: ByteArray, val requestBody: ByteArray, val responseBody: ByteArray)

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // ---------------------------------------------------------------- 加密原语

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }
    private fun b64Url(b: ByteArray): String = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    private fun unb64Url(s: String): ByteArray = Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP)
    private fun sha256(b: ByteArray): ByteArray = java.security.MessageDigest.getInstance("SHA-256").digest(b)
    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    private fun deriveKeys(): Keys {
        val seed = sha256(("jp-api-v1\u0000" + installationId).toByteArray(Charsets.UTF_8))
        val root = hmac(seed, credential.toByteArray(Charsets.UTF_8))
        fun sub(label: String): ByteArray = hmac(root, label.toByteArray(Charsets.UTF_8) + byteArrayOf(1))
        return Keys(
            requestAuth = sub("jp-api-request-auth-v1"),
            requestBody = sub("jp-api-request-body-v1"),
            responseBody = sub("jp-api-response-body-v1"),
        )
    }

    private fun aesGcm(mode: Int, key: ByteArray, nonce: ByteArray, data: ByteArray, aad: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(aad)
        }.doFinal(data)

    // ---------------------------------------------------------------- 请求

    /**
     * 调一次业务 API，返回解密后的 JSONObject。
     * @param body 非 null 走 POST（body 加密）；null 走 GET
     */
    private suspend fun api(path: String, params: Map<String, Any?> = emptyMap(), body: Any? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val ts = System.currentTimeMillis() / 1000
            val nonce = randomBytes(12)
            val q = if (params.isEmpty()) "" else "?" + params.entries.joinToString("&") { (k, v) ->
                "$k=${java.net.URLEncoder.encode(v?.toString().orEmpty(), "UTF-8")}"
            }
            val sep = if (q.isEmpty()) "?" else "&"
            // GET+h5：URL 追加 __jp_crypto_request=<hex(12随机)>，签名用完整 uri
            val cryptoReq = randomBytes(12).joinToString("") { "%02x".format(it) }
            val uri = "$path$q$sep" + "__jp_crypto_request=$cryptoReq"

            val method: String
            val payload: ByteArray
            val extraHeaders: Pair<String, String>?
            if (body != null) {
                method = "POST"
                val raw = when (body) {
                    is String -> body.toByteArray(Charsets.UTF_8)
                    else -> (body as JSONObject).toString().toByteArray(Charsets.UTF_8)
                }
                val aad = "jp-api-request-v1\n$method\n$uri\n$ts\n${b64Url(nonce)}\n$installationId".toByteArray(Charsets.UTF_8)
                val ct = aesGcm(Cipher.ENCRYPT_MODE, keys.requestBody, nonce, raw, aad)
                val env = JSONObject().put("v", 1).put("alg", "A256GCM").put("ts", ts).put("data", b64Url(ct)).toString()
                payload = env.toByteArray(Charsets.UTF_8)
                extraHeaders = "Content-Type" to "application/vnd.jp.encrypted+json"
            } else {
                method = "GET"
                payload = ByteArray(0)
                extraHeaders = null
            }
            val bodyHex = sha256(payload).joinToString("") { "%02x".format(it) }
            val sigData = "$method\n$uri\n$ts\n${b64Url(nonce)}\n$bodyHex".toByteArray(Charsets.UTF_8)
            val sig = b64Url(hmac(keys.requestAuth, sigData))

            val req = Request.Builder().url(BASE + uri)
                .header("Accept", "application/json, application/problem+json")
                .header("X-Client-App", "jp")
                .header("X-Client-Platform", "h5")
                .header("X-Client-Version", VERSION)
                .header("X-Client-Build", "1")
                .header("X-Device-ID", installationId)
                .header("Accept-Language", "zh-CN")
                .header("X-JP-Runtime-Authorization", "Bearer $credential")
                .header("X-JP-Crypto-Version", "1")
                .header("X-JP-Accept-Business-Status", "body")
                .header("X-JP-Timestamp", ts.toString())
                .header("X-JP-Nonce", b64Url(nonce))
                .header("X-JP-Signature", sig)
                .header("User-Agent", USER_AGENT)
                .apply { extraHeaders?.let { header(it.first, it.second) } }
                .let { if (body != null) it.post(payload.toRequestBody("application/vnd.jp.encrypted+json".toMediaTypeOrNull())) else it.get() }
                .build()

            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IllegalStateException("荐片接口 HTTP ${resp.code}: ${text.take(120)}")
                val ctype = resp.header("Content-Type").orEmpty()
                if (!ctype.contains("encrypted", true) && resp.header("X-JP-Crypto-Version") != "1") {
                    // status 等未加密端点
                    return@withContext JSONObject(text)
                }
                val env = JSONObject(text)
                if (env.optInt("v") != 1 || env.optString("alg") != "A256GCM") {
                    throw IllegalStateException("荐片返回非法加密信封")
                }
                val nonce2 = unb64Url(env.optString("nonce"))
                val aad2 = "jp-api-response-v1\n$method\n$uri\n${resp.code}\n$ts\n${b64Url(nonce)}\n$installationId".toByteArray(Charsets.UTF_8)
                val plain = aesGcm(Cipher.DECRYPT_MODE, keys.responseBody, nonce2, unb64Url(env.optString("data")), aad2)
                JSONObject(String(plain, Charsets.UTF_8))
            }
        }

    // ---------------------------------------------------------------- 业务 API

    /** 搜索作品：返回 items（title/poster_url/year/kind/id…）。 */
    suspend fun search(keyword: String, page: Int = 1, pageSize: Int = 30): List<OnlineWork> =
        api("/api/v1/search", mapOf("q" to keyword, "page" to page, "page_size" to pageSize))
            .optJSONArray("items").orEmpty().map { parseWork(it as JSONObject) }

    /**
     * 作品详情：比搜索结果多出 credits（演职员）/classes（标签）/
     * backdrop_url（横版剧照）/heat_score/score/summary。
     * 站点数据里这些字段只在详情接口给，搜索结果里是 null。
     */
    suspend fun workDetail(workId: String): OnlineWork = parseWork(api("/api/v1/works/$workId"))

    /** 播放清单：剧集的集列表 + 线路列表。 */
    suspend fun manifest(workId: String): JSONObject = api("/api/v1/works/$workId/playback-manifest")

    /** 某线路下的集列表。 */
    suspend fun episodes(workId: String, lineKey: String, page: Int = 1, pageSize: Int = 200): List<OnlineEpisode> =
        api("/api/v1/works/$workId/episodes", mapOf("page" to page, "page_size" to pageSize, "line_key" to lineKey))
            .optJSONArray("items").orEmpty().map { o ->
                val j = o as JSONObject
                OnlineEpisode(key = j.optString("key"), index = j.optInt("index"), name = j.optString("name"))
            }

    /** 取某集某线路的可播直链（m3u8/mp4）。 */
    suspend fun mediaAccess(workId: String, episodeIndex: Int, lineKey: String): OnlinePlayback {
        val d = api("/api/v1/media/access", body = JSONObject()
            .put("work_id", workId.toIntOrNull() ?: 0)
            .put("episode_index", episodeIndex)
            .put("preferred_line_key", lineKey)
            .put("delivery_type", "playback"))
        return OnlinePlayback(
            url = d.optString("url"),
            protocol = d.optString("protocol"),
            lineKey = d.optString("danmaku_line_key").ifBlank { lineKey },
        )
    }

    private fun parseWork(o: JSONObject) = OnlineWork(
        id = o.optString("id"),
        title = o.optString("title"),
        originalTitle = o.optString("original_title"),
        kind = normalizeKind(o.optString("kind")),
        year = o.optInt("year"),
        area = o.optString("area"),
        language = o.optString("language"),
        score = o.optInt("score"),
        posterUrl = o.optString("poster_url"),
        backdropUrl = o.optString("backdrop_url"),
        remarks = o.optString("remarks"),
        synopsis = o.optString("synopsis").ifBlank { o.optString("summary") },
        heatScore = o.optInt("heat_score"),
        classes = o.optJSONArray("classes")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        }.orEmpty(),
        credits = o.optJSONArray("credits")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                /* 上游 credits 数组里混过非对象元素，强转会炸整个详情；跳过即可 */
                val j = arr.optJSONObject(i) ?: return@mapNotNull null
                OnlineCredit(
                    name = j.optString("name"),
                    role = normalizeRole(j.optString("role")),
                    sortOrder = j.optInt("sort_order"),
                )
            }.filter { it.name.isNotBlank() }.sortedBy { it.sortOrder }
        }.orEmpty(),
    )

    /** 站点 kind 有 8 种；归一到展示层可用的分类。 */
    private fun normalizeKind(k: String): String = when (k.lowercase()) {
        "movie" -> "movie"
        "anime" -> "anime"
        "variety" -> "variety"
        "doc", "documentary" -> "documentary"
        "short", "short_drama" -> "short"
        "sports" -> "sports"
        "adult" -> "adult"
        else -> "series"  // series 及未知一律按剧集处理，不再误归成电影
    }

    private fun normalizeRole(r: String): String = when (r.lowercase()) {
        "director" -> "导演"
        "writer" -> "编剧"
        else -> "演员"
    }

    companion object {
        private const val BASE = "https://h5.jianpian.tv"
        private const val VERSION = "5.1.5"
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
        private const val KEY_INSTALL = "installation_id"
        private const val KEY_CRED = "credential"
    }
}

/** 在线源作品（作品级元数据，无画质字段）。 */
data class OnlineWork(
    val id: String,
    val title: String,
    val originalTitle: String,
    val kind: String,          // movie / series / anime / variety / documentary / short / sports / adult
    val year: Int,
    val area: String,
    val language: String,
    val score: Int,
    val posterUrl: String,
    val backdropUrl: String,   // 横版剧照（详情页背景，优先于海报）
    val remarks: String,
    val synopsis: String,
    val heatScore: Int,
    val classes: List<String>,
    val credits: List<OnlineCredit>,
)

/** 演职员：role 已归一成中文（演员/导演/编剧）。 */
data class OnlineCredit(val name: String, val role: String, val sortOrder: Int)

data class OnlineEpisode(val key: String, val index: Int, val name: String)

data class OnlinePlayback(val url: String, val protocol: String, val lineKey: String)

private fun JSONArray.orEmpty(): List<Any> = (0 until length()).map { get(it) }
