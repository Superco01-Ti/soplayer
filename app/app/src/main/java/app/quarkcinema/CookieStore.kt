package app.quarkcinema

import android.content.Context
import androidx.core.content.edit

/**
 * 夸克 cookie 的本地存放。
 *
 * ## 为什么是「手动粘贴」而不是登录流程
 *
 * 原型阶段只需要验证「搜 → 转 → 播」这条链能不能通。
 * 登录是独立的一块硬骨头（App 内要注入 WebView、处理滑块、跨站 cookie），
 * 把它塞进原型只会拖慢验证。
 *
 * 所以这里刻意用最笨的办法：用户从浏览器里复制 cookie 粘进来。
 * 链跑通之后，再替换成登录流程 —— 届时只有这一个类的实现要改。
 *
 * ## 为什么不用 EncryptedSharedPreferences
 *
 * 会引入 androidx.security 依赖，且需要额外的密钥管理。
 * 原型阶段先明文存放，注释写明天花板：**正式版必须换成加密存储**。
 */
class CookieStore(context: Context) {

    private val prefs = context.getSharedPreferences("quark_session", Context.MODE_PRIVATE)

    /** 夸克网盘的会话 cookie。空串表示还没设置。 */
    var cookie: String
        get() = prefs.getString(KEY_COOKIE, "").orEmpty()
        set(value) = prefs.edit { putString(KEY_COOKIE, value.trim()) }

    val hasCookie: Boolean get() = cookie.isNotEmpty()

    /** 只显示片段，避免整串 cookie 出现在界面上。 */
    val maskedPreview: String
        get() {
            val value = cookie
            if (value.isEmpty()) return "未设置"
            return if (value.length <= 40) value else "${value.take(28)}…(${value.length} 字符)"
        }

    companion object {
        private const val KEY_COOKIE = "cookie"

        /** 判断一串输入看起来像不像夸克 cookie。 */
        fun looksValid(input: String): Boolean {
            val value = input.trim()
            if (value.length < 40) return false
            // 夸克会话里一定会有 __pus 或 __puus 之一。
            return value.contains("__pus") || value.contains("__puus")
        }
    }
}
