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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
    /** 切换画质档位。由上层重新取播放地址后替换 session。 */
    onSwitchQuality: (String) -> Unit = {},
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<PlaybackException?>(null) }

    /**
     * prepare 阶段的异常。
     *
     * 和 [error] 分开是因为类型不同：那是 PlaybackException（异步回调），
     * 这是同步抛出的普通异常。但界面要一起显示 —— 对用户来说都是
     * 「播不了」，没必要区分。
     */
    var prepareError by remember { mutableStateOf<String?>(null) }

    /** 是否正在缓冲。用于在画面上显示加载指示。 */
    var isBuffering by remember { mutableStateOf(true) }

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

    /*
     * 播放页沉浸式：隐藏状态栏和导航栏。
     *
     * ## 为什么必须做
     *
     * MainActivity 里只调了 `enableEdgeToEdge()` —— 那是「绘制到系统栏
     * 下面」，系统栏**依然可见**。对视频来说这是错的：
     *   · 状态栏那条黑色横条压着画面顶部
     *   · 导航栏的小白条压着控制栏底部，正好和进度条抢位置
     *
     * 用户在播放界面看不到真正的全屏电影，观感直接掉一档。
     *
     * ## 用 BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
     *
     * 不能一劳永逸地锁死 —— 那样用户想拉通知栏、想切个歌都做不到，
     * 只能退出去。这个模式允许从边缘滑动临时唤出，几秒后自动隐藏，
     * 是所有视频 App 的通行做法。
     *
     * ## 为什么在 onDispose 恢复
     *
     * 沉浸式是窗口级状态，不属于某个 Composable。退出播放页不恢复，
     * 网盘列表页也会没有状态栏 —— 时间、电量、信号全看不见，
     * 用户会以为系统出问题了。
     */
    DisposableEffect(Unit) {
        val activity = context as? android.app.Activity
        val window = activity?.window

        if (window != null) {
            val controller = androidx.core.view.WindowCompat
                .getInsetsController(window, window.decorView)

            val prevAppearance = window.decorView.systemUiVisibility
            val prevBehavior = window.insetsController?.systemBarsBehavior

            controller.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat
                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())

            onDispose {
                controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                // 还原：别的页面还要用状态栏
                @Suppress("DEPRECATION")
                run {
                    window.decorView.systemUiVisibility = prevAppearance
                }
                if (prevBehavior != null) {
                    window.insetsController?.systemBarsBehavior = prevBehavior
                }
            }
        } else {
            onDispose { }
        }
    }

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
        /*
         * 播放器调优。
         *
         * ## 为什么不能纯默认
         *
         * `ExoPlayer.Builder(context).build()` 的默认 LoadControl 是
         * 「省内存优先」的保守配置，面向本地文件和短视频：
         *   minBufferMs = 50s, maxBufferMs = 50s
         *   bufferForPlaybackMs = 2500ms（起播前要缓冲 2.5 秒）
         *   bufferForPlaybackAfterRebufferMs = 5000ms（卡顿后等 5 秒）
         *
         * 我们播的是网盘上的高码率原文件（实测 2728kbps，3GB 单文件），
         * 默认值导致两个体验问题：
         *   ① 起播慢 —— 要等 2.5 秒的数据
         *   ② 轻微网络波动就卡 —— 恢复阈值 5 秒太高，用户感知为「卡住」
         *
         * ## 调优思路
         *
         * 起播阈值调低（更快出画面），缓冲上限调高（多预读抗抖动），
         * 恢复阈值调低（卡一下马上续上）。用时长而非字节约束，
         * 避免高码率视频把内存撑爆 —— 见 prioritizeTimeOverSize。
         */
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                30_000,   // 最小缓冲 30 秒（低于此值开始加载）
                120_000,  // 最大缓冲 120 秒（够抗一次网络抖动）
                1_500,    // 起播只需 1.5 秒数据（默认 2500 太保守）
                2_000,    // 卡顿后缓冲 2 秒即恢复（默认 5000 感知明显）
            )
            /*
             * 按时长而非字节判断缓冲是否够。
             *
             * 高码率视频（4K 可能 20Mbps+）按字节算 120 秒会要几百 MB，
             * 直接 OOM。按时长算，内存由 maxBufferMs 和实际码率共同决定，
             * 播放器内部还有字节上限兜底。
             */
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            /*
             * 解码器回退：某个硬解不支持时自动换下一个，而不是直接失败。
             *
             * 原文件可能是各种编码（H.264/H.265/AV1/Dolby Vision），
             * 设备支持度参差不齐。开启回退能少一批「播不了」。
             */
            .setRenderersFactory(
                androidx.media3.exoplayer.DefaultRenderersFactory(context)
                    .setEnableDecoderFallback(true)
            )
            .build()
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

    LaunchedEffect(session) {
        error = null
        prepareError = null

        /*
         * 加载这部片上次调过的字幕延迟。
         *
         * 必须在建媒体源之前 —— 解析器读的是 SubtitleDelay.delayMs，
         * 晚一步就会用旧值解析第一批字幕。
         */
        SubtitleDelay.load(context, session.fid)

        val headers = mapOf(
            "cookie" to session.cookie,
            /*
             * UA 由会话决定，不写死。
             *
             * 原文件（PDS 直链）必须用客户端 UA —— 和取下载地址时
             * 保持一致，否则可能被 CDN 判成异常客户端。
             * 转码流用普通浏览器 UA 即可。
             */
            "user-agent" to session.userAgent,
            "referer" to "https://pan.quark.cn/",
            "origin" to "https://pan.quark.cn",
        )

        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            /*
             * 超时要「短连接、长读取」。
             *
             * connectTimeout 15s：连不上就该赶紧失败重试，不要傻等 30 秒。
             * 用户的感知是「点了没反应」，而 30 秒足够让他以为卡死了。
             *
             * readTimeout 30s：这个不是整个下载的时限，而是**两次数据
             * 到达之间的最大间隔**。CDN 中段回源时（实测冷缓存 0.4MB/s）
             * 会出现几秒的停顿，30s 留足了余量；设太小会在慢节点上
             * 频繁误判失败。
             */
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            /*
             * 允许 gzip —— 虽然视频本身不压缩，但错误响应和
             * 部分元数据会被压缩，省一点是一点。
             */
            .setUserAgent(session.userAgent)

        /*
         * 原文件走并行拉流，转码流走单连接。
         *
         * ## 为什么只对原文件并行
         *
         * 夸克按**连接**限速，所以并行对 PDS 直链有效（实测 1 连接
         * 1.56 MB/s → 4 连接 3.66 MB/s）。
         *
         * 但 HLS 转码流是**分片**的：每个 .ts 是小文件，ExoPlayer 会
         * 自己并发请求多个分片，再叠加一层并行没有收益，反而
         * 因为每个分片再切成 16 块而浪费建连。
         *
         * 转码流本身码率只有 1Mbps，单连接绰绰有余。
         */
        val upstreamFactory: androidx.media3.datasource.DataSource.Factory =
            if (session.isOriginal && session.totalBytes > 0L) {
                ParallelDataSource.Factory(dataSourceFactory, session.totalBytes)
            } else {
                dataSourceFactory
            }

        /*
         * 套一层缓存：命中本地就直接读，未命中才走 upstream 并写盘。
         *
         * ## 为什么缓存放在并行层外面
         *
         * 数据流是 缓存 → 并行 → 网络。看过的片段完全不走网络，
         * 所以并行层在缓存命中时根本没被调用 —— 这是对的，
         * 本地读不需要 16 路连接。
         *
         * ## 什么情况下不缓存
         *
         * 文件比缓存上限还大时不缓存。否则 Media3 的 LRU 淘汰器
         * （整段淘汰）会陷入「写入→超限→删掉→再写」的恶性循环：
         * 一边播一边无效读写，耗电伤闪存，命中率还是 0。
         *
         * 见 PlayCache.shouldCache 的注释。
         *
         * ## FLAG_IGNORE_CACHE_ON_ERROR
         *
         * 缓存文件损坏时不要让播放失败 —— 忽略缓存直接回源。
         * 磁盘写满、缓存被系统清了一半，都会让 CacheDataSource
         * 在打开缓存时抛错；这个标志让它降级成普通网络播放。
         */
        val cacheable = PlayCache.shouldCache(context, session.totalBytes)
        if (!cacheable && session.totalBytes > 0L) {
            Log.i(
                "PlayerScreen",
                "文件 ${session.totalBytes / 1024 / 1024 / 1024}GB 超过缓存预算，本次不缓存",
            )
        }

        val effectiveFactory: androidx.media3.datasource.DataSource.Factory =
            if (cacheable) {
                androidx.media3.datasource.cache.CacheDataSource.Factory()
                    .setCache(PlayCache.get(context))
                    .setUpstreamDataSourceFactory(upstreamFactory)
                    .setFlags(
                        androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR
                    )
            } else {
                upstreamFactory
            }

        /*
         * 用 DefaultMediaSourceFactory 而不是 Hls/Progressive 各自的 Factory。
         *
         * 唯一原因：只有它能挂上 `setSubtitleParserFactory` ——
         * 字幕延迟微调必须从解析层切入（见 SubtitleDelay 的注释）。
         *
         * 代价是它要自己判断容器类型，所以 buildMediaItem() 里
         * 显式设了 mimeType。
         */
        /*
         * 建媒体源。
         *
         * ## 分两条路
         *
         * **有外挂字幕** → 自建 ProgressiveMediaSource，把字幕注入视频流。
         *   官方机制（SubtitleConfiguration）会让每条字幕成为独立
         *   MediaPeriod，与视频一起进 MergingMediaSource，而
         *   MergingMediaPeriod.selectTracks 要求所有 period 返回相同的
         *   启用位置 —— 视频 0、字幕 1，必然抛
         *   `IllegalStateException: Children enabled at different positions.`
         *   详见 MergingSubtitleExtractorsFactory 的注释。
         *
         * **无字幕** → 走 DefaultMediaSourceFactory，让它按 mimeType
         *   选 HLS 或 Progressive（转码流是 m3u8，原文件是 mp4/mkv）。
         *
         * ## 为什么字幕也要用 DefaultExtractorsFactory 的候选
         *
         * 视频容器有 MP4 / MKV / TS 等好几种，sniff 才知道是哪个。
         * `DefaultExtractorsFactory.createExtractors()` 返回候选数组，
         * 播放器会逐个 sniff 直到命中。我们把它交给代理 extractor，
         * 由代理先 sniff 再委托（见 ProxyExtractor）。
         */
        val mediaSource = if (session.subtitles.isNotEmpty() && !session.isHls) {
            buildSubtitleMergedSource(context, session, effectiveFactory)
        } else {
            androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                effectiveFactory,
                androidx.media3.extractor.DefaultExtractorsFactory(),
            )
                .setSubtitleParserFactory(DelayedSubtitleParserFactory())
                .createMediaSource(buildMediaItem(session))
        }

        Log.i(
            "PlayerScreen",
            "mediaSource 建成 url=${session.mediaUrl.take(60)} " +
                "isHls=${session.isHls} isOriginal=${session.isOriginal} " +
                "字幕数=${session.subtitles.size} " +
                "totalBytes=${session.totalBytes}",
        )

        try {
            player.setMediaSource(mediaSource)
            Log.i("PlayerScreen", "setMediaSource 成功，开始 prepare")
            player.prepare()
            Log.i("PlayerScreen", "prepare 调用完成")
        } catch (e: Exception) {
            /*
             * prepare 抛异常不能静默 —— 否则界面就是一个黑屏，
             * 用户完全不知道发生了什么。
             */
            Log.e("PlayerScreen", "prepare 抛异常", e)
            prepareError = "准备播放失败：${e.message}"
            return@LaunchedEffect
        }

        player.playWhenReady = true
        Log.i("PlayerScreen", "playWhenReady 已设为 true")

        player.addListener(object : Player.Listener {
            /**
             * 首帧准备好后跳到上次的位置。
             *
             * 放在 `onPlaybackStateChanged(READY)` 而不是 prepare 之后立即 seek：
             * 此时 duration 才可信，seek 不会被后续的 prepare 覆盖掉。
             */
            override fun onPlaybackStateChanged(state: Int) {
                /*
                 * 缓冲状态要反映到 UI。
                 *
                 * 网盘原文件起播和拖动都需要缓冲，期间画面是黑的。
                 * 不给提示的话用户分不清「在加载」和「卡死了」——
                 * 尤其大文件冷缓存时中段读取实测只有 0.4MB/s，
                 * 那几秒没有反馈会让人以为崩了。
                 */
                isBuffering = state == Player.STATE_BUFFERING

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

                /*
                 * 把 Media3 认到的轨道全打出来。
                 *
                 * 外挂字幕注入视频流之后，这条日志是唯一能确认
                 * 「字幕轨到底有没有被注册进去」的手段 ——
                 * UI 上看不到不等于没注册（可能只是没选中）。
                 */
                Log.i(
                    "PlayerScreen",
                    "轨道清单：共 ${tracks.groups.size} 组，文本轨 ${subtitleGroups.size} 组",
                )
                tracks.groups.forEachIndexed { gi, g ->
                    val types = when (g.type) {
                        C.TRACK_TYPE_VIDEO -> "视频"
                        C.TRACK_TYPE_AUDIO -> "音频"
                        C.TRACK_TYPE_TEXT -> "文本"
                        else -> "其他(${g.type})"
                    }
                    val labels = (0 until g.length).joinToString(",") { i ->
                        val f = g.mediaTrackGroup.getFormat(i)
                        "${f.label ?: f.sampleMimeType ?: "?"}${if (g.isTrackSelected(i)) "*" else ""}"
                    }
                    Log.i("PlayerScreen", "  组$gi $types [${g.length}] $labels")
                }
            }

            /**
             * 记录实际播出的视频尺寸与解码器。
             *
             * 用户反馈「不如别的播放器清晰」，需要区分三种可能：
             *   ① 服务端给的是低码率转码流（已排除：实测平均 3119kbps，
             *      与文件大小吻合）
             *   ② 解码器没走硬件，或走了软解（会明显糊）
             *   ③ 渲染尺寸被压缩（surface 比视频小很多）
             *
             * 这个回调能同时给出答案的一半：实际 VideoSize 和是否硬解。
             */
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                Log.i(
                    "PlayerScreen",
                    "videoSize=${videoSize.width}x${videoSize.height} " +
                        "par=${videoSize.pixelWidthHeightRatio} " +
                        "unappliedRotation=${videoSize.unappliedRotationDegrees}",
                )

                // 解码器信息：硬解还是软解，直接决定画质上限
                runCatching {
                    val tracks = player.currentTracks
                    for (group in tracks.groups) {
                        if (group.type != C.TRACK_TYPE_VIDEO) continue
                        for (i in 0 until group.length) {
                            val f = group.mediaTrackGroup.getFormat(i)
                            Log.i(
                                "PlayerScreen",
                                "videoFormat codec=${f.codecs} ${f.width}x${f.height} " +
                                    "bitrate=${f.bitrate} frameRate=${f.frameRate} " +
                                    "colorInfo=${f.colorInfo}",
                            )
                        }
                    }
                }
            }

            /**
             * 渲染相关：解码器名称。
             *
             * 这条在 AnalyticsListener 上，不在 Player.Listener 上 ——
             * 播放器把它归为「分析数据」而不是「状态变化」。
             */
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

    /**
     * 解码器诊断。
     *
     * ## 为什么单独挂一个 AnalyticsListener
     *
     * `onVideoDecoderInitialized` 只存在于 AnalyticsListener，
     * Player.Listener 上没有。而它给出的**解码器名**是判断
     * 硬解/软解的唯一可靠依据：
     *   `c2.qti.avc.decoder`     → 高通硬解 ✅
     *   `c2.android.avc.decoder` → AOSP 软解 ❌（会明显糊且耗电）
     *
     * 用户反馈「不如别的播放器清晰」，这条日志能直接定性。
     */
    DisposableEffect(player) {
        val listener = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onVideoInputFormatChanged(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                Log.i(
                    "PlayerScreen",
                    "videoInput codec=${format.codecs} ${format.width}x${format.height} " +
                        "bitrate=${format.bitrate}",
                )
            }

            override fun onVideoDecoderInitialized(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                val isHardware = HARDWARE_DECODER_PREFIXES.any {
                    decoderName.contains(it, ignoreCase = true)
                }
                Log.i(
                    "PlayerScreen",
                    "videoDecoder=$decoderName hardware=$isHardware",
                )
            }
        }

        player.addAnalyticsListener(listener)
        onDispose { player.removeAnalyticsListener(listener) }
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

        /*
         * 缓冲指示。
         *
         * 网盘原文件在起播和 seek 后都要等数据，期间画面全黑。
         * 放一个转圈，用户就知道「在加载」而不是「卡死了」。
         *
         * 只在缓冲且没有错误时显示 —— 出错时下面是错误页，
         * 两个一起出现会让人不知道该看哪个。
         */
        if (isBuffering && error == null && prepareError == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.material3.CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(40.dp),
                )
            }
        }

        if (menuOpen) {
            SubtitleMenu(
                groups = subtitleGroups,
                player = player,
                mediaFid = session.fid,
                session = session,
                onSwitchQuality = onSwitchQuality,
                onDismiss = { menuOpen = false },
            )
        }

        /*
         * prepare 阶段的异常。
         *
         * 单独一段，因为类型不同（String 而非 PlaybackException）。
         * 没有这个，prepare 失败就是一个纯黑屏 —— 用户不知道发生了什么，
         * 我们排查也只能靠 logcat。
         */
        prepareError?.let { msg ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xEE000000))
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("无法开始播放", color = Color(0xFFFF6B6B), fontSize = 16.sp)
                Spacer(Modifier.height(20.dp))
                Text(
                    msg,
                    color = Color(0xFFE8EDF7),
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(24.dp))
                Button(onClick = onBack) { Text("返回") }
            }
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
    /** 当前播放的文件 fid —— 字幕延迟按片记忆，要拿它当 key。 */
    mediaFid: String,
    /** 当前播放会话，用于显示画质信息。 */
    session: PlaySession,
    /** 切换画质档位（raw / low）。 */
    onSwitchQuality: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val anySelected = groups.any { g -> (0 until g.length).any { g.isTrackSelected(it) } }

    /** 延迟值需要可观察，改完立刻刷新界面显示。 */
    var delayMs by remember { mutableStateOf(SubtitleDelay.delayMs) }

    /**
     * 应用延迟。
     *
     * ## 为什么要 seek 回当前位置
     *
     * Media3 是**按需流式解析**字幕的：播到哪解析到哪。
     * 改 `SubtitleDelay.delayMs` 只影响**之后**才解析的字幕，
     * 当前已经解析并缓存在内存里的那批 cue 还是旧时间。
     *
     * 表现就是：用户在菜单里调了延迟，但画面上的字幕不动，
     * 要等下一句才生效 —— 体验很差，用户会以为没调对。
     *
     * seek 到当前位置会让 Media3 丢弃当前时间窗的缓存、重新解析，
     * 于是新延迟立刻生效。代价是一次极短的重新加载（本地文件，无网络）。
     *
     * 加 1ms 偏移是必要的：seek 到完全相同的位置，
     * Media3 可能判定为"已经在那了"而跳过重新加载。
     */
    fun applyDelay(newValue: Long) {
        SubtitleDelay.delayMs = newValue
        delayMs = newValue
        SubtitleDelay.save(context, mediaFid, newValue)

        val position = player.currentPosition
        player.seekTo((position + 1).coerceAtMost(player.duration.coerceAtLeast(0L)))
        player.seekTo(position)
    }

    /*
     * 遮罩：点任意空白处关闭。
     *
     * 透明度 0x55 而不是 0xAA —— 用户调延迟时**必须能看见字幕**，
     * 遮太黑等于把参考物也盖掉了。
     */
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x55000000))
            .clickable(onClick = onDismiss),
    ) {
        Column(
            /*
             * ## 为什么面板放顶部、限宽限高
             *
             * 字幕显示在画面下方（Media3 的 bottomPaddingFraction 是 0.08），
             * 控制栏也在底部。面板如果居中或占满，正好把字幕和进度条
             * 一起遮住 —— 用户就没法边看字幕边微调了。
             *
             * 放顶部 + 半透明面板背景，字幕始终可见。
             *
             * 限宽 460dp、限高 380dp：横屏时屏幕很扁，不限高会撑满
             * 整个高度；限宽让面板不至于横向拉得太开。
             */
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 48.dp, start = 16.dp, end = 16.dp)
                .widthIn(max = 460.dp)
                .heightIn(max = 380.dp)
                .background(Color(0xEE161B26), RoundedCornerShape(12.dp))
                .verticalScroll(rememberScrollState())
                .padding(vertical = 8.dp),
        ) {
            /*
             * 明确的关闭入口。
             *
             * 只有"点外部关闭"不够 —— 面板在顶部时，用户的手习惯性
             * 往画面中间点，而那里现在是面板外的遮罩，能关；
             * 但用户未必知道这个规则。给个看得见的关闭按钮最稳。
             */
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "字幕",
                    color = Color(0xFF8A93A6),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(start = 24.dp, top = 4.dp),
                )
                Text(
                    "完成",
                    color = Color(0xFF5B6EF5),
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }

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

            /*
             * 字幕分两组：外挂 / 内嵌。
             *
             * ## 怎么区分
             *
             * 外挂字幕是我们自己塞进视频流的（见
             * SubtitleMergingProgressiveExtractor），label 就是字幕文件名，
             * 名字和 session.subtitles 里的对得上。
             *
             * 内嵌字幕是容器自带的，label 通常是语言名（"中文"/"English"）
             * 或干脆没有，绝不会等于我们那些文件名。
             *
             * ## 为什么要分
             *
             * 同一部片可能既有内嵌字幕又有外挂字幕（尤其压制组会把
             * 内嵌的删掉重挂）。用户需要知道自己在选哪一种 ——
             * 混在一个列表里根本分不清哪个是文件带的、哪个是下载的。
             */
            val externalNames = session.subtitles.map { it.name }.toSet()

            fun isExternal(group: Tracks.Group, index: Int): Boolean {
                val label = group.mediaTrackGroup.getFormat(index).label ?: return false
                return label in externalNames
            }

            // 轨道 id → (group, index)，供下面两组列表复用
            val external = mutableListOf<Pair<Tracks.Group, Int>>()
            val embedded = mutableListOf<Pair<Tracks.Group, Int>>()

            groups.forEach { group ->
                for (i in 0 until group.length) {
                    if (isExternal(group, i)) {
                        external += group to i
                    } else {
                        embedded += group to i
                    }
                }
            }

            if (external.isNotEmpty()) {
                SubtitleGroupHeader("外挂字幕")
                external.forEach { (group, i) -> SubtitleOption(group, i, player, onDismiss) }
            }

            if (embedded.isNotEmpty()) {
                SubtitleGroupHeader("内嵌字幕")
                embedded.forEach { (group, i) -> SubtitleOption(group, i, player, onDismiss) }
            }

            /*
             * 画质信息与档位。
             *
             * ## 为什么必须显示「转码」这个事实
             *
             * 用户会直觉认为画质不好是播放器的问题。实际上夸克对某些
             * 片子（有预生成转码任务的）下发的是 1440x810 转码流，
             * 而不是原文件 1920x1080。
             *
             * 这不是我们能控制的 —— 但必须如实告知。否则用户会一直
             * 怀疑是我们的播放器不行，而真正的原因在服务端。
             */
            QualityRow(
                session = session,
                onSwitchQuality = onSwitchQuality,
            )

            /*
             * 延迟微调。
             *
             * 放在轨道列表下面，因为它是"选完哪条字幕之后"才调的。
             * 只在真的有字幕轨时显示 —— 没字幕时调延迟毫无意义。
             */
            if (groups.isNotEmpty()) {
                SubtitleDelayRow(
                    delayMs = delayMs,
                    onMinus = { applyDelay(SubtitleDelay.adjust(-SubtitleDelay.STEP_MS)) },
                    onPlus = { applyDelay(SubtitleDelay.adjust(SubtitleDelay.STEP_MS)) },
                    onReset = { applyDelay(0L) },
                )
            }
        }
    }
}

