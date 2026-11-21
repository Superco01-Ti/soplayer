package app.quarkcinema

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 播放器可调参数（运行时配置）。
 *
 * ## 为什么要这一层
 *
 * 实测一轮迭代的耗时：
 *
 * ```
 * 改一行 Kotlin → 20~30 秒编译 → 2 秒安装 → 20 秒起播等验证
 * 合计约 50 秒
 * ```
 *
 * 而真正频繁改的是**数字**：字号大一点、长按快一点、面板透一点、
 * 滑动灵敏一点。这些改动不该付 50 秒的代价。
 *
 * 所以把这类参数全部抽到这里，配合 [ConfigChannel] 的广播通道：
 *
 * ```bash
 * adb shell am broadcast -a app.qc.config --es k subtitleScale --ef v 1.4
 * ```
 *
 * **秒级生效，不编译、不重启。**
 *
 * ## 为什么用 mutableStateOf
 *
 * 这些值被 Compose 直接读。用 `mutableStateOf` 包一层，
 * 广播改值后读它的 `@Composable` 会自动重组 —— 画面立刻变，
 * 不需要手动通知谁。
 *
 * ## 持久化
 *
 * 改过的值落 SharedPreferences，重启 App 还在。
 * 想恢复默认：`adb shell am broadcast -a app.qc.config --es k reset`。
 */
object PlayerConfig {

    private const val PREFS = "player_config"

    /**
     * 默认值。
     *
     * ## 为什么必须单独定义，不能拿「当前值」当默认
     *
     * 第一版写的是 `p.getFloat("subtitleBaseSp", subtitleBaseSp)` ——
     * 默认参数用的是**当前值**。清空 prefs 后再 load，读不到 key 就
     * 退回"当前值"，也就是上次改过的那个数 —— **reset 永远无效**。
     *
     * 真机验证：`reset` 之后 `controlHideMs` 还是 60000。
     *
     * 所以默认值必须是独立的、不随运行时状态变化的常量。
     */
    private object D {
        const val subtitleBaseSp = 16f
        const val subtitleDefaultScale = 1.25f
        const val subtitlePosRangeDp = 300f
        const val subtitleBasePadFullscreenDp = 12f
        const val subtitleBasePadNormalDp = 68f

        const val longPressDelayMs = 450L
        const val longPressRate = 2.0f
        const val tapSlopPx = 30f
        const val directionSlopPx = 40f
        const val doubleTapWindowMs = 300L
        const val seekScreenRatio = 0.5f
        const val zoomMax = 5f

        const val controlBarHideMs = 5_000L

        const val panelBgAlpha = 0xA6
        const val panelMaxWidthDp = 340f

        /*
         * 控制栏缩放的基准与夹持范围。
         *
         * 基准 315dp 是怎么来的：这台机器短边 394dp 时，
         * 手工把倍数调到 1.25 刚好 —— 394 / 1.25 ≈ 315。
         * 于是「主流大屏 → 1.25」这条锚点被保住了，
         * 小屏按比例降、平板按比例升。
         *
         * 夹持范围不能省：
         *   · 下限 0.9 —— 再小按钮就低于可读阈值了，
         *     小屏宁可挤一点也别让人看不清
         *   · 上限 1.5 —— 平板横屏短边能到 600dp，
         *     算出来 1.9，那会让一排按钮大到像老人机
         */
        const val controlBarBaseShortSideDp = 315f
        const val controlBarScaleMin = 0.9f
        const val controlBarScaleMax = 1.5f
    }

