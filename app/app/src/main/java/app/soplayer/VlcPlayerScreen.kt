package app.soplayer

import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.viewinterop.AndroidView
import org.videolan.libvlc.MediaPlayer

/**
 * 基于 LibVLC 的播放页。
 *
 * ## 这个文件为什么只接一半 `LocalAppColors`
 *
 * 全站其余页面都用主题色（见 `Theme.kt`），这里**只接强调色**：
 *
 * 理由：本文件的 UI 全部是**浮在视频画面上**的浮层 —— 控制栏、
 * 画质面板、字幕面板、播放列表、锁定按钮。它们的「背景」是
 * 视频内容本身，而视频内容不可预测：可能纯白雪景、可能纯黑夜景。
 *
 * 半透明黑底 + 浅色字是唯一在任意画面内容上都可读的组合，
 * 也是播放器的行业惯例（YouTube / B站 / Netflix 都如此）。
 * 若浅色主题下改成白底深字，遇到白画面就彻底看不见了。
 *
 * 所以底与字（半透明黑 + 浅色/灰字）仍然写死，**不要来「统一」它们**。
 *
 * ## 强调色跟随主题
 *
 * 唯一例外是**强调色**（进度条、选中项、高亮按钮）：它不承担正文可读性，
 * 只做点缀，黑底上换成主题 accent 的提亮版即可保住辨识度，同时让
 * 播放器与 App 配色一致 —— 见 `overlayAccent()`。
 *
 * 真正需要跟随主题的只有页面外的部分（比如退出播放器后回到的列表），
 * 那些在别的文件里。
 *
 * ## 为什么另起一个文件而不是改 PlayerScreen
 *
 * `PlayerScreen` 有 1890 行、44 处 ExoPlayer 调用。整体重写风险太大 ——
 * 一旦哪处漏改，表现是"能进页面但黑屏"，排查成本极高。
 *
 * 所以先做这条**独立最小链路**：夸克直链 → VLC → 外挂字幕。
 * 它验证通过后，再把 PlayerScreen 的整体交互（手势、控制栏、
 * 进度记忆、画质切换）逐步搬过来，最后删掉旧的。
 *
 * ## 媒体播放器的线程模型
 *
 * LibVLC 的所有调用**必须在同一个线程**（它内部不保证线程安全）。
 * 主线程除外的情况：VLC 自己会回调到事件线程。
 *
 * 这里所有操作都在主线程发起（Compose 的 effect 默认在 main），
 * 事件回调用 [mainHandler] 切回主线程再更新 UI 状态。
 */
