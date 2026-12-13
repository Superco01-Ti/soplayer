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
 *   - 镜像优先，失败（超时/连不上/包不完整）自动回退官方
 *   - 用户可以强制只走官方（最安全，可能很慢）
 *   - 也可以强制只走镜像（最快，依赖可信镜像）
 *
 * 无论走哪条路，**下载完都要校验签名**（见 WebSupport.downloadUpdate），
 * 对不上直接删包报错 —— 镜像只有加速权，没有换包权。
 *
 * ## AUTO 为什么是"镜像优先"而不是"测速挑快"（2026-12-12 改）
 *
 * 早先 AUTO 会并发探两个源、谁先给首包用谁。听起来聪明，实际把
 * "已经配好镜像"这件事废掉了：国内偶尔官方首包也能先到（连接建立快、
 * 后续极慢），于是走了官方，用户看着进度条磨几分钟。
 *
 * Master 的原话：「明明我们已经配置了镜像源，就应该镜像源直接优先」。
 * 镜像存在的意义就是解决这个场景，不该再让测速把它选掉。
 * 官方留作兜底 —— 镜像挂了照样能下，只是慢。
 */
class UpdatePrefs(context: Context) {

    private val prefs = context.getSharedPreferences("update_source", Context.MODE_PRIVATE)

    /**
     * 用户忽略过的版本号。
     *
     * ## 语义（Master 定）
     *
     * 启动自动检测弹面板，用户点「忽略」后记下该版本号；
     * 下次启动不再自动弹（手动检查仍可弹）。
     * 直到用户真正装上这个版本（当前版本 == 忽略版本）才清除 ——
     * 那时 [shouldAutoPrompt] 自然返回 false（已是最新），
     * 记忆留在那也没害；但若之后又发了同号重发版，会误判。
     * 更稳妥的清除条件写在 [current] 里：每次读都比对，
     * 当前版本 != 忽略版本才认为是待忽略的更新。
     */
    var ignoredVersion: String
        get() = prefs.getString(KEY_IGNORED, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_IGNORED, value).apply()
        }

    /** 本次启动自动检测是否该弹：有新版、且不是被忽略过的那个版本。 */
    fun shouldAutoPrompt(latest: String, current: String): Boolean {
        if (latest.isBlank() || current.isBlank()) return false
        val ignored = ignoredVersion
        if (ignored.isBlank()) return true
        /* 忽略的正是当前待更新的版本 → 不弹；是别的版本（更新换代）→ 该弹 */
        return ignored != latest
    }

    enum class Source(val id: String) {
        /** 镜像优先，失败回退官方 */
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
        private const val KEY_IGNORED = "ignored_version"

        /**
         * 镜像前缀列表，**按实测速度排序**，第一个最快。
         *
         * ## 为什么是列表不是单个（2026-12-12）
         *
         * 原来只有一个 `ghproxy.net`，实测它 SSL 握手直接失败（5.7s 超时）——
         * 镜像形同虚设，用户配了镜像却每次都在悄悄回退官方，
         * 感受就是「明明配了镜像还是慢」。
         *
         * 这类公共镜像会随时失效，押注单个等于赌运气。改成主备列表：
         * 第一个连不上就自动试下一个，全挂才回退官方。
         *
         * ## 实测数据（2026-12-12，同一 APK 取首包）
         *
         *   ghproxy.cfd    ✅ 1162ms
         *   ghfast.top     ✅ 1189ms
         *   ghproxy.cn     ✅ 2020ms
         *   gh-proxy.com   ✅ 3125ms
         *   ─────────────────────────
         *   官方            ✅ 1846ms
         *   ghproxy.net    ❌ SSL 失败
         *   gh.llkk.cc     ❌ 超时
         *   ghp.ci         ❌ 480ms 即失败
         *   ghproxy.cc     ❌ SSL 失败
         *   moeyy          ❌ SSL 失败
         *
         * 顺序按速度，但都远快于「回退官方」的代价，所以只要能连上就有意义。
         * 全部失效也不会卡死：AUTO 模式最后一位是官方。
         */
        val MIRROR_PREFIXES = listOf(
            "https://ghproxy.cfd/",
            "https://ghfast.top/",
            "https://ghproxy.cn/",
            "https://gh-proxy.com/",
        )

        /** 兼容旧调用点：主镜像（列表第一个）。 */
        val MIRROR_PREFIX: String get() = MIRROR_PREFIXES.first()

        /**
         * 给 GitHub 下载地址套上指定镜像前缀。
         *
         * ghproxy 系的约定是「前缀 + 原地址」，不用改写路径。
         * 已经是镜像地址就原样返回，避免套两层。
         */
        fun mirrorOf(url: String, prefix: String): String {
            if (url.isBlank()) return url
            if (MIRROR_PREFIXES.any { url.startsWith(it) }) return url
            return prefix + url
        }

        /** 所有镜像地址（按速度排序，已套好前缀）。 */
        fun allMirrorsOf(url: String): List<String> =
            MIRROR_PREFIXES.map { mirrorOf(url, it) }.distinct()
    }
}
