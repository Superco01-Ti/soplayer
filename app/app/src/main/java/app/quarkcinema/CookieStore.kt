package app.quarkcinema

import android.content.Context
import androidx.core.content.edit

/**
 * 夸克登录态的本地存放。
 *
 * ## 存的是什么
 *
 * 从 WebView 的 CookieManager 里读出来的 `pan.quark.cn` 会话 cookie，
 * 加上登录后探测到的账号信息（昵称、会员类型）。
 *
 * ## 安全边界（重要）
 *
 * 原型阶段用普通 SharedPreferences 明文存储。这意味着：
 *   · 拿到设备的人可以看到这串 cookie
 *   · root 过的设备可以被读走
 *
 * **正式版必须换成 EncryptedSharedPreferences（androidx.security）**，
 * 这是文档里明确标注的升级项，不是遗忘。
 *
 * ## 为什么也要存账号信息
 *
 * 让用户在首页看到"已登录为 xxx"，而不是一个抽象的状态灯。
 * 用户需要知道自己登的是哪个号 —— 这既是体验，也是防混淆。
 */
class CookieStore(context: Context) {

    private val prefs = context.getSharedPreferences("quark_session", Context.MODE_PRIVATE)

    /** 夸克网盘的会话 cookie。空串表示还没登录。 */
    var cookie: String
        get() = prefs.getString(KEY_COOKIE, "").orEmpty()
        set(value) = prefs.edit { putString(KEY_COOKIE, value.trim()) }

    var nickname: String
        get() = prefs.getString(KEY_NICK, "").orEmpty()
        set(value) = prefs.edit { putString(KEY_NICK, value) }

    var memberType: String
        get() = prefs.getString(KEY_MEMBER, "").orEmpty()
        set(value) = prefs.edit { putString(KEY_MEMBER, value) }

    var uidTail: String
        get() = prefs.getString(KEY_UID, "").orEmpty()
        set(value) = prefs.edit { putString(KEY_UID, value) }

    val hasCookie: Boolean get() = cookie.isNotEmpty()

    /** 登录后写入整套信息。 */
    fun saveSession(cookie: String, account: AccountInfo?) {
        this.cookie = cookie
        this.nickname = account?.nickname.orEmpty()
        this.memberType = account?.memberType.orEmpty()
        this.uidTail = account?.uidTail.orEmpty()
    }

    /** 退出登录。 */
    fun clear() {
        prefs.edit { clear() }
    }

    /** 首页展示用的一行文字。 */
    val displayLabel: String
        get() = when {
            !hasCookie -> "未登录"
            nickname.isEmpty() -> "已登录"
            memberType.isEmpty() -> nickname
            else -> "$nickname · $memberType"
        }

    companion object {
        private const val KEY_COOKIE = "cookie"
        private const val KEY_NICK = "nickname"
        private const val KEY_MEMBER = "member_type"
        private const val KEY_UID = "uid_tail"
    }
}