    /**
     * 控制栏缩放。
     *
     * ## 为什么不能写死一个倍数
     *
     * 一开始写的是固定 `1.25f`。那是在我这台机器上调出来的 ——
     * 1280×2772 @ 520dpi，折合 **394×853 dp**，横屏高度只有 394dp。
     *
     * 换成别的机器这个数就不对了：
     *
     * | 设备 | 短边 dp | 固定 1.25 时按钮占比 |
     * |---|---|---|
     * | 5.5 寸小屏 | ~320 | 偏大，挤 |
     * | 6.8 寸主流大屏 | ~394 | 合适 |
     * | 8 寸平板横屏 | ~600 | 偏小，要凑近看 |
     *
     * `dp` 已经吸收了像素密度（48dp 在任何手机上物理大小一致），
     * 但它吸收不了**屏幕整体尺寸**。同样 48dp，在 5.5 寸屏上占
     * 七分之一高，在 8 寸平板上只占十分之一 —— 后者就是「显得小」。
     *
     * 要推向市场，必须按屏幕算。
     *
     * ## 算法
     *
     * ```
     * scale = 屏幕短边dp / 基准短边dp
     * ```
     *
     * 短边取 `min(宽, 高)`，在横屏时就是高度 —— 而控制栏正是
     * 贴着屏幕底部横铺的一条，它的「合适大小」由横屏高度决定。
     *
     * [controlBarBaseShortSideDp] = 315dp，令主流大屏（394dp）
     * 恰好落在 1.25 —— 也就是在这台机器上调好的那个值。
     *
     * 上下夹住：小屏不至于缩到看不清，平板/折叠屏不至于大到失控。
     */
    val controlBarScale: Float
        @Composable get() {
            val cfg = androidx.compose.ui.platform.LocalConfiguration.current
            val shortSide = minOf(cfg.screenWidthDp, cfg.screenHeightDp).toFloat()
            return (shortSide / D.controlBarBaseShortSideDp)
                .coerceIn(D.controlBarScaleMin, D.controlBarScaleMax)
        }

    // ------------------------------------------------------------ 字幕

    /** 字幕基准字号（sp）。实际字号 = 这个 × scale。 */
    var subtitleBaseSp by mutableStateOf(D.subtitleBaseSp)
        private set

    /** 字幕默认字号倍数。 */
    var subtitleDefaultScale by mutableStateOf(D.subtitleDefaultScale)
        private set

    /**
     * 字幕位置可调范围（dp）。
     *
     * `subtitlePos` 从 0 到 1 时，底部内边距从基准值线性增加，
     * 最多再加这么多。300dp 大约是竖屏的三分之一屏高。
     */
    var subtitlePosRangeDp by mutableStateOf(D.subtitlePosRangeDp)
        private set

    /** 全屏时字幕距底部的基准缝隙（dp）。 */
    var subtitleBasePadFullscreenDp by mutableStateOf(D.subtitleBasePadFullscreenDp)
        private set

    /** 非全屏时字幕距底部的基准缝隙（dp，要让开控制栏）。 */
    var subtitleBasePadNormalDp by mutableStateOf(D.subtitleBasePadNormalDp)
        private set

    // ------------------------------------------------------------ 手势

    /** 长按触发倍速的时长（毫秒）。 */
    var longPressDelayMs by mutableStateOf(D.longPressDelayMs)
        private set

    /** 长按时的临时倍数。 */
    var longPressRate by mutableStateOf(D.longPressRate)
        private set

    /** 判定「点击」而不是「滑动」的位移阈值（像素）。 */
    var tapSlopPx by mutableStateOf(D.tapSlopPx)
        private set

    /** 判定手势方向的位移阈值（像素）。 */
    var directionSlopPx by mutableStateOf(D.directionSlopPx)
        private set

    /** 单击与双击的判定窗口（毫秒）。 */
    var doubleTapWindowMs by mutableStateOf(D.doubleTapWindowMs)
        private set

    /**
     * 横滑灵敏度：滑满整屏宽度对应总时长的比例。
     *
     * 0.5 = 滑满一屏等于半部片。数字越大越灵敏。
     */
    var seekScreenRatio by mutableStateOf(D.seekScreenRatio)
        private set

    /** 双指缩放的上限倍数。 */
    var zoomMax by mutableStateOf(D.zoomMax)
        private set

    // ------------------------------------------------------------ 控制栏

    /** 控制栏显示后自动隐藏的延时（毫秒）。 */
    var controlBarHideMs by mutableStateOf(D.controlBarHideMs)
        private set

    // ------------------------------------------------------------ 面板

    /** 面板背景的不透明度（ARGB 的 alpha 字节，0~255）。 */
    var panelBgAlpha by mutableStateOf(D.panelBgAlpha)
        private set

    /** 面板最大宽度（dp）。 */
    var panelMaxWidthDp by mutableStateOf(D.panelMaxWidthDp)
        private set

    // ------------------------------------------------------------ 载入

    @Volatile
    private var loaded = false

