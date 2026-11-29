package app.soplayer

import android.content.Context

/**
 * 更新下载源偏好。
 *
 * ## 为什么要这个开关
 *
 * GitHub Releases 的下载在国内经常慢到不可用（69MB 的包）。
 * 第三方镜像（ghproxy 一类）能明显加速，但**镜像不是自己控制的**——
 * 它看得到你的下载、理论上也能替换文件内容。
 *
 * 所以做成三档，默认 [Source.AUTO]：
 *   - 先走官方，失败（超时/连不上）再切镜像
 *   - 用户可以强制只走官方（最安全，可能很慢）
 *   - 也可以强制只走镜像（最快，依赖可信镜像）
 *
 * 无论走哪条路，**下载完都要校验签名**（见 WebSupport.downloadUpdate），
 * 对不上直接删包报错 —— 镜像只有加速权，没有换包权。
 */
class UpdatePrefs(context: Context) {

    private val prefs = context.getSharedPreferences("update_source", Context.MODE_PRIVATE)

    enum class Source(val id: String) {
        /** 先官方，失败切镜像 */
        AUTO("auto"),
        /** 只走官方 */
        OFFICIAL("official"),
        /** 只走镜像 */
        MIRROR("mirror"),
    }

    var source: Source
        get() {
            val raw = prefs.getString(KEY_SOURCE, Source.AUTO.id).orEmpty()
            return Source.entries.firstOrNull { it.id == raw } ?: Source.AUTO
        }
        set(value) {
            prefs.edit().putString(KEY_SOURCE, value.id).apply()
        }

    companion object {
        private const val KEY_SOURCE = "source"

        /**
         * 给 GitHub 下载地址套上镜像前缀。
         *
         * ghproxy 系的约定是「前缀 + 原地址」，不用改写路径。
         * 已经是镜像地址就原样返回，避免套两层。
         */
        fun mirrorOf(url: String): String {
            if (url.isBlank()) return url
            if (url.startsWith(MIRROR_PREFIX)) return url
            return MIRROR_PREFIX + url
        }

        /** 默认镜像。换源只改这一处。 */
        const val MIRROR_PREFIX = "https://ghproxy.net/"
    }
}
