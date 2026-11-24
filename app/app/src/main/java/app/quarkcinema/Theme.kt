package app.quarkcinema

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * 全站配色。
 *
 * ## 为什么要有这一层
 *
 * 早先每个页面自己定义一组常量（`Bg` / `DpBg` / `FpBg`…），
 * 三份值几乎一样但各写各的。加「主题设置」时立刻就卡住：
 * 想换一套颜色，得挨个文件改。
 *
 * 所以先抽成一份 token，页面只引用 token 不写死色值。
 * 深色/浅色各一套，后续加主题只需要再加一个 `AppColors` 实例。
 *
 * ## 命名按用途，不按观感
 *
 * `surface` / `textDim` / `accent` 这种名字在换主题时不会骗人；
 * 叫 `darkGray` / `lightGray` 的，浅色主题里就名不副实了。
 *
 * ## 例外：播放器浮层**不**用这套
 *
 * `VlcPlayerScreen` 里的颜色（约 59 处）是刻意写死的，不是漏改。
 * 理由见那边的文件头注释 —— 一句话：它的背景是**视频画面**，
 * 不是主题背景，半透明黑底 + 浅字是唯一在任意画面内容上都能读的
 * 组合。别来「统一」它。
 */
data class AppColors(
    /** 页面底色。 */
    val bg: Color,
    /** 卡片、列表项底色。 */
    val surface: Color,
    /** 比 surface 高一层的底色（输入框、选中态）。 */
    val surfaceHigh: Color,
    /** 主文字。 */
    val textMain: Color,
    /** 次要文字、说明。 */
    val textDim: Color,
    /** 强调色：主按钮、链接、当前项。 */
    val accent: Color,
    /** 分隔线、边框。 */
    val divider: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    /** 这套配色是不是深色底。控制栏渐变、状态栏图标等需要知道。 */
    val isDark: Boolean,
)

val DarkColors = AppColors(
    bg = Color(0xFF0B0E14),
    surface = Color(0xFF161B26),
    surfaceHigh = Color(0xFF1F2636),
    textMain = Color(0xFFE8EDF7),
    textDim = Color(0xFF8A93A6),
    accent = Color(0xFF5B6EF5),
    divider = Color(0xFF232A38),
    success = Color(0xFF3DD68C),
    warning = Color(0xFFFFB020),
    danger = Color(0xFFFF6B6B),
    isDark = true,
)

val LightColors = AppColors(
    bg = Color(0xFFF4F5F9),
    surface = Color(0xFFFFFFFF),
    surfaceHigh = Color(0xFFEAECF3),
    textMain = Color(0xFF1A1D26),
    textDim = Color(0xFF6B7280),
    accent = Color(0xFF4C5EE8),
    divider = Color(0xFFDCE0E8),
    success = Color(0xFF16A34A),
    warning = Color(0xFFD97706),
    danger = Color(0xFFDC2626),
    isDark = false,
)

/** 当前配色。页面里 `LocalAppColors.current` 取。 */
val LocalAppColors = staticCompositionLocalOf { DarkColors }

/*
 * ============================================================
 * 浅色模板（Master 2026-11-24 要挑的那几套）
 * ============================================================
 *
 * ## 为什么做多个浅色模板
 *
 * Master 明确说「反倒觉得浅色更好看」，但没说具体要哪种气质。
 * 与其争论配色，不如做成可切换的模板让他真机挑 —— 比看设计稿准。
 *
 * ## 四套的差异不只是颜色
 *
 * | 模板 | 气质 | 适合 |
 * |---|---|---|
 * | [LightColors] 靛蓝 | 冷静专业 | 通用，当前的默认浅色 |
 * | [WarmLightColors] 暖白琥珀 | 影视杂志 | 海报是主体时的最佳底色 |
 * | [TealLightColors] 墨青 | 极简克制 | 专业影音工具感（Plex/Infuse 风格）|
 * | [VioletLightColors] 柔紫 | Material 原生 | 想要 Google 官方观感 |
 *
 * 暗色 [DarkColors] 不动 —— 那是看片主力，选得很专业。
 */

/** 浅色 · 暖白琥珀。暖底让海报的红色/金色系更出彩，长时间看不刺眼。 */
val WarmLightColors = AppColors(
    bg = Color(0xFFFBF7F2),
    surface = Color(0xFFFFFFFF),
    surfaceHigh = Color(0xFFF5EDE4),
    textMain = Color(0xFF2B2118),
    textDim = Color(0xFF8A7A68),
    accent = Color(0xFFD9622B),
    divider = Color(0xFFEDE2D5),
    success = Color(0xFF15803D),
    warning = Color(0xFFB45309),
    danger = Color(0xFFB91C1C),
    isDark = false,
)

