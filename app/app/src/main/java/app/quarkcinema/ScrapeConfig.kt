package app.quarkcinema

import android.content.Context
import androidx.core.content.edit

/**
 * 刮削相关的本地配置。
 *
 * ## 目前只有 TMDB API key
 *
 * TMDB **没有公共 key**。网上流传的那些有两个问题：
 *   · 随时会被原主人撤销
 *   · 冒用他人身份违反 TMDB 条款（禁止 cloak or conceal Your identity）
 *
 * 所以只能由用户自己申请。申请免费、即时：注册账号后到
 * `themoviedb.org/settings/api` 点 Create，选 Personal 用途即可。
 *
 * ## 三个方案，现在只做第一个
 *
 * | 方案 | 谁提供 key | 状态 |
 * |---|---|---|
 * | A. 用户自己填 | 每个用户申请 | **当前实现** |
 * | B. 内置开发者 key | 我们 | 保留 —— 会被提取，配额共享 |
 * | C. 后端代理 | 我们的服务端 | 保留 —— 单机 App 没条件 |
 *
 * 走 A 不是因为它最好，是因为它最快能验证。现在这套刮削逻辑一次
 * 真机都没跑过，为了等 key 的架构决策卡住验证不划算。
 *
 * **推向市场时 A 走不通** —— 普通用户不会为了看片子去注册 TMDB 账号。
 * 那时只有 B 或 C，而 TMDB 条款第 2 条要求商业用途必须单独签书面协议。
 * 这是产品决策，不是技术能绕过的。
 *
 * ## 没填 key 时的行为
 *
 * 刮削功能静默关闭，**不影响播放**。这是刻意的：key 是可选增强，
 * 不该成为使用前置条件。
 */
class ScrapeConfig(context: Context) {

    private val prefs = context.getSharedPreferences("scrape_config", Context.MODE_PRIVATE)

    /**
     * TMDB 凭证。
     *
     * 两种都可，自动识别（见 [looksValid]）：
     *   · API Key (v3)              —— 32 位十六进制
     *   · API Read Access Token (v4) —— `eyJ` 开头
     *
     * 空串表示还没配置。
     */
    var tmdbApiKey: String
        get() = prefs.getString(KEY_TMDB, "").orEmpty()
        set(value) = prefs.edit { putString(KEY_TMDB, value.trim()) }

    /** 是否已配置，可直接用来判断刮削功能开不开启。 */
    val hasTmdbKey: Boolean get() = tmdbApiKey.isNotBlank()

    /**
     * 粗校验凭证格式。
     *
     * TMDB 给**两种**凭证，都能用，功能等价（二选一，不是都要）：
     *
     * | 名字 | 形态 |
     * |---|---|
     * | API Key (v3 auth) | 32 位十六进制 |
     * | API Read Access Token (v4) | `eyJ` 开头的 JWT |
     *
     * 页面上 v4 token 更显眼，很多人复制的是它 —— 所以两种都收。
     * 只做粗校验（能挡住明显贴错的东西），不做严格校验：
     * 太严的话将来格式一变就把用户挡在门外，而真正的错误
     * 会在第一次请求时明确暴露（401），比在输入框里猜更可靠。
     */
    fun looksValid(key: String): Boolean {
        val k = key.trim()
        if (k.isEmpty()) return false

        // v4 Bearer token（JWT）
        if (k.startsWith("eyJ")) {
            // 至少三段、总长合理。不解析内容 —— 那是服务器的事
            return k.length > 100 && k.count { it == '.' } == 2
        }

        // v3 key：32 位十六进制
        return k.length == 32 && k.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
    }

    /** 当前配置是哪种凭证。没配置返回 null。 */
    fun authKind(): AuthKind? {
        val k = tmdbApiKey
        if (k.isBlank()) return null
        return if (k.startsWith("eyJ")) AuthKind.V4_TOKEN else AuthKind.V3_KEY
    }

    enum class AuthKind(val label: String) {
        V3_KEY("API 密钥（v3）"),
        V4_TOKEN("读访问令牌（v4）"),
    }

    private companion object {
        const val KEY_TMDB = "tmdb_api_key"
    }
}
