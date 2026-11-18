package app.quarkcinema

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.media3.common.Player
import kotlin.math.roundToInt

/**
 * 播放器手势状态。
 *
 * ## 为什么单独拆一个类
 *
 * 参考 NextPlayer 的做法：手势逻辑和 UI 绘制分开。
 * 之前这些状态全塞在 PlayerScreen 里，改一个手势要在 500 多行里翻。
 *
 * 这个类只做三件事：算值、存值、通知。不碰任何 Composable。
 *
 * ## 拿不了 NextPlayer 的哪部分
 *
 * 它用 `player.setIsScrubbingModeEnabled` 让拖动时不出声、不卡顿 ——
 * 那是 nextlib 的扩展方法（GPL），Media3 原生没有。
 * 我们直接 `seekTo`，代价是拖动过程中会持续解码，快速拖动可能卡一下。
 */
@Stable
class PlayerGestureState(
    private val player: Player,
    private val context: android.content.Context,
) {
    /** 当前正在做哪种竖滑手势。null 表示没在滑。 */
    var verticalGesture by mutableStateOf<VerticalGesture?>(null)
        private set

    /**
     * 音量：当前真实级数与最大级数。
     *
     * ## 为什么用级数而不是百分比
     *
     * 系统的音量是**离散整数级**（这台机器是 0~25），不是连续浮点。
     * 之前用 `起点的浮点值 + 位移` 再转级数，有两个问题：
     *   · 每次取整都丢精度，连续滑动会累积偏差
     *   · 显示 `+30%` 是增量，不是用户想知道的「我现在是几」
     *
     * 现在直接按级数增减，显示 `15/25`，所见即系统真实值。
     */
    var volumeLevel by mutableIntStateOf(0)
        private set

    var volumeMaxLevel by mutableIntStateOf(0)
        private set

    /**
     * 亮度：当前真实百分比 0~100。
     *
     * 同样不用增量 —— 用户调亮度是要「调到某个亮度」，
     * 看 `+20%` 没有意义。
     */
    var brightnessPercent by mutableIntStateOf(0)
        private set

    /**
     * 横滑时视频的真实位置与总时长。
     *
     * 显示这两个绝对值（`12:34 / 45:00`）而不是 `+00:30` ——
     * 用户拖动时想知道的是「我会跳到哪」，不是「我跳了多久」。
     */
    var seekPositionMs by mutableStateOf(0L)
        private set

    var seekDurationMs by mutableStateOf(0L)
        private set

    /** 横向拖动是否进行中。 */
    var isSeeking by mutableStateOf(false)
        private set

    // ---- 内部：拖动起点快照 ----

    private var startY = 0f
    private var startX = 0f
    private var startVolumeLevel = 0
    private var startBrightnessPercent = 0f
    private var startPosition = 0L

    private val audioManager =
        context.getSystemService(android.content.Context.AUDIO_SERVICE)
            as android.media.AudioManager

    // ---------------------------------------------------------------- 竖滑

    /**
     * 竖滑起点：左半屏调亮度，右半屏调音量。
     *
     * 这是播放器的通用约定（NextPlayer、MX Player、VLC 都这样），
     * 用户不用学。分界线取屏宽中点，不取某个固定 dp ——
     * 横屏竖屏都能对半。
     */
    fun onVerticalDragStart(offset: Offset, size: IntSize) {
        val leftHalf = offset.x < size.width / 2f
        verticalGesture = if (leftHalf) VerticalGesture.BRIGHTNESS else VerticalGesture.VOLUME

        startY = offset.y

        // 起点快照读系统真实值，不是缓存的旧值
        volumeMaxLevel = maxVolumeLevel()
        startVolumeLevel = currentVolumeLevel()
        volumeLevel = startVolumeLevel

        startBrightnessPercent = currentBrightness()
        brightnessPercent = (startBrightnessPercent * 100).toInt()
    }

    /**
     * 竖滑过程：位移映射到**真实值域**。
     *
     * ## 音量为什么按级数算
     *
     * 滑过整屏高度 = 走完全部音量级数。级数取整后直接写回系统，
     * 所以显示的数字和系统音量条永远一致，不会出现「显示 60%
     * 但系统是 15/25」这种对不上的情况。
     *
     * ## 亮度为什么按百分比算
     *
     * 屏幕亮度是连续的（0.01~1.0），没有离散级数，所以用百分比。
     * 显示的是当前真实亮度，不是「相对起点的变化」。
     */
    fun onVerticalDrag(currentY: Float, screenHeight: Int) {
        val gesture = verticalGesture ?: return
        if (screenHeight <= 0) return

        // 归一化位移：向上滑为正
        val fraction = (startY - currentY) / screenHeight

        when (gesture) {
            VerticalGesture.VOLUME -> {
                val max = volumeMaxLevel
                if (max <= 0) return

                /*
                 * 全屏高度对应全部级数。
                 *
                 * 用 roundToInt 而不是截断：截断会让向上滑的第一下
                 * 永远是 0 级变化，手感发黏。
                 */
                val deltaLevels = (fraction * max).roundToInt()
                val target = (startVolumeLevel + deltaLevels).coerceIn(0, max)

                applyVolumeLevel(target)
                // 回读系统值，确保显示的就是真实生效的
                volumeLevel = currentVolumeLevel()            }

            VerticalGesture.BRIGHTNESS -> {
                val target = (startBrightnessPercent + fraction).coerceIn(0.01f, 1f)
                setBrightness(target)
                brightnessPercent = (target * 100).toInt()
            }
        }
    }

    fun onVerticalDragEnd() {
        verticalGesture = null
    }

    // ---------------------------------------------------------------- 横滑

    /**
     * 横滑起点。
     *
     * 拿不到可信 duration 时直接不进入快进模式 —— 否则算出来的
     * 目标位置是负数，会跳到开头。
     */
    fun onHorizontalDragStart(offset: Offset) {
        if (player.duration <= 0L) return
        if (!player.isCurrentMediaItemSeekable) return

        isSeeking = true
        startX = offset.x
        startPosition = player.currentPosition

        seekDurationMs = player.duration
        seekPositionMs = startPosition
    }

    /**
     * 横滑过程：映射到**真实的绝对位置**。
     *
     * ## 为什么不再从起点累加
     *
     * 之前是 `起点位置 + 累计位移 × 比例`，滑得快时每次增量取整
     * 都会丢精度，长片拖动会明显「跟不上手指」。
     *
     * 现在是「手指当前在哪，就直接算那一点的绝对位置」——
     * 一次算清，不依赖历史状态，也不会有累积误差。
     *
     * ## 比例为什么按屏幕宽度
     *
     * 滑过整屏宽 = 走完整个视频时长（但有 5 分钟上限）。
     * 这样长片短片的手感一致，都是「滑一屏走一屏的进度」。
     */
    fun onHorizontalDrag(currentX: Float, screenWidth: Int) {
        if (!isSeeking || screenWidth <= 0) return

        val duration = seekDurationMs
        if (duration <= 0L) return

        // 相对起点的位移占总宽度的比例
        val travelledRatio = (currentX - startX) / screenWidth

        val rawTarget = startPosition + (duration * travelledRatio).toLong()

        // 单次手势最多 5 分钟，否则长片一滑就飞了
        val maxShift = startPosition + MAX_SEEK_MS
        val minShift = startPosition - MAX_SEEK_MS

        val target = rawTarget
            .coerceAtMost(maxShift)
            .coerceAtLeast(minShift)
            .coerceIn(0L, duration)

        seekPositionMs = target
        player.seekTo(target)
    }

    fun onHorizontalDragEnd() {
        isSeeking = false
        // 保留最终位置，不清零 —— 指示器淡出时还能显示目标位置
    }

    // ---------------------------------------------------------------- 单击 / 双击

    /**
     * 双击左右两侧快进快退。
     *
     * 左 1/3 退 10 秒，右 1/3 进 10 秒，中间不响应 ——
     * 中间双击通常是「暂停/播放」，不该被误当成快进。
     */
    fun onDoubleTap(offset: Offset, size: IntSize): SeekFeedback? {
        val edge = size.width / 3f
        val delta = when {
            offset.x < edge -> -DOUBLE_TAP_SEEK_MS
            offset.x > size.width - edge -> DOUBLE_TAP_SEEK_MS
            else -> return null
        }

        if (player.duration <= 0L) return null
        val target = (player.currentPosition + delta).coerceIn(0L, player.duration)
        player.seekTo(target)

        return SeekFeedback(deltaMs = delta, targetMs = target)
    }

    // ---------------------------------------------------------------- 系统能力

    /** 系统最大音量级数（这台机器通常是 25）。 */
    private fun maxVolumeLevel(): Int =
        audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)

    /** 系统当前音量级数。每次都实时读，不缓存 —— 别的 App 可能刚改过。 */
    private fun currentVolumeLevel(): Int =
        audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)

    /**
     * 按级数设置音量。
     *
     * flag 传 0 表示不弹系统音量条 —— 我们自己画指示器，
     * 两个都弹会重叠。
     */
    private fun applyVolumeLevel(level: Int) {
        val max = maxVolumeLevel()
        audioManager.setStreamVolume(
            android.media.AudioManager.STREAM_MUSIC,
            level.coerceIn(0, max),
            0,
        )
    }

    /**
     * 当前屏幕亮度（0..1）。
     *
     * 用 Activity 的 window 亮度而不是系统亮度：改系统亮度要权限，
     * 而且用户不希望看个片把整个手机弄暗。
     *
     * `-1` 是系统的「跟随系统」哨兵值，这时取系统亮度当起点。
     */
    private fun currentBrightness(): Float {
        val window = (context as? android.app.Activity)?.window
        val current = window?.attributes?.screenBrightness ?: -1f
        return if (current >= 0f) current else {
            /*
             * 跟随系统时读系统亮度。
             *
             * 用 Settings.System 需要读权限，但 SCREEN_BRIGHTNESS 属于
             * 可读的公开设置，普通 App 也能读。读失败就退回 0.5。
             */
            runCatching {
                android.provider.Settings.System.getInt(
                    context.contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS,
                ) / 255f
            }.getOrDefault(0.5f)
        }
    }

    private fun setBrightness(value: Float) {
        val window = (context as? android.app.Activity)?.window ?: return
        window.attributes = window.attributes.apply {
            screenBrightness = value.coerceIn(0.01f, 1f)
        }
    }

    companion object {
        private const val MAX_SEEK_MS = 5 * 60 * 1000L
        private const val DOUBLE_TAP_SEEK_MS = 10_000L
    }
}

/** 竖向手势的两种含义。 */
enum class VerticalGesture { VOLUME, BRIGHTNESS }

/** 双击快进后要显示的反馈。 */
data class SeekFeedback(val deltaMs: Long, val targetMs: Long)