/**
 * 画质行：显示实际拿到的规格，并给出档位切换。
 *
 * ## 为什么要显示「转码」而不是只显示分辨率
 *
 * 用户对「1440×810」这个数字没有概念，但对「转码」有直觉 ——
 * 那是被服务端压过的意思。写明这一点，用户就不会再怀疑播放器。
 *
 * ## 为什么只有两档
 *
 * 夸克 `/file/play` 的 `resolution_list` 实测只有 `["raw","low"]`，
 * 传其它任何值（origin/uhd/4k/RAW…）都会回落成 `low` 的 480x270。
 * 所以 UI 只能给两档，不能凭空画一个「原画」按钮骗用户。
 *
 * 若将来夸克开放更多档位，这里按 resolution_list 动态生成即可。
 */
@Composable
private fun QualityRow(
    session: PlaySession,
    onSwitchQuality: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("画质", color = Color(0xFF8A93A6), fontSize = 11.sp)

            /*
             * 转码标记。
             *
             * 只在真的被降质时显示，原画时不打扰用户。
             */
            if (!session.isOriginal) {
                Text(
                    "服务端转码",
                    color = Color(0xFFFFB454),
                    fontSize = 11.sp,
                    modifier = Modifier
                        .background(Color(0x33FFB454), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }

        Spacer(Modifier.height(6.dp))

        Text(
            session.qualityLabel,
            color = Color(0xFFE8EDF7),
            fontSize = 13.sp,
        )

        /*
         * 降质的真实原因。
         *
         * 用户看到 1440x810 会以为是播放器的问题，这里直接说明
         * 原文件是多少、为什么拿不到 —— 把责任归位。
         */
        if (!session.isOriginal && session.originalWidth > 0) {
            Spacer(Modifier.height(4.dp))
            Text(
                "原文件 ${session.originalWidth}×${session.originalHeight} " +
                    "${session.originalBitrate}kbps，夸克只提供转码流",
                color = Color(0xFF8A93A6),
                fontSize = 11.sp,
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QualityChip(
                label = "高清",
                active = session.resolution == "raw",
                onClick = { if (session.resolution != "raw") onSwitchQuality("raw") },
            )
            QualityChip(
                label = "省流",
                active = session.resolution == "low",
                onClick = { if (session.resolution != "low") onSwitchQuality("low") },
            )
        }
    }
}

@Composable
private fun QualityChip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (active) Color.White else Color(0xFF8A93A6),
        fontSize = 13.sp,
        modifier = Modifier
            .background(
                if (active) Color(0xFF5B6EF5) else Color(0xFF232A38),
                RoundedCornerShape(6.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}

/**
 * 字幕延迟调节行。
 *
 * ## 为什么用三个按钮而不是滑动条
 *
 * 延迟调节是"微调"：用户看字幕早了/晚了，点几下就够。
 * 滑动条在播放器浮层里精度太差（手指挡住看不到值），
 * 而且容易误触到 0 以外的值。
 *
 * 0.5 秒一档，±60 秒封顶 —— 覆盖绝大多数片源差异。
 */
@Composable
private fun SubtitleDelayRow(
    delayMs: Long,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    onReset: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 10.dp),
    ) {
        Text(
            "字幕延迟",
            color = Color(0xFF8A93A6),
            fontSize = 11.sp,
        )

        Spacer(Modifier.height(8.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DelayButton("−0.5s", onMinus)

            /*
             * 当前值。点它可以归零 —— 比单独放一个"重置"按钮省空间，
             * 而且用户下意识会点那个数字想"恢复正常"。
             */
            Text(
                text = SubtitleDelay.formatDelay(delayMs),
                color = if (delayMs == 0L) Color(0xFF8A93A6) else Color(0xFF5B6EF5),
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onReset)
                    .padding(vertical = 8.dp),
            )

            DelayButton("+0.5s", onPlus)
        }
    }
}

@Composable
private fun DelayButton(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        color = Color(0xFFE8EDF7),
        fontSize = 13.sp,
        modifier = Modifier
            .background(Color(0xFF232A38), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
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
            // 面板限高后要省空间：垂直 14dp 收到 11dp
            .padding(horizontal = 24.dp, vertical = 11.dp),
    )
}

/**
 * 字幕分组标题（外挂 / 内嵌）。
 *
 * 比轨道行矮一点、颜色暗一点 —— 它是分隔符，不是可点的选项。
 */
@Composable
private fun SubtitleGroupHeader(text: String) {
    Text(
        text = text,
        color = Color(0xFF8A94A6),
        fontSize = 12.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = 2.dp),
    )
}

