package app.quarkcinema

import androidx.compose.runtime.Composable

/**
 * 播放器面板（可插拔）。
 *
 * ## 设计意图：借鉴 DSH 的插件哲学
 *
 * 这个项目要长期迭代，而「加一个面板」是最常见的新功能形态
 * （播放列表、弹幕设置、音频均衡器…）。如果每次都要改三处
 * （新增状态变量、工具栏加按钮、挂载点加 if），
 * 那 3000 行的主界面很快会变成一坨。
 *
 * 所以面板做成数据 —— **加面板 = 往列表里追加一项**，
 * 不碰 `PlayerScreen` 的任何其他代码：
 *
 * ```kotlin
 * val panels = listOf(
 *     PlayerPanel(
 *         id = "subtitle",
 *         button = { IconButton(...) { Icon(ClosedCaption) } },
 *         content = { VlcSubtitleMenu(...) },
 *     ),
 *     // 加新面板就往下追加
 * )
 * ```
 *
 * 工具栏遍历列表渲染按钮，打开的面板按 id 挂载。
 *
 * ## 为什么 button 和 content 都是 @Composable lambda
 *
 * 面板的按钮往往要显示**动态状态**（字幕按钮在选中时变蓝、
 * 画质按钮显示当前分辨率）。给字符串标签是不够的 ——
 * 让面板自带 UI 才是最灵活、也不会把状态机塞进主界面的做法。
 *
 * 代价是 `panels` 列表每次重组都会重建。实测开销可忽略
 * （几次对象分配），而换来的是主界面完全不用知道面板内部长什么样。
 */
class PlayerPanel(
    /** 唯一标识。同一时刻只允许一个面板展开。 */
    val id: String,

    /**
     * 按钮放在工具栏哪一侧。
     *
     * ## 为什么需要这个
     *
     * 控制栏是分区设计的：
     * ```
     * 1080P  ⏸                          自适应  倍速  CC  ⛶
     * └─状态区─┘                        └──── 操作区 ────┘
     * ```
     *
     * 画质按钮显示「当前是什么画质」，属于状态，靠左；
     * 字幕/倍速是操作，靠右。如果强行都放一边，
     * 要么状态淹没在操作里，要么操作被推到角落。
     *
     * 所以面板自己声明槽位，工具栏按槽位分别遍历 ——
     * 加面板仍然只是加一项，只是多了「放哪边」这一个信息。
     */
    val slot: PanelSlot = PanelSlot.TRAILING,

    /** 工具栏上的按钮。由面板自己决定长什么样、点了做什么。 */
    val button: @Composable () -> Unit,

    /** 面板内容。展开时挂载，关闭时销毁。 */
    val content: @Composable () -> Unit,
)

/** 工具栏槽位。 */
enum class PanelSlot {
    /** 左侧状态区。 */
    LEADING,

    /** 右侧操作区。 */
    TRAILING,
}
