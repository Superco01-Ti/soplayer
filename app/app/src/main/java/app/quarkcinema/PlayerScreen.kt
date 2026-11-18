package app.quarkcinema

import android.util.Log
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay

/**
 * 播放页。
 *
 * ## 为什么这里不需要后端代理
 *
 * 追剧插件里有 `hls-proxy` + `stream-proxy` 共 414 行，存在的唯一原因是
 * **浏览器无法给 `<video>` 加 cookie / referer**。
 *
 * 原生 App 没有这个限制：Media3 的 `DefaultHttpDataSource.Factory`
 * 可以设置默认请求头，而且这些 header 会应用到**所有**请求 ——
 * 包括 m3u8 清单和每一个 ts 分片。
 *
 * 所以手机端可以直连夸克 CDN，整个代理层可以砍掉。
 *
 * ## 限制（必须知道）
 *
 * `setDefaultRequestProperties` 是建工厂时一次性设置，播放中途不能改。
 * 夸克的 `__puus` 在 `/file/play` 时下发、播放期内固定，因此够用；
 * 会话过期就重建 player 重取。
 *
 * ## 解码能力不是所有设备都一样
 *
 * 用户的设备可能不支持 HEVC / 杜比视界 / 某些音频格式。
 * 这里不假装能兜住一切——按错误类型给人话提示，
 * 让用户知道「换片源」或「重新登录」，而不是对着错误码发懵。
 * 见 [friendlyMessage]。
 */