/**
 * 一条可选的字幕轨道。
 *
 * 抽出来是因为外挂和内嵌两组都要用 —— 早先这段逻辑内联在
 * 循环里，分成两组后会出现两份一模一样的代码。
 */
@Composable
private fun SubtitleOption(
    group: Tracks.Group,
    index: Int,
    player: ExoPlayer,
    onDismiss: () -> Unit,
) {
    val format = group.mediaTrackGroup.getFormat(index)
    val label = format.label
        ?: format.language
        ?: "字幕 ${index + 1}"

    SubtitleRow(
        label = label,
        selected = group.isTrackSelected(index),
        onClick = {
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                // 先解禁文本轨道，否则 override 不会生效
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(
                    TrackSelectionOverride(group.mediaTrackGroup, index)
                )
                .build()
            onDismiss()
        },
    )
}

/** 手势主轴的两种可能。第一次拖动方向决定，中途不再改变。 */
private enum class DragAxis { HORIZONTAL, VERTICAL }

/**
 * 硬解解码器的名字特征。
 *
 * MediaCodec 的命名规范是 `c2.<厂商>.<编码>.decoder`：
 *   `c2.qti.avc.decoder`     高通
 *   `c2.exynos.avc.decoder`  三星
 *   `c2.mtk.avc.decoder`     联发科
 *   `c2.android.avc.decoder` AOSP 软解（这个就是要警惕的）
 *
 * 没有权威 API 能查「这个解码器是不是硬件加速」，只能靠名字判断。
 * 判断错也不影响功能，只影响诊断日志的可读性。
 */
