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
     * TMDB API Key（v3 auth）。
     *
     * 空串表示还没配置。v3 key 是 32 位十六进制字符串。
     */
    var tmdbApiKey: String
        get() = prefs.getString(KEY_TMDB, "").orEmpty()
        set(value) = prefs.edit { putString(KEY_TMDB, value.trim()) }

    /** 是否已配置，可直接用来判断刮削功能开不开启。 */
    val hasTmdbKey: Boolean get() = tmdbApiKey.isNotBlank()

    /**
     * 粗校验 key 的格式。
     *
     * TMDB 的 v3 key 是 32 位十六进制。也有 v4 的 Bearer token
     * （JWT 形式，以 `eyJ` 开头），那是另一种认证方式，这里不支持 ——
     * 只在输入时提示，不阻止保存（万一 TMDB 改了格式，
     * 硬拦着反而挡住用户）。
     */
    fun looksValid(key: String): Boolean {
        val k = key.trim()
        if (k.isEmpty()) return false
        if (k.startsWith("eyJ")) return false // 这是 v4 token，本实现不认
        return k.length == 32 && k.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
    }

    private companion object {
        const val KEY_TMDB = "tmdb_api_key"
    }
}
