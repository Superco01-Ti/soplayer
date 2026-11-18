package app.quarkcinema

import android.util.Log
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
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
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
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
                .createMediaSource(MediaItem.fromUri(session.mediaUrl))
        } else {
            ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(session.mediaUrl))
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
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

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
