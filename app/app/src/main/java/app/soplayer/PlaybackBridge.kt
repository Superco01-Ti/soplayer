package app.soplayer

/**
 * 播放器与后台媒体控制之间的桥。
 *
 * ## 为什么需要它（Master 2026-12-13）
 *
 * 需求是「App 转入后台后，能从系统岛 / 通知控制播放、暂停」。
 *
 * 现实约束：Android 没有 iOS 那套 Dynamic Island 公开 API。
 * 国产 OS 的岛（小米超级岛、vivo 原子岛等）的**通用上游**是
 * 标准媒体通知 —— 小米官方文档写明「已接入媒体通知的应用，
 * 超级岛会自动展示」，HyperOS 也会把任何带 MediaSession 的通知
 * 渲染成岛播放器。所以做好 MediaSession + 媒体通知，
 * 这些岛和 Android 原生后台控制会一并生效。
 *
 * 而播放器现在活在 Compose 里（[VlcPlayerScreen] 的 `remember`），
 * 前台服务（[PlaybackService]）够不到它。于是中间放这一层单例：
 *
 * ```
 * VlcPlayerScreen ──attach/update──▶ PlaybackBridge ◀──read/control── PlaybackService
 *                                          │
 *                                          └──onStateChanged──▶ 更新通知
 * ```
 *
 * ## 为什么不把播放器整体搬进 Service
 *
 * 那是完整的后台播放架构重构（播放器生命周期、Surface 归属、
 * 字幕渲染全要动）。本次目标是「后台能控制 + 能常驻」，
 * 桥接层能达成，且改动面小、可回退。
 * 边界写在下面 [Controller] 的注释里。
 */
object PlaybackBridge {

    /** 一次播放的快照。Service 拿它渲染通知。 */
    data class State(
        val active: Boolean = false,
        val title: String = "",
        val subtitle: String = "",
        val isPlaying: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
    )

    /**
     * UI 侧提供的控制能力。
     *
     * ## 边界（明确写下来，避免以后误以为支持）
     *
     * 这里只转发「播放 / 暂停 / 跳转到某个位置」三种动作。
     * 上一集 / 下一集没有接：切集要走 `MainActivity` 的
     * `onPickEpisode`（要重新取播放地址、转存、找字幕），
     * 那是 ViewModel 的职责，不是播放器的。
     * 需要时再加一个回调注入，不要在桥里现造。
     */
    interface Controller {
        fun play()
        fun pause()
        fun seekTo(ms: Long)
    }

    @Volatile
    var state: State = State()
        private set

    /** UI 侧注册的控制入口；离开播放页时清空。 */
    @Volatile
    private var controller: Controller? = null

    /**
     * 状态变化监听（Service 注册）。
     *
     * 回调可能来自 VLC 的事件线程 —— 注册方自己负责切主线程。
     */
    @Volatile
    var onStateChanged: ((State) -> Unit)? = null

    /** UI 创建播放器后调用：注册控制并点亮桥。 */
    fun attach(controller: Controller, title: String, subtitle: String) {
        this.controller = controller
        state = State(
            active = true,
            title = title,
            subtitle = subtitle,
            isPlaying = false,
            positionMs = 0L,
            durationMs = 0L,
        )
        notifyChanged()
    }

    /**
     * 切集时只换标题，不动控制引用。
     *
     * 换集不重建播放器（见 VlcPlayerScreen 的 DisposableEffect key），
     * 所以 controller 还是同一个；只更新展示文案。
     */
    fun updateMeta(title: String, subtitle: String) {
        if (!state.active) return
        state = state.copy(title = title, subtitle = subtitle)
        notifyChanged()
    }

    /** 播放/暂停与进度同步。 */
    fun update(
        isPlaying: Boolean? = null,
        positionMs: Long? = null,
        durationMs: Long? = null,
    ) {
        if (!state.active) return
        val next = state.copy(
            isPlaying = isPlaying ?: state.isPlaying,
            positionMs = positionMs ?: state.positionMs,
            durationMs = durationMs ?: state.durationMs,
        )
        if (next == state) return
        state = next
        notifyChanged()
    }

    /** 离开播放页：清空控制与状态，Service 据此收通知。 */
    fun detach() {
        controller = null
        state = State()
        notifyChanged()
    }

    // ---------------------------------------------------------------- 控制入口

    /** 供 Service / 通知按钮调用。没有活跃播放时静默忽略。 */
    fun play() {
        controller?.play()
    }

    fun pause() {
        controller?.pause()
    }

    fun seekTo(ms: Long) {
        controller?.seekTo(ms.coerceAtLeast(0L))
    }

    private fun notifyChanged() {
        val s = state
        onStateChanged?.invoke(s)
    }
}
