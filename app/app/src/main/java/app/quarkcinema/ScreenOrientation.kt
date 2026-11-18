package app.quarkcinema

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.view.Surface

/**
 * 屏幕方向控制。
 *
 * ## 为什么需要它
 *
 * 现在只能靠物理翻转手机、等系统传感器识别。但用户经常是躺着看、
 * 或者手机开着自动旋转锁 —— 那些情况下横竖屏根本翻不过来。
 * 影视 App 必须有手动切换按钮。
 *
 * ## 三种状态而不是两种
 *
 * 影视播放器的惯例是「竖屏 → 横屏 → 竖屏」循环。
 * 但还要考虑用户本来就把手机横着拿的情况：
 *
 *   · 竖屏时点按钮 → 转横屏
 *   · 横屏时点按钮 → 转竖屏
 *
 * 用 `SCREEN_ORIENTATION_SENSOR_LANDSCAPE` 还是 `LANDSCAPE`？
 * 用 SENSOR_ 系列：它在目标方向内仍然跟随传感器（横屏下左右翻转
 * 也能自动适应），比锁死单一方向自然。
 */
object ScreenOrientation {

    /**
     * 当前是否是横屏。
     *
     * 用显示旋转判断而不是 Configuration.orientation —— 后者在
     * 分屏/折叠屏场景下会给出与用户观感不符的值。
     */
    fun isLandscape(context: Context): Boolean {
        val rotation = (context as? Activity)
            ?.display
            ?.rotation
            ?: return false

        return rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
    }

    /**
     * 切换横竖屏。
     *
     * 返回切换后是否处于横屏，供调用方更新按钮图标。
     */
    fun toggle(activity: Activity): Boolean {
        val toLandscape = !isLandscape(activity)

        activity.requestedOrientation = if (toLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }

        return toLandscape
    }

    /**
     * 恢复跟随系统。
     *
     * 退出播放页时必须调 —— 否则用户在播放页转了横屏，
     * 回到列表页还是横的，整个 App 都歪着。
     */
    fun release(activity: Activity) {
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
}
