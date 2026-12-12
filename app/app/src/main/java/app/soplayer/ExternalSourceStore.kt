package app.soplayer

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

    /**
     * 是否存在任何外部源账号（明文标记，不碰加密存储）。
     *
     * ## 为什么需要这个标记（根因修复，2026-12-12）
     *
     * 加密存储的初始化要访问 Android Keystore。换机、恢复备份、
     * 系统升级都可能让主密钥对不上 keyset，那时初始化直接抛
     * `KeyStoreException: Signature/MAC verification failed`。
     *
     * 真机踩到：文件里**一个账号都没有**（用户从没配过 WebDAV/SMB），
     * 但 `SourceRegistry.all()` → `enabled()` → `prefs` lazy 初始化
     * 照样触发，异常一路传到 `countWorks()`，整个刮削收尾崩掉。
     *
     * 也就是说：**用户根本没用这个功能，却被它拖垮了**。
     *
     * ## 修法
     *
     * 用一个普通 SharedPreferences 存「配过没配过」这一个布尔。
     * 没配过就永远不初始化加密存储 —— 不碰 Keystore，
     * 也就不可能因为密钥问题崩。
     *
     * 这是根因修复而不是兜底：把「可选功能」和「核心流程」解耦，
     * 没启用可选功能时，它连一行代码都不该跑。
     */
    private val hasAnyMarker: SharedPreferences by lazy {
        context.getSharedPreferences("external_sources_flag", Context.MODE_PRIVATE)
    }

    /** 有没有配过外部源。 */
    fun hasAny(): Boolean = try {
        hasAnyMarker.getBoolean(KEY_HAS_ANY, false)
    } catch (e: Exception) {
        false
    }

    private fun markHasAny(v: Boolean) {
        try {
            hasAnyMarker.edit().putBoolean(KEY_HAS_ANY, v).apply()
        } catch (e: Exception) {
            /* 标记写不进去不影响主流程 */
        }
    }

    /**
     * 加密存储。
     *
     * ## 初始化失败的处理
     *
     * 走到这里说明用户**确实配过**外部源（[hasAny] 为真），
     * 那就必须初始化。万一密钥失效（换机/恢复备份），
     * 这里会抛异常 —— 交给调用方决定怎么呈现，
     * 但**绝不能让它冒泡到刮削流程**（见 [SourceRegistry.all] 的兜底）。
     */
    private val prefs: SharedPreferences? by lazy {
        if (!hasAny()) return@lazy null
        try {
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
        } catch (e: Exception) {
            decryptFailed = true
            android.util.Log.w("ExternalSource", "加密存储不可用：${e.message}", e)
            null
        }
    }

    /**
     * 加密存储是否解密失败过。
     *
     * 账号页读它来决定要不要提示「配置读取失败，请重新添加」。
     * 用 @Volatile：刮削线程会写，UI 线程会读。
     */
    @Volatile
    var decryptFailed: Boolean = false
        private set

    /** 所有账号，按添加顺序。 */
    fun all(): List<Account> {
        val p = prefs ?: return emptyList()
        val ids = try {
            p.getString(KEY_IDS, "").orEmpty()
                .split(',').filter { it.isNotBlank() }
        } catch (e: Exception) {
            /*
             * 拿到 prefs 但读取仍可能抛（密钥中途失效、文件损坏）。
             * 同上：外部源是可选功能，不能拖垮刮削。
             */
            decryptFailed = true
            android.util.Log.w("ExternalSource", "读外部源列表失败：${e.message}", e)
            return emptyList()
        }
        return ids.mapNotNull { id -> find(id) }
    }

    /** 已启用的账号。 */
    fun enabled(): List<Account> = all().filter { it.enabled }

    fun find(id: String): Account? {
        val p = prefs ?: return null
        val json = try {
            p.getString("account_$id", null)
        } catch (e: Exception) {
            decryptFailed = true
            null
        } ?: return null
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

    /**
     * 新增或更新一个账号。
     *
     * 返回 false 表示没存下来（加密存储不可用）。
     * 账号页要据此提示用户，而不是让用户以为存好了。
     */
    fun save(account: Account): Boolean {
        val p = prefs ?: return false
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
        return try {
            val ids = p.getString(KEY_IDS, "").orEmpty()
                .split(',').filter { it.isNotBlank() }.toMutableList()
            if (account.id !in ids) ids.add(account.id)
            p.edit()
                .putString(KEY_IDS, ids.joinToString(","))
                .putString("account_${account.id}", o.toString())
                .apply()
            /* 标记「配过外部源」—— 下次启动才会去初始化加密存储 */
            markHasAny(true)
            true
        } catch (e: Exception) {
            decryptFailed = true
            android.util.Log.w("ExternalSource", "保存外部源失败：${e.message}", e)
            false
        }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        val a = find(id) ?: return
        save(a.copy(enabled = enabled))
    }

    fun remove(id: String) {
        val p = prefs ?: return
        try {
            val ids = p.getString(KEY_IDS, "").orEmpty()
                .split(',').filter { it.isNotBlank() && it != id }
            p.edit()
                .putString(KEY_IDS, ids.joinToString(","))
                .remove("account_$id")
                .apply()
            /* 全删光了 → 清标记，之后不再碰加密存储 */
            if (ids.isEmpty()) markHasAny(false)
        } catch (e: Exception) {
            decryptFailed = true
            android.util.Log.w("ExternalSource", "删除外部源失败：${e.message}", e)
        }
    }

    /** 分配一个不重复的 id。 */
    fun newId(kind: MediaSource.Kind): String {        val prefix = when (kind) {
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

        /**
         * 明文标记：配过外部源没有。
         *
         * 存在独立的普通 SharedPreferences 里，不加密 ——
         * 它只是一个布尔，泄露与否无所谓；换来的是「没配外部源时
         * 完全不碰 Keystore」，从而不会因密钥问题拖垮刮削。
         */
        const val KEY_HAS_ANY = "has_any"
    }
}