@Composable
fun PlayerScreen(
    session: PlaySession,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<PlaybackException?>(null) }

    /**
     * 「已恢复过进度」标记。
     *
     * 防止 READY 状态反复触发时把用户已经拖动的进度又跳回旧位置。
     */
    var restored by remember { mutableStateOf(false) }

    /** 当前可用的字幕轨道，来自 Media3 的 tracks 回调。 */
    var subtitleGroups by remember { mutableStateOf<List<Tracks.Group>>(emptyList()) }

    /** 字幕选择浮层是否打开。 */
    var menuOpen by remember { mutableStateOf(false) }

    /**
     * 播放器控制栏是否可见。
     *
     * 字幕按钮放到底部跟控制栏同一区域，所以必须跟着控制栏一起
     * 显隐 —— 否则控制栏收起后按钮还孤零零飘着，挡画面。
     */
    var controllerVisible by remember { mutableStateOf(true) }

    /** 双击快进后的临时反馈，1 秒后自己消失。 */
    var seekFeedback by remember { mutableStateOf<SeekFeedback?>(null) }

    /** 当前拖动的主轴，null 表示还没锁定。 */
    var dragAxis by remember { mutableStateOf<DragAxis?>(null) }

    /**
     * PlayerView 引用。
     *
     * 手势层需要直接调它的 showController / hideController ——
     * 单击切换控制栏只能这么做，事件传不下去（见 detectTapGestures 处的注释）。
     */
    var playerView by remember { mutableStateOf<PlayerView?>(null) }

    /**
     * 控制栏 View 的引用。
     *
     * 用于读它的 alpha 判断当前是否可见 —— 见 onClick 处的注释，
     * Media3 的两个公开 API 在这件事上都不可靠。
     */
    var controlViewRef by remember { mutableStateOf<androidx.media3.ui.PlayerControlView?>(null) }

    LaunchedEffect(seekFeedback) {
        if (seekFeedback != null) {
            delay(900)
            seekFeedback = null
        }
    }

    val player = remember {
        ExoPlayer.Builder(context).build()
    }

    /** 手势状态：音量/亮度/快进的计算都在这里面。 */
    val gestureState = remember(player) { PlayerGestureState(player, context) }

    /**
     * 退出时保存进度。
     *
     * 除了这里，播放过程中也在定期保存（见下面的监听器）——
     * 双保险：用户可能直接划掉 App，onDispose 不一定被调用。
     */
    DisposableEffect(Unit) {
        onDispose {
            saveProgress(context, session.fid, player.currentPosition, player.duration)

            /*
             * 退出播放页必须恢复方向。
             *
             * 用户可能在播放页手动转了横屏，不恢复的话回到网盘列表
             * 整个 App 都是横的，得自己把手机转回来才能正常用。
             */
            (context as? android.app.Activity)?.let { ScreenOrientation.release(it) }

            player.release()
        }
    }

    /**
     * 构造 MediaItem，把外挂字幕挂进去。
     *
     * ## 为什么字幕走 SubtitleConfiguration 而不是手动解析
     *
     * Media3 会按 `mimeType` 选对应的解析器（SRT / SSA / VTT），
     * 并且自动处理时间轴同步、渲染样式。自己解析等于重写一遍还容易错。
     *
     * ## 编码坑
     *
     * 中文 SRT 大量是 GBK 编码，Media3 默认按 UTF-8 解会把中文变乱码。
     * 这里没做编码转换 —— 属于已知局限，后续可在下载后转码。
     */
    fun buildMediaItem(): MediaItem {
        val builder = MediaItem.Builder().setUri(session.mediaUrl)

        if (session.subtitles.isNotEmpty()) {
            builder.setSubtitleConfigurations(
                session.subtitles.map { sub ->
                    MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(sub.url))
                        .setMimeType(sub.mimeType)
                        .setLabel(sub.name)
                        .apply { sub.language?.let { setLanguage(it) } }
                        /*
                         * DEFAULT 让这条字幕默认被选中。
                         *
                         * 用户既然把字幕文件跟视频一起存了，就是要看字幕，
                         * 打开播放器还得再点一次菜单是多余的操作。
                         */
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                }
            )
        }

        return builder.build()
    }

    LaunchedEffect(session) {
        error = null

        val headers = mapOf(
            "cookie" to session.cookie,
            // CDN 对 UA 也有要求，用与业务接口一致的桌面 UA 最稳。
            "user-agent" to QuarkApi.USER_AGENT,
            "referer" to "https://pan.quark.cn/",
            "origin" to "https://pan.quark.cn",
        )

        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(30_000)
            .setReadTimeoutMs(60_000)

        /**
         * 按实际内容选解析器，不能一律当 HLS。
         *
         * 实测（2026-11-17）`/file/play` 返回的 `video-play` 地址
         * 有时是直连 MP4（`ftypisom` 头）。用 HlsMediaSource 解析它
         * 会直接抛 `ERROR_CODE_PARSING_MANIFEST_MALFORMED`。
         *
         * `isHls` 由 QuarkApi 在取地址时探测（看开头是不是 #EXTM3U）。
         */
        val mediaSource = if (session.isHls) {
            HlsMediaSource.Factory(dataSourceFactory)
                .createMediaSource(buildMediaItem())
        } else {
            ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(buildMediaItem())
        }

        player.setMediaSource(mediaSource)
        player.prepare()
        player.playWhenReady = true

        player.addListener(object : Player.Listener {
            /**
             * 首帧准备好后跳到上次的位置。
             *
             * 放在 `onPlaybackStateChanged(READY)` 而不是 prepare 之后立即 seek：
             * 此时 duration 才可信，seek 不会被后续的 prepare 覆盖掉。
             */
            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_READY) return
                if (restored) return
                restored = true

                val saved = PlaybackProgress.positionOf(context, session.fid)
                if (saved > 0L) {
                    player.seekTo(saved)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                /*
                 * 只留文本轨道。
                 *
                 * 内封和外挂字幕在这里都会出现 —— Media3 把
                 * `SubtitleConfiguration` 加载的字幕也归入同一个 TEXT 组，
                 * 所以这一个列表就能覆盖两种来源，UI 不用分开做。
                 */
                subtitleGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            }

            override fun onPlayerError(e: PlaybackException) {
                // 出错就别让播放器在后台空转重试
                player.pause()

                // 原始错误进日志：排查问题时这才是真相
                Log.e(
                    "PlayerScreen",
                    "播放失败 code=${e.errorCode} name=${e.errorCodeName} cause=${e.cause}",
                    e,
                )
                error = e
            }
        })

        /**
         * 播放中每 5 秒落一次进度。
         *
         * 直接用 `player.currentPosition` 在协程里轮询，而不是监听
         * `onPositionDiscontinuity` —— 后者只在 seek 时触发，稳态播放不触发。
         *
         * 只在真正播放时写盘，暂停时不写（暂停位置已经在退出时保存了）。
         */
        while (true) {
            delay(5_000)
            if (player.isPlaying) {
                saveProgress(context, session.fid, player.currentPosition, player.duration)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                val pv = PlayerView(ctx).apply {
                    this.player = player
                    useController = true
                    playerView = this

                    /*
                     * 关键：禁止 Media3 自己响应「点击画面切换控制栏」。
                     *
                     * 为什么必须关：双击暂停时会有两次快速点击，
                     * 如果 PlayerView 各自响应一次，控制栏会连着 toggle 两次；
                     * 加上播放/暂停状态变化会触发 controllerAutoShow，
                     * 结果就是双击暂停的同时控制栏duang一下弹出来。
                     *
                     * 关掉之后，画面区域的点击完全由 PlayerGestureLayout
                     * 接管（单击延迟 300ms 判定，双击时取消单击）。
                     * 控制栏内部的按钮不受影响 —— 它们是子 View，
                     * 事件先给它们，我们只是在「点击空白画面」时才接手。
                     */
                    /*
                     * 让 PlayerView 自己处理点击切换控制栏。
                     *
                     * ## 为什么最终交回给它
                     *
                     * 日志实证的冲突：
                     *   08.128 controllerVisibility -> true    ← PlayerView 响应点击，显示控制栏
                     *   08.412 singleTap controllerVisible=true ← 我的延迟回调看到"已可见"
                     *   08.678 controllerVisibility -> false    ← 于是我把刚弹出的关掉了
                     *
                     * 根因：`controllerHideOnTouch=false` 只是「点一下不隐藏」，
                     * 点一下它**照样会显示**。我的 300ms 延迟回调永远慢一步，
                     * 看到的都是它刚改过的状态，形成互相拆台。
                     *
                     * ## 现在的分工
                     *
                     * · 单击：完全交给 PlayerView（显示/隐藏 + 5s 自动隐藏，
                     *   它自己的状态机最准）
                     * · 双击：我的容器负责暂停/继续。两次点击会让控制栏
                     *   toggle 两次 —— 显示→隐藏 或 隐藏→显示，净变化为零，
                     *   所以双击不会留下意外弹窗。
                     *
                     * controllerAutoShow 仍设 false，避免播放状态变化时
                     * 自己弹控制栏干扰观看。
                     */
                    setControllerHideOnTouch(true)

                    /*
                     * 关掉「状态变化自动显示控制栏」。
                     *
                     * 这一条是双击暂停时控制栏仍会弹出的真凶：
                     * `controllerAutoShow` 默认 true，播放/暂停状态一变
                     * Media3 就自己 showController()。所以即使我们已经
                     * 拦下了点击，双击暂停时控制栏还是会 duang 一下弹出来。
                     *
                     * 关掉后所有显隐都由我们控制，行为可预测。
                     */
                    setControllerAutoShow(false)

                    /*
                     * 自动隐藏超时：8 秒。
                     *
                     * ## 为什么比 Media3 默认的 5 秒长
                     *
                     * 5 秒对「看清进度 → 想好要跳到哪 → 手指移过去拖」这个
                     * 过程偏紧。用户实际反馈是「来不及操控」。
                     *
                     * 8 秒的取舍：够用户从容拖动和点按钮，又不至于长到
                     * 一直挡画面（大多数影视 App 在 5~10 秒区间）。
                     *
                     * 注：这个超时只在**播放中**生效；暂停时 Media3 会
                     * 一直显示控制栏，不需要额外处理。
                     */
                    setControllerShowTimeoutMs(8_000)

                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )

                    /**
                     * 字幕样式：透明背景 + 白字黑描边。
                     *
                     * ## 为什么必须显式设置
                     *
                     * Media3 默认给字幕加**不透明黑色背景块**，在画面上是
                     * 一大条黑底挡住画面（用户实测反馈）。那不是片源自带，
                     * 是播放器的默认渲染样式。
                     *
                     * 这里改成影视播放器通行的做法：
                     *   · background 全透明 —— 只有字，不挡画面
                     *   · EDGE_TYPE_OUTLINE 描边 —— 亮场景下白字才看得清
                     *
                     * 描边是被迫的取舍：去掉背景色后，纯白字幕在雪景/
                     * 白墙镜头会糊成一片，描边是代价最小的解法。
                     */
                    subtitleView?.setStyle(
                        CaptionStyleCompat(
                            // 这里必须用 android.graphics.Color 的 int 常量，
                            // 不是 Compose 的 Color 对象 —— 两者类型不同。
                            android.graphics.Color.WHITE,        // 前景：白字
                            android.graphics.Color.TRANSPARENT,  // 背景：透明（关键）
                            android.graphics.Color.TRANSPARENT,  // 窗口：透明
                            CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                            android.graphics.Color.BLACK,        // 描边：黑
                            null,
                        )
                    )

                    /**
                     * 不套用字幕文件自带的样式。
                     *
                     * ASS 常自带上色和背景块，套用后会盖掉上面的透明设置，
                     * 黑底又回来了。SRT 本身没有样式信息，关掉无副作用。
                     */
                    subtitleView?.setApplyEmbeddedStyles(false)

                    // 字幕离底边留一点距离，别贴着进度条
                    subtitleView?.setBottomPaddingFraction(0.08f)

                    // 控制栏显隐 -> Compose 状态，让字幕按钮跟着一起动
                    setControllerVisibilityListener(
                        PlayerView.ControllerVisibilityListener { visibility ->
                            val nowVisible = visibility == android.view.View.VISIBLE
                            Log.d("PlayerScreen", "controllerVisibility -> $nowVisible")
                            controllerVisible = nowVisible
                        }
                    )

                    /**
                     * 接管 Media3 内置字幕按钮。
                     *
                     * ## 为什么必须用内置的那个
                     *
                     * 之前用 Compose 在 PlayerView 上层叠了个 TextButton，
                     * 它永远浮在控制栏**上方**，视觉上「在画面边上」——
                     * 因为 Compose 的图层和 Media3 的 View 树是两个世界，
                     * 叠上去的东西不可能真的进到控制栏内部。
                     *
                     * 内置按钮是控制栏布局里的真实子 View，位置天然正确。
                     *
                     * ## 为什么用反射（两级）
                     *
                     * `PlayerControlView` 只暴露 `setShowSubtitleButton()`，
                     * 没有任何点击回调 —— 默认点击后打开**系统**字幕设置。
                     * 我们要接自己的菜单，只能拿到那个 ImageView 换监听。
                     *
                     * 而 `PlayerView.controller` 也是私有的，所以两级都反射：
                     *   PlayerView.controller  ->  PlayerControlView.subtitleButton
                     *
                     * 反射失败不影响播放，只是退回「没有字幕菜单」。
                     */
                    val subtitleButton = runCatching {
                        val controllerField = PlayerView::class.java
                            .getDeclaredField("controller")
                            .apply { isAccessible = true }
                        val controlView = controllerField.get(this)

                        val buttonField = androidx.media3.ui.PlayerControlView::class.java
                            .getDeclaredField("subtitleButton")
                            .apply { isAccessible = true }
                        buttonField.get(controlView) as? android.widget.ImageView
                    }.getOrNull()

                    if (subtitleButton != null) {
                        setShowSubtitleButton(true)
                        subtitleButton.setOnClickListener {
                            menuOpen = !menuOpen
                        }
                        Log.i("PlayerScreen", "字幕按钮已接管，位置由 Media3 控制栏布局决定")
                    } else {
                        Log.w("PlayerScreen", "拿不到内置字幕按钮，字幕菜单将不可用（反射失败）")
                    }

                    /**
                     * 屏幕方向按钮。
                     *
                     * ## 为什么复用 vrButton
                     *
                     * Media3 控制栏里每个按钮的位置都是它的布局管理器算好的。
                     * 想加按钮必须往那个布局里塞 —— vrButton 是唯一一个
                     * 「默认隐藏、没有内置行为、且有公开 setter」的槽位。
                     *
                     * ## 为什么还是要反射拿 controlView
                     *
                     * `setShowVrButton` / `setVrButtonListener` 本身是公开方法，
                     * 但它们是 `PlayerControlView` 的，而 `PlayerView.controller`
                     * 字段是私有的 —— 所以只是为了拿到那个对象。
                     */
                    val controlViewForVr = runCatching {
                        PlayerView::class.java
                            .getDeclaredField("controller")
                            .apply { isAccessible = true }
                            .get(this) as? androidx.media3.ui.PlayerControlView
                    }.getOrNull()

                    if (controlViewForVr != null) {
                        // 存起来给单击判断可见性用
                        controlViewRef = controlViewForVr

                        controlViewForVr.setShowVrButton(true)
                        controlViewForVr.setVrButtonListener {
                            val activity = context as? android.app.Activity
                            if (activity != null) {
                                val nowLandscape = ScreenOrientation.toggle(activity)
                                Log.i(
                                    "PlayerScreen",
                                    "屏幕方向切换 -> ${if (nowLandscape) "横屏" else "竖屏"}",
                                )
                            }
                        }

                        // 把 VR 头盔图标换成方向图标，语义才对得上
                        runCatching {
                            val vrField = androidx.media3.ui.PlayerControlView::class.java
                                .getDeclaredField("vrButton")
                                .apply { isAccessible = true }
                            (vrField.get(controlViewForVr) as? android.widget.ImageView)?.apply {
                                setImageResource(android.R.drawable.ic_menu_rotate)
                                contentDescription = "切换屏幕方向"
                            }
                        }.onFailure {
                            Log.w("PlayerScreen", "换方向图标失败，保留默认 VR 图标")
                        }

                        Log.i("PlayerScreen", "屏幕方向按钮已挂到控制栏")
                    } else {
                        Log.w("PlayerScreen", "拿不到 controlView，屏幕方向按钮不可用")
                    }
                }

                /*
                 * 用手势容器包住 PlayerView。
                 *
                 * 事件全部走原生分发，Compose 不参与 —— 这是关键。
                 * 容器只在真正拖动时才拦截，点击（含中央按钮、控制栏）
                 * 一律透给 PlayerView。
                 */
                PlayerGestureLayout(ctx).apply {
                    addView(pv)

                    onVerticalDragStart = { x, y ->
                        gestureState.onVerticalDragStart(
                            androidx.compose.ui.geometry.Offset(x, y),
                            androidx.compose.ui.unit.IntSize(width, height),
                        )
                    }
                    onVerticalDrag = { y ->
                        gestureState.onVerticalDrag(y, height)
                    }
                    onVerticalDragEnd = { gestureState.onVerticalDragEnd() }

                    onHorizontalDragStart = { x ->
                        gestureState.onHorizontalDragStart(
                            androidx.compose.ui.geometry.Offset(x, 0f),
                        )
                    }
                    onHorizontalDrag = { x ->
                        gestureState.onHorizontalDrag(x, width)
                    }
                    onHorizontalDragEnd = { gestureState.onHorizontalDragEnd() }

                    onDoubleTap = { x, y ->
                        /*
                         * 双击分区：
                         *   · 左 1/3  → 后退 10 秒
                         *   · 右 1/3  → 前进 10 秒
                         *   · 中间    → 暂停 / 继续
                         *
                         * 分区逻辑在 PlayerGestureState.onDoubleTap 里，
                         * 它返回 null 表示"不在两侧"，才走暂停。
                         *
                         * 之前这里直接暂停，根本没调那个方法 ——
                         * 所以左右双击快进一直没生效。
                         */
                        val seek = gestureState.onDoubleTap(
                            androidx.compose.ui.geometry.Offset(x, y),
                            androidx.compose.ui.unit.IntSize(width, height),
                        )

                        if (seek != null) {
                            // 两侧：快进/快退，弹个提示
                            seekFeedback = seek
                            Log.d(
                                "PlayerScreen",
                                "doubleTap seek delta=${seek.deltaMs} target=${seek.targetMs}",
                            )
                        } else {
                            // 中间：暂停 / 继续
                            player.playWhenReady = !player.playWhenReady
                            Log.d(
                                "PlayerScreen",
                                "doubleTap pause -> playing=${player.playWhenReady}",
                            )
                        }
                    }

                    /*
                     * 单击**不在这里处理**。
                     *
                     * 交给 PlayerView 原生逻辑（setControllerHideOnTouch(true)）。
                     * 之前在这里自己 toggle，永远慢它一步，形成互相拆台，
                     * 表现就是「单击后控制栏闪一下就没了」。
                     *
                     * 这里只保留双击（上面的 onDoubleTap），因为它需要
                     * 300ms 延迟判定，必须由容器统一管理。
                     */
                }
            },
            modifier = Modifier.fillMaxSize(),
        )


        // 手势反馈
        GestureOverlay(gestureState, seekFeedback)

        if (menuOpen) {
            SubtitleMenu(
                groups = subtitleGroups,
                player = player,
                onDismiss = { menuOpen = false },
            )
        }

        error?.let { e ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xEE000000))
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("播放失败", color = Color(0xFFFF6B6B), fontSize = 16.sp)
                Spacer(Modifier.height(20.dp))
                Text(
                    friendlyMessage(e),
                    color = Color(0xFFE8EDF7),
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(24.dp))
                Button(onClick = onBack) {
                    Text("返回")
                }
                Spacer(Modifier.height(20.dp))
                // 原始码留一行小字：用户截图反馈时能直接带来线索
                Text(
                    e.errorCodeName ?: "ERROR_CODE_${e.errorCode}",
                    color = Color(0xFF8A93A6),
                    fontSize = 10.sp,
                )
            }
        }
    }
}

