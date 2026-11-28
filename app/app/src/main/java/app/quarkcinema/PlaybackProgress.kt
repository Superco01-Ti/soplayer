package app.quarkcinema

import android.content.Context
import android.content.SharedPreferences

/**
 * 播放进度记忆。
 *
 * ## 为什么必须有
 *
 * 看剧看到一半退出，下次从头开始 —— 这一条就足够让人卸载。
 * 它比字幕还基础：字幕是"某些片子需要"，进度是"每次都需要"。
 *
 * ## 为什么存本地，不存网盘
 *
 * 存网盘（比如写个 `.progress.json`）能跨设备续播，但代价是：
 *   · 要往用户网盘写额外文件，容易招人反感
 *   · 要多设备冲突处理
 *   · 要额外的读写权限路径
 *
 * 而我们的产品定位是「工具」——用户换设备时对续播的期待本就不高。
 * 本地存零成本、零污染，够用。
 *
 * ## 存的是什么
 *
 * `fid -> 毫秒位置`。用 fid 而不是片名当 key：
 * 片名会重复（不同清晰度的同名文件、同一集的多个版本），
 * 文件名还可能被服务端规范化过，只有 fid 是稳定的。
 */
object PlaybackProgress {

    private const val PREFS = "playback_progress"

    /**
     * 播放到多短才算"看完"，从而清掉记录。
     *
     * 否则一集看完，进度停在 99%，下次点进去又跳回结尾附近 ——
     * 用户以为播不动了。留 30 秒的余量覆盖片尾字幕。
     */
    private const val NEAR_END_MARGIN_MS = 30_000L

    /**
     * 太靠前的进度不值得记。
     *
     * 用户点开看了 5 秒就退，下次从 0 开始才是他要的；
     * 硬跳回第 3 秒反而诡异。
     */
    private const val MIN_SAVE_MS = 10_000L

    /*
     * ## 为什么还要单独存时长和「已看完」标记
     *
     * 早先只存 `fid -> 位置`，看完就把记录删掉。这在**播放**上没问题，
     * 但**播放列表**没法显示进度了：
     *
     * - 只知道位置、不知道总长 → 算不出百分比
     * - 看完即删除 → 列表里那一集永远显示「未看」
     *
     * 所以补两个旁路键。用后缀而不是另开一个 prefs 文件，是为了
     * 「同一份记录一起读写、一起清理」，不会出现位置清了标记还留着。
     *
     * fid 是 32 位 hex，不会撞上这两个后缀。
     */
    private const val SUFFIX_DURATION = ".dur"
    private const val SUFFIX_FINISHED = ".fin"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 读上次看到哪。没有记录或已接近片尾则返回 0。 */
    fun positionOf(context: Context, fid: String): Long {
        if (fid.isEmpty()) return 0L
        return try {
            prefs(context).getLong(fid, 0L)
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * 读上次记录的总时长；没播过返回 0。
     *
     * 播放列表靠它算百分比 —— 没有它就只能显示「未看」。
     */
    fun durationOf(context: Context, fid: String): Long {
        if (fid.isEmpty()) return 0L
        return try {
            prefs(context).getLong(fid + SUFFIX_DURATION, 0L)
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * 这一集是否已经看完。
     *
     * 判定依据是 `save` 时打下的标记，不是「位置接近结尾」——
     * 因为看完会把位置清成 0（好让下次从头播），那时已经
     * 算不出「接近结尾」了。
     */
    fun isFinished(context: Context, fid: String): Boolean {
        if (fid.isEmpty()) return false
        return try {
            prefs(context).getBoolean(fid + SUFFIX_FINISHED, false)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 记录进度。
     *
     * `durationMs <= 0` 时（时长未知，常见于直播或某些容器）
     * 默认这是正片内容，照常保存 —— 因为此时无法判断是否接近结尾。
     */
    fun save(context: Context, fid: String, positionMs: Long, durationMs: Long) {
        if (fid.isEmpty()) return

        try {
            val editor = prefs(context).edit()

            val nearEnd = durationMs > 0 && positionMs >= durationMs - NEAR_END_MARGIN_MS
            if (nearEnd) {
                /*
                 * 看完了。
                 *
                 * 位置清掉（下次从头播，不能跳回片尾），
                 * 但要留下时长 + 完成标记 —— 播放列表需要知道
                 * 「这一集看过了」，否则永远显示「未看」。
                 */
                editor.remove(fid)
                if (durationMs > 0) {
                    editor.putLong(fid + SUFFIX_DURATION, durationMs)
                }
                editor.putBoolean(fid + SUFFIX_FINISHED, true)
            } else if (positionMs < MIN_SAVE_MS) {
                // 几乎没看，三样一起清干净
                editor.remove(fid)
                editor.remove(fid + SUFFIX_DURATION)
                editor.remove(fid + SUFFIX_FINISHED)
            } else {
                editor.putLong(fid, positionMs)
                if (durationMs > 0) {
                    editor.putLong(fid + SUFFIX_DURATION, durationMs)
                }
                editor.remove(fid + SUFFIX_FINISHED)
            }
            editor.apply()
        } catch (e: Exception) {
            // 存进度失败不该影响播放
        }
    }

    fun clear(context: Context, fid: String) {
        try {
            prefs(context).edit()
                .remove(fid)
                .remove(fid + SUFFIX_DURATION)
                .remove(fid + SUFFIX_FINISHED)
                .apply()
        } catch (e: Exception) {
            // 忽略
        }
    }

    /**
     * 汇总某部在线作品的全部集进度。
     *
     * 在线源的 fid 格式是 `jp:{workId}:{epIndex}`，进度本身已经存在这份
     * prefs 里 —— 这里只按前缀扫出来汇总，不另存一份（避免两份数据打架）。
     *
     * @return 每集的 index / 已看毫秒 / 总时长 / 是否看完，按集号升序。
     */
    fun onlineWorkProgress(context: Context, workId: String): List<OnlineEpProgress> {
        val prefix = "jp:$workId:"
        val all = try { prefs(context).all } catch (e: Exception) { return emptyList() }
        val indices = all.keys.mapNotNull { key ->
            key.removePrefix(prefix).takeIf { key.startsWith(prefix) && it.all { c -> c.isDigit() } }?.toIntOrNull()
        }.distinct().sorted()
        return indices.map { idx ->
            val fid = "$prefix$idx"
            OnlineEpProgress(
                index = idx,
                positionMs = (all[fid] as? Long) ?: 0L,
                durationMs = (all[fid + SUFFIX_DURATION] as? Long) ?: 0L,
                finished = (all[fid + SUFFIX_FINISHED] as? Boolean) ?: false,
            )
        }
    }
}

/** 在线源单集进度（从 [PlaybackProgress] 汇总而来）。 */
data class OnlineEpProgress(
    val index: Int,
    val positionMs: Long,
    val durationMs: Long,
    val finished: Boolean,
)
