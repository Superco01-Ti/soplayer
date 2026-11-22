package app.quarkcinema

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * 外部资源源（WebDAV / SMB）的账号配置存储。
 *
 * ## 为什么加密
 *
 * 这里存的是用户自建服务的**明文密码**。CookieStore 那套明文 SP
 * 存的是会话 cookie（有时效、可重登），密码不一样 —— 泄露就是
 * 长期凭据泄露。所以用 EncryptedSharedPreferences + Keystore。
 *
 * ## 为什么一个 Store 管多个账号
 *
 * 用户可能有多个 WebDAV（家里 NAS + 公司服务）和多个 SMB 共享。
 * 每个账号一条记录，用 [id] 区分（同时作为 MediaSource.id 的前缀）。
 *
 * ## 数据结构
 *
 * 每条账号存成一个 JSON 字符串，key 是 `account_<id>`；
 * 另存一个 `ids` 列表保持顺序。加密由 EncryptedSharedPreferences 负责，
 * 我们只管结构。
 */
class ExternalSourceStore(context: Context) {

    data class Account(
        val id: String,
        val kind: MediaSource.Kind,
        val displayName: String,
        /** WebDAV 基址（如 `https://nas.local/dav`）或 SMB 主机（`smb://nas.local`） */
        val baseUrl: String,
        val username: String,
        val password: String,
        /** 是否启用。关闭的源不出现在账号页以外的地方。 */
        val enabled: Boolean = true,
    ) {
        companion object {
            fun webdav(id: String, name: String, url: String, user: String, pass: String) =
                Account(id, MediaSource.Kind.WEBDAV, name, url, user, pass)

            fun smb(id: String, name: String, host: String, user: String, pass: String) =
                Account(id, MediaSource.Kind.SMB, name, host, user, pass)
        }
    }

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "external_sources_enc",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    /** 所有账号，按添加顺序。 */
    fun all(): List<Account> {
        val ids = prefs.getString(KEY_IDS, "").orEmpty()
            .split(',').filter { it.isNotBlank() }
        return ids.mapNotNull { id -> find(id) }
    }

    /** 已启用的账号。 */
    fun enabled(): List<Account> = all().filter { it.enabled }

    fun find(id: String): Account? {
        val json = prefs.getString("account_$id", null) ?: return null
        return try {
            val o = org.json.JSONObject(json)
            Account(
                id = o.optString("id", id),
                kind = when (o.optString("kind")) {
                    "webdav" -> MediaSource.Kind.WEBDAV
                    "smb" -> MediaSource.Kind.SMB
                    else -> MediaSource.Kind.QUARK
                },
                displayName = o.optString("displayName"),
                baseUrl = o.optString("baseUrl"),
                username = o.optString("username"),
                password = o.optString("password"),
                enabled = o.optBoolean("enabled", true),
            )
        } catch (e: Exception) {
            null
        }
    }

    /** 新增或更新一个账号。 */
    fun save(account: Account) {
        val ids = prefs.getString(KEY_IDS, "").orEmpty()
            .split(',').filter { it.isNotBlank() }.toMutableList()
        if (account.id !in ids) ids.add(account.id)

        val o = org.json.JSONObject().apply {
            put("id", account.id)
            put("kind", when (account.kind) {
                MediaSource.Kind.WEBDAV -> "webdav"
                MediaSource.Kind.SMB -> "smb"
                MediaSource.Kind.QUARK -> "quark"
            })
            put("displayName", account.displayName)
            put("baseUrl", account.baseUrl)
            put("username", account.username)
            put("password", account.password)
            put("enabled", account.enabled)
        }
        prefs.edit()
            .putString(KEY_IDS, ids.joinToString(","))
            .putString("account_${account.id}", o.toString())
            .apply()
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val a = find(id) ?: return
        save(a.copy(enabled = enabled))
    }

    fun remove(id: String) {
        val ids = prefs.getString(KEY_IDS, "").orEmpty()
            .split(',').filter { it.isNotBlank() && it != id }
        prefs.edit()
            .putString(KEY_IDS, ids.joinToString(","))
            .remove("account_$id")
            .apply()
    }

    /** 分配一个不重复的 id。 */
    fun newId(kind: MediaSource.Kind): String {
        val prefix = when (kind) {
            MediaSource.Kind.WEBDAV -> "webdav"
            MediaSource.Kind.SMB -> "smb"
            MediaSource.Kind.QUARK -> "quark"
        }
        var n = 1
        while (find("$prefix:$n") != null) n++
        return "$prefix:$n"
    }

    private companion object {
        const val KEY_IDS = "ids"
    }
}