private val HARDWARE_DECODER_PREFIXES = listOf(
    "qti", "exynos", "mtk", "hisi", "kirin", "samsung", "amlogic", "rockchip",
)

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

/* ============================================================ 顶层工具 */
/**
 * 构造带外挂字幕的媒体源：字幕注入视频流。
 *
 * ## 为什么不用官方的 SubtitleConfiguration
 *
 * 官方机制让每条字幕成为独立 MediaPeriod，与视频一起进
 * `MergingMediaSource`；而 `MergingMediaPeriod.selectTracks` 要求
 * 所有 period 返回相同的启用位置 —— 视频 0、字幕 1，必然抛
 * `IllegalStateException: Children enabled at different positions.`
 *
 * 详见 [MergingSubtitleExtractorsFactory] 的完整说明。
 *
 * @param dataSourceFactory 数据源工厂（已含并行/缓存包装）
 */
private fun buildSubtitleMergedSource(
    context: android.content.Context,
    session: PlaySession,
    dataSourceFactory: androidx.media3.datasource.DataSource.Factory,
): androidx.media3.exoplayer.source.MediaSource {
    val parserFactory = DelayedSubtitleParserFactory()

    /*
     * 每条字幕一个 extractor。
     *
     * 数据源用**普通**工厂（不带并行/缓存）：
     * 字幕是本地文件（file://），走网络那套只会多绕一圈。
     */
    val plainFactory = androidx.media3.datasource.DefaultDataSource.Factory(context)

    val subtitleExtractors = session.subtitles.mapIndexed { index, sub ->
        SubtitleCuesExtractor(
            dataSourceFactory = plainFactory,
            subtitleUri = sub.url,
            label = sub.name,
            language = sub.language,
            // 解析用原始字幕格式（text/x-ssa 等），不是 cues 格式
            sourceMimeType = sub.mimeType,
            parserFactory = parserFactory,
            /*
             * 只有第一条默认选中。
             *
             * 文本渲染器一次只渲染一条，全选没有意义；
             * 而且顺序由 findSubtitlesFor 保证（ASS 优先）。
             */
            isDefault = index == 0,
        )
    }

    /*
     * 自己实现 ProgressiveMediaExtractor。
     *
     * 不能用 ExtractorsFactory：Media3 内部的 BundledExtractorsAdapter
     * 只支持一个 extractor，而且候选数组长度为 1 时会**跳过 sniff** ——
     * 我们需要在嗅探之后再挂字幕轨道，只能自己接管 init。
     *
     * 容器解析器按**文件扩展名**选，不做 sniff ——
     * sniff 要连续字节，会逼并行拉流退回单连接，砍掉一半速度。
     * 详见 SubtitleMergingProgressiveExtractor 的注释。
     */
    val progressiveExtractorFactory = androidx.media3.exoplayer.source.ProgressiveMediaExtractor.Factory {
        SubtitleMergingProgressiveExtractor(
            fileName = session.fileName,
            // DefaultExtractorInput 的长度参数要字节数，不是时长
            totalBytes = session.totalBytes,
            subtitleExtractors = subtitleExtractors,
        )
    }

    return androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(
        dataSourceFactory,
        progressiveExtractorFactory,
    ).createMediaSource(buildMediaItem(session))
}

