package app.quarkcinema

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 会话探测器：判断一串 cookie 到底能不能打接口。
 *
 * ## 为什么不看 cookie 名字
 *
 * 追剧插件踩过这个坑：一开始死盯 `__st_drive` 这个键，
 * 但 PC 网页登录根本不写它 —— 用户明明登录成功，插件却一直报"没凭据"。
 *
 * 正确做法是**不看键名，直接问服务器**：只要这串 cookie 能换来账号数据，
 * 就是真登录。键名叫什么都无所谓。
 *
 * ## 用什么接口探测
 *
 * `/account/info` 是换会话时用的同一个接口，游客态和登录态的返回不同：
 *   · 登录态：success=true 且 data 里有 nick_name / member_type
 *   · 游客态：success=false 或 data 为空
 */
object SessionProbe {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** 快速判定：能不能用。 */
    suspend fun isUsable(cookie: String): Boolean {
        if (cookie.isBlank()) return false
        return try {
            val payload = fetchAccountInfo(cookie)
            payload?.optBoolean("success") == true &&
                payload.optJSONObject("data")?.let { data ->
                    data.optString("nick_name").isNotEmpty() || data.optString("nickname").isNotEmpty()
                } == true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 同 [isUsable] 的阻塞版本。
     *
     * 给 `LoginWebActivity` 的轮询线程用 —— 那里是普通 Thread 而非协程，
     * 调用 suspend 函数需要额外搭 bridge，不如直接暴露一个同步入口。
     */
    fun isUsableBlocking(cookie: String): Boolean {
        if (cookie.isBlank()) return false
        return try {
            val request = Request.Builder()
                .url("https://pan.quark.cn/account/info?fr=pc&platform=pc")
                .header("user-agent", QuarkApi.USER_AGENT)
                .header("origin", "https://pan.quark.cn")
                .header("referer", "https://pan.quark.cn/")
                .header("accept", "application/json, text/plain, */*")
                .header("cookie", cookie)
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (text.isEmpty()) return false
                val payload = JSONObject(text)
                payload.optBoolean("success") == true &&
                    payload.optJSONObject("data")?.let { data ->
                        data.optString("nick_name").isNotEmpty() ||
                            data.optString("nickname").isNotEmpty()
                    } == true
            }
        } catch (e: Exception) {
            false
        }
    }

    /** 取账号信息；失败返回 null。 */
    suspend fun probe(cookie: String): AccountInfo? = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) return@withContext null
        try {
            val payload = fetchAccountInfo(cookie) ?: return@withContext null
            if (payload.optBoolean("success") != true) return@withContext null

            val data = payload.optJSONObject("data") ?: return@withContext null
            val nick = data.optString("nick_name").ifEmpty { data.optString("nickname") }
            if (nick.isEmpty()) return@withContext null

            AccountInfo(
                nickname = nick,
                memberType = data.optString("member_type"),
                uidTail = data.optString("uid").takeLast(6),
            )
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun fetchAccountInfo(cookie: String): JSONObject? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://pan.quark.cn/account/info?fr=pc&platform=pc")
            .header("user-agent", QuarkApi.USER_AGENT)
            .header("origin", "https://pan.quark.cn")
            .header("referer", "https://pan.quark.cn/")
            .header("accept", "application/json, text/plain, */*")
            .header("cookie", cookie)
            .build()

        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (text.isEmpty()) return@withContext null
            try {
                JSONObject(text)
            } catch (e: Exception) {
                null
            }
        }
    }
}

data class AccountInfo(
    val nickname: String,
    val memberType: String,
    val uidTail: String,
) {
    val memberLabel: String
        get() = when (memberType.uppercase()) {
            "SUPER_VIP", "SVIP" -> "SVIP"
            "VIP" -> "VIP"
            "" -> "普通用户"
            else -> memberType
        }
}