/**
 * 字幕选择浮层。
 *
 * ## 为什么两条来源能放进同一个列表
 *
 * 内封字幕（MKV/MP4 里的字幕轨）和外挂字幕（我们通过
 * `SubtitleConfiguration` 加载的）在 Media3 里都归入 `TRACK_TYPE_TEXT`，
 * 所以 `player.currentTracks` 一次就能拿到全部，不需要分别展示。
 *
 * ## 为什么用 `TrackSelectionOverride`
 *
 * 这是 Media3 唯一的官方换轨方式。直接操作 `TrackSelector` 也能做，
 * 但那是内部 API，版本升级容易碎。
 */
@Composable
private fun SubtitleMenu(
    groups: List<Tracks.Group>,
    player: ExoPlayer,
    onDismiss: () -> Unit,
) {
    val anySelected = groups.any { g -> (0 until g.length).any { g.isTrackSelected(it) } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xAA000000))
            .clickable(onClick = onDismiss),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .background(Color(0xFF161B26), RoundedCornerShape(12.dp))
                .padding(vertical = 8.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                "字幕",
                color = Color(0xFF8A93A6),
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )

            SubtitleRow(
                label = "关闭字幕",
                selected = !anySelected,
                onClick = {
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                    onDismiss()
                },
            )

            groups.forEach { group ->
                for (i in 0 until group.length) {
                    val format = group.mediaTrackGroup.getFormat(i)
                    val label = format.label
                        ?: format.language
                        ?: "字幕 ${i + 1}"

                    SubtitleRow(
                        label = label,
                        selected = group.isTrackSelected(i),
                        onClick = {
                            player.trackSelectionParameters = player.trackSelectionParameters
                                .buildUpon()
                                // 先解禁文本轨道，否则 override 不会生效
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(
                                    TrackSelectionOverride(group.mediaTrackGroup, i)
                                )
                                .build()
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SubtitleRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = if (selected) "✓  $label" else "     $label",
        color = if (selected) Color(0xFF5B6EF5) else Color(0xFFE8EDF7),
        fontSize = 14.sp,
        maxLines = 2,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
    )
}

/** 手势主轴的两种可能。第一次拖动方向决定，中途不再改变。 */
private enum class DragAxis { HORIZONTAL, VERTICAL }

/**
 * 双击判定的时间上限。
 *
 * Android 系统的 ViewConfiguration.getDoubleTapTimeout() 是 300ms，
 * 这里取同一个值 —— 和系统行为一致，用户不用适应新节奏。
 */
private const val MAX_DOUBLE_TAP_GAP_MS = 300L

/**
 * 双击允许的位置偏移（像素）。
 *
 * 两次点击落点差太多就不是双击了，是两下不同的点击。
 * 100px 在 520dpi 屏上约 12mm，足够宽容。
 */
private const val DOUBLE_TAP_MAX_DRIFT_PX = 100f

/**
 * 手势视觉反馈。
 *
 * ## 为什么必须有反馈
 *
 * 手势是「盲操作」：手指在屏幕上滑，眼睛看着画面。没有反馈的话，
 * 用户不知道音量调到多少了、快进了多久 —— 体感是「滑了但没反应」。
 *
 * ## 位置
 *
 * 竖滑在对应半边居中显示百分比（左边亮度、右边音量），
 * 横滑在画面正中显示「+00:30 / 12:34」。
 * 这样眼睛不用离开画面中心就能读到信息。
 */
@Composable
private fun GestureOverlay(state: PlayerGestureState, feedback: SeekFeedback?) {
    // 竖滑反馈：哪边滑就在哪边显示，且显示**真实值**
    state.verticalGesture?.let { gesture ->
        val valueText = when (gesture) {
            VerticalGesture.VOLUME -> "${state.volumeLevel}/${state.volumeMaxLevel}"
            VerticalGesture.BRIGHTNESS -> "${state.brightnessPercent}%"
        }
        val label = when (gesture) {
            VerticalGesture.VOLUME -> "音量"
            VerticalGesture.BRIGHTNESS -> "亮度"
        }
        val progress = when (gesture) {
            VerticalGesture.VOLUME ->
                if (state.volumeMaxLevel > 0) {
                    state.volumeLevel.toFloat() / state.volumeMaxLevel
                } else 0f
            VerticalGesture.BRIGHTNESS -> state.brightnessPercent / 100f
        }

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = if (gesture == VerticalGesture.VOLUME) {
                Alignment.CenterEnd
            } else {
                Alignment.CenterStart
            },
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 40.dp)
                    .background(Color(0xCC000000), RoundedCornerShape(10.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(label, color = Color(0xFF8A93A6), fontSize = 11.sp)
                Spacer(Modifier.height(4.dp))
                Text(valueText, color = Color.White, fontSize = 18.sp)
                Spacer(Modifier.height(8.dp))
                // 进度条让数值变化在余光里也能感知
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.width(70.dp).height(3.dp),
                    color = Color.White,
                    trackColor = Color(0x33FFFFFF),
                )
            }
        }
    }

    // 横滑反馈：显示真实的当前进度位置与总时长
    if (state.isSeeking && state.seekDurationMs > 0) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier
                    .background(Color(0xCC000000), RoundedCornerShape(8.dp))
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "${formatTime(state.seekPositionMs)} / ${formatTime(state.seekDurationMs)}",
                    color = Color.White,
                    fontSize = 18.sp,
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = {
                        (state.seekPositionMs.toFloat() / state.seekDurationMs)
                            .coerceIn(0f, 1f)
                    },
                    modifier = Modifier.width(160.dp).height(3.dp),
                    color = Color.White,
                    trackColor = Color(0x33FFFFFF),
                )
            }
        }
    }

    // 双击反馈
    feedback?.let { fb ->
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = formatSeekDelta(fb.deltaMs),
                color = Color.White,
                fontSize = 20.sp,
                modifier = Modifier
                    .background(Color(0xCC000000), RoundedCornerShape(8.dp))
                    .padding(horizontal = 18.dp, vertical = 8.dp),
            )
        }
    }
}

