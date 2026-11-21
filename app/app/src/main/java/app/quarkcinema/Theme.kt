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

/** 主题模式。 */
enum class ThemeMode(val label: String, val description: String) {
    DARK("深色", "黑底，夜间和看片时最舒服"),
    LIGHT("浅色", "白底，白天户外看得清"),
    SYSTEM("跟随系统", "系统切深色就跟着切"),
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
    }

    fun set(context: Context, next: ThemeMode) {
        mode = next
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
        ThemeMode.SYSTEM -> if (systemDark) DarkColors else LightColors
    }
}
