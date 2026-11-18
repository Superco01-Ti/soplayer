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
            if (nearEnd || positionMs < MIN_SAVE_MS) {
                // 看完/几乎没看，清掉记录比留个坏位置好
                editor.remove(fid)
            } else {
                editor.putLong(fid, positionMs)
            }
            editor.apply()
        } catch (e: Exception) {
            // 存进度失败不该影响播放
        }
    }

    fun clear(context: Context, fid: String) {
        try {
            prefs(context).edit().remove(fid).apply()
        } catch (e: Exception) {
            // 忽略
        }
    }
}
