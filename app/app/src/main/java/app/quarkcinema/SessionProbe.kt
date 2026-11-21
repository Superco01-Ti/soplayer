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
 *   · 登录态：success=true 且 data 里有 nick_name / nickname
 *   · 游客态：success=false 或 data 为空
 *
 * **注意**：这个接口只证明「登录有效」，不提供会员状态 ——
 * 它的 data 里没有 member_type 字段。会员要看 [fetchMember]。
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

            /*
             * 会员状态要看**另一个接口**。
             *
             * ## 踩过的坑
             *
             * 早先这里读的是 `/account/info` 的 `member_type` —— 但那个
             * 接口的 data 里**根本没有这个字段**，实测只返回
             * `nickname` / `avatarUri` / `mobilekps`。
             *
             * 于是 `optString` 永远拿到空串，SVIP 用户被显示成「普通」。
             *
             * 正确来源是 `/1/clouddrive/member`，域名也不是 pan.quark.cn，
             * 而是 `drive-member-h.quark.cn`（从网盘前端 index.js 里挖出来的
             * `cloudDriveConfig.memberCloudDriveHost`）。
             *
             * 那边返回 `member_type: "SUPER_VIP"` 和 `super_vip_exp_at`，
             * 还有容量数据（见 [MemberInfo]）。
             */
            val member = fetchMember(cookie)

            AccountInfo(
                nickname = nick,
                memberType = member?.memberType.orEmpty(),
                uidTail = data.optString("uid").takeLast(6),
            )
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 会员与容量信息。
     *
     * 字段名对照接口原文：
     *
     * | 字段 | 含义 |
     * |---|---|
     * | `member_type` | `SUPER_VIP` / `VIP` / `Z_VIP` / `MINI_VIP` / 空 |
     * | `super_vip_exp_at` | SVIP 到期时间（毫秒），可能没有 |
     * | `use_capacity` | 已用字节 |
     * | `total_capacity` | 总字节 |
     */
    data class MemberInfo(
        val memberType: String,
        val expiresAtMs: Long,
        val usedBytes: Long,
        val totalBytes: Long,
    ) {
        val isVip: Boolean
            get() = memberType.isNotBlank() && memberType != "UNPAID"

        /** 给用户看的会员名。`SUPER_VIP` → `SVIP`。 */
        val label: String
            get() = when (memberType) {
                "SUPER_VIP" -> "SVIP"
                "Z_VIP" -> "超级会员"
                "VIP" -> "VIP"
                "MINI_VIP" -> "轻享会员"
                else -> ""
            }
    }

    /** 取会员与容量信息；失败返回 null（不阻断登录）。 */
    suspend fun fetchMember(cookie: String): MemberInfo? = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) return@withContext null
        try {
            val request = Request.Builder()
                .url(
                    "https://drive-member-h.quark.cn/1/clouddrive/member" +
                        "?fetch_subscribe=true&_ch=home&fetch_identity=true&pr=ucpro&fr=pc",
                )
                .header("user-agent", QuarkApi.USER_AGENT)
                .header("origin", "https://pan.quark.cn")
                .header("referer", "https://pan.quark.cn/")
                .header("accept", "application/json, text/plain, */*")
                .header("cookie", cookie)
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (text.isEmpty()) return@withContext null
                val payload = JSONObject(text)
                // 这个接口用 code=0 表示成功，不是 success=true
                if (payload.optInt("code", -1) != 0) return@withContext null
                val data = payload.optJSONObject("data") ?: return@withContext null

                val type = data.optString("member_type")
                val exp = when (type) {
                    "SUPER_VIP" -> data.optLong("super_vip_exp_at")
                    "Z_VIP" -> data.optLong("z_vip_exp_at")
                    else -> data.optLong("exp_at")
                }
                MemberInfo(
                    memberType = type,
                    expiresAtMs = exp,
                    usedBytes = data.optLong("use_capacity"),
                    totalBytes = data.optLong("total_capacity"),
                )
            }
        } catch (e: Exception) {
            android.util.Log.w("SessionProbe", "取会员信息失败：${e.message}")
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