    /**
     * 从 SharedPreferences 载入。幂等，可重复调。
     *
     * 在 `MainActivity.onCreate` 里调一次即可。
     */
    fun load(context: Context) {
        if (loaded) return
        loaded = true

        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        /*
         * 每个 fallback 都用 D.* 常量，不是当前值。
         *
         * 这样 prefs 里没有这个 key 时（首次启动、或刚 reset 过），
         * 拿到的一定是真正的默认值。
         */
        subtitleBaseSp = p.getFloat("subtitleBaseSp", D.subtitleBaseSp)
        subtitleDefaultScale = p.getFloat("subtitleScale", D.subtitleDefaultScale)
        subtitlePosRangeDp = p.getFloat("subtitlePosRange", D.subtitlePosRangeDp)
        subtitleBasePadFullscreenDp =
            p.getFloat("subtitlePadFull", D.subtitleBasePadFullscreenDp)
        subtitleBasePadNormalDp = p.getFloat("subtitlePadNormal", D.subtitleBasePadNormalDp)

        longPressDelayMs = p.getLong("longPressDelay", D.longPressDelayMs)
        longPressRate = p.getFloat("longPressRate", D.longPressRate)
        tapSlopPx = p.getFloat("tapSlop", D.tapSlopPx)
        directionSlopPx = p.getFloat("dirSlop", D.directionSlopPx)
        doubleTapWindowMs = p.getLong("doubleTapWindow", D.doubleTapWindowMs)
        seekScreenRatio = p.getFloat("seekRatio", D.seekScreenRatio)
        zoomMax = p.getFloat("zoomMax", D.zoomMax)

        controlBarHideMs = p.getLong("controlHideMs", D.controlBarHideMs)

        panelBgAlpha = p.getInt("panelAlpha", D.panelBgAlpha)
        panelMaxWidthDp = p.getFloat("panelWidth", D.panelMaxWidthDp)

        android.util.Log.i("PlayerConfig", "已载入")
    }

    /**
     * 按 key 改一个值（广播通道用）。
     *
     * @return true = 认出了这个 key
     */
    fun set(key: String, value: Float, context: Context): Boolean {
        val v = value
        val ok = when (key) {
            "subtitleBaseSp" -> { subtitleBaseSp = v; true }
            "subtitleScale" -> {
                subtitleDefaultScale = v.coerceIn(0.5f, 3f)
                true
            }
            "subtitlePosRange" -> { subtitlePosRangeDp = v; true }
            "subtitlePadFull" -> { subtitleBasePadFullscreenDp = v; true }
            "subtitlePadNormal" -> { subtitleBasePadNormalDp = v; true }
            "longPressDelay" -> { longPressDelayMs = v.toLong(); true }
            "longPressRate" -> { longPressRate = v; true }
            "tapSlop" -> { tapSlopPx = v; true }
            "dirSlop" -> { directionSlopPx = v; true }
            "doubleTapWindow" -> { doubleTapWindowMs = v.toLong(); true }
            "seekRatio" -> { seekScreenRatio = v; true }
            "zoomMax" -> { zoomMax = v; true }
            "controlHideMs" -> { controlBarHideMs = v.toLong(); true }
            "panelAlpha" -> { panelBgAlpha = v.toInt().coerceIn(0, 255); true }
            "panelWidth" -> { panelMaxWidthDp = v; true }
            else -> false
        }
        if (ok) persist(context, key, value)
        return ok
    }

    /** 恢复全部默认值。 */
    fun reset(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        android.util.Log.i("PlayerConfig", "已重置为默认值")
        // 重新载入默认：清空后 loaded 置 false，让 load 重新跑
        loaded = false
        load(context)
    }

    /**
     * 当前所有配置的快照，广播 `--es k dump` 时回显，方便确认改没改到。
     */
    fun dump(): String = buildString {
        append("subtitleBaseSp=$subtitleBaseSp ")
        append("subtitleScale=$subtitleDefaultScale ")
        append("longPressDelay=$longPressDelayMs ")
        append("tapSlop=$tapSlopPx ")
        append("seekRatio=$seekScreenRatio ")
        append("controlHideMs=$controlBarHideMs ")
        append("panelAlpha=$panelBgAlpha")
    }

    private fun persist(context: Context, key: String, value: Float) {
        runCatching {
            val e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            // 整型/浮点分开存，否则读回来类型不对
            when (key) {
                "longPressDelay", "doubleTapWindow", "controlHideMs" ->
                    e.putLong(key, value.toLong())
                "panelAlpha" -> e.putInt(key, value.toInt())
                else -> e.putFloat(key, value)
            }
            e.apply()
        }
    }
}