@Composable
fun VlcPlayerScreen(
    session: PlaySession,
    displayName: String,
    onBack: () -> Unit,
    /**
     * 切换到同目录的另一集。
     *
     * 由 ViewModel 负责取新会话（要转存 + 拿播放地址 + 找字幕），
     * 播放页只负责发起请求 —— 它不该知道会话是怎么来的。
     *
     * 默认空实现，方便单独预览播放页时不必接这个回调。
     */
    onPickEpisode: (fid: String, name: String) -> Unit = { _, _ -> },
    /**
     * 取当前集的海报相对路径（TMDB poster_path）。
     *
     * ## 为什么注入而不是播放器自己查
     *
     * 海报在 MediaLibrary 的元信息缓存里（tmdbId → posterPath），
     * 播放页不持有 ScrapeStore/MediaLibrary。
     * 由调用方按 fid 查绑定再查元信息后注入，播放页只负责把路径
     * 交给后台桥渲染通知/灵动岛。查不到返回空串，通知退化为无图。
     */
    posterPathOf: (fid: String) -> String = { "" },
    /** 夸克 API 实例，用于加载播放列表（列同目录）。 */
    api: QuarkApi = QuarkApi(),
    /**
     * 播放列表列目录闭包。外部源（WebDAV/SMB）传入对应源的 listDir，
     * 绕开 api.siblingsOf 的夸克专属调用。null 时用夸克 api（兼容）。
     */
    listDir: (suspend (String) -> List<DriveEntry>)? = null,
) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    /*
     * 播放期间拉起前台服务。
     *
     * ## 为什么在这里而不是 MainActivity
     *
     * 服务的生命周期就该跟播放页走：进页面开始、离开页面结束。
     * 放在 Activity 里要另外判断「当前是不是播放页」，
     * 多一处需要同步的状态就多一处会漏的地方。
     *
     * 前台服务带来的两件事：
     *   · 媒体通知（系统岛 / 锁屏 / 通知栏都读它）
     *   · 进程前台优先级 —— 按 Home 退后台后播放器不被优先回收
     */
    DisposableEffect(Unit) {
        PlaybackService.start(context)
        onDispose { PlaybackService.stop(context) }
    }

    /*
     * 标题跟随片名变化。
     *
     * 换集时播放器会重建（mediaUrl 是 effect key），attach 已经带上新
     * displayName；但若只是同名换源（url 变、标题不变）或标题晚到，
     * 会话里的文案需要单独对齐一次，否则通知会显示上一集的名称。
     */
    LaunchedEffect(displayName) {
        if (displayName.isNotBlank()) {
            PlaybackBridge.updateMeta(title = displayName, subtitle = session.resolution)
        }
    }

    /*
     * 海报与切集可用性跟随集变化。
     *
     * 海报和列表都是异步的（元信息缓存 / 列目录），刚进播放页时
     * 可能还没到。各自独立对齐到桥：列表到了补 hasNext/hasPrev，
     * 海报路径变了补 posterPath。任一不到都不阻塞另外两个。
     * （playlist 变量在下面声明区，这里用 LaunchedEffect(session.mediaUrl)
     *  等它可用后在列表加载完成的 effect 里同步，见下方 playlist 加载段。）
     */
    LaunchedEffect(session.fid) {
        /*
         * 海报优先级：会话自带完整 URL（在线源）> 绑定查询（网盘/本机）。
         *
         * 在线源没有绑定表，posterUrl 只在建会话时有这一份；
         * 统一在这里交汇，桥只认一种形态（完整 URL 或 TMDB 相对路径，
         * Service 侧 posterBitmapSync 已兼容两种）。
         */
        val poster = session.posterUrl.ifBlank {
            runCatching { posterPathOf(session.fid) }.getOrDefault("")
        }
        if (poster.isNotBlank() || PlaybackBridge.state.posterPath.isNotBlank()) {
            PlaybackBridge.updateMeta(
                title = displayName,
                subtitle = session.resolution,
                posterPath = poster,
            )
        }
    }

    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var videoLayout by remember { mutableStateOf<org.videolan.libvlc.util.VLCVideoLayout?>(null) }

    /*
     * 已经挂过视图的播放器。
     *
     * `attachViews` 不能重复调用（会抛 "already attached"），
     * 而 Compose 的 update 会随重组反复跑 —— 用这个记住挂过哪个。
     *
     * 用 mutableStateOf 而不是普通变量：`update` 闭包捕获的是
     * 变量引用，普通 var 会被捕获成旧值，导致反复重挂。
     */
    var attachedPlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    /*
     * 本地代理。
     *
     * VLC 3.x 发不出超长 cookie（见 LocalMediaProxy 的注释），
     * 所以让它播 127.0.0.1 上的代理地址，cookie 由代理带。
     *
     * 用 remember 绑定 session，换片时重建。
     */
    /*
     * 只有走代理的夸克才需要构造 header（Composable 函数，必须在
     * remember 的 lambda 外面调用）。直连源用 session.directHeaders。
     */
    val proxyHeaders = if (session.directPlay) emptyMap() else buildVlcHeaders(session)

    /*
     * content:// → FileDescriptor。
     *
     * LibVLC 读不了 Android 的 content URI —— 本机媒体（MediaStore）给的
     * 正是 content://，直接传会「起播即出错」（实测日志：起播后 4 秒
     * `播放出错`）。
     *
     * 两条路试过：`/proc/self/fd/N` 路径**打不开**；libVLC 的
     * `Media(libVLC, FileDescriptor)` 构造可以 —— 交给它自己处理描述符。
     *
     * fd 必须在本页存活期间一直开着，所以挂在 remember 上、
     * 由 DisposableEffect 在离开时关闭。
     */
    val contentFd = remember(session.mediaUrl) {
        if (session.mediaUrl.startsWith("content://")) {
            runCatching {
                context.contentResolver.openFileDescriptor(
                    android.net.Uri.parse(session.mediaUrl), "r",
                )
            }.getOrNull()
        } else {
            null
        }
    }
    DisposableEffect(contentFd) {
        onDispose { runCatching { contentFd?.close() } }
    }
    /**
     * 兜底地址：真正生效的是 [contentFd]（见 VlcPlayRequest.fileDescriptor），
     * 这里只在拿不到 fd 时留一个可读的标识，别再传回 content:// 让 VLC 干瞪眼。
     */
    val playableUrl = contentFd?.let {
        "/proc/self/fd/${it.fd}"
    } ?: session.mediaUrl

    val proxy: MediaProxy? = remember(session.mediaUrl) {
        if (session.isHls && session.mediaUrl.contains(".m3u8", true)) {
            /*
             * 在线 HLS 源：走 HlsProxy —— 把 m3u8 分片 URL 重写到本地、
             * 8 路并发预取 + 磁盘缓存，把带宽吃满（Master 要求至少 60%）。
             * 在线源虽然 directPlay=true（不需要 cookie 代理），但 HLS 的
             * 并发/缓存是另一回事，两者不冲突。
             */
            HlsProxy(context, session.mediaUrl, session.fid)
        } else if (session.directPlay) {
            /* WebDAV / SMB：源自己支持 Range，直连即可 */
            null
        } else {
            /*
             * 缓存要不要开。
             *
             * `shouldCache` 会检查文件大小是否在预算内（太大不缓存，
             * 免得一个 30GB 的片把整个缓存挤爆）。
             */
            val cacheable = PlayCache.shouldCache(context, session.totalBytes)
            val cache = if (cacheable) {
                runCatching { PlayCache.get(context) }.getOrNull()
            } else {
                android.util.Log.i(
                    "VlcPlayer",
                    "文件 ${session.totalBytes / 1024 / 1024}MB 超出缓存预算，本次不缓存",
                )
                null
            }

            LocalMediaProxy(
                upstreamUrl = session.mediaUrl,
                headers = proxyHeaders,
                /*
                 * 传总字节数 —— 代理要靠它**先回响应头再连上游**。
                 *
                 * VLC 等响应头只等几十毫秒，而连夸克 CDN 要 500~900ms。
                 * 没有这个值，代理只能先连上游、后回头，VLC 必然超时。
                 */
                totalBytes = session.totalBytes,
                /*
                 * 缓存键用 fid，不用直链。
                 *
                 * 直链每次请求都换（`auth_key` 不同），拿它当 key
                 * 等于每次都是新文件、永远不命中。
                 * fid 是文件在网盘里的稳定标识。
                 */
                cacheKey = if (cache != null) session.fid else null,
                cache = cache,
            )
        }
    }

    DisposableEffect(proxy) {
        proxy?.start()
        onDispose { proxy?.stop() }
    }

    /*
     * 播放进度状态。
     *
     * ## 为什么要按 `session.fid` 分（关键）
     *
     * 早先是裸的 `remember { }`，没有 key —— 切集时 Compose 复用同一个
     * State，于是**新的集一进来就继承了上一集的进度和时长**：
     *
     *   · 没看过的第 2 集，进度条直接显示第 1 集停下的位置
     *   · `durationMs` 也是第 1 集的，进度百分比算出来是错的
     *   · 更糟的是 `LengthChanged` 到来前若有一次保存，
     *     会把「新集 fid + 旧集时长」写进存档，把没看过的集污染成
     *     「看到一半」
     *
     * 用 fid 当 key 之后：换集 → State 重建 → 归零，界面从 0:00 开始。
     *
     * ## 为什么不是用 mediaUrl 当 key
     *
     * `mediaUrl` 在同一集的**切解码模式**时不变，理论上也行。
     * 但 fid 是更根本的身份 —— url 可能因重定向/带签名参数而变，
     * 而 fid 永远指同一集。切解码模式时 fid 不变，`positionMs` 得以保留，
     * 这正是 [resumeMs] 里 `decoderEpoch > 0` 分支依赖的。
     */
    var positionMs by remember(session.fid) { mutableLongStateOf(0L) }
    var durationMs by remember(session.fid) { mutableLongStateOf(0L) }
    var isPlaying by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }

    /*
     * 播放中强制常亮。
     *
     * ## 为什么（Master 2026-12-12）
     *
     * 之前没申请任何 WakeLock / KEEP_SCREEN_ON：
     * 全仓 grep 无命中 —— 播放时屏幕会按系统息屏时长（默认 30s~2min）
     * 自己暗下去。正常播放器（VLC 官方、B 站、腾讯视频）播放中都常亮。
     *
     * ## 做法
     *
     * 跟随 isPlaying 同步窗口标志：播放中加 FLAG_KEEP_SCREEN_ON，
     * 暂停/停止时清掉。页面离开（DisposableEffect）兜底清除，
     * 不会把主界面也常亮。
     *
     * 只用窗口标志，不额外持有 WakeLock 锁：
     * 标志随窗口生命周期走，Activity 销毁自动失效，不会忘释放耗电。
     */
    val playerActivity = remember(context) { context.findActivity() }
    LaunchedEffect(isPlaying) {
        val window = playerActivity?.window ?: return@LaunchedEffect
        if (isPlaying) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(playerActivity) {
        onDispose {
            playerActivity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /*
     * ## 屏幕锁定
     *
     * 主流播放器都有：躺着看的时候怕误触，锁住之后只有解锁按钮能点。
     *
     * 两段状态分开存，是因为它们的决定因素不同：
     *
     * - `screenLocked` 是**用户意图**，只有点按钮才能改
     * - `lockHintVisible` 是**提示是否在显示**，3 秒后自动回落
     *
     * 锁定时单击屏幕只会让 `lockHintVisible` 亮一下，
     * 绝不去动 `showControls` —— 那正是锁的意义。
     */
    var screenLocked by remember { mutableStateOf(false) }
    var lockHintVisible by remember { mutableStateOf(false) }

    /*
     * 提示显示的「第几次」。
     *
     * 3 秒自动隐藏用 `LaunchedEffect(lockHintTick)` 驱动：
     * 用户连续点击时 `lockHintVisible` 一直是 true，改它不触发重组，
     * 计时不会重置 —— 会让提示提前消失。
     * 递增这个计数才能让 effect 重启、重新计满 3 秒。
     */
    var lockHintTick by remember { mutableIntStateOf(0) }

    /**
     * 当前展开的面板 id；null 表示没有面板展开。
     *
     * ## 为什么是一个变量而不是每个面板一个 bool
     *
     * 面板是互斥的 —— 同时开两个会互相遮挡。用一个 id 表达
     * 「谁开着」，天然避免了「两个都开」的非法状态，
     * 也省掉每加一个面板就要加一个新 bool 的样板。
     */
    var openPanel by remember { mutableStateOf<String?>(null) }

    /*
     * 播放列表（同目录的其他视频）。
     *
     * 进页面后异步加载 —— 要发 2 次网络请求（查父目录 + 列目录），
     * 不能挡着起播。
     *
     * 失败或目录里没有兄弟视频时，列表只含当前项（`isTrivial = true`），
     * 面板仍可打开但没什么可切 —— 这是正常退化，不报错。
     */
    var playlist by remember(session.mediaUrl) { mutableStateOf<Playlist?>(null) }
    var playlistLoading by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }

    /*
     * 全屏（沉浸式）。
     *
     * ## 为什么用状态而不是改 Manifest
     *
     * 播放页要能随时进出全屏，而 Activity 的 `screenOrientation`
     * 和 window flags 都是进程级的 —— 改它们会影响整个 App。
     *
     * 这里用状态驱动：
     *   · 全屏 → 隐藏状态栏/导航栏 + 横屏
     *   · 退出 → 恢复
     * 离开播放页时 DisposableEffect 兜底恢复，不会把主界面搞乱。
     */
    var isFullscreen by remember { mutableStateOf(false) }

    /*
     * 画面填充模式。
     *
     * VLC 只给了 `setScale` 和 `setAspectRatio`，表达不了「裁剪」。
     * 真正能区分三者的是**视图尺寸**：把 VLCVideoLayout 内部那块
     * 视频 SurfaceView 放大到超出父容器，再由父容器裁掉溢出的部分 ——
     * 这就是 CROP（填满、切边）；不放大就是 FIT（完整、留黑边）。
     *
     * STRETCH 则是让 VLC 自己按屏幕比例拉伸，不走视图变换。
     */
    var scaleMode by remember { mutableStateOf(VideoScaleMode.FIT) }

    /*
     * 视频原始分辨率。
     *
     * CROP 模式要用它算「放大多少才能盖满屏幕」。
     * 从 VLC 的 `currentVideoTrack` 拿；拿不到就当 16:9 处理
     * （绝大多数影视都是这个比例，退化时不至于难看）。
     */
    var videoWidth by remember { mutableStateOf(0) }
    var videoHeight by remember { mutableStateOf(0) }

    /*
     * 进全屏前的屏幕方向，退出时原样还原。
     *
     * 默认 UNSPECIFIED（跟随传感器）。真机上不记住这个值会出现
     * 「退出全屏后转不回竖屏」—— 因为系统横屏后会保留横屏状态。
     */
    var savedOrientation by remember {
        mutableStateOf(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
    }

    /*
     * 手势缩放。
     *
     * ## 只放大画面，不动字幕、不改分辨率
     *
     * 缩放作用在**视频层那块 SurfaceView** 的 `scaleX/scaleY` 上：
     *   · 字幕是另一块视图，不受影响 —— 位置、大小都不变
     *   · VLC 拿到的 Surface 尺寸不变，解码分辨率不变
     *   · 纯 GPU 合成层的变换，没有额外开销
     *
     * `userZoom` 是「在填充模式基础上再放大多少倍」，
     * 1.0 表示不放大。这样它和 CROP/FIT 是乘算关系，互不干扰。
     */
    var userZoom by remember { mutableStateOf(1f) }
    var userPanX by remember { mutableStateOf(0f) }
    var userPanY by remember { mutableStateOf(0f) }

    /*
     * 字幕由 Compose 自己渲染（不走 VLC）。
     *
     * ## 为什么必须自己画
     *
     * 真机验证：`VLCVideoLayout` 里只有 **1 个 SurfaceView** ——
     * VLC 把字幕和视频画在同一块 Surface 上。
     *
     * 后果是手势放大视频时，字幕跟着放大、跟着位移。
     * 而需求是「放大画面但字幕位置不变」，这在 VLC 的渲染
     * 管线里无解。
     *
     * 所以改成：
     *   · VLC 只负责视频（`setSpuTrack(-1)` 关掉它的字幕）
     *   · 字幕由 Compose 画在视频层之上，坐标跟窗口走
     *
     * 这样缩放的 `scaleX/scaleY` 作用在视频 SurfaceView 上，
     * 完全碰不到这层 Text。
     */
    var cues by remember(session.mediaUrl) { mutableStateOf<List<SubtitleCue>>(emptyList()) }
    var cueText by remember { mutableStateOf<String?>(null) }

    /** 当前选中的字幕下标（-1 = 关闭）。 */
    var subtitleIndex by remember(session.mediaUrl) { mutableStateOf(-1) }

    /*
     * AI 优化字幕。
     *
     * ## 为什么直接在播放器里做，不走 WebView 的 bridge
     *
     * 播放器是 Compose 原生界面，bridge 的 push 只能到 WebView 的 window。
     * 在这里直接调 Kotlin 服务，状态就活在 Compose 里，进度能实时刷。
     *
     * ## 产物挂成一个额外的可选轨
     *
     * 不替换原字幕：用户要能对照「原文 vs 优化后」。所以单独一份
     * `aiSub`，选中它时用它的文件路径去解析。
     */
    var aiPolishing by remember(session.mediaUrl) { mutableStateOf(false) }
    var aiProgressText by remember(session.mediaUrl) { mutableStateOf("") }
    /*
     * AI 优化产物：**进页面先找上次的成品**。
     *
     * 一集优化完，下次重播不该再跑一遍（提取几十分钟 + 优化几十批）。
     * 产物按 fid 命名，天然按片源隔离，进程重启也能命中。
     */
    var aiSubPath by remember(session.mediaUrl) {
        mutableStateOf(
            java.io.File(context.cacheDir, "ai-subs/ai-${session.fid}.ai.vtt")
                .takeIf { it.isFile && it.length() > 32 }
                ?.absolutePath,
        )
    }
    var aiError by remember(session.mediaUrl) { mutableStateOf<String?>(null) }

    /**
     * 「AI 字幕优化完毕」气泡。
     *
     * 优化是后台跑的，用户这会儿可能已经在看画面 —— 完成时不该弹个
     * 抢焦点的对话框把播放打断，所以用一块小透明气泡从字幕按钮上方浮出来，
     * 两秒多自己消失。
     */
    var aiDoneBubble by remember(session.mediaUrl) { mutableStateOf(false) }

    /*
     * 内嵌字幕轨（容器里的字幕，不是同目录的 .srt/.ass）。
     *
     * ## 为什么需要单独一套
     *
     * 我们有两类字幕，来源和渲染方式完全不同：
     *
     * | 类型 | 来源 | 渲染 |
     * |---|---|---|
     * | 外挂 | 网盘同目录的 .srt/.ass 文件 | `SubtitleCues` 解析 + Compose 画 |
     * | 内嵌 | MKV/MP4 容器里的字幕轨 | 只能让 VLC 自己画 |
     *
     * 内嵌轨的字节在视频文件内部，我们没法单独取出来解析
     * （那要把整个 mdat 走一遍），所以只能走 VLC 的 spu 通道。
     *
     * ## 代价
     *
     * 内嵌字幕会跟着视频一起缩放（因为 VLC 画在同一层）。
     * 这是可接受的 —— 有外挂时优先用外挂（体验更好），
     * 没有外挂时至少有内嵌字幕可看，总比什么都没有强。
     */
    var embeddedSubs by remember(session.mediaUrl) {
        mutableStateOf<List<Pair<Int, String>>>(emptyList())
    }

    /** 当前启用的内嵌轨 id；-1 = 关闭。 */
    var embeddedSubId by remember { mutableStateOf(-1) }

    /*
     * MP4 元数据（HDR / 音轨语言）。
     *
     * ## 为什么要自己解析
     *
     * VLC 的 Java 层只给分辨率和 codec 名，`profile` / `description`
     * 全是 -1 / null，音轨也只有 "Track 1" 这种占位名。
     *
     * 而产品要展示的是「杜比视界 / HDR10 / 普通」和「国语 / 粤语」——
     * 这些信息都在 MP4 的 moov box 里，只能自己读。
     *
     * 探测在 IO 线程做，不阻塞起播；失败了就退化成只用 VLC 的信息。
     */
    var mp4Info by remember(session.mediaUrl) { mutableStateOf<Mp4Probe.Result?>(null) }

    /*
     * 设备能力（HDR 支持 + 硬解支持）。
     *
     * 进程内缓存，探测一次就够 —— `MediaCodecList` 枚举在低端机上
     * 要几十毫秒，每次进播放页都跑是浪费。
     */
    val caps = remember { DisplayCapabilities.detect(context) }

    /**
     * 在 `VLCVideoLayout` 里找到那块视频 SurfaceView。
     *
     * libVLC 的布局里视频层是 SurfaceView（字幕层是另一块），
     * 深度优先找第一个即可 —— 判断「Surface 还有没有效」不需要区分层级。
     */
    fun findSurfaceView(root: android.view.View): android.view.SurfaceView? {
        if (root is android.view.SurfaceView) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findSurfaceView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /*
     * ============ 回到前台重新绑定视频 Surface ============
     *
     * ## 真机 bug（Master 报）：暂停 → 切后台 → 返回 → 点播放 → 黑屏有声音
     *
     * 根因是 Surface 的生命周期和播放器脱钩了：
     *
     *   · 切后台时系统会**销毁 SurfaceView 的 Surface**
     *   · 回到前台 Surface 会重建（新的一块），但 VLC 的 vout 还指向
     *     旧的那块 —— 音频走音频线程，与 Surface 无关，所以「有声无画」
     *
     * 我们此前**完全没有监听前后台**（全文件没有 ON_PAUSE / ON_RESUME），
     * 所以这个错误绑定一直没人纠正。
     *
     * ## 只在 Surface 真的失效时才重绑
     *
     * 无条件 detach+attach 也能修黑屏，但每次都重建 vout —— 那就是
     * 「切回来短暂黑一下」的来源。多数场景 Surface 还活着，根本不用动它。
     *
     * ## 已知且接受的行为
     *
     * 系统真的回收了 Surface 时，重建 vout 期间必然有一段无画面 ——
     * 这一步躲不掉（VLC 的 vout 不允许重复 attach，只能先 detachViews）。
     * 不做截图遮罩：多一层状态去盖几百毫秒，收益不值得那份复杂度。
     */
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, player, videoLayout) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event != androidx.lifecycle.Lifecycle.Event.ON_RESUME) return@LifecycleEventObserver
            val mp = player ?: return@LifecycleEventObserver
            val lv = videoLayout ?: return@LifecycleEventObserver

            val surfaceAlive = runCatching {
                findSurfaceView(lv)?.holder?.surface?.isValid == true
            }.getOrDefault(false)

            if (surfaceAlive) {
                android.util.Log.i("VlcPlayer", "回到前台：Surface 仍有效，不重绑")
                return@LifecycleEventObserver
            }

            runCatching {
                mp.vlcVout.detachViews()
                mp.attachViews(lv, null, true, false)
                android.util.Log.i("VlcPlayer", "回到前台：Surface 已失效，重新绑定")
            }.onFailure {
                android.util.Log.w("VlcPlayer", "回到前台重绑 Surface 失败：${it.message}")
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    /*
     * 当前解码模式。
     *
     * 初值先按「设备能力 + 片源编码」自动决定，等 mp4Info 探测完
     * 再用真实编码复算一次（见下面的 LaunchedEffect）。
     *
     * 这样即使设备不支持硬解，也不会「默认硬解 → 起播报错」，
     * 而是直接以软解起播。
     */
    var decoderMode by remember {
        mutableStateOf(
            DecoderPreference.resolve(context, caps, codec = null).mode
        )
    }

    /** 自动降级的说明（非空时在画质抽屉里提示）。 */
    var decoderNotice by remember { mutableStateOf<String?>(null) }

    /**
     * 片源是不是杜比视界。
     *
     * 提升成外层状态是为了让画质抽屉能拦住「切软解」——杜比视界没有
     * 软解实现（IPTPQc2 没有对应的色彩还原路径），切过去画面必然偏色。
     * 探测在 LaunchedEffect 里，局部变量面板访问不到。
     */
    var isDoviSource by remember(session.mediaUrl) { mutableStateOf(false) }

    /*
     * 用户切换解码模式后重建播放器。
     *
     * VLC 的解码模块是 `Media` 的选项，只在打开媒体时读一次 ——
     * 改它必须重建 Media 和 MediaPlayer，不能热切。
     *
     * 用一个递增的 key 触发 `DisposableEffect` 重跑。
     *
     * ## 按 `session.fid` 分（切集归零）
     *
     * 这个计数属于「这一集的解码器切换次数」。带着上一集的计数进新集
     * 没有意义，还会让 [resumeMs] 里的 `decoderEpoch > 0` 分支误以为
     * 「这是同一次观看中途重建」，从而去用 `positionMs` 续播 ——
     * 而切集后 `positionMs` 已经归零，虽然当前逻辑下不会误用，
     * 但把这个前提交给两个独立状态去互相保证太脆弱。
     *
     * 归零之后语义清晰：epoch > 0 只可能来自「这一集」的切换动作。
     */
    var decoderEpoch by remember(session.fid) { mutableStateOf(0) }

    /*
     * 音轨列表与当前选中。
     *
     * `mp.audioTracks` 给的是 `TrackDescription`（id + name），
     * 名字是 "Track 1" 这种占位 —— 真正的语言和编码要从
     * `mp4Info.audio` 里补（VLC 不解析这些）。
     */
    /*
     * 音轨 —— 拆成「原始 id」和「显示标签」两层。
     *
     * ## 为什么不能在同一处算
     *
     * VLC 的轨道列表在第一帧就可用，但 MP4 的语言/编码探测是异步的
     * （要读 4.7MB 的 moov，慢节点上要 2~3 秒）。
     *
     * 早先在 Vout 里一次性算标签，那时 `mp4Info` 还是 null ——
     * 标签退化成了"音轨 1"，编码和声道全丢了（真机日志证实）。
     *
     * 拆开后：id 列表由 VLC 驱动，标签由 `mp4Info` 变化驱动，
     * 探测一回来标签就自动补全。
     */
    var audioIds by remember { mutableStateOf<List<Int>>(emptyList()) }
    var currentAudio by remember { mutableStateOf(-1) }

    val audioTracks: List<Pair<Int, String>> = remember(audioIds, mp4Info) {
        if (audioIds.isNotEmpty()) {
            android.util.Log.i(
                "VlcPlayer",
                "音轨标签(${mp4Info?.audio?.size ?: -1}): " +
                    audioIds.mapIndexed { pos, id ->
                        buildAudioLabel(mp4Info?.audio?.getOrNull(id - 1), pos + 1, audioIds.size)
                    }.joinToString(),
            )
        }
        audioIds.mapIndexed { pos, id ->
            id to buildAudioLabel(
                meta = mp4Info?.audio?.getOrNull(id - 1),
                ordinal = pos + 1,
                total = audioIds.size,
            )
        }
    }



    /** VLC 报的码率（第一帧后才有值，用于抽屉展示）。 */
    var videoBitrate by remember { mutableStateOf(0) }

    /**
     * 这台设备能不能硬解**当前片源**。
     *
     * 探测前按「有没有硬解器」粗判，探测后按真实编码精确判断。
     */
    val hardwareAvailable: Boolean = run {
        val codec = mp4Info?.video?.codec
        if (codec != null) {
            DisplayCapabilities.canHardwareDecode(caps, codec)
        } else {
            caps.hasHardwareDecoder
        }
    }

    LaunchedEffect(session.mediaUrl) {
        /*
         * 元信息探测：读文件头识别分辨率/HDR/杜比。
         *
         * 两种数据源：
         * - 夸克（!directPlay）：LocalMediaProxy.readRange
         * - WebDAV（directPlay + probeReader）：源自己提供的 Range 读取
         *
         * 两者都没有就跳过（SMB 暂不支持探测）—— 不影响播放，
         * 只是画质标签只能显示 VLC 给的信息。
         */
        val useSessionProbe = session.directPlay && session.probeReader != null
        val probeSize = if (useSessionProbe) session.probeSize else session.totalBytes
        if (probeSize <= 0L) return@LaunchedEffect
        val info = withContext(Dispatchers.IO) {
            /*
             * 先试 MP4，不行再试 MKV。
             *
             * ## 为什么必须两个都试（真机教训）
             *
             * 网盘里的 4K 片源**几乎全是 MKV**：
             *   · VisionQuest...DV.H.265.mkv
             *   · 2026.2160p.AMZN.WEB-DL...H.265.mkv
             *   · 夸克云解压/ 下的剧集全是 mkv
             *
             * 早先只调 `Mp4Probe`，对这些文件一律返回空
             * （日志：`找不到 moov box`），于是 HDR 识别
             * **从来没工作过** —— 用户看到的标永远只有分辨率。
             *
             * 两个解析器各读各的容器：MP4 走 box 链，
             * MKV 走 EBML。探测成本是一次头部读，可接受。
             */
            // 统一 Range reader：夸克走代理，WebDAV 走源自带的读取器
            val readRange: (Long, Int) -> ByteArray = if (useSessionProbe) {
                { off, len -> session.probeReader!!(off, len) }
            } else {
                /* HlsProxy 不做字节级 probe（HLS 没有单一容器头），只有夸克代理支持 */
                { off, len -> (proxy as? LocalMediaProxy)?.readRange(off, len) ?: ByteArray(0) }
            }

            val mp4 = Mp4Probe.probe(probeSize, readRange)

            if (mp4.video != null) {
                mp4
            } else {
                /*
                 * MP4 解析失败 → 试试 MKV。
                 *
                 * 用同一个 `readRange`，所以不需要额外打开文件。
                 * MkvProbe 返回 null 表示「确实不是 MKV」，
                 * 这时退回 MP4 的空结果（至少音轨信息一致）。
                 */
                val mkv = MkvProbe.probe(probeSize, readRange)
                mkv ?: mp4
            }
        }
        mp4Info = info
        android.util.Log.i(
            "VlcPlayer",
            "元数据探测：视频=${info.video?.let {
                "${it.width}x${it.height} ${it.codec} ${it.bitDepth}bit ${it.hdr.label}" +
                    (if (it.frameRate > 0.0) " ${formatFps(it.frameRate)}" else "")
            }} 音轨=${info.audio.size} 条 " +
                info.audio.joinToString { "${it.language}/${it.codec}/${it.channels}ch" },
        )

        /*
         * 拿到真实编码后，重算解码模式。
         *
         * 探测前 `codec = null`，`resolve` 只能按「有没有硬解器」粗判。
         * 现在知道是 avc1 还是 hvc1 了，可以精确判断这台设备到底
         * 能不能硬解**这个**编码。
         *
         * ## 杜比视界必须硬解（这条优先级高于用户选择）
         *
         * 软解路径是 `avcodec` 解 + `swscale` 转，**没有任何一层认识
         * IPTPQc2**。硬解能出对颜色靠的是 opaque 直通 ——
         * 解码器直接写显示 Surface，颜色由硬件还原，VLC 完全不碰
         * 画面帧。软解会把像素交回 VLC 自己合成，结果就是紫绿。
         *
         * 实测确认过：同一个 DV 片源，硬解正常，切软解立刻偏色。
         * 所以这里直接钉死硬解，并给出原因让用户知道为什么切不过去。
         */
        val codec = info.video?.codec
        val isDovi = info.video?.hdr == Mp4Probe.HdrType.DOLBY_VISION
        val canHardware = if (codec.isNullOrBlank()) {
            caps.hasHardwareDecoder
        } else {
            DisplayCapabilities.canHardwareDecode(caps, codec)
        }
        /* 供画质抽屉拦截「切软解」用 */
        isDoviSource = isDovi
        val resolved = if (isDovi && canHardware) {
            DecoderPreference.Resolution(
                mode = DecoderMode.HARDWARE,
                autoSwitched = true,
                reason = "杜比视界需要硬件直通解码；软解无法还原它的色彩空间，画面会偏色",
            )
        } else {
            DecoderPreference.resolve(context, caps, codec)
        }
        if (resolved.mode != decoderMode) {
            android.util.Log.i(
                "VlcPlayer",
                "解码模式调整为 ${resolved.mode.label}（${resolved.reason}）",
            )
            decoderMode = resolved.mode
            decoderNotice = if (resolved.autoSwitched) resolved.reason else null
            // 触发播放器重建，让新选项生效
            decoderEpoch++
        } else if (resolved.autoSwitched) {
            decoderNotice = resolved.reason
        }
    }

    /*
     * 加载播放列表（同目录的其他视频）。
     *
     * ## 为什么单独一个 effect
     *
     * 它要发 2 次网络请求（查父目录 + 列目录），比 MP4 探测还慢。
     * 合进其他 effect 会互相拖累 —— 而且列表加载失败
     * 绝不该影响播放。
     *
     * ## 依赖 session.mediaUrl
     *
     * 换集时 mediaUrl 变，列表重新加载（新集可能在不同目录）。
     * 切解码模式时 mediaUrl 不变，列表不重复拉 —— 这是对的，
     * 目录没变就没必要再请求。
     */
    LaunchedEffect(session.mediaUrl) {
        playlistLoading = true
        /*
         * 在线源（jianpian）播进来时已带整部剧的集列表 —— 直接用，
         * 不再走 PlaylistLoader 列网盘目录（在线源根本没有目录可列）。
         */
        val loaded = if (session.embeddedPlaylist != null) {
            val items = session.embeddedPlaylist!!
            val cur = items.indexOfFirst { it.fid == session.fid }
            Playlist(items = items, currentIndex = if (cur >= 0) cur else 0)
        } else if (session.sourceId == SourceRegistry.EXTERNAL_ID) {
            /* 外部媒体（系统「打开方式」）：没有网盘目录可列，只有它自己 */
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    PlaylistLoader.load(
                        api = api,
                        context = context,
                        cookie = session.cookie,
                        // 列目录用裸路径（外部源 fid 带 sourceId 前缀，不能当路径）
                        currentFid = session.playlistFid,
                        currentName = displayName,
                        currentSize = session.totalBytes,
                        listDir = listDir,
                    )
                }.getOrElse {
                    android.util.Log.w("VlcPlayer", "播放列表加载失败：${it.message}")
                    null
                }
            }
        }
        playlist = loaded
        playlistLoading = false
        /*
         * 列表到了，同步切集可用性到后台桥。
         *
         * 灵动岛 / 通知的上下集按钮只在真能切时才显示，
         * 这里跟着 playlist 状态走（加载完那一刻补一次）。
         */
        PlaybackBridge.updateMeta(
            title = displayName,
            subtitle = session.resolution,
            hasNext = loaded?.let { it.currentIndex + 1 in it.items.indices } == true,
            hasPrev = loaded?.let { it.currentIndex - 1 in it.items.indices } == true,
        )
    }

    /*
     * 默认选第一条字幕。
     *
     * ## 为什么不依赖 VLC 的 spu track
     *
     * 字幕已经改由 `SubtitleCues` + Compose 渲染，VLC 那边
     * 根本不挂 `addSlave`。所以「有哪些字幕」直接就是
     * `session.subtitles`，不需要再问引擎要轨道列表。
     *
     * ## 为什么默认开启
     *
     * 用户下外挂字幕就是为了看，还要手动选一遍很烦。
     * 真的不想看，点一下「关闭」即可。
     */
    LaunchedEffect(session.mediaUrl) {
        if (subtitleIndex < 0 && session.subtitles.isNotEmpty()) {
            subtitleIndex = 0
            android.util.Log.i("VlcPlayer", "默认选中字幕[0] ${session.subtitles[0].name}")
        }
    }

    /** 字幕时间偏移（毫秒），正数表示字幕延后出现。 */
    var subtitleDelayMs by remember { mutableStateOf(0L) }

    /*
     * 字幕字号**档位**（-4 ~ +4，0 = 基准）。
     *
     * ## 为什么是档位不是倍数（Master 反馈）
     *
     * 早先存倍数（默认 1.25），但 VLC 的 `sub-text-scale=1.0`
     * 在 4K 视频上小得看不清 —— 它按视频高度算比例，4K 下太小。
     *
     * 改成档位后：
     *   · 面板显示「0」= 默认，用户一眼看懂
     *   · 0 档内部映射到 `BASE_EMBEDDED_SCALE = 2.0`，4K 下也够大
     *   · 正负各 4 档，覆盖「太小」到「太大」的完整范围
     *
     * 外挂字幕用同一个档位，映射到 sp（见 `embeddedSpOf`）。
     */
    var subtitleStep by remember { mutableIntStateOf(SubtitlePrefs.scaleStep(context)) }

    /*
     * 字幕垂直位置（0 = 贴底，1 = 抬到中部）。
     *
     * 同样持久化 —— 用户调好一次，以后所有片子都按这个位置显示。
     */
    var subtitlePos by remember { mutableStateOf(SubtitlePrefs.position(context)) }

    /*
     * 字幕延迟也持久化。
     *
     * 同一部剧的字幕偏移通常是固定的（压制组的时间轴有固定误差），
     * 记住它省得每集都调一次。
     */
    LaunchedEffect(Unit) {
        subtitleDelayMs = SubtitlePrefs.delay(context)
    }

    /*
     * ---- 手势相关的运行状态 ----
     */

    /** 长按倍速前的原速率，松手时恢复它。 */
    var savedRate by remember { mutableStateOf(1f) }

    /** 当前是否处于长按加速（0 = 没有）。用于控制栏显示倍速徽标。 */
    var boostRate by remember { mutableStateOf(0f) }

    /** 横滑时的进度预览；null 表示没在拖。 */
    var seekPreviewMs by remember { mutableStateOf<Long?>(null) }

    /*
     * 双击跳转的提示：(「+10秒」, 目标位置)。
     *
     * 只闪 800ms 自动消失 —— 双击是瞬时动作，提示不该赖着。
     */
    var seekFeedback by remember { mutableStateOf<Pair<String, Long>?>(null) }

    LaunchedEffect(seekFeedback) {
        if (seekFeedback != null) {
            kotlinx.coroutines.delay(800)
            seekFeedback = null
        }
    }

    /** 音量/亮度手势的浮层提示。 */
    var gestureHint by remember { mutableStateOf<String?>(null) }

    /** 当前亮度（0~1）。手势调节用。 */
    var currentBrightness by remember { mutableStateOf(1f) }

    /** 当前音量与其上限。 */
    var currentVolume by remember { mutableStateOf(0) }
    var maxVolume by remember { mutableStateOf(1) }

    /*
     * 读取系统初始音量与亮度。
     *
     * ## 为什么必须读真实值
     *
     * 手势调节的基准值必须是**当前系统状态**。写死 1f / 0 会导致：
     *   · 亮度写死 1.0 → 用户滑一下，屏幕从最亮突然变成中等
     *   · 音量写死 0 → 用户滑一下，声音从 0 突然跳到很大
     *
     * 读一次系统值，用户滑动的起点就是「现在这样」，
     * 增减都是相对量，体感才对。
     */
    LaunchedEffect(Unit) {
        // ---- 音量 ----
        val am = context.getSystemService(android.content.Context.AUDIO_SERVICE)
            as? android.media.AudioManager
        if (am != null) {
            maxVolume = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                .coerceAtLeast(1)
            currentVolume = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        }

        // ---- 亮度 ----
        /*
         * `window.attributes.screenBrightness` 为 -1 时表示「跟随系统」，
         * 此时要去 `Settings.System` 读系统亮度档位，再除以 255 归一化。
         *
         * 直接读窗口值是不够的 —— 用户没在这个页面调过亮度时
         * 那个值永远是 -1。
         */
        val activity = context.findActivity()
        val winBrightness = activity?.window?.attributes?.screenBrightness ?: -1f
        currentBrightness = if (winBrightness >= 0f) {
            winBrightness
        } else {
            runCatching {
                android.provider.Settings.System.getInt(
                    context.contentResolver,
                    android.provider.Settings.System.SCREEN_BRIGHTNESS,
                ) / 255f
            }.getOrDefault(0.5f).coerceIn(0.02f, 1f)
        }
    }

    /*
     * 应用画面填充模式。
     *
     * ## 三种模式怎么落地
     *
     * VLC 的 `setScale` / `setAspectRatio` 只够表达「拉伸」，
     * 表达不了「填满并裁掉溢出」。
     *
     * 能区分三者的是**视图几何**：
     *
     * ```
     * FIT      视频视图 = 屏幕大小，VLC 内部 letterbox 留黑边
     * CROP     视频视图 > 屏幕大小（按片源比例放大到刚好盖满），
     *          父容器 clipChildren 裁掉溢出
     * STRETCH  视频视图 = 屏幕大小，VLC 强制按屏幕比例渲染
     * ```
     *
     * ## 为什么 CROP 要算缩放比
     *
     * 比如 4:3 的片源放 20:9 全屏：
     *   · 按宽度铺满 → 高度溢出 → 上下裁掉
     *   · 放大倍数 = max(屏宽/片宽, 屏高/片高)
     *
     * 这跟 CSS 的 `object-fit: cover` 是同一个算法。
     */
    LaunchedEffect(scaleMode, isFullscreen, videoLayout, videoWidth, videoHeight) {
        val layout = videoLayout ?: return@LaunchedEffect
        val mp = player ?: return@LaunchedEffect

        /*
         * STRETCH 交给 VLC：把显示比例强制成屏幕比例，内容会被拉变形。
         * 其余两种让 VLC 保持原比例，靠视图几何做文章。
         */
        when (scaleMode) {
            VideoScaleMode.STRETCH -> {
                val w = layout.width
                val h = layout.height
                if (w > 0 && h > 0) {
                    mp.aspectRatio = "$w:$h"
                }
                resetInternalVideoView(layout)
            }

            VideoScaleMode.FIT -> {
                mp.aspectRatio = null      // 恢复原比例
                mp.scale = 0f              // 0 = 适应窗口
                resetInternalVideoView(layout)
            }

            VideoScaleMode.CROP -> {
                mp.aspectRatio = null
                mp.scale = 0f
                applyCropGeometry(layout, videoWidth, videoHeight)
            }
        }
    }

    /*
     * 手势缩放单独一个 effect。
     *
     * ## 为什么不能合进上面那个
     *
     * 上面那个 effect 的 key 是「填充模式 + 分辨率」—— 这些变化时
     * 要重置视图几何。如果把手势缩放也塞进去，key 里就得加
     * `userZoom`，而 `userZoom` 在捏合过程中每帧都变 →
     * effect 每帧重启 → 每次都调 `resetInternalVideoView` 把缩放冲掉。
     *
     * 表现就是「捏的时候画面跳一下又弹回去」。
     *
     * 拆开后：填充模式变化时重置 + 重新叠加手势倍数；
     * 手势变化时只叠加，不动基础几何。
     */
    LaunchedEffect(userZoom, userPanX, userPanY, scaleMode) {
        val layout = videoLayout ?: return@LaunchedEffect
        val sv = findInternalVideoView(layout) ?: return@LaunchedEffect

        /*
         * 先还原到「填充模式本该有的几何」，再叠加手势倍数。
         *
         * 不还原直接乘会累积 —— 捏三次每次 1.2 倍，结果是 1.728
         * 但我们只该显示 userZoom（3.6 被 coerce 到 3.6），
         * 视图上的 scale 会和 userZoom 越差越远。
         */
        when (scaleMode) {
            VideoScaleMode.CROP -> applyCropGeometry(layout, videoWidth, videoHeight)
            else -> {
                sv.scaleX = 1f
                sv.scaleY = 1f
            }
        }

        if (userZoom > 1.01f) {
            sv.scaleX *= userZoom
            sv.scaleY *= userZoom
            sv.translationX = userPanX
            sv.translationY = userPanY
        } else {
            sv.translationX = 0f
            sv.translationY = 0f
        }
    }

    /*
     * 全屏 / 退出全屏。
     *
     * ## 沉浸式的正确做法
     *
     * 两件事必须同时做，少一件就有残留：
     *
     * ① `setDecorFitsSystemWindows(window, false)`
     *    让内容延伸到状态栏区域下面（否则隐藏了栏、内容也不铺开）
     *
     * ② `controller.hide(systemBars())`
     *    真正把状态栏和导航栏藏起来
     *
     * 只做 ② 会得到「栏没了、但画面在栏的位置是黑的」；
     * 只做 ① 会得到「内容铺开了、但栏还在上面挡着」。
     *
     * ## 方向
     *
     * 全屏时强制横屏（看电影的常规姿势），退出时还给系统。
     * 用 `SCREEN_ORIENTATION_SENSOR_LANDSCAPE` 而不是 LANDSCAPE，
     * 这样用户倒着拿手机也能转过来。
     */
    DisposableEffect(isFullscreen) {
        val activity = context.findActivity()
        if (activity == null) {
            android.util.Log.w("VlcPlayer", "拿不到 Activity，跳过全屏处理")
            onDispose { }
        } else {
            val window = activity.window
            val controller =
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)

            if (isFullscreen) {
                /*
                 * 进全屏前先记住当前方向。
                 *
                 * ## 为什么必须记住（真机 bug）
                 *
                 * 退出时如果只是设 `UNSPECIFIED`，系统会「跟随传感器」——
                 * 而很多机器在横屏后被系统记成横屏，退出全屏就转不回
                 * 竖屏了。用户看到的是「点了恢复，画面还是横的」。
                 *
                 * 记住进入前的真实值，退出时原样还原，才不会有这个歧义。
                 */
                savedOrientation = activity.requestedOrientation

                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
                controller.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat
                        .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                activity.requestedOrientation =
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
                controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())

                /*
                 * 还原方向。
                 *
                 * `savedOrientation` 可能是 `UNSPECIFIED`（跟随传感器），
                 * 直接设回去在多数机器上不够 —— 系统会保留上一次的
                 * 横屏状态。所以分两步：
                 *
                 *   ① 先强制竖屏，让屏幕立刻转回来
                 *   ② 再下一帧恢复成原来的值
                 *
                 * 只做 ② 会「看着没反应」，只做 ① 会「永远锁竖屏」。
                 */
                activity.requestedOrientation =
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                window.decorView.post {
                    runCatching {
                        activity.requestedOrientation = savedOrientation
                    }
                }
            }

            onDispose {
                /*
                 * 兜底恢复。
                 *
                 * 即使 `isFullscreen` 是 false（用户没进过全屏），
                 * 离开播放页时也要确保系统栏是显示的 ——
                 * 否则主界面会顶着一条被隐藏的状态栏，很怪。
                 */
                runCatching {
                    androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
                    controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    activity.requestedOrientation =
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }
    }

    /*
     * 创建播放器。
     *
     * ## key 只放 `session.mediaUrl`，不要放 `subtitles.size`
     *
     * 早先 key 是 `(session.mediaUrl, session.subtitles.size)`。
     * 字幕是**异步加载**的：进页面时 0 条，几百毫秒后变成 2 条 ——
     * key 一变，整个 effect 就 dispose + 重建播放器。
     *
     * 后果很严重：
     *   · 旧播放器被 dispose，`onDispose` 把当时的进度存了一遍
     *   · 新播放器从 `resumeMs`（remember 缓存的旧值）重新起播
     *   · 表现为「每次播放都从同一个位置开始」
     *
     * 现在只认 mediaUrl —— 换片才重建，同一部片从头到尾一个实例。
     */
    DisposableEffect(session.mediaUrl, decoderEpoch) {
        /*
         * 字幕字号/位置是 VLC 全局选项，必须在这里传给引擎。
         *
         * 参数变了引擎会重建（见 VlcEngine.get 的比对逻辑）——
         * 这就是「调内嵌字幕字号会闪一下」的来源。
         */
        val libVlc = VlcEngine.get(
            context = context,
            subtitleScale = SubtitlePrefs.embeddedScaleOf(subtitleStep),
            subtitleMarginRatio = subtitlePos,
        )
        val mp = MediaPlayer(libVlc)
        player = mp

        /*
         * 接上后台控制桥。
         *
         * 系统岛 / 通知上的播放暂停按钮走 PendingIntent → PlaybackService
         * → PlaybackBridge → 这里的 controller，最终落到真正的 VLC 播放器。
         *
         * VLC 的调用必须在它自己的线程上，controller 回调来自
         * 服务的主线程 handler —— 同一个主线程，但仍统一 post 一遍，
         * 免得将来桥的调用方换成别的线程时踩线程问题。
         */
        PlaybackBridge.attach(
            controller = object : PlaybackBridge.Controller {
                override fun play() {
                    mainHandler.post { runCatching { mp.play() } }
                }

                override fun pause() {
                    mainHandler.post { runCatching { mp.pause() } }
                }

                override fun seekTo(ms: Long) {
                    mainHandler.post { runCatching { mp.setTime(ms, true) } }
                }

                /*
                 * 切集：复用播放列表面板的同一条路（onPickEpisode）。
                 *
                 * 列表是异步加载的，Controller 回调时用 remember 的
                 * playlist 状态取当前下标的下一项。没有列表/已到末集
                 * 就忽略（桥的 hasNext 已在按钮层挡过一次，这里再挡一次）。
                 */
                override fun skipNext() {
                    val pl = playlist ?: return
                    val next = pl.currentIndex + 1
                    if (next !in pl.items.indices) return
                    val item = pl.items[next]
                    mainHandler.post { onPickEpisode(item.fid, item.name) }
                }

                override fun skipPrevious() {
                    val pl = playlist ?: return
                    val prev = pl.currentIndex - 1
                    if (prev !in pl.items.indices) return
                    val item = pl.items[prev]
                    mainHandler.post { onPickEpisode(item.fid, item.name) }
                }
            },
            title = displayName,
            subtitle = session.resolution,
            posterPath = session.posterUrl.ifBlank {
                runCatching { posterPathOf(session.fid) }.getOrDefault("")
            },
            hasNext = (playlist?.let { it.currentIndex + 1 in it.items.indices } == true),
            hasPrev = (playlist?.let { it.currentIndex - 1 in it.items.indices } == true),
        )

        mp.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Playing -> mainHandler.post {
                    isPlaying = true
                    PlaybackBridge.update(isPlaying = true)
                }
                MediaPlayer.Event.Paused,
                MediaPlayer.Event.Stopped -> mainHandler.post {
                    isPlaying = false
                    PlaybackBridge.update(isPlaying = false)
                }

                MediaPlayer.Event.EndReached -> mainHandler.post {
                    isPlaying = false
                    /*
                     * 看完：位置和时长都按「全长」存，PlaylistPanel 据此
                     * 把这一集标成已看完、进度条拉满。
                     *
                     * ## 为什么要判 `durationMs > 0`
                     *
                     * `durationMs` 现在按 `session.fid` 分，切集后归零。
                     * 若新集极短或刚起播就 EndReached（或解码异常导致的
                     * 假 EndReached），此时 durationMs 还是 0 —— 存下去就是
                     * 「位置 0、时长 0」，等于把这一集标记成「刚开头」，
                     * 与「看完了」正好相反。
                     *
                     * 拿不到时长就干脆不存，留待下一次真实的保存。
                     */
                    if (durationMs > 0L) {
                        PlaybackProgress.save(context, session.fid, durationMs, durationMs)
                    }
                }

                MediaPlayer.Event.TimeChanged -> mainHandler.post {
                    positionMs = event.timeChanged
                    /* 进度同步给后台会话：锁屏/岛展开时的进度条读它 */
                    PlaybackBridge.update(positionMs = event.timeChanged)
                }

                MediaPlayer.Event.LengthChanged -> mainHandler.post {
                    durationMs = event.lengthChanged
                    PlaybackBridge.update(durationMs = event.lengthChanged)
                    /*
                     * 这里不再问 VLC 要字幕轨。
                     *
                     * 字幕已改由 `SubtitleCues` + Compose 渲染，
                     * VLC 那边根本没挂 `addSlave` —— 查了也永远是 0 条。
                     */
                }

                MediaPlayer.Event.Vout -> mainHandler.post {
                    /*
                     * 拿视频分辨率 —— CROP 模式算缩放比要用。
                     *
                     * `currentVideoTrack` 在第一帧渲染前是 null
                     * （轨道还没选出来），所以只有这里能可靠拿到。
                     */
                    runCatching {
                        mp.currentVideoTrack?.let { t ->
                            if (t.width > 0 && t.height > 0) {
                                videoWidth = t.width
                                videoHeight = t.height
                                /*
                                 * 打全字段 —— 画质识别要靠这些。
                                 *
                                 * VLC 的 `VideoTrack` 只有宽高/SAR/帧率/朝向，
                                 * `Track` 基类才有 codec / profile / bitrate。
                                 * 两边的字段都打出来，才能确定画质展示能写多细。
                                 */
                                android.util.Log.i(
                                    "VlcPlayer",
                                    "视频轨 ${t.width}x${t.height} " +
                                        "codec=${t.codec} orig=${t.originalCodec} " +
                                        "profile=${t.profile} level=${t.level} " +
                                        "bitrate=${t.bitrate} desc=${t.description}",
                                )
                            }
                        }
                    }
                    /*
                     * 音轨 —— 每帧渲染时同步一次。
                     *
                     * `mp.audioTracks` 给的是 `TrackDescription`（id + "Track N"），
                     * 语言和编码要从 `mp4Info.audio` 补。
                     *
                     * 按顺序对齐：VLC 的轨道 id 从 1 开始，mp4 的 audio
                     * 列表也是按 trak 顺序，两边下标差 1。
                     */
                    /*
                     * 音轨 id 列表（纯 VLC 侧信息，第一帧就可用）。
                     *
                     * 显示标签由 `mp4Info` 派生（见 audioTracks），
                     * 不在这里算 —— 探测是异步的，这里算会拿到空元数据。
                     */
                    runCatching {
                        val ids = mp.audioTracks?.filter { it.id > 0 }?.map { it.id }
                            ?: emptyList()
                        if (ids != audioIds) audioIds = ids
                        if (currentAudio < 0) currentAudio = mp.audioTrack
                    }
                    /*
                     * 内嵌字幕轨 —— 收集 + 自动启用。
                     *
                     * ## 为什么在这里做（真机证据）
                     *
                     * 起播时立刻查 `spuTracks` 拿到的是空表：
                     * VLC 先解析容器拿到时长，再去初始化字幕轨，
                     * 两者不是同一时刻。只有第一帧渲染（Vout）后
                     * 才有值。
                     *
                     * 真机日志里的 `can't get Subtitles Surface`
                     * 就是证据 —— VLC 想画字幕，但我们没给它
                     * 字幕轨的启用信号。
                     *
                     * ## 自动启用的优先级
                     *
                     * 有外挂字幕时不启用内嵌 —— 外挂走 Compose 渲染，
                     * 能缩放不变形、能调字号位置，体验明显更好。
                     * 只有「没有外挂」时才退回内嵌。
                     */
                    runCatching {
                        val tracks = mp.spuTracks
                            ?.filter { it.id >= 0 }
                            ?.map { it.id to it.name }
                            ?: emptyList()

                        if (tracks.isNotEmpty() && tracks != embeddedSubs) {
                            embeddedSubs = tracks
                            android.util.Log.i(
                                "VlcPlayer",
                                "内嵌字幕轨 ${tracks.size} 条: " +
                                    tracks.joinToString { "${it.first}=${it.second}" },
                            )
                        }

                        /*
                         * 恢复内嵌字幕轨（独立判断，不在上面的 if 里）。
                         *
                         * ## 为什么必须拆出来（真机 bug）
                         *
                         * 早先这段写在 `tracks != embeddedSubs` 里面，
                         * 结果重建播放器后 `embeddedSubs` 还是旧值，
                         * 条件不成立、恢复逻辑**根本不执行** ——
                         * 用户改个字幕字号，字幕就没了。
                         *
                         * 现在只要「该有内嵌字幕」而「VLC 那边是关的」，
                         * 就重新启用，与列表是否变化无关。
                         *
                         * ## 优先按记忆的轨道名
                         *
                         * 用户上次选了「简中」，这一集也自动选简中，
                         * 而不是退回第一条英文。名字匹配失败才用第一条。
                         */
                        if (tracks.isNotEmpty() &&
                            session.subtitles.isEmpty() &&
                            mp.spuTrack < 0
                        ) {
                            val remembered = SubtitlePrefs.embeddedTrackName(context)
                            val target = tracks.firstOrNull { it.second == remembered }
                                ?: tracks.firstOrNull()

                            if (target != null) {
                                val ok = mp.setSpuTrack(target.first)
                                if (ok) {
                                    embeddedSubId = target.first
                                    // 同步记忆的延迟
                                    mp.spuDelay = subtitleDelayMs * 1000L
                                    android.util.Log.i(
                                        "VlcPlayer",
                                        "启用内嵌字幕 ${target.first}=${target.second}" +
                                            "（记忆=${remembered ?: "无"}，" +
                                            "延迟=${subtitleDelayMs}ms）",
                                    )
                                }
                            }
                        }
                }
                }

                MediaPlayer.Event.EncounteredError -> mainHandler.post {
                    /*
                     * 把已知上下文一起打出来。
                     *
                     * VLC 的 Java 事件不带原因，真正的失败信息在
                     * native 侧。但至少要知道当时用的什么 url、
                     * 字幕挂了几条 —— 这些是我们能控的变量。
                     */
                    android.util.Log.e(
                        "VlcPlayer",
                        // 脱敏：WebDAV 的 Basic Auth 内嵌在 URL 里，不能打进日志
                        "播放出错 url=${session.mediaUrl.replace(Regex("//[^/@]+@"), "//***@").take(200)} " +
                            "字幕=${session.subtitles.size} " +
                            "spuTrack=${mp.spuTrack}",
                    )
                    errorText = "VLC 播放出错"
                }
            }
        }

        onDispose {
            /*
             * 保存「这一集」的进度。
             *
             * ## 为什么显式取到局部变量
             *
             * `session` 是函数参数，每次重组是新值。理论上这个 lambda
             * 捕获的是 effect 创建那次的值（旧集 = 正确）。但这是
             * **Compose 闭包捕获的隐性语义**，一旦哪天这里被改成
             * 读别处的状态就会悄悄写错集。
             *
             * 显式固定下来，让「保存的是哪一集」变成读代码就能确定的事。
             */
            val savedFid = session.fid
            val savedPos = positionMs
            val savedDur = durationMs
            runCatching { PlaybackProgress.save(context, savedFid, savedPos, savedDur) }
            /*
             * 顺序：先 stop 再 release。
             *
             * 不 detachViews —— VLCVideoLayout 自己会在视图销毁时解绑，
             * 我们插手反而和它的生命周期打架（抛 already attached /
             * not attached 之类的异常）。
             */
            runCatching { mp.stop() }
            runCatching { mp.release() }
            player = null
            /* 断开后台控制桥：服务据此收通知、结束前台态 */
            PlaybackBridge.detach()
        }
    }

    /*
     * 起播。
     *
     * ## 起播条件：视频 TextureView 已就绪
     *
     * 必须等 `videoView` 的 SurfaceTexture 可用 —— 否则 VLC 解码了
     * 却没地方输出，报 `Opaque Vout request failed`，表现为
     * 时间在走、画面全黑。
     *
     * ## 为什么用 started 标记
     *
     * `LaunchedEffect` 的 key 会多次变化（player 赋值、视图赋值），
     * effect 因此会跑多轮。真机日志里能直接看到后果：
     *
     *   已起播 代理=http://127.0.0.1:44287/media.mp4   ← 第一轮
     *   已起播 代理=http://127.0.0.1:44287/media.mp4   ← 第二轮，重复
     *
     * 两个播放器抢同一个代理连接，VLC 那边就报 connection failure。
     * 用一个标记把起播锁成一次。
     */
    var started by remember(session.mediaUrl, decoderEpoch) { mutableStateOf(false) }

    /*
     * 续播位置（毫秒）。
     *
     * 进播放页时读一次，之后不再变 —— 起播只发生一次，
     * 中途改它没有意义。
     *
     * 两个边界要处理：
     *   · 太靠前（< 10 秒）→ 当没看过，从头开始
     *   · 太靠后（> 95%）→ 当看完了，从头开始
     * 否则会出现「点开就剩 30 秒」或者「点开直接跳结尾」。
     */
    val resumeMs = remember(session.mediaUrl, decoderEpoch) {
        /*
         * 切换解码模式时（epoch > 0）从**当前播放位置**续播。
         *
         * ## 为什么不重新读 PlaybackProgress
         *
         * 那是「上次退出时的位置」，而切换解码是同一场观看的中间动作。
         * 用户看到 1:22，切个软解却跳回 1:16，体感是"进度回滚了"。
         *
         * 所以：首播读存档，重建读内存里的 positionMs。
         */
        if (decoderEpoch > 0 && positionMs > 10_000L) {
            android.util.Log.i("VlcPlayer", "重建续播 ${positionMs / 1000} 秒")
            positionMs
        } else {
            val saved = PlaybackProgress.positionOf(context, session.fid)
            if (saved <= 10_000L) {
                0L
            } else {
                android.util.Log.i("VlcPlayer", "续播位置 ${saved / 1000} 秒")
                saved
            }
        }
    }

    LaunchedEffect(player, videoLayout) {
        val mp = player ?: return@LaunchedEffect
        videoLayout ?: return@LaunchedEffect
        if (started) return@LaunchedEffect

        /*
         * 等代理就绪。
         *
         * `proxy.localUrl` 依赖端口，而端口在 `start()` 里才由系统分配 ——
         * 早取会拿到 `http://127.0.0.1:0/media.mp4`，VLC 直接连不上。
         */
        var waited = 0
        while (proxy != null && proxy.port == 0 && waited < 3000) {
            kotlinx.coroutines.delay(50)
            waited += 50
        }
        /*
         * 直连源（WebDAV/SMB）不需要本地代理。
         * 只有走代理的夸克才检查端口就绪。
         */
        if (proxy != null && proxy.port == 0) {
            errorText = "本地代理启动失败"
            android.util.Log.e("VlcPlayer", "代理端口未就绪，放弃起播")
            return@LaunchedEffect
        }

        started = true

        val request = VlcPlayRequest(
            /*
             * 直连源用 session.mediaUrl（http(s)/smb://）；
             * 夸克走本地代理，cookie 由代理补上 —— 绕开 VLC 3.x
             * 传不出长 header 的限制。
             */
            url = proxy?.localUrl ?: playableUrl,
            fileDescriptor = contentFd?.fileDescriptor,
            headers = session.directHeaders,   // 直连源自带的 header（如 WebDAV Basic Auth）
            /*
             * **不把字幕交给 VLC。**
             *
             * 真机验证：`VLCVideoLayout` 只有 1 块 SurfaceView，
             * VLC 的字幕和视频画在同一层 —— 缩放视频时字幕跟着动。
             *
             * 现在字幕由 `SubtitleCues` + Compose 自己画，
             * 给 VLC 传空列表，让它别再渲染一遍（否则会重影）。
             */
            subtitles = emptyList(),
            /*
             * 续播位置。
             *
             * `PlaybackProgress.save` 每 5 秒落一次盘，这里读回来。
             * 传毫秒，`VlcMediaFactory` 会转成 `:start-time` 秒给 VLC。
             */
            startMs = resumeMs,
            decoderMode = decoderMode,
            /*
             * 内嵌字幕的渲染参数。
             *
             * 外挂字幕走 Compose，这两项对它无效 —— 但也不冲突，
             * 因为外挂开着时内嵌轨是关的。
             */
            subtitleScale = SubtitlePrefs.embeddedScaleOf(subtitleStep),
            subtitleMarginRatio = subtitlePos,
        )
        val media = VlcMediaFactory.create(
            VlcEngine.get(
                context = context,
                subtitleScale = SubtitlePrefs.embeddedScaleOf(subtitleStep),
                subtitleMarginRatio = subtitlePos,
            ),
            request,
        )
        mp.media = media
        /*
         * **不要 release 这个 Media。**
         *
         * ## 踩过的坑（真机）
         *
         * 早先照 Media3 的习惯，setMedia 之后立刻 `media.release()`，
         * 结果字幕全丢 —— VLC 认到 0 条 spu 轨道：
         *
         *   挂字幕[1] xxx.ass → file:///.../xxx.srt
         *   挂字幕[2] xxx.srt → file:///.../xxx.srt
         *   （之后没有任何字幕轨日志）
         *
         * 原因：`addSlave` 把字幕挂在 **Media 对象**上，不是挂在
         * MediaPlayer 上。Media release 之后，它内部的 slave 列表
         * 跟着销毁，播放器再去读就什么也没有。
         *
         * 而且 VLC 对此**完全静默** —— 不报错、不打日志，
         * 只是字幕不出现。这类问题只能靠"轨道数量"来验。
         *
         * 正确做法：Media 的生命周期交给 MediaPlayer 管理
         * （`setMedia` 会持有引用），我们自己不主动释放。
         * 真正该 release 的时机是 `MediaPlayer.release()` 之后。
         */
        mp.play()
        android.util.Log.i(
            "VlcPlayer",
            "已起播 直连=${session.directPlay} 代理=${proxy?.localUrl ?: "无"} " +
                "实传=${(proxy?.localUrl ?: playableUrl).take(80)} " +
                "上游=${session.mediaUrl.replace(Regex("//[^/@]+@"), "//***@").take(80)}",
        )
    }

    /**
     * 可选字幕全集：原有外挂轨 + AI 优化产物（有才加）。
     *
     * 用派生状态而不是把 aiSub 塞进 session —— session 是 remember 的
     * 不可变数据，改它得重建播放会话，代价太大。
     */
    val allSubs = remember(session.mediaUrl, aiSubPath) {
        val base = session.subtitles
        val ai = aiSubPath
        if (ai.isNullOrBlank()) base
        else base + SubtitleTrack(
            name = "AI 优化后",
            url = "file://$ai",
            mimeType = "text/vtt",
            language = "zh",
        )
    }

    /**
     * 启动 AI 优化。
     *
     * 源优先级：**外挂字幕**（直接读文件）→ 否则**内嵌字幕**（先按 MP4
     * 样本表提取成 VTT，再走同一条优化路径）。
     *
     * 反复点永远基于原文，不取已优化的那份 —— 否则改两轮会越改越偏。
     */
    val aiScope = rememberCoroutineScope()
    fun startAiPolish() {
        if (aiPolishing) return
        val ai = AiConfig(context)
        if (!ai.isReady) {
            aiError = "先在设置页配好 AI（地址、Key、模型）"
            return
        }
        val external = session.subtitles.firstOrNull()
        if (external == null && embeddedSubs.isEmpty()) {
            aiError = "这一集没有可优化的字幕"
            return
        }
        aiPolishing = true
        aiError = null
        aiProgressText = "准备中…"
        aiScope.launch {
            /* 内嵌字幕先提取成文件，之后和外挂走同一条路 */
            var sourcePath = external?.url.orEmpty()
            if (external == null) {
                val cacheDir = java.io.File(context.cacheDir, "ai-subs")
                val extracted = SubtitlePolishService.extractEmbedded(
                    session = session,
                    cacheDir = cacheDir,
                    onStage = { stage -> aiProgressText = stage },
                )
                val pair = extracted.getOrNull()
                if (pair == null) {
                    aiPolishing = false
                    aiError = extracted.exceptionOrNull()?.message ?: "内嵌字幕提取失败"
                    return@launch
                }
                sourcePath = "file://${pair.first}"
            }

            val outcome = SubtitlePolishService.polish(
                context = context,
                rawPath = sourcePath,
                ai = ai,
                cacheDir = java.io.File(context.cacheDir, "ai-subs"),
                /* 按 fid 命名：重播这一集时能直接命中 */
                outputStem = "ai-${session.fid}",
                onProgress = { done, total ->
                    aiProgressText = "优化中 $done/$total 条"
                },
                onBatch = { info ->
                    val bits = mutableListOf("第 ${info.index}/${info.total} 批")
                    if (info.changed > 0) bits.add("改 ${info.changed}")
                    if (info.skipped > 0) bits.add("删 ${info.skipped}")
                    if (info.failed > 0) bits.add("失败 ${info.failed}")
                    aiProgressText = bits.joinToString(" · ")
                },
            )
            aiPolishing = false
            if (outcome.ok) {
                aiSubPath = outcome.vttPath
                aiProgressText = ""
                /*
                 * 不自动切轨 —— 换字幕是用户的决定，不是我们的。
                 * 新轨已经出现在字幕面板里（「AI 优化后」），
                 * 这里只弹一个不打断播放的气泡告诉他可以切了。
                 */
                aiDoneBubble = true
                aiScope.launch {
                    kotlinx.coroutines.delay(2600)
                    aiDoneBubble = false
                }
            } else {
                aiError = outcome.error.ifBlank { "优化失败" }
            }
        }
    }

    /*
     * 加载字幕内容。
     *
     * 只读文件、不碰 VLC —— `addSlave` 那条路已经不用了
     * （见 `cues` 的注释）。
     *
     * 进页面时默认选第一条有内容的字幕。
     */
    LaunchedEffect(session.mediaUrl, subtitleIndex, aiSubPath) {
        if (subtitleIndex < 0 || subtitleIndex >= allSubs.size) {
            cues = emptyList()
            cueText = null
            return@LaunchedEffect
        }
        val track = allSubs[subtitleIndex]
        cues = withContext(Dispatchers.IO) { SubtitleCues.load(track.url) }
        android.util.Log.i(
            "VlcPlayer",
            "字幕「${track.name}」解析到 ${cues.size} 条",
        )
    }

    /*
     * 按播放位置取当前字幕。
     *
     * 250ms 轮一次 —— 字幕粒度本来就在秒级，这个频率足够，
     * 又不会像每帧计算那样白烧 CPU。
     */
    LaunchedEffect(cues, subtitleDelayMs) {
        if (cues.isEmpty()) {
            cueText = null
            return@LaunchedEffect
        }
        while (true) {
            val pos = positionMs - subtitleDelayMs
            val c = SubtitleCues.cueAt(cues, pos)
            val next = c?.text
            if (next != cueText) cueText = next
            kotlinx.coroutines.delay(250)
        }
    }

    /*
     * 控制栏 5 秒自动隐藏。
     *
     * ## 为什么需要
     *
     * 控制栏一直挂着会挡住画面（尤其是全屏看电影时）。
     * 主流播放器都是「操作完几秒自动收起」。
     *
     * ## 为什么用 LaunchedEffect(showControls)
     *
     * 每次 `showControls` 变成 true 时重新计时 —— 用户点一下
     * 屏幕、拖一下进度条，计时都从头开始，不会「刚拖完就消失」。
     *
     * 5 秒是主流取值（Netflix/B站/YouTube 播放器都在 3~5 秒）。
     */
    LaunchedEffect(showControls) {
        if (showControls) {
            kotlinx.coroutines.delay(PlayerConfig.controlBarHideMs)
            showControls = false
        }
    }

    /*
     * 锁定后解锁提示 3 秒自动隐藏。
     *
     * 和上面控制栏那套是**两套独立计时**：锁定时控制栏根本不出现，
     * 只有这个圆形按钮会亮 3 秒。用 `lockHintTick` 当 key 而不是
     * `lockHintVisible` —— 连续点击时后者一直是 true，不会重启计时。
     */
    LaunchedEffect(lockHintTick) {
        if (lockHintVisible) {
            kotlinx.coroutines.delay(3000)
            lockHintVisible = false
        }
    }

    /*
     * 进度轮询。
     *
     * VLC 的 TimeChanged 事件在部分版本里不按固定频率发，
     * 单纯依赖它会让进度条一顿一顿的。额外每秒读一次，
     * 保证拖动条平滑。
     *
     * ## 顺便存进度（关键）
     *
     * 早先只在 `onDispose` 存，而 `onDispose` 只在**正常离开页面**
     * 时执行 —— 用户切后台被系统杀、强杀进程、崩溃，全都存不上。
     *
     * 真机表现：进度永远停在第一次存下的那个值，每次进来都从
     * 那里开始（我们踩到的就是卡在 2:41）。
     *
     * 改成每 5 秒落一次盘。代价是一次 SharedPreferences.apply()
     * （内存写 + 异步落盘，可忽略），换来的是「杀进程也不丢进度」。
     */
    LaunchedEffect(player) {
        /*
         * 把「这一集是谁」在协程启动时就固定下来。
         *
         * ## 为什么不能实时读 `session.fid`
         *
         * 切集时 `session` 参数先变、`player` 后变（要等 DisposableEffect
         * 先 dispose 旧的）。在那个空档里，这个协程可能还在跑最后一轮 ——
         * 此时读 `session.fid` 会拿到**新集**，而 `it.time` 是**旧集的
         * 播放位置**。一存就是「新集 fid + 旧集位置」，
         * 把从没看过的集污染成「看到一半」。
         *
         * 这正是「切到没看过的集，进度却和上一集一样」的成因之一。
         *
         * 协程启动时捕获，之后全程用它，无论 session 怎么变都不会写错。
         */
        val fidOfThisRun = session.fid
        var sinceLastSave = 0L
        while (player != null) {
            player?.let {
                val p = it.time
                if (p > 0) positionMs = p
                if (durationMs <= 0L) {
                    val d = it.length
                    if (d > 0) durationMs = d
                }

                // 每 5 秒存一次（500ms × 10）
                if (p > 0) {
                    sinceLastSave += 500
                    if (sinceLastSave >= 5_000) {
                        sinceLastSave = 0
                        PlaybackProgress.save(context, fidOfThisRun, p, durationMs)
                    }
                }
            }
            kotlinx.coroutines.delay(500)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {

        // ---------------------------------------------------------- 面板容器
        /*
         * 面板注册表（借鉴 DSH 的插件哲学）。
         *
         * ## 加一个面板 = 往这个列表追加一项
         *
         * 每个面板自带「按钮长什么样」和「内容长什么样」，
         * 主界面只负责遍历渲染和按 id 挂载 —— 不需要知道
         * 面板内部有任何状态。
         *
         * 所以新增播放列表、弹幕设置之类的面板时，
         * 不用改这里之外任何一行代码。
         *
         * ## 为什么 content 用 lambda 而不是 early-return
         *
         * 面板都带大量闭包捕获（当前值 + 回调）。写成 lambda
         * 让它们在列表构建时才求值，重组时自然拿到最新状态。
         */
        val panels = listOf(
            // ---- 画质 ----
            PlayerPanel(
                id = "quality",
                slot = PanelSlot.LEADING,
                button = {
                    val v = mp4Info?.video
                    if (v?.hdr == Mp4Probe.HdrType.DOLBY_VISION) {
                        /*
                         * 杜比视界：用双 D 标识替代分辨率文字。
                         *
                         * 4K 的 DV 片源只写 "4K" 会丢掉最关键的信息 ——
                         * 用户看不出这台机器正在用杜比解码器出画。
                         * 而且 DV 片源必然高分辨率，"4K" 是多余的那半句。
                         *
                         * 标识用 Canvas 矢量画，不引位图：清晰度随屏幕
                         * 自适应，颜色跟随控制栏文字色，也省掉版权素材。
                         */
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clickable {
                                    openPanel = if (openPanel == "quality") null else "quality"
                                }
                                .padding(start = 4.dp, end = 8.dp),
                        ) {
                            DolbyVisionMark(
                                color = Color(0xFFE8EDF7),
                                // 与右侧两行文字的总高对齐，视觉上是一整块
                                markHeight = (14 * PlayerConfig.controlBarScale).dp,
                            )
                            Spacer(Modifier.width(4.dp))
                            /*
                             * 两行小字。
                             *
                             * 竖屏控制栏宽度有限，单行 "Dolby Vision"
                             * 会把暂停键挤出可视区。显式换行比依赖宽度
                             * 自动折行更可控；两行总高
                             * （2 × 8sp，行高 7sp）与旁边双 D 标（14dp）
                             * 基本齐平，整体看是一个紧凑的标识块。
                             */
                            Text(
                                text = "Dolby\nVision",
                                color = Color(0xFFE8EDF7),
                                fontSize = (8 * PlayerConfig.controlBarScale).sp,
                                lineHeight = (7 * PlayerConfig.controlBarScale).sp,
                                maxLines = 2,
                                /*
                                 * 固定宽度：给两行文字留出确定的空间，
                                 * 避免在单词内部折断（"Dolby" → "Dol by"）。
                                 * "Vision" 在 8sp 下约 24dp，34dp 足够。
                                 */
                                modifier = Modifier.width(
                                    (34 * PlayerConfig.controlBarScale).dp
                                ),
                            )
                        }
                    } else if (v != null && v.hdr != Mp4Probe.HdrType.SDR) {
                        /*
                         * HDR10 / HDR10+ / HLG。
                         *
                         * 这三种没有杜比那样的统一图形标识（HDR10+ 有自己的
                         * 徽标，但 HDR10/HLG 就是文字），所以用琥珀色 + 半粗
                         * 加粗区分，比分辨率更能说明画质。
                         *
                         * 触发前提是容器写了 `Colour`（MKV）或 `colr`（MP4）。
                         * 网盘里目前没找到真 HDR 片源 —— 抓过 SPS 确认
                         * AMZN 那个 2160p 是 8bit Main profile 的 SDR，
                         * 不是 HDR10。这条分支是就位状态，有片源就会亮。
                         */
                        Text(
                            text = v.hdr.label,
                            color = Color(0xFFFFC107),
                            /*
                             * 字号压到 9sp：HDR10 / HDR10+ / HLG 这些
                             * 标识是**关键信息，不允许省略**（不能出现
                             * "HDR…"）。靠小字号保证竖屏也放得下，
                             * 而不是靠 ellipsis 截断。
                             */
                            fontSize = (9 * PlayerConfig.controlBarScale).sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            modifier = Modifier
                                .clickable {
                                    openPanel = if (openPanel == "quality") null else "quality"
                                }
                                .padding(start = 4.dp, end = 8.dp),
                        )
                    } else {
                        Text(
                            text = run {
                                val w = v?.width ?: videoWidth
                                when {
                                    w >= 3800 -> "4K"
                                    w >= 2500 -> "2K"
                                    w >= 1900 -> "1080P"
                                    w >= 1200 -> "720P"
                                    w > 0 -> "${w}P"
                                    else -> "画质"
                                }
                            },
                            color = Color(0xFFE8EDF7),
                            fontSize = (13 * PlayerConfig.controlBarScale).sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .clickable {
                                    openPanel = if (openPanel == "quality") null else "quality"
                                }
                                .padding(
                                    start = 4.dp * PlayerConfig.controlBarScale,
                                    end = 8.dp * PlayerConfig.controlBarScale,
                                ),
                        )
                    }
                },
                content = {
                    QualityDrawer(
                        video = mp4Info?.video,
                        vlcWidth = videoWidth,
                        vlcHeight = videoHeight,
                        bitrate = videoBitrate,
                        caps = caps,
                        decoderMode = decoderMode,
                        decoderNotice = decoderNotice,
                        hardwareAvailable = hardwareAvailable,
                        doviBlocksSoftware = isDoviSource,
                        audioTracks = audioTracks,
                        currentAudio = currentAudio,
                        onDecoder = { mode ->
                            /*
                             * 切解码模式 = 重建播放器。
                             *
                             * VLC 的解码模块是 Media 的选项，只在打开媒体时
                             * 读一次，没法热切。这里记住用户选择 + 递增 epoch，
                             * `DisposableEffect` 的 key 变化就会重建。
                             *
                             * ## 杜比视界不许切软解
                             *
                             * 这里必须拦一道：上面「DV 强制硬解」只发生在
                             * 进页面时算一次，用户从抽屉里直接改档位会绕过它 ——
                             * 结果是画面一片偏色（Profile 5 尤其明显）。
                             * 拒绝并把原因说清楚，别让用户以为是播放器的锅。
                             */
                            if (isDoviSource && mode == DecoderMode.SOFTWARE) {
                                decoderNotice =
                                    "杜比视界没有软解实现（色彩空间靠硬件还原），已保持硬解"
                            } else if (mode != decoderMode) {
                                DecoderPreference.save(context, mode)
                                decoderMode = mode
                                decoderNotice = null
                                decoderEpoch++
                                android.util.Log.i("VlcPlayer", "用户切到 ${mode.label}，重建播放器")
                            }
                            openPanel = null
                        },
                        onAudio = { id ->
                            player?.setAudioTrack(id)
                            currentAudio = id
                            openPanel = null
                        },
                        onDismiss = { openPanel = null },
                        fullscreen = isFullscreen,
                    )
                },
            ),

            // ---- 字幕 ----
            PlayerPanel(
                id = "subtitle",
                button = {
                    /*
                     * 图标按 `controlBarScale` 放大。
                     *
                     * IconButton 不传 size 时是 48dp 容器 + 24dp 图标。
                     * 放大后容器跟着到 60dp —— 不是严格的 72dp，
                     * 因为容器只是**触摸区**，再大就把控制栏撑太高，
                     * 而视觉上的主要是图标本身。
                     *
                     * 60dp 仍远大于 Android 推荐的 48dp 最小触摸目标，
                     * 躺着单手点也不会点空。
                     */
                    val scale = PlayerConfig.controlBarScale
                    /*
                     * 字幕按钮外面套一层 Box：AI 优化完成时在按钮**上方**
                     * 浮一块小气泡。
                     *
                     * 用 offset 而不是加进 Column —— offset 不参与测量，
                     * 气泡出现不会把控制栏顶高，画面不跳。
                     */
                    Box {
                        IconButton(
                            onClick = {
                                openPanel = if (openPanel == "subtitle") null else "subtitle"
                            },
                            modifier = Modifier
                                .width((48 * scale).dp)
                                .height(44.dp),
                        ) {
                            Icon(
                                Icons.Filled.ClosedCaption,
                                "字幕",
                                tint = if (subtitleIndex >= 0 || embeddedSubId >= 0) {
                                    overlayAccent()
                                } else {
                                    Color.White
                                },
                                modifier = Modifier.size((24 * scale).dp),
                            )
                        }
                        if (aiDoneBubble) {
                            androidx.compose.material3.Surface(
                                color = Color(0xCC1A1D24),
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .offset(y = (-34).dp)
                                    .widthIn(max = 190.dp),
                            ) {
                                Text(
                                    text = "AI 字幕已就绪，点字幕切换",
                                    color = Color(0xFFE8EDF7),
                                    fontSize = 11.sp,
                                    maxLines = 2,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                },
                content = {
                    VlcSubtitleMenu(
                        /*
                         * 轨道列表直接来自 `session.subtitles`。
                         *
                         * 值用「下标 + 1」保持和 `subtitleIndex` 的换算一致
                         * （`onPick` 里减 1 还原）。
                         */
                        /*
                         * 两类字幕合并成一个列表。
                         *
                         * ## 为什么合并
                         *
                         * 用户不关心字幕是外挂还是内嵌，他只想「选一个字幕」。
                         * 分两个菜单是让用户替我们区分实现细节。
                         *
                         * ## id 编码
                         *
                         * 外挂：`下标 + 1`（正数，1..N）
                         * 内嵌：`-2 - 下标`（负数，-2, -3, ...）
                         *
                         * 用正负号区分来源，`onPick` 里按符号还原。
                         * -1 留给「关闭」，所以内嵌从 -2 起。
                         */
                        tracks = buildList {
                            /* 用 allSubs：AI 优化产物也在这份列表里 */
                            allSubs.forEachIndexed { i, t ->
                                add((i + 1) to t.name)
                            }
                            embeddedSubs.forEachIndexed { i, e ->
                                add((-2 - i) to "内嵌 · ${e.second}")
                            }
                        },
                        current = when {
                            subtitleIndex >= 0 -> subtitleIndex + 1
                            embeddedSubId >= 0 -> {
                                val i = embeddedSubs.indexOfFirst { it.first == embeddedSubId }
                                if (i >= 0) -2 - i else -1
                            }
                            else -> -1
                        },
                        /*
                         * AI 优化入口只在两个前提同时成立时出现：
                         *   1. 当前源是夸克（内嵌字幕提取依赖它转码流里的字幕轨）
                         *   2. 有字幕可优化（外挂文件，或容器内嵌轨）
                         */
                        aiEnabled = session.sourceId == SourceRegistry.QUARK_ID &&
                            (session.subtitles.isNotEmpty() || embeddedSubs.isNotEmpty()),
                        aiPolishing = aiPolishing,
                        aiStatus = aiProgressText,
                        aiError = aiError,
                        hasAiSub = !aiSubPath.isNullOrBlank(),
                        onAiPolish = { startAiPolish() },
                        scaleStep = subtitleStep,
                        onScale = { step ->
                            subtitleStep = step
                            // 立刻落盘 —— 用户调完就走，不能指望 onDispose
                            SubtitlePrefs.saveScaleStep(context, step)
                            /*
                             * 内嵌字幕要重建**引擎**才生效。
                             *
                             * ## 为什么（真机验证的引擎限制）
                             *
                             * 外挂字幕走 Compose，`Text(fontSize=...)`
                             * 改状态立刻重组，无需重建。
                             *
                             * 内嵌字幕由 VLC 渲染，字号是
                             * `--sub-text-scale` —— 这是 **LibVLC 全局选项**，
                             * 不是 Media 选项。
                             *
                             * 早先试过 `media.addOption(":sub-text-scale=...")`，
                             * 日志确认选项进了 Media，但画面毫无变化：
                             * VLC 在初始化字幕渲染器时读全局配置，
                             * 不看 media 的选项表。
                             *
                             * 所以只能重建引擎（`VlcEngine.get` 比对参数后
                             * 自动重建），代价是几百毫秒的闪动。
                             *
                             * 只在「当前确实用内嵌字幕」时重建：
                             * 外挂场景下重建是白费。
                             */
                            if (embeddedSubId >= 0) {
                                decoderEpoch++
                                android.util.Log.i(
                                    "VlcPlayer",
                                    "内嵌字幕字号档 $step → 重建引擎",
                                )
                            }
                        },
                        position = subtitlePos,
                        onPosition = { v ->
                            subtitlePos = v
                            SubtitlePrefs.savePosition(context, v)
                            // 同上：位置也是 Media 选项（`:sub-margin`）
                            if (embeddedSubId >= 0) {
                                decoderEpoch++
                                android.util.Log.i(
                                    "VlcPlayer",
                                    "内嵌字幕位置 ${v} → 重建播放器",
                                )
                            }
                        },
                        delayMs = subtitleDelayMs,
                        fullscreen = isFullscreen,
                        onPick = { id ->
                            /*
                             * 按 id 的符号分流：
                             *
                             *   id > 0  → 外挂字幕（Compose 渲染）
                             *   id <= -2 → 内嵌字幕（VLC 渲染）
                             *   id == -1 → 关闭
                             *
                             * 关掉另一类 —— 两套渲染同时开着会重影。
                             */
                            if (id >= 1) {
                                // 外挂
                                val idx = id - 1
                                /*
                                 * 边界要用 **allSubs**，不能用 session.subtitles。
                                 *
                                 * AI 优化产物的下标正好等于 session.subtitles.size，
                                 * 拿旧边界判断会判定越界、把它设成 -1（= 关闭）——
                                 * 表现就是「AI 优化后」在列表里点不动。
                                 */
                                subtitleIndex = if (idx in allSubs.indices) idx else -1
                                // 关掉内嵌，避免重影
                                if (embeddedSubId >= 0) {
                                    player?.setSpuTrack(-1)
                                    embeddedSubId = -1
                                }
                            } else if (id <= -2) {
                                // 内嵌
                                val idx = -2 - id
                                val track = embeddedSubs.getOrNull(idx)
                                if (track != null) {
                                    player?.setSpuTrack(track.first)
                                    embeddedSubId = track.first
                                    // 关掉外挂层
                                    subtitleIndex = -1
                                    /*
                                     * 记住这次的选择（按名字，不按 id）。
                                     *
                                     * 下一集自动启用同名字幕 —— 用户不用
                                     * 每集都重新选「简中」。
                                     */
                                    SubtitlePrefs.saveEmbeddedTrackName(context, track.second)
                                    android.util.Log.i(
                                        "VlcPlayer",
                                        "记忆内嵌字幕 ${track.second}",
                                    )
                                }
                            } else {
                                // 关闭全部
                                subtitleIndex = -1
                                player?.setSpuTrack(-1)
                                embeddedSubId = -1
                                // 明确关闭也要记住，否则下一集又会自动开
                                SubtitlePrefs.saveEmbeddedTrackName(context, null)
                            }
                            openPanel = null
                        },
                        onDelay = { deltaMs ->
                            /*
                             * 字幕延时由我们自己的显示层负责。
                             *
                             * 早先调 `mp.spuDelay`，那是 VLC 内部渲染用的；
                             * 我们不再走 VLC 渲染，调它没意义。
                             */
                            subtitleDelayMs += deltaMs
                            SubtitlePrefs.saveDelay(context, subtitleDelayMs)

                            /*
                             * 延迟要同时作用于两套字幕。
                             *
                             * ## 外挂
                             * Compose 层在算「当前该显示哪条 cue」时
                             * 减掉 `subtitleDelayMs`，读状态自动生效。
                             *
                             * ## 内嵌
                             * 由 VLC 渲染，只能调 `setSpuDelay`。
                             * **这个接口是运行时的**（不像字号要重建），
                             * 所以内嵌字幕调延迟是即时的。
                             *
                             * 单位：VLC 用微秒，我们用毫秒。
                             */
                            player?.spuDelay = subtitleDelayMs * 1000L

                            android.util.Log.i(
                                "VlcPlayer",
                                "字幕偏移 ${subtitleDelayMs}ms（外挂+内嵌已同步）",
                            )
                        },
                        onDismiss = { openPanel = null },
                    )
                },
            ),
            // ---- 播放列表 ----
            PlayerPanel(
                id = "playlist",
                button = {
                    /*
                     * 只有一个视频时不显示按钮。
                     *
                     * 没有兄弟集可切，放个按钮在那儿点了没反应是噪音。
                     * 加载中也先不显示，避免闪一下又消失。
                     */
                    val pl = playlist
                    if (pl != null && !pl.isTrivial) {
                        Text(
                            text = "选集",
                            color = Color(0xFFE8EDF7),
                            fontSize = (13 * PlayerConfig.controlBarScale).sp,
                            modifier = Modifier
                                .clickable {
                                    openPanel =
                                        if (openPanel == "playlist") null else "playlist"
                                }
                                .padding(
                                    horizontal = 8.dp * PlayerConfig.controlBarScale,
                                    vertical = 6.dp * PlayerConfig.controlBarScale,
                                ),
                        )
                    }
                },
                content = {
                    PlaylistPanel(
                        playlist = playlist,
                        loading = playlistLoading,
                        onPick = { item ->
                            openPanel = null
                            onPickEpisode(item.fid, item.name)
                        },
                        onDismiss = { openPanel = null },
                        fullscreen = isFullscreen,
                    )
                },
            ),
        )

        /*
         * 挂载当前展开的面板。
         *
         * 只按 id 找 —— 没找到就什么都不渲染（openPanel 为 null
         * 或指向一个已不存在的面板时，天然安全）。
         */
        // ---------------------------------------------------------- 视频画面
        /*
         * 用 VLCVideoLayout。
         *
         * ## 为什么退回它（试过 TextureView，失败）
         *
         * 自建 `FrameLayout + 两块 TextureView` 的方案在
         * `attachViews()` 处报 `invalid state`，即使：
         *   · `setSubtitlesView` / `setVideoView` 都返回成功
         *   · 两块 TextureView 的 `surfaceTexture` 都非 null
         *
         * 反编译 `SurfaceHelper.attach()` 看到它有三分支：
         *   mSurfaceView / mTextureView / mSurface，都不是就抛
         *   `IllegalStateException`。
         *
         * 我们的 helper 明明有 mTextureView，所以异常来自
         * `attachTextureView()` 内部 —— 那里面还有额外的状态检查，
         * 继续追下去成本高于收益。
         *
         * ## 已知代价
         *
         * VLCVideoLayout 内部是 **SurfaceView**，带来两个问题：
         *   · 会盖住 Compose 控制栏（竖屏看不到暂停/字幕按钮）
         *   · 暂停恢复后可能丢画面
         *
         * 这两个问题记在 docs/已知问题.md，后续用独立 Overlay
         * 或换播放视图方案解决。当前优先级是**先能正常播**。
         */
        AndroidView(
            factory = { ctx ->
                val lv = org.videolan.libvlc.util.VLCVideoLayout(ctx)
                /*
                 * 必须存下来 —— 起播的 LaunchedEffect 等它。
                 *
                 * 回退版本时漏了这行，导致 `videoLayout` 永远是 null，
                 * 起播条件 `videoLayout ?: return` 直接返回，
                 * 表现是画面全黑、时间卡 00:00、连代理都没收到请求。
                 */
                videoLayout = lv

                /*
                 * CROP 模式靠这里裁掉溢出。
                 *
                 * 视频视图放大后会超出父容器边界，需要父容器
                 * 把超出的部分裁掉 —— `clipChildren` 就是这个开关。
                 */
                (lv as android.view.ViewGroup).clipChildren = true

                /*
                 * ## 持续保证视频层居中
                 *
                 * 只在 attachViews 之后设一次是不够的：真机实测
                 * **一转屏 gravity 就被重置回 -1**（画面重新贴到左上角）：
                 *
                 *   竖屏 #0 layout=1280x2772 sv=1280x720 at(0,1026) g17  ✓
                 *   横屏 #1 layout=2772x1280 sv=2276x1280 at(0,0)  g-1  ✗
                 *
                 * 根因：`ViewStub.inflate()` 生成的 LayoutParams 不带
                 * stub 上写的 `layout_gravity="center"`，尺寸是 VLC 后来
                 * 算的、位置却始终没有约束。转屏时布局重算，
                 * LayoutParams 回到默认值，居中就丢了。
                 *
                 * 挂在 OnLayoutChangeListener 上做兜底：每次布局变化都
                 * 检查一次，缺居中就补。改完 gravity 已经是 CENTER，
                 * 下一轮判定不再进入，不会无限递归。
                 */
                lv.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    runCatching {
                        val sv = findInternalVideoView(v as
                            org.videolan.libvlc.util.VLCVideoLayout)
                        val lp = sv?.layoutParams
                            as? android.widget.FrameLayout.LayoutParams
                        if (sv != null && lp != null &&
                            lp.gravity != android.view.Gravity.CENTER
                        ) {
                            lp.gravity = android.view.Gravity.CENTER
                            sv.layoutParams = lp
                        }
                    }
                }
                lv
            },
            update = { layout ->
                val mp = player ?: return@AndroidView
                if (attachedPlayer === mp) return@AndroidView

                runCatching {
                    /*
                     * attachViews(layout, displayManager, subtitles, textureView)
                     *
                     * ## 第三个参数：从 false 改回 true，因为渲染路径变了
                     *
                     * ### 以前为什么是 false
                     *
                     * 那时 VLC 走 gles2（GL 渲染），内嵌字幕由 `spu text`
                     * 的 freetype 模块直接叠在 GL 输出上，不需要字幕
                     * Surface。而传 true 会 inflate 官方布局里的
                     * `subtitles_surface_stub` —— 它声明的是 **1dp × 1dp**，
                     * 一旦参与 `VLCVideoLayout`（FrameLayout）的测量，
                     * VLC 重算视频区域后画面就偏了（真机对照：偏上、
                     * 下方黑边变大）。所以当时选 false。
                     *
                     * ### 为什么现在必须 true
                     *
                     * 杜比视界要它。DV Profile 5 的像素是 IPTPQc2，
                     * gles2 不认识，画面紫绿。正确路径是 opaque 直通
                     * （解码器直接写显示 Surface，色彩由硬件还原）。
                     * 但直通模式下 VLC 拿不到画面帧，没法把字幕混进
                     * 视频 —— 它需要一块独立的字幕 Surface 来画。
                     * 没有这块 Surface，VLC 3.0 原本会直接放弃 opaque
                     * 回退 gles2（就是紫色的来源），我们已在
                     * `modules/video_output/android/display.c` 里把
                     * 那个致命退出改成警告，并同步把 AAR 里
                     * `vlc_video_layout.xml` 的字幕 stub 从 1dp
                     * 改成 match_parent + center，让字幕层真正可用。
                     *
                     * ### 如果画面又开始偏移
                     *
                     * 先量 `layout.width/height` 与视频可见区域的差，
                     * 再确认字幕 SurfaceView 的 LayoutParams 是不是被
                     * VLC 的 Java 层改回 1dp。别急着回退参数 ——
                     * 回退等于放弃杜比视界色彩。
                     */
                    mp.attachViews(layout, null, true, false)

                    /*
                     * ## 不要动 VLC 的 scaleType（保持默认 SURFACE_BEST_FIT）
                     *
                     * 试过设成 `SURFACE_FILL`，想让 View 铺满从而「不偏移」，
                     * 结果画面**变扁**：
                     *
                     * opaque 直通模式下解码器是**直接写 Surface**的，
                     * Surface 多大就铺多满、不做比例适配。`SURFACE_FILL`
                     * 把 Surface 变成 2772×1280（2.17:1），而片源是
                     * 3840×2160（16:9），硬件就把 16:9 拉伸成 2.17:1。
                     *
                     * 所以 opaque 路径下 Surface 的宽高比**必须等于视频
                     * 宽高比** —— 这正是默认 `SURFACE_BEST_FIT` 做的：
                     * 它算出一个 2276×1280 的 View（正好 16:9），
                     * 配合布局里的 `layout_gravity="center"` 居中显示。
                     *
                     * 结论：VLC 的这套布局对 opaque 直通是对的，
                     * 画面位置/比例都交给它；我们只在 CROP 模式下
                     * 对视图做**等比**放大（见 applyCropGeometry），
                     * 不再改 scaleType。
                     */
                }.onFailure {
                    android.util.Log.e("VlcPlayer", "attachViews 失败: ${it.message}")
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        // ---------------------------------------------------------- 错误
        errorText?.let { msg ->
            Text(
                text = msg,
                color = Color(0xFFFF6B6B),
                fontSize = 14.sp,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        /*
         * 统一手势层。
         *
         * ## 为什么不能分两层（真机教训）
         *
         * 早先试过「点击层 + 缩放手层」叠两个 Box：
         *
         *   · 缩放层在下 → 双指事件被上层的 `detectTapGestures` 吃掉，捏合无反应
         *   · 缩放层在上 → `awaitEachGesture` 持有事件流，单击/双击全部失效
         *
         * 两种叠法都堵死一条路。Compose 的指针事件只能有一个仲裁者，
         * 分两层必然互抢。
         *
         * ## 所以合成一个
         *
         * 在一次 `awaitEachGesture` 里跟踪整段手势，结束时再判定：
         *
         * ```
         * 全程单指且位移 < 30px  → 单击（切控制栏）/ 双击（分区操作）
         * 曾出现 ≥2 指           → 缩放 + 平移，且不长按判定为点击
         * ```
         *
         * 这样「控制栏显示时手势仍生效」和「控制栏按钮可点」不再冲突 ——
         * 控制栏在自己的矩形内直接吃掉事件，根本不会到这里。
         *
         * ## 双击为什么要延迟 300ms
         *
         * 单击和双击共用一次按下，只能等一个双击窗口再决定是哪个。
         * 主流播放器都是这个体感，用户感知不到延迟。
         */
        val gestureScope = rememberCoroutineScope()
        var pendingSingleTap by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

        /*
         * 长按计时器。
         *
         * ## 为什么必须是独立定时器（真机反馈「不跟手」的根因）
         *
         * 早先把长按判定写在 `awaitPointerEvent()` 的循环里：
         *
         * ```kotlin
         * do {
         *     val event = awaitPointerEvent()      // ← 卡在这里等事件
         *     if (now - downAt > 500) { 触发倍速 }  // ← 手指不动就永远不执行
         * } while (...)
         * ```
         *
         * **`awaitPointerEvent()` 只在有新指针事件时才返回。**
         * 用户长按时手指是静止的 —— 系统不产生事件，循环就停在
         * 那行等着，那段超时检查根本没机会跑。
         *
         * 结果：必须等手指出现微小移动（产生事件）才触发倍速，
         * 用户感知就是「按了半天没反应，一动手才变 2x」。
         *
         * 修法：按下时用 `gestureScope.launch` 起一个独立定时器，
         * 450ms 后直接触发，完全不依赖事件流。一旦判定为滑动/多指
         * 就 cancel 掉，避免误触发。
         */
        var longPressJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(player, durationMs) {
                    var lastTapAt = 0L

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)

                        /*
                         * ## 锁定状态：独立处理，一次解决所有误触
                         *
                         * 锁屏的意义是「躺着看时碰一下不会出事」。所以锁定后
                         * 这一段**必须在所有手势判定之前**拦掉，否则：
                         *
                         * - 横滑会跳进度
                         * - 竖滑会改音量/亮度
                         * - 长按会倍速
                         * - 双击会跳 ±10 秒
                         *
                         * 光把「单击切控制栏」拦掉是不够的 —— 那些动作
                         * 走的是别的分支。
                         *
                         * 这里的做法是：只跟踪位移，抬手时位移够小就算
                         * 一次点击 → 让解锁提示亮 3 秒，然后结束。
                         */
                        if (screenLocked) {
                            var lockMoved = 0f
                            var lockLast = down.position
                            var stillDown = true
                            while (stillDown) {
                                val ev = awaitPointerEvent()
                                val ch = ev.changes.firstOrNull() ?: break
                                lockMoved += (ch.position - lockLast).getDistance()
                                lockLast = ch.position
                                stillDown = ev.changes.any { it.pressed }
                                // 吃掉事件，别让下层再处理
                                ev.changes.forEach { it.consume() }
                            }
                            if (lockMoved < PlayerConfig.tapSlopPx) {
                                lockHintVisible = true
                                lockHintTick++
                            }
                            return@awaitEachGesture
                        }

                        var maxPointers = 1
                        var totalMoved = 0f
                        var lastPos = down.position

                        /*
                         * 手势模式。
                         *
                         * 一次手势里只能二选一 —— 判定后就锁死，
                         * 避免「先横滑再竖滑」时来回跳。
                         */
                        var mode = GestureMode.UNDECIDED

                        /*
                         * 长按计时起点（保留作调试参考，判定已改由定时器做）。
                         */
                        val downAt = android.os.SystemClock.uptimeMillis()

                        /*
                         * 长按状态：用 AtomicBoolean 而不是普通 var ——
                         * 定时器协程和手势循环都要读写它，普通变量
                         * 跨协程可见性没有保证。
                         */
                        val longPressFired = java.util.concurrent.atomic.AtomicBoolean(false)

                        /*
                         * 起一个独立定时器做长按判定。
                         *
                         * 450ms 是主流播放器的取值（B站/YouTube 在 400~500ms）。
                         * 短于 350ms 容易和普通点击混淆，长于 600ms 会觉得迟钝。
                         */
                        longPressJob?.cancel()
                        longPressJob = gestureScope.launch {
                            kotlinx.coroutines.delay(PlayerConfig.longPressDelayMs)
                            longPressFired.set(true)
                            player?.let { mp ->
                                savedRate = mp.rate
                                mp.rate = PlayerConfig.longPressRate
                                boostRate = PlayerConfig.longPressRate
                                android.util.Log.i(
                                    "VlcPlayer",
                                    "长按倍速 ${PlayerConfig.longPressRate}x（计时触发）",
                                )
                            }
                        }

                        /** 横滑的起始位置和当时的播放位置。 */
                        var seekFromX = 0f
                        var seekFromPos = 0L
                        var seekTarget = 0L

                        /** 竖滑的起始位置和当时的音量/亮度。 */
                        var scrollFromY = 0f
                        var scrollBaseValue = 0f

                        do {
                            val event = awaitPointerEvent()
                            val pressedNow = event.changes.count { it.pressed }
                            if (pressedNow > maxPointers) maxPointers = pressedNow

                            val ch = event.changes.firstOrNull()
                            val dx = if (ch != null) ch.position.x - lastPos.x else 0f
                            val dy = if (ch != null) ch.position.y - lastPos.y else 0f
                            if (ch != null) {
                                totalMoved += (ch.position - lastPos).getDistance()
                                lastPos = ch.position
                            }

                            // ---- 双指：缩放 ----
                            if (pressedNow >= 2) {
                                /*
                                 * ## 双指一出现就必须掐掉长按计时器
                                 *
                                 * 冲突现象：两指捏合缩放时，画面突然跳到
                                 * 倍速，松手才恢复。
                                 *
                                 * 原因：第一根手指按下时启动了长按定时器
                                 * （见上面 `longPressJob = gestureScope.launch`），
                                 * 这个定时器**不依赖指针事件**、到点就触发。
                                 * 用户两指开始缩放后，定时器照样在 450ms
                                 * 到点把 rate 改成 `longPressRate` ——
                                 * 缩放和倍速叠在一起。
                                 *
                                 * 修法：只要这一轮事件里按下的指针数 ≥ 2，
                                 * 立刻 cancel。第二指通常在第一指之后
                                 * 100ms 内落下，远早于 450ms，所以能拦住。
                                 */
                                if (longPressJob?.isActive == true) {
                                    longPressJob?.cancel()
                                    android.util.Log.i(
                                        "VlcPlayer",
                                        "双指介入，取消长按计时"
                                    )
                                }
                                /*
                                 * 兜底：极端情况（先单指按满 450ms 触发倍速，
                                 * 之后才落下第二指）。这时定时器已经跑完，
                                 * cancel 无效，得把 rate 恢复回去。
                                 * `getAndSet(false)` 保证只执行一次。
                                 */
                                if (longPressFired.getAndSet(false)) {
                                    player?.let { mp -> mp.rate = savedRate }
                                    boostRate = 0f
                                    android.util.Log.i(
                                        "VlcPlayer",
                                        "双指介入，退出长按倍速，恢复 ${savedRate}x"
                                    )
                                }

                                mode = GestureMode.ZOOM
                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()

                                val next = (userZoom * zoomChange).coerceIn(1f, PlayerConfig.zoomMax)
                                if (next != userZoom) userZoom = next

                                if (userZoom > 1f) {
                                    userPanX += panChange.x
                                    userPanY += panChange.y
                                }
                                event.changes.forEach { it.consume() }
                                continue
                            }

                            // ---- 长按已触发：吃掉事件但不再做别的判定 ----
                            if (longPressFired.get()) {
                                /*
                                 * 长按期间保持倍速，直到松手。
                                 *
                                 * 手指轻微移动也**不取消** —— 主流的体感是
                                 * 「按住就加速，不管手稳不稳」，中途取消会
                                 * 让倍速一闪一闪的。
                                 */
                                continue
                            }

                            // ---- 单指滑动方向判定 ----
                            if (mode == GestureMode.UNDECIDED && totalMoved > PlayerConfig.directionSlopPx) {
                                /*
                                 * 一旦判定为滑动，取消长按计时器 ——
                                 * 用户是在滑，不是要加速。
                                 */
                                longPressJob?.cancel()
                                mode = if (kotlin.math.abs(lastPos.x - down.position.x) >
                                    kotlin.math.abs(lastPos.y - down.position.y)
                                ) {
                                    GestureMode.SEEK
                                } else {
                                    GestureMode.VERTICAL
                                }

                                if (mode == GestureMode.SEEK) {
                                    seekFromX = down.position.x
                                    seekFromPos = player?.time ?: positionMs
                                    seekTarget = seekFromPos
                                } else {
                                    scrollFromY = down.position.y
                                    /*
                                     * 左半屏调亮度、右半屏调音量。
                                     *
                                     * 这是播放器的通行分区，用户不用学。
                                     */
                                    scrollBaseValue = if (down.position.x < size.width / 2f) {
                                        currentBrightness
                                    } else {
                                        currentVolume.toFloat()
                                    }
                                }
                            }

                            // ---- 横滑：拖进度 ----
                            if (mode == GestureMode.SEEK && durationMs > 0) {
                                /*
                                 * 灵敏度：整屏宽度 = 总时长的 1/2。
                                 *
                                 * 太快会难以微调，太慢要滑好几次才动一分钟。
                                 * 半部片子刚好 —— 从片头滑到片尾大约划两次。
                                 */
                                val deltaFrac = (lastPos.x - seekFromX) / size.width
                                seekTarget = (seekFromPos + (deltaFrac * durationMs * PlayerConfig.seekScreenRatio).toLong())
                                    .coerceIn(0L, durationMs)
                                seekPreviewMs = seekTarget
                                event.changes.forEach { it.consume() }
                            }

                            // ---- 竖滑：音量 / 亮度 ----
                            if (mode == GestureMode.VERTICAL) {
                                /*
                                 * 思路：向上滑增大，向下滑减小。
                                 * 整屏高度对应满量程。
                                 */
                                val deltaFrac = (scrollFromY - lastPos.y) / size.height
                                val isLeft = down.position.x < size.width / 2f
                                if (isLeft) {
                                    val v = (scrollBaseValue + deltaFrac).coerceIn(0.02f, 1f)
                                    applyBrightness(context, v)
                                    currentBrightness = v
                                    /*
                                     * 亮度用百分比 —— 系统的亮度本质就是
                                     * 0~255 的等级，换算成 % 最直观。
                                     */
                                    gestureHint = "亮度 ${(v * 100).toInt()}%"
                                } else {
                                    val v = (scrollBaseValue + deltaFrac * maxVolume).toInt()
                                        .coerceIn(0, maxVolume)
                                    applyVolume(context, v)
                                    currentVolume = v
                                    /*
                                     * 音量显示 **1~100 的数值**，不是百分比。
                                     *
                                     * Master 明确要求这个口径 —— 系统音量
                                     * 档位（比如 0~15）换算成 1~100 更好理解，
                                     * 而且跨设备一致。
                                     *
                                     * 映射：volume / maxVolume × 100，下限 1
                                     * （静音时也显示 1，避免"音量 0"看起来像出错）。
                                     */
                                    val display = ((v.toFloat() / maxVolume) * 100f)
                                        .toInt()
                                        .coerceIn(1, 100)
                                    gestureHint = "音量 $display"
                                }
                                event.changes.forEach { it.consume() }
                            }
                        } while (event.changes.any { it.pressed })

                        // ---- 手势结束 ----

                        /*
                         * 不管有没有触发，都收掉定时器 ——
                         * 否则松手后 450ms 还会突然加速一下。
                         */
                        longPressJob?.cancel()
                        longPressJob = null

                        // 长按松手：恢复原速
                        if (longPressFired.get()) {
                            player?.let { mp -> mp.rate = savedRate }
                            boostRate = 0f
                            android.util.Log.i("VlcPlayer", "长按结束，恢复 ${savedRate}x")
                        }

                        // 横滑松手：真正跳转
                        if (mode == GestureMode.SEEK) {
                            player?.let { mp ->
                                mp.time = seekTarget
                                positionMs = seekTarget
                            }
                            seekPreviewMs = null
                        }

                        // 竖滑松手：清掉提示
                        if (mode == GestureMode.VERTICAL) {
                            gestureHint = null
                        }

                        /*
                         * 点击判定。
                         *
                         * 只有「没被判定为滑动、没长按」的短促单指手势才算点击。
                         */
                        if (maxPointers == 1 &&
                            totalMoved < PlayerConfig.tapSlopPx &&
                            !longPressFired.get() &&
                            mode == GestureMode.UNDECIDED
                        ) {
                            val now = android.os.SystemClock.uptimeMillis()
                            if (now - lastTapAt < PlayerConfig.doubleTapWindowMs) {
                                pendingSingleTap?.cancel()
                                pendingSingleTap = null
                                lastTapAt = 0L

                                val mp = player
                                if (mp != null) {
                                    val w = size.width.toFloat()
                                    val x = down.position.x
                                    when {
                                        x < w / 3f -> {
                                            val t = (mp.time - 10_000L).coerceAtLeast(0L)
                                            mp.time = t
                                            positionMs = t
                                            /*
                                             * 双击后退：弹「-10秒」提示。
                                             *
                                             * 用 `seekFeedback` 而不是 `seekPreviewMs` ——
                                             * 后者是横滑专用的（松手才真正跳转），
                                             * 双击是即时跳转，不该共用同一个状态。
                                             */
                                            seekFeedback = "-10秒" to t
                                        }
                                        x > w * 2f / 3f -> {
                                            val t = (mp.time + 10_000L).coerceAtMost(
                                                if (durationMs > 0) durationMs else Long.MAX_VALUE
                                            )
                                            mp.time = t
                                            positionMs = t
                                            seekFeedback = "+10秒" to t
                                        }
                                        else -> {
                                            if (mp.isPlaying) mp.pause() else mp.play()
                                        }
                                    }
                                }
                            } else {
                                lastTapAt = now
                                pendingSingleTap?.cancel()
                                pendingSingleTap = gestureScope.launch {
                                    kotlinx.coroutines.delay(300)
                                    showControls = !showControls
                                    lastTapAt = 0L
                                }
                            }
                        }
                    }
                }
        )


        // ---------------------------------------------------------- 字幕层
        /*
         * 字幕画在视频之上、控制栏之下。
         *
         * ## 为什么这一层不受缩放影响
         *
         * 它在 Compose 的布局坐标系里，和视频那块 SurfaceView 是
         * **兄弟节点**，不共享变换矩阵。手势改的是视频视图的
         * `scaleX/scaleY/translation`，这层的坐标一点不动 ——
         * 这正是 Master 要的「放大画面，字幕位置不变」。
         *
         * ## 位置
         *
         * 默认贴底（Master 要求「尽可能靠近最下侧，只留必要缝隙」），
         * 用户可通过字幕菜单的「字幕位置」把它往上抬。
         * 控制栏弹出时字幕会被压在下面（z 序低），这是对的 ——
         * 用户在看控制栏时不需要字幕。
         */
        cueText?.let { text ->
            /*
             * 字幕位置。
             *
             * ## 基准缝隙
             *
             * 全屏 12dp、非全屏 68dp：
             *   · 12dp 是「不贴边」的最小视觉缝隙，再小字幕底边会
             *     蹭到手势条，看着像被裁掉
             *   · 非全屏要给底部控制栏让位（约 60dp 高 + 余量）
             *
             * ## 用户可调
             *
             * `subtitlePos` 0~1 把缝隙线性放大，最多再往上抬 30% 屏高
             * （约 320dp 封顶）。用户看画面下方细节时可以临时抬高。
             */
            val basePad = if (isFullscreen) {
                PlayerConfig.subtitleBasePadFullscreenDp.dp
            } else {
                PlayerConfig.subtitleBasePadNormalDp.dp
            }
            val extraPad = (subtitlePos * PlayerConfig.subtitlePosRangeDp).dp
            val bottomPad = basePad + extraPad

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = bottomPad, start = 20.dp, end = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = text,
                    color = Color.White,
                    /*
                     * 字号 = 基准 16sp × 用户倍数（默认 1.25 → 20sp）。
                     *
                     * 行高按字号等比放大，否则大字会挤在一起。
                     */
                    fontSize = SubtitlePrefs.embeddedSpOf(subtitleStep).sp,
                    lineHeight = (SubtitlePrefs.embeddedSpOf(subtitleStep) * 1.4f).sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    /*
                     * 描边效果：黑色阴影 + 半透明底。
                     *
                     * 纯白字在亮画面上完全看不清（这部片有好几个
                     * 雪地/白衣场景），加阴影是最省事又通用的做法。
                     */
                    style = androidx.compose.ui.text.TextStyle(
                        shadow = androidx.compose.ui.graphics.Shadow(
                            color = Color.Black,
                            offset = androidx.compose.ui.geometry.Offset(0f, 2f),
                            blurRadius = 6f,
                        ),
                    ),
                    modifier = Modifier
                        .background(
                            Color(0x66000000),
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(4.dp),
                        )
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }

        // ---------------------------------------------------------- 手势反馈
        /*
         * 滑动时在屏幕中央给个半透明浮层。
         *
         * ## 为什么必须有
         *
         * 音量/亮度、进度都是「操作了但界面上不一定看得出来」的动作。
         * 没有反馈时用户的体感是「我滑了，好像没反应」。
         *
         * ## 三种反馈
         *
         * ```
         * 横滑拖进度  00:38 / 01:41:16   + 进度条
         * 左竖滑亮度  亮度 75%           + 进度条
         * 右竖滑音量  音量 62            + 进度条
         * ```
         *
         * 背景用 `0x99000000`（60% 黑）—— 够压住画面看清字，
         * 又能透出下面的画面，不会像全黑面板那样突兀。
         */
        val overlayInfo: Triple<String, Float, Unit>? = when {
            seekPreviewMs != null -> {
                val frac = if (durationMs > 0) {
                    seekPreviewMs!!.toFloat() / durationMs
                } else {
                    0f
                }
                Triple(
                    "${formatTimeVlc(seekPreviewMs!!)} / ${formatTimeVlc(durationMs)}",
                    frac.coerceIn(0f, 1f),
                    Unit,
                )
            }
            /*
             * 双击跳转提示。
             *
             * 第一行是「+10秒」，第二行显示跳到的位置和总时长 ——
             * 用户既知道跳了多少，也知道现在在哪。
             */
            seekFeedback != null -> {
                val (label, target) = seekFeedback!!
                val frac = if (durationMs > 0) {
                    target.toFloat() / durationMs
                } else {
                    0f
                }
                Triple(
                    "$label   ${formatTimeVlc(target)} / ${formatTimeVlc(durationMs)}",
                    frac.coerceIn(0f, 1f),
                    Unit,
                )
            }
            gestureHint != null -> {
                val frac = when {
                    gestureHint!!.startsWith("亮度") -> currentBrightness
                    else -> currentVolume.toFloat() / maxVolume
                }
                Triple(gestureHint!!, frac.coerceIn(0f, 1f), Unit)
            }
            else -> null
        }

        overlayInfo?.let { (text, frac, _) ->
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color(0x99000000), shape = RoundedCornerShape(10.dp))
                    .padding(horizontal = 22.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(text = text, color = Color.White, fontSize = 17.sp)

                /*
                 * 细进度条 —— 让用户知道"调到多少了"而不只是看数字。
                 *
                 * 用 Box 手搭而不是 LinearProgressIndicator：
                 * 后者有默认高度和动画，在这种临时浮层里显得笨重。
                 */
                Box(
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .width(140.dp)
                        .height(3.dp)
                        .background(Color(0x33FFFFFF), shape = RoundedCornerShape(2.dp)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(frac)
                            .height(3.dp)
                            .background(overlayAccent(), shape = RoundedCornerShape(2.dp)),
                    )
                }
            }
        }

        // ---------------------------------------------------------- 顶栏
        /*
         * 标题栏放在顶部，靠近系统通知栏。
         *
         * ## 为什么从底部搬上来
         *
         * 底部控制栏要放进度条 + 播放/暂停 + 字幕，空间本来就紧。
         * 标题一旦是长文件名（`Reawakened.Man.2026.1080p...`），
         * 就会把右侧按钮挤出去 —— 之前竖屏看不到播放/字幕按钮
         * 就是这个原因。
         *
         * 挪到顶部后：
         *   · 标题独占一行，能完整显示（超长自动省略）
         *   · 底部只放控制元件，不用抢空间
         *   · 和主流播放器一致（顶部标题、底部进度）
         *
         * 显隐跟 `showControls` 同步 —— Master 明确要求
         * 「随下方控制栏一起显隐」。
         */
        if (showControls) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(
                            colors = listOf(Color(0xCC000000), Color(0x00000000)),
                        )
                    )
                    /*
                     * 让开状态栏。
                     *
                     * 不加这行，标题会被系统通知栏（信号、电量）压住，
                     * 在刘海屏上甚至直接被挖孔切掉。
                     */
                    .statusBarsPadding()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Filled.ArrowBack, "返回", tint = Color.White)
                }
                Text(
                    text = displayName,
                    color = Color.White,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // ---------------------------------------------------------- 中央快捷键
        /*
         * 画面中央的快捷播放/暂停键。
         *
         * ## 为什么需要（之前没有）
         *
         * 控制栏在底部，竖屏/全屏躺着看时拇指够到底部要挪手。
         * 中央大按钮是主流播放器（B站/腾讯视频）的标准做法：
         * 点一下就暂停/继续，不用找控制栏。
         *
         * ## 显隐与控制栏同步
         *
         * 单击画面切 `showControls`（已有逻辑），这个键跟同一个状态走，
         * 消失时长也走同一套 `LaunchedEffect(showControls)` 计时，
         * 不另起一套计时器 —— 两边永远同进同退。
         *
         * 锁定时不显示：锁定就是为了防误触，中央键出现等于锁了个寂寞。
         * 这里用 `showControls && !screenLocked` 双条件。
         */
        if (showControls && !screenLocked) {
            IconButton(
                onClick = {
                    if (isPlaying) player?.pause() else player?.play()
                },
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(72.dp)
                    .background(Color(0x99000000), androidx.compose.foundation.shape.CircleShape),
            ) {
                Icon(
                    imageVector = if (isPlaying) {
                        Icons.Filled.Pause
                    } else {
                        Icons.Filled.PlayArrow
                    },
                    contentDescription = if (isPlaying) "暂停" else "播放",
                    tint = Color.White,
                    modifier = Modifier.size(40.dp),
                )
            }
        }

        // ---------------------------------------------------------- 屏幕锁定
        /*
         * ## 两个按钮，左右各一个
         *
         * 单手横握时左手拇指在左、右手拇指在右。只放一个的话，
         * 总有一只手要跨过屏幕去够，躺床上用特别别扭。
         *
         * ## 为什么是「中间偏上」而不是正中
         *
         * 正中是画面主体位置，也是拇指自然停留区，最容易误触。
         * 往上偏一点既够得着，又不挡人脸。
         *
         * ## 显隐规则
         *
         * - 未锁定 → 完全跟随控制栏（`showControls`）
         * - 已锁定 → 只看 `lockHintVisible`，3 秒后自己消失
         *
         * 锁定时 `showControls` 恒为 false，所以这时屏幕上除了这两个
         * 圆按钮什么都没有 —— 这就是「锁定」的体感。
         */
        if (isFullscreen) {
            val lockUiVisible = if (screenLocked) lockHintVisible else showControls

            if (lockUiVisible) {
                val onLockClick: () -> Unit = {
                    if (screenLocked) {
                        // 解锁：控制栏一起回来
                        screenLocked = false
                        lockHintVisible = false
                        showControls = true
                        android.util.Log.i("VlcPlayer", "解除屏幕锁定")
                    } else {
                        // 上锁：收起控制栏，提示亮 3 秒后自动隐藏
                        screenLocked = true
                        showControls = false
                        lockHintVisible = true
                        lockHintTick++
                        android.util.Log.i("VlcPlayer", "屏幕已锁定")
                    }
                }

                LockButton(
                    locked = screenLocked,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = 24.dp, y = (-32).dp),
                    onClick = onLockClick,
                )
                LockButton(
                    locked = screenLocked,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .offset(x = (-24).dp, y = (-32).dp),
                    onClick = onLockClick,
                )
            }
        }

        // ---------------------------------------------------------- 控制栏
        if (showControls) {
            /*
             * 按钮放大倍数。
             *
             * 面板注册那一段（1684 行附近）也有一个同名局部量，
             * 但那是另一个 lambda 的作用域，这里用不到 ——
             * 各自取一次，值都来自 `PlayerConfig.controlBarScale`，
             * 不会漂移。
             */
            val scale = PlayerConfig.controlBarScale
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Color(0xCC000000))
                    /*
                     * 内边距。
                     *
                     * ## 水平 28dp
                     *
                     * 原来 12dp 时最左/最右的按钮几乎贴着屏幕边缘 ——
                     * 单手握着看片，拇指根部正好压在那儿，
                     * 而刘海屏/圆角屏上视觉上像被切掉一块。
                     *
                     * ## 上下不对称（关键）
                     *
                     * 早先上下都写 4dp，结果**按钮贴着屏幕底部下沿**。
                     * 那是躺着看片时最难点的位置：手指要够到屏幕最底，
                     * 拇指会被手机边框挡住；而且系统手势条就在下面，
                     * 防误触区会把靠底的点击吃掉一部分。
                     *
                     * 所以上下分开给：
                     *   · 上 6dp  —— 进度条轨道上方留一点呼吸
                     *   · 下 16dp —— 把按钮整排从屏幕边缘抬起来
                     *
                     * 这样按钮在控制栏里**垂直居中偏上**，
                     * 上下都有余量，拇指自然落在图标中心。
                     *
                     * `background` 写在 `padding` 之前，所以底部这
                     * 16dp 仍是控制栏的深色 —— 视觉上是一条完整的
                     * 底栏，而不是浮在画面上的悬浮块。
                     */
                    .padding(
                        start = 28.dp,
                        end = 28.dp,
                        top = 6.dp,
                        bottom = 16.dp,
                    )
            ) {
                // 进度条
                /*
                 * 必须 `fillMaxWidth()`。
                 *
                 * ## 踩过的坑
                 *
                 * 这行原来只写了 `Row(verticalAlignment = ...)`，没有
                 * `fillMaxWidth()`。Row 默认按内容宽度撑开，于是
                 * 里面那个 `Modifier.weight(1f)` 的 Slider 分不到
                 * 剩余空间 —— 只能拿到它的最小固有宽度。
                 *
                 * 表现是：进度条轨道只画到屏幕 64% 的位置就断了，
                 * 右侧 `1:41:16` 之后空着一大块。而且整条进度条
                 * 看起来偏左，视觉重心不稳。
                 *
                 * `weight` 只在**有确定剩余空间**的父布局里才有意义，
                 * 父 Row 自己不铺满，weight 就是空转。
                 */
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    /*
                     * 时间文字跟着控制栏一起放大。
                     *
                     * 它是标签不是按钮，但和下面那排 15px 的按钮
                     * 挨在一起 —— 只放大按钮不放大时间，两个 00:01
                     * 会显得特别弱小，整行看着不协调。
                     */
                    Text(
                        formatTimeVlc(positionMs),
                        color = Color.White,
                        fontSize = (12 * scale).sp,
                    )
                    Slider(
                        value = if (durationMs > 0) positionMs.toFloat() / durationMs else 0f,
                        onValueChange = { frac ->
                            val target = (frac * durationMs).toLong()
                            positionMs = target
                        },
                        onValueChangeFinished = {
                            player?.time = positionMs
                        },
                        /*
                         * 高度压到 24dp。
                         *
                         * Material3 的 Slider 默认占 ~48dp —— 那是把
                         * 拇指的触摸热区也算进去的高度，视觉上真正
                         * 有内容的只有中间那条 4dp 的轨道。
                         *
                         * 压到 24dp 有两个作用：
                         *   · 控制栏整体变薄，少占画面
                         *   · 轨道下方的空白从 14dp 收到 10dp，
                         *     它和下面那排按钮之间的视觉间隙跟着变小
                         *
                         * 触摸仍然够用：横向拖动对纵向精度要求很低，
                         * 而且这 24dp 是整个 Slider 的命中区。
                         */
                        modifier = Modifier
                            .weight(1f)
                            .height(24.dp)
                            .padding(horizontal = 8.dp),
                        /*
                         * 强调色跟随 App 主题：不传的话 Material3 用
                         * colorScheme.primary（默认紫），跟主题完全无关。
                         * 轨道底仍是半透明白，保证任意画面上都看得见。
                         */
                        colors = SliderDefaults.colors(
                            thumbColor = overlayAccent(),
                            activeTrackColor = overlayAccent(),
                            inactiveTrackColor = Color(0x33FFFFFF),
                        ),
                    )
                    Text(
                        formatTimeVlc(durationMs),
                        color = Color.White,
                        fontSize = (12 * scale).sp,
                    )
                }

                /*
                 * 进度条与按钮之间的呼吸。
                 *
                 * Slider 是 24dp 但轨道只有 4dp，上下各剩 10dp 空；
                 * 按钮容器 44dp 里图标 30dp，上下各剩 7dp。
                 * 两个直接相邻时，轨道到图标的实际视觉间距约 17dp ——
                 * 够是够了，但整行看着像糊在一起。
                 *
                 * 再加 6dp，让「读数区」和「操作区」在视觉上分成
                 * 两段：上面是看进度的，下面是点按钮的。
                 */
                Spacer(Modifier.height(6.dp))

                /*
                 * 按钮行。
                 *
                 * ## 为什么不用 `Arrangement.SpaceBetween`（真机 bug）
                 *
                 * 竖屏时总宽本来就紧：左侧「画质标签 + 暂停」，右侧
                 * 「倍速 + 字幕 + 全屏」。`SpaceBetween` 只负责把两块
                 * 推到两端，**不压缩**任何子项 —— 一旦内容总宽超过屏幕，
                 * 最右边的全屏键就被直接顶出可视区，点击落空。
                 *
                 * 现在改成：左侧 `weight(1f)` 吃掉剩余空间（可被压缩），
                 * 右侧保持固有宽度。右侧因此永远贴在最右且完整在屏内，
                 * 视觉上仍是「左状态 / 右操作」两段。
                 */
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    /*
                     * 左侧：播放/暂停 + 时间。
                     *
                     * 标题和返回已经搬到顶栏，这里不再重复 ——
                     * 底部只放「和播放本身有关」的控件。
                     */
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        /*
                         * 左侧状态区：只渲染 `slot = LEADING` 的面板按钮。
                         *
                         * 画质标签自身的宽度由各标签自己约束（Dolby 固定
                         * 宽度换两行、HDR 用 9sp 小字），这里不再额外压缩 ——
                         * 否则 Text 会在单词内部断行（"Dolby" 变 "Dol　by"）。
                         */
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            panels.filter { it.slot == PanelSlot.LEADING }
                                .forEach { it.button() }
                        }

                        IconButton(
                            onClick = {
                                if (isPlaying) player?.pause() else player?.play()
                            },
                            modifier = Modifier
                            .width((48 * scale).dp)
                            .height(44.dp),
                        ) {
                            Icon(
                                imageVector = if (isPlaying) {
                                    Icons.Filled.Pause
                                } else {
                                    Icons.Filled.PlayArrow
                                },
                                contentDescription = if (isPlaying) "暂停" else "播放",
                                tint = Color.White,
                                modifier = Modifier.size((24 * scale).dp),
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        /*
                         * 画面调整（仅全屏时出现）。
                         *
                         * ## 为什么收敛成一个按钮
                         *
                         * 早先是「自适应 / 裁剪 / 拉伸」三个并排的选项，
                         * 占掉将近三分之一的控制栏宽度，而这三个是
                         * **互斥单选**——同时展示三个选项，对用户是噪音，
                         * 真正的信息只有「现在是什么模式」。
                         *
                         * 现在一个按钮，显示当前模式，点一下循环切下一档。
                         * 和旁边的「倍速」是同一套交互，用户不用学两套。
                         *
                         * 非全屏时不显示：竖屏空间本来就小，
                         * 而且小窗下裁剪/拉伸的差异看不出来。
                         */
                        if (isFullscreen) {
                            Text(
                                text = scaleMode.label,
                                /*
                                 * 用主题蓝高亮 —— 这个按钮的文案本身就
                                 * 是「当前状态」，配合可点击的属性，
                                 * 蓝色让它看起来像个能操作的控件，
                                 * 而不是一段静态说明文字。
                                 */
                                color = overlayAccent(),
                                fontSize = (12 * scale).sp,
                                modifier = Modifier
                                    .clickable {
                                        val all = VideoScaleMode.entries
                                        val next = all[(scaleMode.ordinal + 1) % all.size]
                                        scaleMode = next
                                        android.util.Log.i(
                                            "VlcPlayer",
                                            "画面模式 → ${next.label}",
                                        )
                                    }
                                    .padding(
                                        horizontal = 8.dp * scale,
                                        vertical = 6.dp * scale,
                                    ),
                            )
                        }

                        // 倍速
                        /*
                         * 点一下循环切档。
                         *
                         * 为什么不弹菜单：切倍速是高频动作，多一层弹窗
                         * 反而慢。档位不多，循环点几下就到想要的。
                         *
                         * 显示的文案：
                         *   · 长按临时加速中 → 显示那个临时速率（让用户知道现在是 2x）
                         *   · 无变速       → 显示「倍速」两个字，避免一排数字噪音
                         *   · 有变速       → 显示具体倍数
                         */
                        val realRate = player?.rate ?: 1f
                        val isBoosted = boostRate > 0f
                        val rateLabel = when {
                            isBoosted -> "${trimRate(boostRate)}x"
                            kotlin.math.abs(realRate - 1f) < 0.01f -> "倍速"
                            else -> "${trimRate(realRate)}x"
                        }
                        Text(
                            text = rateLabel,
                            color = if (isBoosted ||
                                kotlin.math.abs(realRate - 1f) >= 0.01f
                            ) {
                                overlayAccent()
                            } else {
                                Color(0xFFE8EDF7)
                            },
                            fontSize = (13 * scale).sp,
                            modifier = Modifier
                                .clickable {
                                    val mp = player ?: return@clickable
                                    val cur = mp.rate
                                    val idx = PLAYBACK_RATES.indexOfFirst {
                                        kotlin.math.abs(it - cur) < 0.01f
                                    }
                                    val next = if (idx < 0) {
                                        PLAYBACK_RATES[0]
                                    } else {
                                        PLAYBACK_RATES[(idx + 1) % PLAYBACK_RATES.size]
                                    }
                                    mp.rate = next
                                    savedRate = next
                                    android.util.Log.i("VlcPlayer", "倍速切到 ${next}x")
                                }
                                .padding(
                                    horizontal = 8.dp * scale,
                                    vertical = 6.dp * scale,
                                ),
                        )

                        /*
                         * 右侧操作区：渲染 `slot = TRAILING` 的面板按钮。
                         *
                         * 现在是字幕。将来加播放列表、弹幕设置之类，
                         * 往 panels 列表追加一项即可（默认就是 TRAILING）。
                         */
                        panels.filter { it.slot == PanelSlot.TRAILING }
                            .forEach { it.button() }

                        /*
                         * 屏幕翻转（全屏）。
                         *
                         * 图标用 `Fullscreen` / `FullscreenExit` —— 用户
                         * 一看就知道是"放大 / 缩回"，比旋转图标更直观。
                         */
                        IconButton(
                            onClick = { isFullscreen = !isFullscreen },
                            modifier = Modifier
                            .width((48 * scale).dp)
                            .height(44.dp),
                        ) {
                            Icon(
                                imageVector = if (isFullscreen) {
                                    Icons.Filled.FullscreenExit
                                } else {
                                    Icons.Filled.Fullscreen
                                },
                                contentDescription = if (isFullscreen) "退出全屏" else "全屏",
                                tint = Color.White,
                                modifier = Modifier.size((24 * scale).dp),
                            )
                        }
                    }
                }
            }
        }

        panels.firstOrNull { it.id == openPanel }?.let { panel ->
            panel.content()
        }

        /*
         * ---------------------------------------------------------- HDR 特效
         *
         * 放在这里（面板之后）而不是更早：它是纯视觉提示，
         * 不该被任何面板或控制栏盖住。
         *
         * ## 为什么用「每集一次」的键
         *
         * `session.fid` 变化 = 换集，特效重新播一次（新的一集
         * 可能画质不同，值得重新提示）。切解码模式时 fid 不变，
         * 不会重播 —— 那是同一场观看的中间动作，再闪一次很吵。
         *
         * 只在 `mp4Info` 已就绪时取 hdr：探测是异步的，
         * 早于它就拿到 null，特效会漏掉。
         */
        val splashHdr = mp4Info?.video?.hdr
        if (splashHdr != null && splashHdr != Mp4Probe.HdrType.SDR) {
            /*
             * 用 fid 当 key 的「已播过」标记。
             *
             * 不用 `remember { mutableStateOf(false) }` 裸状态 ——
             * 换集时要重置，而裸 remember 不会。
             */
            var splashPlayed by remember(session.fid) { mutableStateOf(false) }
            if (!splashPlayed) {
                HdrSplashOverlay(
                    hdr = splashHdr,
                    onFinished = { splashPlayed = true },
                )
            }
        }
    }
}