/**
 * 构造 MediaItem。
 *
 * ## 字幕不在这里挂
 *
 * 早期版本用 `setSubtitleConfigurations`，那是官方机制，
 * 但会让字幕成为独立 MediaPeriod → 与视频位置冲突 → 崩溃。
 * 现在字幕由 [buildSubtitleMergedSource] 注入视频流。
 *
 * ## 编码坑
 *
 * 中文 SRT 大量是 GBK 编码，Media3 默认按 UTF-8 解会把中文变乱码。
 * 字幕在下载后已经转成 UTF-8（见 SubtitleTranscoder）。
 */
private fun buildMediaItem(session: PlaySession): MediaItem {
    val builder = MediaItem.Builder().setUri(session.mediaUrl)

    /*
     * 显式指定容器类型。
     *
     * 夸克的 video-play 地址没有扩展名，`DefaultMediaSourceFactory`
     * 光看 URL 无法判断是 HLS 还是 MP4，会一律当渐进式处理 ——
     * 那样 HLS 清单会解析失败。
     *
     * `session.isHls` 是取地址时按内容探测出来的（看开头是不是
     * #EXTM3U），比 URL 后缀可靠。
     */
    builder.setMimeType(
        if (session.isHls) {
            androidx.media3.common.MimeTypes.APPLICATION_M3U8
        } else {
            androidx.media3.common.MimeTypes.VIDEO_MP4
        }
    )

    /*
     * 字幕**不再**用 MediaItem.setSubtitleConfigurations。
     *
     * ## 为什么
     *
     * 官方机制会把每条字幕变成**独立 MediaPeriod**，与视频一起进
     * `MergingMediaSource`。而 `MergingMediaPeriod.selectTracks` 有
     * 硬校验（反编译自 Media3 1.5.1）：
     *
     *   long selectedPosition = periods[0].selectTracks(...);
     *   for (int i = 1; i < periods.length; i++) {
     *     if (periods[i].selectTracks(...) != selectedPosition) {
     *       throw new IllegalStateException(
     *           "Children enabled at different positions.");
     *     }
     *   }
     *
     * 视频 period 返回 0、字幕 period 返回 1 —— 必然抛异常。
     * 实测：选字幕瞬间整个播放失败
     *   ERROR_CODE_FAILED_RUNTIME_CHECK
     *   cause=IllegalStateException: Children enabled at different positions.
     *
     * 字幕改为**注入视频流**（见 MergingSubtitleExtractorsFactory）：
     * 走同一个 ExtractorOutput、同一个 group，只是不同的 track 索引。
     */
    return builder.build()

}





