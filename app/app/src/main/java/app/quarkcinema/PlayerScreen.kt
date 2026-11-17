package app.quarkcinema

import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView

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
 */
@Composable
fun PlayerScreen(
    session: PlaySession,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }

    val player = remember {
        ExoPlayer.Builder(context).build()
    }

    DisposableEffect(Unit) {
        onDispose {
            player.release()
        }
    }

    LaunchedEffect(session) {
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
         * 会直接抛 `ERROR_CODE_PARSING_MANIFEST_MALFORMED`，
         * 就是用户看到的那条报错。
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
            override fun onPlayerError(e: PlaybackException) {
                error = "${e.errorCodeName}: ${e.message ?: "未知错误"}"
            }
        })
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

        error?.let { message ->
            Text(
                text = "播放失败\n\n$message\n\n点左上角返回",
                color = Color(0xFFFF6B6B),
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp),
            )
        }
    }
}