/**
 * 字幕选单。
 *
 * 只用 VLC 原生的 spu track 机制 —— 外挂和内嵌字幕在 VLC 里
 * 是**同一个列表**（都挂在 spu 上），所以不需要我们分组。
 * 这一点比 Media3 干净：那边外挂走 MediaPeriod、内嵌走容器提取，
 * 两套机制要在 UI 上合并。
 */
@Composable
private fun VlcSubtitleMenu(
    /*
     * 字幕轨道：(选中值, 显示名)。
     *
     * 不再用 `MediaPlayer.TrackDescription` —— 字幕已经不走 VLC，
     * 这些项来自 `session.subtitles`，用 (下标+1, 文件名) 表达
     * 更直接。值 -1 保留给「关闭」。
     */
    tracks: List<Pair<Int, String>>,
    current: Int,
    /** 字号档位（-4 ~ +4，0 = 基准）。 */
    scaleStep: Int,
    onScale: (Int) -> Unit,
    position: Float,
    onPosition: (Float) -> Unit,
    /** 当前字幕延迟（毫秒）。面板要显示它，用户才知道调到了哪。 */
    delayMs: Long,
    /** 是否全屏。全屏时面板靠右，避免挡住画面正中。 */
    fullscreen: Boolean,
    onPick: (Int) -> Unit,
    onDelay: (Long) -> Unit,
    /* ---- AI 优化字幕 ---- */
    /**
     * 是否显示 AI 优化入口。
     *
     * 由调用方判断两个前提：当前源是夸克、且有外挂或内嵌字幕。
     * 不满足就整块不渲染 —— 不出现比「出现但点了没用」好。
     */
    aiEnabled: Boolean = false,
    /** 是否正在优化（按钮转成进度状态） */
    aiPolishing: Boolean = false,
    /** 进度/批次文案，如「第 3/12 批 · 改 8 删 2」 */
    aiStatus: String = "",
    /** 失败原因（非空时红字显示） */
    aiError: String? = null,
    /** 是否已有优化产物可切 */
    hasAiSub: Boolean = false,
    /** 点击「AI 优化字幕」 */
    onAiPolish: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xE6000000))
            .clickable(
                indication = null,
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
            ) { onDismiss() }
            /*
             * 边距加在外层 —— 见 QualityDrawer 里的说明，
             * 加在 Column 上会让贴右侧的面板被屏幕裁掉。
             */
            .then(if (fullscreen) Modifier.padding(end = 20.dp) else Modifier),
        /*
         * 全屏时靠右，非全屏居中。
         *
         * ## 为什么全屏要右移
         *
         * 横屏全屏时画面是宽幅的，居中的面板会盖住画面主体。
         * 靠右贴着边，用户的视线还在中间的画面和字幕上，
         * 调设置时不用移开眼睛太远。
         */
        contentAlignment = if (fullscreen) Alignment.CenterEnd else Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                /*
                 * 面板尺寸限制（Master 反馈「太大了，最大 1/3 屏就够」）。
                 *
                 * 不加限制时，那一长串文件名会把 Column 撑到满屏宽 ——
                 * 横屏下尤其夸张，整个画面被吃掉。
                 *
                 * `widthIn(max = 340.dp)` 是手机上一个舒服的设置面板宽度，
                 * 横屏也不会超过 1/3。
                 */
                .widthIn(max = 340.dp)
                /*
                 * 高度限制 + 滚动（真机反馈「延迟按钮被顶出去了」）。
                 *
                 * ## 为什么会溢出
                 *
                 * 面板内容随片源变化：内嵌字幕可能 5~6 条，加上
                 * 「字幕大小」「字幕位置」「字幕延迟」三组控件，
                 * 竖屏（高度有限）下总高度会超过屏幕。
                 *
                 * Column 本身不滚动，超出部分直接被裁掉 ——
                 * 用户看到的就是「延迟按钮不见了」。
                 *
                 * ## 为什么用 heightIn 而不是固定 height
                 *
                 * 内容少时（只有 1 条字幕）不该占满整屏，
                 * `heightIn(max=)` 让它自然收缩。
                 */
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
                /*
                 * 面板背景半透明（Master 要求「更透明一点，但别影响文字」）。
                 *
                 * `0xA6` = 65% 不透明：
                 *   · 够压住画面，白字读得清
                 *   · 又能透出后面的画面，不像一块实心黑板那么突兀
                 *
                 * 注意透明度只加在**背景**上，文字用不透明色，
                 * 所以不会连带把字也变淡。
                 */
                .background(Color(0xA61A1A22), shape = RoundedCornerShape(12.dp))
                .padding(16.dp)
                .clickable(
                    indication = null,
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                ) { /* 吃掉点击，避免关掉面板 */ },
        ) {
            Text("字幕", color = Color.White, fontSize = 15.sp)
            Box(Modifier.padding(top = 6.dp))

            // 关闭字幕
            Text(
                text = if (current < 0) "✓  关闭字幕" else "    关闭字幕",
                color = if (current < 0) overlayAccent() else Color(0xFFE8EDF7),
                fontSize = 13.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onPick(-1) }
                    .padding(vertical = 8.dp),
            )

            if (tracks.isEmpty()) {
                Text(
                    "（这部片没有外挂字幕）",
                    color = Color(0xFF8A94A6),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }

            tracks.forEach { (id, name) ->
                Text(
                    text = if (id == current) "✓  $name" else "     $name",
                    color = if (id == current) overlayAccent() else Color(0xFFE8EDF7),
                    fontSize = 13.sp,
                    /*
                     * 文件名截断。
                     *
                     * 外挂字幕的文件名往往和视频一样长（`xxx.1080p.WEB-DL...ass`），
                     * 单行能撑出屏幕。省略号 + 单行是最省事的处理。
                     */
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPick(id) }
                        .padding(vertical = 8.dp),
                )
            }

            /*
             * AI 优化字幕。
             *
             * 放在字幕列表紧下方 —— 用户的动线是「发现这集字幕很机翻 →
             * 就在这儿点优化」，不该跳出去找设置。
             *
             * `aiEnabled` 由调用方算好：当前源是夸克、且有外挂或内嵌字幕。
             * 不满足就整块不渲染 —— 与其给一个点了没用的按钮，不如不出现。
             */
            if (aiEnabled) {
                Box(Modifier.padding(top = 10.dp))
                val canPolish = !aiPolishing
                Text(
                    text = when {
                        aiPolishing -> "✦  $aiStatus"
                        hasAiSub -> "✦  AI 优化后已就绪（在上方列表里）"
                        else -> "✦  AI 优化字幕"
                    },
                    color = if (aiPolishing) overlayAccent() else Color(0xFFE8EDF7),
                    fontSize = 13.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = canPolish) { onAiPolish() }
                        .padding(vertical = 8.dp),
                )
                if (!aiError.isNullOrBlank()) {
                    Text(
                        text = aiError,
                        color = Color(0xFFFF8A80),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
            }

            Box(Modifier.padding(top = 8.dp))
            Text("字幕大小", color = Color(0xFF8A94A6), fontSize = 12.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "A-",
                    color = if (scaleStep > SubtitlePrefs.MIN_STEP) {
                        Color(0xFFE8EDF7)
                    } else {
                        Color(0xFF4A4F5C)
                    },
                    fontSize = 15.sp,
                    modifier = Modifier
                        .clickable(enabled = scaleStep > SubtitlePrefs.MIN_STEP) {
                            onScale(scaleStep - 1)
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
                /*
                 * 显示**档位**而不是 sp 值。
                 *
                 * 0 = 基准（默认），用户一眼知道「现在就是默认大小」。
                 */
                Text(
                    text = if (scaleStep > 0) "+$scaleStep" else "$scaleStep",
                    color = overlayAccent(),
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                Text(
                    text = "A+",
                    color = if (scaleStep < SubtitlePrefs.MAX_STEP) {
                        Color(0xFFE8EDF7)
                    } else {
                        Color(0xFF4A4F5C)
                    },
                    fontSize = 19.sp,
                    modifier = Modifier
                        .clickable(enabled = scaleStep < SubtitlePrefs.MAX_STEP) {
                            onScale(scaleStep + 1)
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            Box(Modifier.padding(top = 10.dp))
            /*
             * 字幕位置（垂直）。
             *
             * ## 为什么用「上移 / 下移」而不是滑块
             *
             * 面板里塞 Slider 会让高度翻倍，而且拖动时手指会盖住
             * 数值。两个按钮 + 百分比显示，点起来明确，面板也紧凑。
             *
             * 每次 10%，从 0%（贴底）到 100%（抬到画面中部）。
             */
            Text("字幕位置", color = Color(0xFF8A94A6), fontSize = 12.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "↑ 上移",
                    color = Color(0xFFE8EDF7),
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clickable {
                            onPosition((position + 0.1f).coerceAtMost(SubtitlePrefs.MAX_POS))
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
                Text(
                    text = "${(position * 100).toInt()}%",
                    color = overlayAccent(),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                Text(
                    text = "↓ 下移",
                    color = Color(0xFFE8EDF7),
                    fontSize = 13.sp,
                    modifier = Modifier
                        .clickable {
                            onPosition((position - 0.1f).coerceAtLeast(SubtitlePrefs.MIN_POS))
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            Box(Modifier.padding(top = 10.dp))
            /*
             * 字幕延迟。
             *
             * ## 为什么必须显示当前值（Master 反馈）
             *
             * 早先只有四个按钮，没有任何回显 —— 用户点两下 +0.5s
             * 之后完全不知道现在偏了多少。调时间轴本来就是个
             * 「边看边微调」的过程，看不到基准等于闭眼调。
             *
             * 现在标题右侧常驻显示当前值（如 `+0.5s` / `0.0s`），
             * 每点一次立刻更新。
             */
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("字幕延迟", color = Color(0xFF8A94A6), fontSize = 12.sp)
                Text(
                    text = formatDelay(delayMs),
                    color = if (delayMs == 0L) Color(0xFF8A94A6) else overlayAccent(),
                    fontSize = 12.sp,
                )
            }
            Row {
                /*
                 * 四个增量按钮。
                 *
                 * ## 语义是「在当前基础上再加」
                 *
                 * 不是「跳到 +0.5s」，而是「现在的基础上 +0.5s」。
                 * 这样用户连点三下 +0.5s 得到 +1.5s，
                 * 而不是三次都停在 +0.5s。
                 *
                 * 单位毫秒。统一 Long，避免 listOf 推导成 Any。
                 */
                listOf(-1000L to "-1s", -500L to "-0.5s", 500L to "+0.5s", 1000L to "+1s")
                    .forEach { (deltaMs, label) ->
                        Text(
                            text = label,
                            color = Color(0xFFE8EDF7),
                            fontSize = 12.sp,
                            modifier = Modifier
                                .clickable { onDelay(deltaMs) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
            }

            /*
             * 归零。
             *
             * 调歪了想回到原始时间轴，一个个点回去太麻烦。
             * 单独给一个按钮，语义明确。
             */
            if (delayMs != 0L) {
                Text(
                    text = "重置延迟",
                    color = Color(0xFF8A94A6),
                    fontSize = 12.sp,
                    modifier = Modifier
                        .clickable { onDelay(-delayMs) }
                        .padding(top = 4.dp, bottom = 6.dp),
                )
            }
        }
    }
}

/** 把 PlaySession 变成 VLC 要的 header 表。 */
private fun buildVlcHeaders(session: PlaySession): Map<String, String> = buildMap {
    /*
     * 先自证 cookie 里有 __puus。
     *
     * ## 为什么必须打这一行
     *
     * 夸克 CDN 只认 `/file/download` 响应下发的 `__puus`，
     * 没有它就是 HTTP 412 Precondition Failed。
     *
     * 而 412 在 VLC 那边只显示成 `HTTP connection failure`，
     * 完全看不出是鉴权问题 —— 排查时会一路怀疑 header 传递、
     * option 长度、VLC 版本，全是岔路。
     *
     * 这一行日志把「cookie 到底带没带凭证」变成一眼可见的事实。
     */
    android.util.Log.i(
        "VlcHeaders",
        "cookie=${session.cookie.length}字节 " +
            "含__puus=${session.cookie.contains("__puus")} " +
            "含__pus=${session.cookie.contains("__pus")}",
    )

    put("User-Agent", session.userAgent)
    put("Referer", "https://pan.quark.cn/")
    put("Origin", "https://pan.quark.cn")
    if (session.cookie.isNotEmpty()) put("Cookie", session.cookie)
}

/** 毫秒 → mm:ss / h:mm:ss。 */
private fun formatTimeVlc(ms: Long): String {
    if (ms <= 0) return "00:00"
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}




/**
 * 画面填充模式。
 *
 * 用户看 4:3 老片或 21:9 宽银幕时，屏幕比例和片源比例不一致，
 * 需要自己选怎么填。
 */
enum class VideoScaleMode(val label: String) {
    /** 完整显示，保持比例，不合的地方留黑边。 */
    FIT("自适应"),

    /**
     * 填满屏幕，裁掉超出的部分。
     *
     * 适合「黑边太碍眼，宁可切掉一点画面」的场景。
     * 实现靠把视频视图放大到超出父容器再 clip。
     */
    CROP("裁剪"),

    /** 填满屏幕，不保持比例（画面会变形）。 */
    STRETCH("拉伸"),
}

/**
 * 从 Context 里找 Activity。
 *
 * Compose 的 `LocalContext` 可能是 `ContextWrapper` 包了好几层
 * （尤其是用 Dialog / Popup 时），不能直接强转 —— 要一层层剥。
 * 剥不到就返回 null，调用方降级处理，不要抛。
 */
private fun android.content.Context.findActivity(): android.app.Activity? {
    var ctx: android.content.Context? = this
    while (ctx is android.content.ContextWrapper) {
        if (ctx is android.app.Activity) return ctx
        ctx = ctx.baseContext
    }
    return ctx as? android.app.Activity
}

/**
 * 把视频视图还原成「铺满父容器」的默认几何。
 *
 * FIT / STRETCH 都用它收尾 —— 这两种模式不需要视图变换，
 * 让 VLC 自己按窗口大小渲染就好。
 *
 * ## 为什么每次都要显式还原
 *
 * CROP 会把视频视图放大并偏移。如果用户从 CROP 切到 FIT，
 * 不还原的话视图还停在放大状态 —— 画面依旧被裁，
 * 用户会以为「按钮没反应」。
 */
private fun resetInternalVideoView(layout: org.videolan.libvlc.util.VLCVideoLayout) {
    val sv = findInternalVideoView(layout) ?: return
    sv.layoutParams = android.widget.FrameLayout.LayoutParams(
        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
    )
    sv.translationX = 0f
    sv.translationY = 0f
    sv.scaleX = 1f
    sv.scaleY = 1f
}

/**
 * CROP：把视频视图放大到刚好盖满父容器。
 *
 * 算法等同 CSS 的 `object-fit: cover`：
 *
 * ```
 * scale = max(父宽 / 视频宽, 父高 / 视频高)
 * ```
 *
 * 哪个方向先到边界就以哪个为准，另一边溢出被父容器裁掉。
 *
 * ## 为什么用 scaleX/scaleY 而不是改 layoutParams
 *
 * SurfaceView 的 layoutParams 变更会触发 Surface 重建 ——
 * VLC 那边会收到一次视图尺寸变化，画面会闪一下甚至断流。
 *
 * `scaleX` / `scaleY` 是纯 View 变换，Surface 尺寸不变，
 * VLC 完全无感，画面连续。
 */
private fun applyCropGeometry(
    layout: org.videolan.libvlc.util.VLCVideoLayout,
    videoWidth: Int,
    videoHeight: Int,
) {
    val sv = findInternalVideoView(layout) ?: return

    val parentW = layout.width.toFloat()
    val parentH = layout.height.toFloat()
    if (parentW <= 0f || parentH <= 0f) return

    /*
     * 片源比例未知时退回 16:9。
     *
     * 拿不到分辨率的场景是真的存在的（Vout 还没触发、
     * 或者某些流没有 VideoTrack 信息），这时候按 16:9 算
     * 至少比不处理强。
     */
    val vw = if (videoWidth > 0) videoWidth.toFloat() else 16f
    val vh = if (videoHeight > 0) videoHeight.toFloat() else 9f

    /*
     * ## 必须用视图自身的实际尺寸，并且**等比**放大
     *
     * 这段以前是按「视图被 MATCH_PARENT 铺满、内容被拉伸」来算的，
     * 于是用了 `sx = ratio / parentRatio` 这种**非等比**缩放 ——
     * 在 gles2 路径下成立，因为 GL 会在铺满的 Surface 里自己做
     * letterbox，我们只要把那个"内容区域"拉满就行。
     *
     * opaque 直通后不成立了：解码器直接写 Surface，**Surface 多大
     * 内容就铺多大**，没有中间层做比例适配。此时 VLC 的
     * `SURFACE_BEST_FIT` 会把 Surface 设成和视频同比例
     * （3840×2160 → 2276×1280），内容不拉伸。
     *
     * 所以这里改成：拿视图当前尺寸当基准，算一个**统一的**放大倍数，
     * 让缩放后的视图刚好盖住父容器。等比是硬要求 —— 一旦 sx != sy，
     * 画面立刻变扁/变细。
     *
     * 例（2772×1280 的容器、2276×1280 的视图）：
     *   scale = max(2772/2276, 1280/1280) = max(1.218, 1.0) = 1.218
     *   → 2772×1559，宽度填满、上下各裁掉约 140px，比例仍是 16:9。
     */
    val svW = sv.width.toFloat()
    val svH = sv.height.toFloat()
    if (svW <= 0f || svH <= 0f) return

    val scale = maxOf(parentW / svW, parentH / svH)

    sv.scaleX = scale
    sv.scaleY = scale
    // 缩放以中心为基准，视觉上就是「从中间放大」
    sv.pivotX = svW / 2f
    sv.pivotY = svH / 2f
}

/**
 * 找出 VLCVideoLayout 内部那块**视频** SurfaceView。
 *
 * ## 必须按 id 找，不能取"第一个 SurfaceView"
 *
 * 布局里有 `video` 和 `subtitle` 两块 SurfaceView。早先取第一个
 * 运气好是对的视频层，但顺序没有保证 —— 一旦拿到字幕层，
 * 手势缩放就会把**字幕**放大，视频反而不动。
 *
 * 按 id `video` 精确匹配，语义明确。
 */
private fun findInternalVideoView(
    layout: org.videolan.libvlc.util.VLCVideoLayout,
): android.view.SurfaceView? {
    /*
     * 优先按资源 id 精确查找 `surface_video`。
     *
     * ## 为什么不能用「第一个 SurfaceView」兜底（真机 bug）
     *
     * 打开字幕层后布局里有两块 SurfaceView：
     *   · `surface_video`        —— 视频
     *   · `surface_subtitles`    —— 字幕
     *
     * 早先的兜底是 `firstSurface(layout)`，它返回遍历顺序里
     * 第一个 SurfaceView —— 有时是字幕层。把字幕层当视频层做
     * 缩放/平移，结果就是**画面整体偏移**（字幕层被撑满后
     * 位置错乱）。
     *
     * 所以兜底必须**排除字幕层**。
     */
    val res = layout.resources
    val videoId = res.getIdentifier("video", "id", "org.videolan.libvlc")
    if (videoId != 0) {
        layout.findViewById<android.view.SurfaceView>(videoId)?.let { return it }
    }

    // 再试官方布局里的 inflatedId
    val surfId = res.getIdentifier("surface_video", "id", "org.videolan.libvlc")
    if (surfId != 0) {
        layout.findViewById<android.view.SurfaceView>(surfId)?.let { return it }
    }

    /*
     * 最后兜底：找第一个**不是字幕层**的 SurfaceView。
     */
    val subId = res.getIdentifier("surface_subtitles", "id", "org.videolan.libvlc")

    fun firstNonSubtitle(v: android.view.View): android.view.SurfaceView? {
        if (v is android.view.SurfaceView) {
            if (subId != 0 && v.id == subId) return null
            return v
        }
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                firstNonSubtitle(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }
    return firstNonSubtitle(layout)
}

/**
 * 帧率显示文案。
 *
 * `DefaultDuration` 反算出来是浮点数，直接格式化会得到
 * `23.976023976023978fps` 这种。这里保留两位、并去掉多余的 0：
 *
 * | 输入 | 输出 |
 * |---|---|
 * | 24.0 | `24fps` |
 * | 23.976023976… | `23.98fps` |
 * | 29.970029970… | `29.97fps` |
 * | 59.940059940… | `59.94fps` |
 *
 * 用 `Locale.US` 是为了避免某些地区设置把小数点变成逗号。
 */
private fun formatFps(fps: Double): String {
    if (fps <= 0.0) return ""
    val rounded = Math.round(fps * 100.0) / 100.0
    val text = if (rounded % 1.0 == 0.0) {
        rounded.toInt().toString()
    } else {
        String.format(java.util.Locale.US, "%.2f", rounded)
            .trimEnd('0')
            .trimEnd('.')
    }
    return "${text}fps"
}

/**
 * 杜比视界的双 D 标识（矢量绘制，不用位图）。
 *
 * ## 为什么自己画
 *
 * 1. **清晰度**：位图在 2.17:1 的长条控制栏里缩放会糊，矢量不会。
 * 2. **跟随主题**：颜色直接传进来，深色/浅色界面都能用同一套代码。
 * 3. **不引版权素材**：官方 logo 是商标，仓库里不放原图更干净。
 *
 * ## 形状
 *
 * 杜比的标识是**两个实心半圆**，弧朝外、直边相对，中间留一道缝：
 *
 * ```
 *   (  )      ← 左半圆朝右、右半圆朝左
 *   (  )
 * ```
 *
 * 宽高比约 1.15:1（两个半圆几乎贴上，只留一道细缝 —— 缝隙大了
 * 会散成「两个括号」，不像一个整体标识）。半径 `r = 高度/2`，
 * 每个 D 的宽度就是 `r`，中间缝隙由画布宽度减去两个 `r` 得到。
 */
@Composable
private fun DolbyVisionMark(
    color: androidx.compose.ui.graphics.Color,
    markHeight: androidx.compose.ui.unit.Dp,
) {
    androidx.compose.foundation.Canvas(
        modifier = Modifier
            .height(markHeight)
            .width(markHeight * 1.15f),
    ) {
        val h = size.height
        val r = h / 2f

        /* 左 D：圆心在左边缘上，取右半圆（x ∈ [0, r]） */
        drawPath(
            path = androidx.compose.ui.graphics.Path().apply {
                moveTo(0f, 0f)
                arcTo(
                    rect = androidx.compose.ui.geometry.Rect(-r, 0f, r, h),
                    startAngleDegrees = -90f,
                    sweepAngleDegrees = 180f,
                    forceMoveTo = false,
                )
                close()
            },
            color = color,
        )

        /* 右 D：圆心在右边缘上，取左半圆（x ∈ [w-r, w]） */
        val rightCx = size.width
        drawPath(
            path = androidx.compose.ui.graphics.Path().apply {
                moveTo(rightCx, 0f)
                arcTo(
                    rect = androidx.compose.ui.geometry.Rect(rightCx - r, 0f, rightCx + r, h),
                    startAngleDegrees = 90f,
                    sweepAngleDegrees = 180f,
                    forceMoveTo = false,
                )
                close()
            },
            color = color,
        )
    }
}

/**
 * 屏幕锁定按钮。
 *
 * ## 为什么做成圆形半透明而不是普通 IconButton
 *
 * 它**浮在画面上**，没有控制栏那条黑底衬着。纯图标在亮场景里会
 * 完全看不见，所以需要一层 40% 黑的圆底 —— 既保证可读，又不至于
 * 像控制栏那样挡掉一大片画面。
 *
 * ## 两个都调同一个 `onClick`
 *
 * 左右两个按钮不是「左锁右解」这种分工，而是**同一个动作的两个
 * 落点**，方便左右手。所以它们永远同图标、同状态、同行为。
 */
@Composable
private fun LockButton(
    locked: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(Color(0x66000000))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (locked) Icons.Filled.Lock else Icons.Filled.LockOpen,
            contentDescription = if (locked) "解除屏幕锁定" else "锁定屏幕",
            tint = Color(0xFFE8EDF7),
            modifier = Modifier.size(20.dp),
        )
    }
}










/**
 * 一次手势的归属。
 *
 * 判定后**锁死**，避免「先横滑再竖滑」时模式来回跳。
 */
private enum class GestureMode {
    /** 还没判定（可能是点击）。 */
    UNDECIDED,

    /** 横滑：拖进度。 */
    SEEK,

    /** 竖滑：左边亮度、右边音量。 */
    VERTICAL,

    /** 双指：缩放画面。 */
    ZOOM,
}

/** 倍速档位（点一下循环）。 */
private val PLAYBACK_RATES = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f)

/**
 * 设置屏幕亮度。
 *
 * ## 为什么改 window 属性而不是系统设置
 *
 * `Settings.System.SCREEN_BRIGHTNESS` 要写系统设置（需要权限，
 * 而且会改掉用户全局亮度）。播放器里调亮度应该**只作用于当前页面**，
 * 退出后恢复 —— 这正是 `WindowManager.LayoutParams.screenBrightness`
 * 的语义。
 *
 * 值域 0~1，其中 0 是「跟随系统」，所以下限取 0.02 避免变成全黑。
 */
private fun applyBrightness(context: android.content.Context, value: Float) {
    val activity = context.findActivity() ?: return
    runCatching {
        val lp = activity.window.attributes
        lp.screenBrightness = value.coerceIn(0.02f, 1f)
        activity.window.attributes = lp
    }
}

/** 设置媒体音量。 */
private fun applyVolume(context: android.content.Context, value: Int) {
    runCatching {
        val am = context.getSystemService(android.content.Context.AUDIO_SERVICE)
            as? android.media.AudioManager ?: return
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, value, 0)
    }
}



/**
 * 倍速的显示文案。
 *
 * 1.0 显示成 "1.0" 很冗余，1.25 显示成 "1.2" 又丢了精度。
 * 规则：整数倍显示整数（"2x"），非整数保留两位并去掉尾零（"1.25x" / "1.5x"）。
 */
private fun trimRate(rate: Float): String {
    return if (kotlin.math.abs(rate - rate.toInt()) < 0.001f) {
        rate.toInt().toString()
    } else {
        "%.2f".format(rate).trimEnd('0').trimEnd('.')
    }
}



/**
 * 字幕延迟的显示文案。
 *
 * 规则：
 *   · 0       → `0.0s`（不显示符号，看起来像"没偏移"）
 *   · 正数     → `+0.5s`（字幕延后出现）
 *   · 负数     → `-1.0s`（字幕提前出现）
 *
 * 保留一位小数 —— 我们的调节粒度就是 500ms，再多一位是噪音。
 */
private fun formatDelay(ms: Long): String {
    if (ms == 0L) return "0.0s"
    val seconds = ms / 1000f
    return if (seconds > 0) {
        "+%.1fs".format(seconds)
    } else {
        "%.1fs".format(seconds)
    }
}



/**
 * ISO-639-2 三字母语言码 → 中文名。
 *
 * MP4 的 `mdhd` 里存的是三字母码（`chi` / `eng` / `jpn`…），
 * 用户看不懂，转成中文。
 *
 * 常见码表覆盖影视里 99% 的情况；不认识的原样显示（比如 `und`
 * 是"未定义"，直接显示成"未标注"）。
 */
private fun audioLanguageLabel(code: String): String {
    if (code.isBlank()) return "未标注"
    return when (code.lowercase()) {
        "chi", "zho", "cmn" -> "国语"
        "yue" -> "粤语"
        "eng" -> "英语"
        "jpn" -> "日语"
        "kor" -> "韩语"
        "fra", "fre" -> "法语"
        "deu", "ger" -> "德语"
        "spa" -> "西班牙语"
        "rus" -> "俄语"
        "ita" -> "意大利语"
        "por" -> "葡萄牙语"
        "tha" -> "泰语"
        "hin" -> "印地语"
        "und" -> "未标注"
        else -> code
    }
}

/** MP4 audio sample entry → 可读的编码名。 */
private fun audioCodecLabel(fourcc: String): String = when (fourcc.lowercase()) {
    "mp4a" -> "AAC"
    "ac-3" -> "杜比 AC-3"
    "ec-3" -> "杜比 EAC-3"
    "dtsc" -> "DTS"
    "flac" -> "FLAC"
    "opus" -> "Opus"
    "alac" -> "ALAC"
    else -> fourcc
}

/** 声道数 → 布局名。 */
private fun channelLabel(ch: Int): String = when (ch) {
    1 -> "单声道"
    2 -> "立体声"
    6 -> "5.1"
    8 -> "7.1"
    else -> "${ch}声道"
}

/**
 * 画质抽屉。
 *
 * ## 为什么叫"抽屉"却做成了面板
 *
 * Master 要的交互是「点画质按钮 → 弹抽屉」。这里用居中/靠右的
 * 半透明面板实现，和字幕面板同一套视觉，用户不用学两套。
 *
 * ## 三块内容
 *
 * ```
 * 画质
 *   3840×2160 · 杜比视界 · HEVC 10bit · 25.0Mbps     ← 当前片源实况
 *   [原画]  [低清]
 *
 * 解码
 *   [硬解] [硬解+] [软解] [软解+]
 *   硬解不可用时的置灰 + 一行说明
 *
 * 音轨
 *   国语 · AAC · 立体声
 *   粤语 · AAC · 5.1
 * ```
 */
@Composable
private fun QualityDrawer(
    video: Mp4Probe.VideoInfo?,
    vlcWidth: Int,
    vlcHeight: Int,
    bitrate: Int,
    caps: DisplayCapabilities.Result,
    decoderMode: DecoderMode,
    decoderNotice: String?,
    hardwareAvailable: Boolean,
    /**
     * 片源是杜比视界时置 true：软解档位置灰不可选。
     *
     * 杜比视界的像素是 IPTPQc2，软解路径（avcodec + swscale）没有任何
     * 一层认识它 —— 切过去不是「画质差」而是整屏偏色（Profile 5 尤其离谱）。
     * 与其让用户点出一个坏画面，不如直接关掉这个选项。
     */
    doviBlocksSoftware: Boolean = false,
    audioTracks: List<Pair<Int, String>>,
    currentAudio: Int,
    onDecoder: (DecoderMode) -> Unit,
    onAudio: (Int) -> Unit,
    onDismiss: () -> Unit,
    fullscreen: Boolean,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xE6000000))
            .clickable(
                indication = null,
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
            ) { onDismiss() }
            /*
             * 边距加在**外层**，不要加在 Column 里面。
             *
             * 加在 Column 上时，`widthIn(max=360dp)` + `padding(end=20dp)`
             * 会让实际占位变成 380dp，而 `CenterEnd` 又把它贴到屏幕右缘 ——
             * 结果右半边被屏幕切掉（真机截图里"硬解"两个字只露一半）。
             *
             * 加在外层 Box 上，Column 就在内边距之内对齐，不会被裁。
             */
            .then(if (fullscreen) Modifier.padding(end = 20.dp) else Modifier),
        contentAlignment = if (fullscreen) Alignment.CenterEnd else Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 360.dp)
                .background(Color(0xA61A1A22), shape = RoundedCornerShape(12.dp))
                .padding(16.dp)
                .clickable(
                    indication = null,
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                ) { },
        ) {
            // ------------------------------------------------ 画质
            Text("画质", color = Color.White, fontSize = 15.sp)

            Box(Modifier.padding(top = 6.dp))
            /*
             * 当前片源实况。
             *
             * 分辨率优先用 MP4 探测的（准确），退化到 VLC 的（第一帧后才有）。
             * HDR 类型只有 MP4 探测能给出 —— VLC 的 profile 永远是 -1。
             */
            val w = video?.width ?: vlcWidth
            val h = video?.height ?: vlcHeight
            val resLabel = when {
                w <= 0 || h <= 0 -> "分辨率未知"
                w >= 3800 -> "4K"
                w >= 2500 -> "2K"
                w >= 1900 -> "1080P"
                w >= 1200 -> "720P"
                else -> "${w}P"
            }

            Text(
                text = buildString {
                    if (w > 0 && h > 0) {
                        append("$resLabel  ${w}×$h")
                    } else {
                        append(resLabel)
                    }
                    /*
                     * 规格串：编码 · 色深 · 动态范围 · 帧率 · 码率
                     *
                     * 各项都只在**确实拿到了**才拼上去 —— 探测失败时
                     * 宁可少一项，也不显示 "0bit" / "0fps" 这种假数据。
                     */
                    video?.let { v ->
                        if (v.codec.isNotBlank()) {
                            append(" · ")
                            append(v.codec)
                        }
                        if (v.bitDepth in 8..16) {
                            append(" · ")
                            append("${v.bitDepth}bit")
                        }
                        if (v.hdr != Mp4Probe.HdrType.SDR) {
                            append(" · ")
                            append(v.hdr.label)
                        }
                        if (v.frameRate > 0.0) {
                            append(" · ")
                            append(formatFps(v.frameRate))
                        }
                    }
                    if (bitrate > 0) {
                        append(" · ")
                        append("%.1fMbps".format(bitrate / 1_000_000f))
                    }
                },
                color = overlayAccent(),
                fontSize = 13.sp,
            )

            /*
             * 设备 HDR 支持提示。
             *
             * 片源是 HDR 但屏幕不支持时，用户会觉得"颜色发灰"，
             * 这里点明原因，省得以为是播放器的锅。
             */
            if (video?.hdr != null &&
                video.hdr != Mp4Probe.HdrType.SDR &&
                !caps.hdrTypes.contains(video.hdr)
            ) {
                Text(
                    text = "此片是${video.hdr.label}，但设备屏幕不支持，" +
                        "画面会按 SDR 显示（颜色偏灰是正常的）",
                    color = Color(0xFFFFB74D),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            /*
             * 杜比视界状态说明。
             *
             * ## 这段原本是「引擎不支持」的告警，现在结论反了
             *
             * 旧文案写着「当前播放引擎不支持杜比视界的动态元数据，
             * 画面颜色会偏粉或偏绿」—— 那是**换自编译 LibVLC 之前**
             * 的事实：官方 libvlc-all 没有 `video/dolby-vision`，
             * 通用 HEVC 解码器不处理 RPU，画面确实紫绿。
             *
             * 现在项目内置的是打过 58 个 DV 补丁的 VLC 3.0.25，
             * 走 opaque 直通让 `c2.qti.dv.decoder` 出画，颜色由硬件
             * 还原。真机日志：`Dolby Vision profile 5 (no EL):
             * decoder c2.qti.dv.decoder`，满帧零丢帧。
             *
             * 所以这里改成**如实报告当前状态**：
             *
             * - 设备支持 DV 且片源是 DV → 说明正在硬解直通（正面信息）
             * - 设备不支持 → 才提醒可能偏色
             *
             * 判据只依赖 `caps`（设备声明的 HDR 能力），
             * 不再猜引擎。
             */
            if (video?.hdr == Mp4Probe.HdrType.DOLBY_VISION) {
                val dvSupported =
                    caps.hdrTypes.contains(Mp4Probe.HdrType.DOLBY_VISION)
                Text(
                    text = if (dvSupported) {
                        "杜比视界 · 硬件直通解码，颜色由解码器还原（不做软件色调映射）"
                    } else {
                        "此设备未声明支持杜比视界：Profile 5 片源可能偏色，" +
                            "Profile 8 会退到 HDR10 兼容层"
                    },
                    color = if (dvSupported) Color(0xFF81C784) else Color(0xFFFFB74D),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            // ------------------------------------------------ 解码
            Box(Modifier.padding(top = 14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("解码", color = Color(0xFF8A94A6), fontSize = 12.sp)
                Text(
                    text = decoderMode.label,
                    color = overlayAccent(),
                    fontSize = 12.sp,
                )
            }

            Row(modifier = Modifier.padding(top = 4.dp)) {
                DecoderMode.entries.forEach { mode ->
                    /*
                     * 两处置灰：
                     * · 硬解档位在设备不支持时（走不了硬解）
                     * · 软解档位在片源是杜比视界时（软解必偏色，见参数注释）
                     *
                     * 不是"点了没反应"，而是真的视觉上灰掉、点不动 ——
                     * 用户一眼就知道这个选择在这里不存在。
                     */
                    val enabled = when {
                        mode.isHardware && !hardwareAvailable -> false
                        mode == DecoderMode.SOFTWARE && doviBlocksSoftware -> false
                        else -> true
                    }
                    Text(
                        text = mode.label,
                        color = when {
                            !enabled -> Color(0xFF4A4F5C)
                            mode == decoderMode -> overlayAccent()
                            else -> Color(0xFFE8EDF7)
                        },
                        fontSize = 13.sp,
                        modifier = Modifier
                            .clickable(enabled = enabled) { onDecoder(mode) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }

            /*
             * 说明文字。
             *
             * 两种情况要解释：
             *   · 设备压根没有硬解器（置灰的理由）
             *   · 系统自动降级过（Master 要的"说明理由"）
             */
            val hint = when {
                !hardwareAvailable ->
                    "这台设备没有可用的硬件解码器，只能软件解码"
                decoderNotice != null -> decoderNotice
                else -> decoderMode.description
            }
            Text(
                text = hint,
                color = if (!hardwareAvailable) Color(0xFFFFB74D) else Color(0xFF8A94A6),
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 2.dp),
            )

            // ------------------------------------------------ 音轨
            Box(Modifier.padding(top = 14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("音轨", color = Color(0xFF8A94A6), fontSize = 12.sp)
                if (audioTracks.size > 1) {
                    Text(
                        text = "${audioTracks.size} 条",
                        color = Color(0xFF8A94A6),
                        fontSize = 11.sp,
                    )
                }
            }

            if (audioTracks.isEmpty()) {
                Text(
                    "（没有识别到音轨）",
                    color = Color(0xFF8A94A6),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                audioTracks.forEach { (id, label) ->
                    Text(
                        text = if (id == currentAudio) "✓  $label" else "     $label",
                        color = if (id == currentAudio) overlayAccent() else Color(0xFFE8EDF7),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onAudio(id) }
                            .padding(vertical = 7.dp),
                    )
                }
            }
        }
    }
}


/**
 * 音轨的显示文案。
 *
 * ## 为什么不再一律显示「未标注」
 *
 * MP4 的 `mdhd.language` 是 `und` 或 0 时表示**文件压根没写语言**
 * （规范里的 "undetermined"）。这是容器层面的官方说法：信息不存在。
 *
 * 想补上只有两条路，都不划算：
 *   · 从文件名猜（`CHS`/`ENG`）—— 猜错比不标更糟
 *   · 音频指纹 + ML 语言识别 —— 要引入上百 MB 的模型、解码音频、
 *     首次等几秒，嘈杂场景还不准。破坏性远超收益。
 *
 * 所以改成**按信息量决定显示什么**：
 *
 * ```
 * 只有 1 条音轨   →  AAC · 立体声          （没有歧义，不需要语言）
 * 多条且无语言    →  音轨 2 · AAC · 立体声   （用序号区分，这是唯一的信息）
 * 有语言标记      →  国语 · AAC            （正常显示）
 * ```
 *
 * 「未标注」只会在「多条音轨里某条没写语言、另一条写了」时出现 ——
 * 那时它才真的传达了「这条不知道是哪国话」。
 */
private fun buildAudioLabel(
    meta: Mp4Probe.AudioInfo?,
    ordinal: Int,
    total: Int,
): String {
    val lang = meta?.language.orEmpty()
    val hasRealLang = lang.isNotBlank() &&
        !lang.equals("und", ignoreCase = true)

    return buildString {
        when {
            hasRealLang -> append(audioLanguageLabel(lang))
            // 多条音轨：用序号区分（这是文件里唯一可靠的信息）
            total > 1 -> append("音轨 $ordinal")
            // 单条音轨：不标语言，直接说编码
            else -> Unit
        }

        if (meta != null) {
            if (isNotEmpty() && meta.codec.isNotBlank()) append(" · ")
            if (meta.codec.isNotBlank()) append(audioCodecLabel(meta.codec))
            if (meta.channels > 0) {
                if (isNotEmpty()) append(" · ")
                append(channelLabel(meta.channels))
            }
        }
    }.ifBlank { "音轨 $ordinal" }
}

/**
 * 播放器浮层上的强调色：当前主题的 accent，在黑底上提亮一档。
 *
 * 为什么提亮：墨青这类深 accent 直接放在半透明黑底上对比度不足，
 * 提亮后既保留主题辨识度，又保证进度条/选中项看得清。
 */
@Composable
private fun overlayAccent(): Color {
    val c = LocalAppColors.current.accent
    return Color(
        red = c.red + (1f - c.red) * 0.22f,
        green = c.green + (1f - c.green) * 0.22f,
        blue = c.blue + (1f - c.blue) * 0.22f,
        alpha = 1f,
    )
}
