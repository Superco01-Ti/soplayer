package app.quarkcinema

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 播放器手势容器：包住 PlayerView，在**原生层**处理手势。
 *
 * ## 为什么必须用原生 View 而不是 Compose 的 pointerInput
 *
 * 这一块连栽了三轮，根因都是同一个：**Compose 的 pointerInput 一旦覆盖在
 * AndroidView 之上，就会接管触摸事件，原生 View 收不到**。
 *
 *   · 第一轮 `detectTapGestures` → 控制栏按钮全失灵
 *   · 第二轮 缩到 85% 高度 → 中央播放键被吃掉
 *   · 第三轮 改用 awaitEachGesture + 不 consume
 *     → 双击好了，但中央按钮和单击仍然全废
 *
 * 第三轮最典型的错误：我以为「不调用 consume() 就等于放行」。
 * 事实是 Compose 的指针事件管线本身就会把触摸从 AndroidView 手里拿过去，
 * 跟消不消费无关。
 *
 * ## 正确做法：onInterceptTouchEvent
 *
 * 这是 Android 自己的手势拦截机制（ScrollView、ViewPager 都靠它）：
 *
 *   · 手指按下 → 不拦截，事件照常给 PlayerView（点击、按钮全正常）
 *   · 手指移动超过 touchSlop → 才开始拦截，改由自己处理
 *   · 一旦拦截，PlayerView 会收到 ACTION_CANCEL，不会误触
 *
 * 这样点击和滑动天生分流，不需要任何"让事件透下去"的骚操作。
 *
 * ## 为什么手势层仍然覆盖全屏
 *
 * 因为拦截只发生在拖动时，点击永远透传，所以盖全屏没有副作用 ——
 * 反而让底部区域也能滑手势（Compose 版为了不挡控制栏只盖了 85%）。
 */
@SuppressLint("ViewConstructor")
class PlayerGestureLayout(context: Context) : FrameLayout(context) {

    // ---- 手势回调：由 PlayerScreen 注入 ----

    var onVerticalDragStart: ((x: Float, y: Float) -> Unit)? = null
    var onVerticalDrag: ((y: Float) -> Unit)? = null
    var onVerticalDragEnd: (() -> Unit)? = null

    var onHorizontalDragStart: ((x: Float) -> Unit)? = null
    var onHorizontalDrag: ((x: Float) -> Unit)? = null
    var onHorizontalDragEnd: (() -> Unit)? = null

    var onDoubleTap: ((x: Float, y: Float) -> Unit)? = null

    /**
     * 单击回调（延迟后触发）。
     *
     * 配合 [onDoubleTap] 使用：一次点击先挂起，300ms 内没有第二下
     * 才认定是单击。这是所有影视播放器的通用做法 —— 用户感知不到
     * 那 300ms，但能换来双击不误触发。
     */
    var onClick: (() -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** 用于延迟执行单击判定。 */
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private var downX = 0f
    private var downY = 0f

    /** 是否已进入拖动态。 */
    private var dragging = false

    /** 主轴。第一次超过阈值时锁定。 */
    private var axis: Axis? = null

    // 双击检测
    private var lastTapUpAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    /**
     * 已经处理过的 ACTION_UP 事件时间戳。
     *
     * ## 为什么需要去重
     *
     * 实测日志：只发了一次 tap，onClick 却被回调了两次：
     *   singleTap visible=true alpha=1.0
     *   singleTap visible=true alpha=1.0   ← 同一次点击
     *
     * 两次连着的 show/hide 就是「控制栏闪一下就没了」的真凶 ——
     * 跟自动隐藏超时毫无关系。
     *
     * 用 eventTime 兜底：同一个 ACTION_UP 即使被投递多次，也只算一次。
     */
    private var lastUpEventTime = 0L

    private enum class Axis { HORIZONTAL, VERTICAL }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                dragging = false
                axis = null
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging) return true

                val dx = ev.x - downX
                val dy = ev.y - downY
                if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    dragging = true
                    axis = if (abs(dx) > abs(dy)) Axis.HORIZONTAL else Axis.VERTICAL