/** 浅色 · 墨青。Plex / Infuse 那类专业影音风，极简克制。 */
val TealLightColors = AppColors(
    bg = Color(0xFFF6F8F8),
    surface = Color(0xFFFFFFFF),
    surfaceHigh = Color(0xFFEAF0F0),
    textMain = Color(0xFF14201F),
    textDim = Color(0xFF6B7F7D),
    accent = Color(0xFF0E7A6E),
    divider = Color(0xFFDFE8E7),
    success = Color(0xFF047857),
    warning = Color(0xFFB45309),
    danger = Color(0xFFB91C1C),
    isDark = false,
)

/** 浅色 · 柔紫。Material 3 原生感（M3 标准紫 6750A4）。 */
val VioletLightColors = AppColors(
    bg = Color(0xFFFBF8FF),
    surface = Color(0xFFFFFFFF),
    surfaceHigh = Color(0xFFF0EAF8),
    textMain = Color(0xFF1D1A22),
    textDim = Color(0xFF79747E),
    accent = Color(0xFF6750A4),
    divider = Color(0xFFE7E0EC),
    success = Color(0xFF146C2E),
    warning = Color(0xFF8A5100),
    danger = Color(0xFFBA1A1A),
    isDark = false,
)

/** 主题模式。 */
enum class ThemeMode(val label: String, val description: String) {
    DARK("深色", "黑底，夜间和看片时最舒服"),
    LIGHT("浅色 · 靛蓝", "冷静专业，当前的默认浅色"),
    LIGHT_WARM("浅色 · 暖白", "影视杂志感，海报更出彩"),
    LIGHT_TEAL("浅色 · 墨青", "极简克制，专业影音风"),
    LIGHT_VIOLET("浅色 · 柔紫", "Material 3 原生感"),
    SYSTEM("跟随系统", "系统切深色就跟着切"),
    ;

    /**
     * 这个模式对应的配色。
     *
     * ## 为什么放在枚举上
     *
     * 设置页要画「色板小样」让 Master 一眼对比 —— 拿不到配色就只能
     * 显示一串文字。放这儿让 UI 直接 `mode.colors.accent` 取色。
     *
     * SYSTEM 给浅色兜底：它真正的值取决于系统，没法静态给。
     */
    val colors: AppColors
        get() = when (this) {
            DARK -> DarkColors
            LIGHT -> LightColors
            LIGHT_WARM -> WarmLightColors
            LIGHT_TEAL -> TealLightColors
            LIGHT_VIOLET -> VioletLightColors
            SYSTEM -> LightColors
        }
}

/**
 * 主题状态。
 *
 * 存在 SharedPreferences 里：主题是**长期偏好**，重启 App 应该保持。
 * （对比 `driveShowNonMedia` 那种临时意图，就不该持久化。）
 */
object AppTheme {

    private const val PREFS = "app_theme"
    private const val KEY_MODE = "mode"

    var mode by mutableStateOf(ThemeMode.DARK)
        private set

    /** 启动时读一次。 */
    fun load(context: Context) {
        val name = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, ThemeMode.DARK.name)
        mode = runCatching { ThemeMode.valueOf(name.orEmpty()) }
            .getOrDefault(ThemeMode.DARK)
        // 恢复上次的浅色模板（「跟随系统」走浅色时要用）
        rememberLight(mode)
    }

    fun set(context: Context, next: ThemeMode) {
        mode = next
        // 记住这套浅色，供「跟随系统」走浅色时复用
        rememberLight(next)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, next.name)
            .apply()
    }

    /**
     * 解析出实际要用的配色。
     *
     * @param systemDark 系统当前是否深色（`isSystemInDarkTheme()`）
     */
    fun resolve(systemDark: Boolean): AppColors = when (mode) {
        ThemeMode.DARK -> DarkColors
        ThemeMode.LIGHT -> LightColors
        ThemeMode.LIGHT_WARM -> WarmLightColors
        ThemeMode.LIGHT_TEAL -> TealLightColors
        ThemeMode.LIGHT_VIOLET -> VioletLightColors
        /*
         * 跟随系统：只区分深浅，不区分浅色模板。
         *
         * 「跟随系统 + 选哪个浅色模板」是两个正交的偏好，
         * 但当前只有一个 mode 字段。简化处理：跟随系统时用
         * 上次选中的浅色模板。
         */
        ThemeMode.SYSTEM -> if (systemDark) DarkColors else lastLightColors
    }

    /**
     * 上次选中的浅色模板。「跟随系统」走到浅色时用它。
     *
     * 默认用户现在这套（靛蓝）。
     */
    private var lastLightColors: AppColors = LightColors

    /** 记下用户这次挑的浅色模板，供「跟随系统」复用。 */
    private fun rememberLight(mode: ThemeMode) {
        if (mode != ThemeMode.DARK && mode != ThemeMode.SYSTEM) {
            lastLightColors = mode.colors
        }
    }
}