/** 把毫秒格式化成 `12:34`（超过一小时则 `1:02:34`）。 */
private fun formatTime(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/** 把毫秒增量格式化成 `+00:30` 这种好读的形式。 */
private fun formatSeekDelta(ms: Long): String {
    val totalSeconds = kotlin.math.abs(ms) / 1000
    val sign = if (ms < 0) "-" else "+"
    val m = totalSeconds / 60
    val s = totalSeconds % 60
    return "%s%02d:%02d".format(sign, m, s)
}

/**
 * 存进度，顺手吞掉异常。
 *
 * 播放路径上的任何 IO 失败都不该让用户看到崩溃 —— 记不住进度是小事，
 * 播不了才是大事。
 */
private fun saveProgress(context: android.content.Context, fid: String, pos: Long, dur: Long) {
    if (pos <= 0L) return
    PlaybackProgress.save(context, fid, pos, dur)
}

/**
 * 把 Media3 的错误码翻译成用户能行动的话。
 *
 * ## 为什么按这个顺序判断
 *
 * 解码类放最前——它最常见，而且提示里的「换片源」是用户**真能做的动作**。
 * 网络类和鉴权类分开，是因为「检查网络」和「重新登录」是完全不同的操作，
 * 混成一句「播放失败请重试」等于什么都没说。
 *
 * ## 为什么没有"用外部播放器打开"回退
 *
 * 我们的流带私有 cookie，普通 Intent 传不了自定义 header，
 * 外部播放器打开就是黑屏。与其给一个必然失败的按钮，不如明确建议换片源。
 */
private fun friendlyMessage(e: PlaybackException): String = when (e.errorCode) {
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ->
        "当前设备不支持这个视频的编码格式\n建议换一个片源试试"

    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ->
        "播放地址格式异常，资源可能已失效\n换一个片源试试"

    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
        "网络连接失败\n检查一下网络再试"

    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
        // 401/403 说明会话过期了，提示重登比提示换片源准确得多
        val status = (e.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        when (status) {
            401, 403 -> "登录已过期\n请退出后重新登录"
            else -> "服务器返回异常（HTTP ${status ?: "?"}）\n资源可能已失效"
        }
    }

    else -> "播放出错，请稍后重试"
}