                    // 用按下点当起点，不是当前点 —— 否则前 slop 那段位移会丢
                    when (axis) {
                        Axis.HORIZONTAL -> onHorizontalDragStart?.invoke(downX)
                        Axis.VERTICAL -> onVerticalDragStart?.invoke(downX, downY)
                        null -> Unit
                    }
                    return true
                }
            }

            MotionEvent.ACTION_UP -> {
                /*
                 * 单击 / 双击判别。
                 *
                 * ## 为什么不能立刻把点击透给 Media3
                 *
                 * 上一版是「不拦截、让 PlayerView 自己处理点击」，结果：
                 * 双击时两次点击各触发一次控制栏 toggle，加上播放状态
                 * 变化触发的 autoShow，用户看到的是「双击暂停，控制栏
                 * 却弹出来了」。
                 *
                 * ## 现在的做法：挂起 300ms 再判
                 *
                 * 用 Handler.postDelayed 把「单击」推迟到双击窗口之后：
                 *   · 300ms 内来了第二下 → 取消挂起，执行双击
                 *   · 没来                → 300ms 后执行单击
                 *
                 * 这跟系统 ViewConfiguration 的 doubleTapTimeout 一致，
                 * 用户完全感知不到延迟。
                 *
                 * 注意这里仍然**不拦截**（返回 false）：控制栏里的按钮
                 * 是子 View，需要在 ACTION_UP 之前就拿到事件。
                 * 我们只在「没人消费这次点击」时才由自己处理 ——
                 * 而 PlayerView 已经设了 setControllerHideOnTouch(false)，
                 * 不会再抢画面点击。
                 */
                if (!dragging) {
                    /*
                     * 去重：同一个 ACTION_UP 可能被投递多次。
                     *
                     * 日志实证同一次 tap 触发两次 onClick，两次连着
                     * show/hide 就是「控制栏闪一下就消失」的真凶。
                     */
                    if (ev.eventTime == lastUpEventTime) {
                        return false
                    }
                    lastUpEventTime = ev.eventTime

                    val now = SystemClock.uptimeMillis()
                    val gap = now - lastTapUpAt
                    val drift = hypot(
                        (ev.x - lastTapX).toDouble(),
                        (ev.y - lastTapY).toDouble(),
                    )

                    val isDoubleTap = gap in DOUBLE_TAP_MIN_GAP_MS..DOUBLE_TAP_MAX_GAP_MS &&
                        drift < DOUBLE_TAP_MAX_DRIFT

                    if (isDoubleTap) {
                        // 双击：取消待执行的单击，只做暂停
                        handler.removeCallbacksAndMessages(null)
                        lastTapUpAt = 0L
                        onDoubleTap?.invoke(ev.x, ev.y)
                    } else {
                        // 可能是单击，也可能是双击的第一下 —— 先挂起
                        lastTapUpAt = now
                        lastTapX = ev.x
                        lastTapY = ev.y

                        handler.removeCallbacksAndMessages(null)
                        handler.postDelayed(
                            { onClick?.invoke() },
                            DOUBLE_TAP_MAX_GAP_MS,
                        )
                    }
                }
            }
        }

        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                when (axis) {
                    Axis.HORIZONTAL -> onHorizontalDrag?.invoke(ev.x)
                    Axis.VERTICAL -> onVerticalDrag?.invoke(ev.y)
                    null -> Unit
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                finishDrag()
            }
        }

        // 返回 true 表示这次手势由我们接管到底
        return dragging
    }

    private fun finishDrag() {
        when (axis) {
            Axis.HORIZONTAL -> onHorizontalDragEnd?.invoke()
            Axis.VERTICAL -> onVerticalDragEnd?.invoke()
            null -> Unit
        }
        dragging = false
        axis = null
    }

    companion object {
        /** 双击两次抬起的最小间隔，防抖用。 */
        private const val DOUBLE_TAP_MIN_GAP_MS = 40L

        /** 双击间隔上限，取系统 ViewConfiguration 的同值（300ms）。 */
        private const val DOUBLE_TAP_MAX_GAP_MS = 300L

        /** 双击允许的位置偏移。 */
        private const val DOUBLE_TAP_MAX_DRIFT = 100.0
    }
}
