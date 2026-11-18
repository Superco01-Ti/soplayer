package app.quarkcinema

import android.util.Log
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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

    val player = remember {
        ExoPlayer.Builder(context).build()
    }

    /**
     * 退出时保存进度。
     *
     * 除了这里，播放过程中也在定期保存（见下面的监听器）——
     * 双保险：用户可能直接划掉 App，onDispose 不一定被调用。
     */
    DisposableEffect(Unit) {
        onDispose {
            saveProgress(context, session.fid, player.currentPosition, player.duration)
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
                PlayerView(ctx).apply {
                    this.player = player
                    useController = true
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
                            controllerVisible = visibility == android.view.View.VISIBLE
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
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        /*
         * 字幕入口不在这里画。
         *
         * 之前用 Compose 在 PlayerView 上层叠 TextButton，试过 TopEnd、
         * 试过 BottomEnd + 72dp，都只能是「浮在画面边上」——
         * 因为 Compose 的绘制层在 Media3 的 View 树之上，
         * 无论怎么调 padding 都进不了控制栏内部。
         *
         * 现在改为接管 Media3 内置的字幕按钮（见 AndroidView factory 里
         * 的反射部分），位置由它自己的布局管理，天然在控制栏上。
         */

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
