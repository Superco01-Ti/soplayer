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
        /** 本集海报的 TMDB 相对路径（拼 w500 给通知用）。空 = 无海报。 */
        val posterPath: String = "",
        /** 是否有下一集可切。Controller 计算后写入，Service 据此决定按钮是否置灰。 */
        val hasNext: Boolean = false,
        /** 是否有上一集可切。 */
        val hasPrev: Boolean = false,
    )

    /**
     * UI 侧提供的控制能力。
     *
     * ## 切集为什么放在这里
     *
     * 需求是「灵动岛上能切前后集」。切集本身要走 `MainActivity` 的
     * `onPickEpisode`（重新取播放地址、转存、找字幕），那是
     * ViewModel 的职责 —— 播放页的 Controller 只负责把
     * 「切下一集」翻译成对 `onPickEpisode` 的调用，
     * 桥不直接碰会话、不现造切集逻辑。
     *
     * 没有列表时（单集电影）hasNext/hasPrev 为 false，
     * 服务端不显示按钮，不报错。
     */
    interface Controller {
        fun play()
        fun pause()
        fun seekTo(ms: Long)
        fun skipNext()
        fun skipPrevious()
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
    fun attach(
        controller: Controller,
        title: String,
        subtitle: String,
        posterPath: String = "",
        hasNext: Boolean = false,
        hasPrev: Boolean = false,
    ) {
        this.controller = controller
        state = State(
            active = true,
            title = title,
            subtitle = subtitle,
            isPlaying = false,
            positionMs = 0L,
            durationMs = 0L,
            posterPath = posterPath,
            hasNext = hasNext,
            hasPrev = hasPrev,
        )
        notifyChanged()
    }

    /**
     * 切集时只换标题，不动控制引用。
     *
     * 换集不重建播放器（见 VlcPlayerScreen 的 DisposableEffect key），
     * 所以 controller 还是同一个；只更新展示文案。
     */
    fun updateMeta(
        title: String,
        subtitle: String,
        posterPath: String? = null,
        hasNext: Boolean? = null,
        hasPrev: Boolean? = null,
    ) {
        if (!state.active) return
        state = state.copy(
            title = title,
            subtitle = subtitle,
            posterPath = posterPath ?: state.posterPath,
            hasNext = hasNext ?: state.hasNext,
            hasPrev = hasPrev ?: state.hasPrev,
        )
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

    /** 切下一集。无列表/无下一集时静默忽略（按钮本身已置灰，这里是第二道闸）。 */
    fun skipNext() {
        if (!state.hasNext) return
        controller?.skipNext()
    }

    fun skipPrevious() {
        if (!state.hasPrev) return
        controller?.skipPrevious()
    }

    private fun notifyChanged() {
        val s = state
        onStateChanged?.invoke(s)
    }
}
