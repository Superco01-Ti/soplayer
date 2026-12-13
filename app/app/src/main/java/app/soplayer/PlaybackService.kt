package app.soplayer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 播放期间的前台服务：持有媒体会话与媒体通知。
 *
 * ## 它解决什么（Master 2026-12-13）
 *
 * App 转入后台后，要能通过系统岛 / 通知控制播放、暂停。
 *
 * Android 侧能同时做到「后台可见」和「可被系统岛识别」的，
 * 只有**媒体通知**这一条路：
 *
 * | 平台 | 媒体通知接好之后 |
 * |---|---|
 * | 小米超级岛（HyperOS） | 官方文档：已接入媒体通知的应用自动上岛 |
 * | vivo 原子岛 / OPPO / 其他 | 同为系统媒体控制的渲染层，多数同源识别 |
 * | 原生 Android | 锁屏媒体卡片 + 通知栏媒体控件 |
 *
 * 而厂商**专项**岛参数（小米超级岛的业务字段、vivo 的 superx.island）
 * 需要开发者平台开通服务、提报场景、设备白名单审核 —— 那是运营动作，
 * 不是代码能自己开通的。接好媒体通知是本 App 唯一能自主完成的部分。
 *
 * ## 生命周期
 *
 * 进播放页时 [start]，离开播放页时 [stop]。
 * 播放中按 Home 退到后台：Activity 只是 stop，服务仍是前台，
 * 进程优先级高、播放器不被回收，岛与通知都能控制。
 *
 * 边界：Activity 若被系统彻底回收，Compose 里的播放器实例会随进程消失。
 * 真正的「进程级后台播放」需要把播放器搬进服务，那是更大的重构，
 * 不在本次范围（见 [PlaybackBridge] 的说明）。
 */
class PlaybackService : Service() {

    private var session: MediaSessionCompat? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 上一次通知里的播放态与标题，用来判断「真变了才重建通知」。 */
    private var lastPlaying: Boolean? = null
    private var lastTitle: String = ""
    private var lastSubtitle: String = ""
    private var lastPosterPath: String = ""
    private var lastHasNext: Boolean = false
    private var lastHasPrev: Boolean = false

    /** 本集海报位图缓存（按 posterPath 键），避免每次状态变化都重新拉图。 */
    private var cachedPosterPath: String = ""
    private var cachedPoster: android.graphics.Bitmap? = null

    /** 正在拉哪一张海报（防重复起线程）。主线程读写。 */
    private var posterLoadingPath: String = ""

    override fun onCreate() {
        super.onCreate()
        createChannel()
        setupSession()

        /*
         * 桥的状态变化 → 刷新通知。
         *
         * 回调可能来自 VLC 事件线程，一律切主线程再动通知。
         */
        PlaybackBridge.onStateChanged = { st ->
            mainHandler.post { onBridgeChanged(st) }
        }

        /* 前台服务必须立刻带通知，否则会被系统判定为违规启动。 */
        val st = PlaybackBridge.state
        startForeground(NOTIFICATION_ID, buildNotification(st))
        pushSessionState(st)
        lastPlaying = st.isPlaying
        lastTitle = st.title
        lastSubtitle = st.subtitle
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        /*
         * 通知上的播放/暂停按钮走的是 getService，会打到这里。
         *
         * ## 为什么按钮不直接调 PlaybackBridge
         *
         * PendingIntent 只能指向组件（Activity / Service / Broadcast），
         * 不能指向内存里的单例。所以按钮先起这个服务、带上 action，
         * 由服务在活着的进程里转给桥 —— 桥再用 UI 注册的 controller
         * 操作真正的播放器。
         */
        when (intent?.action) {
            ACTION_TOGGLE -> {
                if (PlaybackBridge.state.isPlaying) {
                    PlaybackBridge.pause()
                } else {
                    PlaybackBridge.play()
                }
            }
            ACTION_NEXT -> PlaybackBridge.skipNext()
            ACTION_PREV -> PlaybackBridge.skipPrevious()
        }
        /*
         * 不做重投递：这个服务跟着播放页走，
         * 进程被杀后重新拉起来也没有播放器可控制，重建一个空服务没意义。
         * 用 NOT_STICKY + 由 UI 决定何时 start 更干净。
         */
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        PlaybackBridge.onStateChanged = null
        session?.let {
            it.isActive = false
            it.release()
        }
        session = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 会话

    private fun setupSession() {
        val s = MediaSessionCompat(this, SESSION_TAG)
        s.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() {
                PlaybackBridge.play()
            }

            override fun onPause() {
                PlaybackBridge.pause()
            }

            override fun onSeekTo(pos: Long) {
                PlaybackBridge.seekTo(pos)
            }

            override fun onSkipToNext() {
                PlaybackBridge.skipNext()
            }

            override fun onSkipToPrevious() {
                PlaybackBridge.skipPrevious()
            }

            /*
             * 停止 = 退出播放。这里只暂停并把通知收掉，
             * 不强行 navigation 回上一页 —— 后台不该操纵前台路由。
             */
            override fun onStop() {
                PlaybackBridge.pause()
                stopSelf()
            }
        })
        s.isActive = true
        session = s
    }

    private fun onBridgeChanged(st: PlaybackBridge.State) {
        if (!st.active) {
            /* 播放页已退出：收通知并结束服务 */
            stopSelf()
            return
        }
        pushSessionState(st)

        /*
         * 只有播放态 / 标题真的变了才重建通知。
         *
         * 位置不动通知：`setState` 里已经带了播放速度，
         * 系统会自己插值进度条。为进度每帧重建通知纯属浪费
         * （还会触发一批 NotificationListenerService 回调）。
         */
        val changed = st.isPlaying != lastPlaying ||
            st.title != lastTitle ||
            st.subtitle != lastSubtitle ||
            st.posterPath != lastPosterPath ||
            st.hasNext != lastHasNext ||
            st.hasPrev != lastHasPrev
        if (changed) {
            lastPlaying = st.isPlaying
            lastTitle = st.title
            lastSubtitle = st.subtitle
            lastPosterPath = st.posterPath
            lastHasNext = st.hasNext
            lastHasPrev = st.hasPrev
            notificationManager()?.notify(NOTIFICATION_ID, buildNotification(st))
        }
    }

    /** 把播放态写进会话，锁屏与岛读的是这里。 */
    private fun pushSessionState(st: PlaybackBridge.State) {
        val s = session ?: return
        val state = if (st.isPlaying) {
            PlaybackStateCompat.STATE_PLAYING
        } else {
            PlaybackStateCompat.STATE_PAUSED
        }
        val meta = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, st.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, st.subtitle)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, st.durationMs)
        /*
         * 海报进会话：系统岛 / 锁屏读的是 ALBUM_ART。
         *
         * ## 为什么异步拉（真机踩坑）
         *
         * 早先在主线程同步拉图：CDN 首拉约 1.9 秒，主线程被堵住，
         * 状态推送赶不上，图拉失败还把空结果写进缓存，
         * 之后再也不重试 —— 表现就是「只有片名、没有海报」。
         *
         * 现在：主线程只读缓存；没命中就起子线程拉，
         * 拉到回主线程补一次会话+通知推送；拉失败不写缓存，
         * 下次状态变化再试。同一路径只起一个线程。
         */
        val poster = cachedPoster?.takeIf { cachedPosterPath == st.posterPath }
        if (poster != null) {
            meta.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, poster)
        } else {
            ensurePosterLoading(st.posterPath)
        }
        s.setMetadata(meta.build())
        /*
         * 切集动作按需声明：没有下一集就不报 SKIP_TO_NEXT，
         * 系统岛那边的按钮会自己消失，不会留一个点了没反应的假按钮。
         */
        var actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_STOP
        if (st.hasNext) actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_NEXT
        if (st.hasPrev) actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        s.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(state, st.positionMs, if (st.isPlaying) 1.0f else 0f)
                .build()
        )
    }

    // ---------------------------------------------------------------- 通知

    private fun buildNotification(st: PlaybackBridge.State): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(st.title.ifBlank { "正在播放" })
            .setContentText(st.subtitle)
            .setColor(Color.WHITE)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openPlayerIntent())

        /*
         * 三按钮：上一集 / 播放暂停 / 下一集。
         *
         * 没有下一集时下一集按钮不加（而不是加了置灰）——
         * 通知按钮没有可靠的置灰态，加一个点了没反应的按钮
         * 只会让用户以为坏了。会话的 ACTION 位同样只在可切时声明，
         * 两边保持一致。
         */
        if (st.hasPrev) {
            builder.addAction(
                NotificationCompat.Action(
                    android.R.drawable.ic_media_previous, "上一集",
                    serviceAction(ACTION_PREV),
                )
            )
        }
        val toggleAction = if (st.isPlaying) {
            NotificationCompat.Action(
                android.R.drawable.ic_media_pause, "暂停",
                serviceAction(ACTION_TOGGLE),
            )
        } else {
            NotificationCompat.Action(
                android.R.drawable.ic_media_play, "播放",
                serviceAction(ACTION_TOGGLE),
            )
        }
        builder.addAction(toggleAction)
        if (st.hasNext) {
            builder.addAction(
                NotificationCompat.Action(
                    android.R.drawable.ic_media_next, "下一集",
                    serviceAction(ACTION_NEXT),
                )
            )
        }

        /* 海报大图：岛展开态和通知展开态都读它（只读缓存，异步拉到后会补推送）。 */
        cachedPoster?.takeIf { cachedPosterPath == st.posterPath }?.let { builder.setLargeIcon(it) }

        session?.let { s ->
            val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(s.sessionToken)
            /*
             * 收起态最多 3 个按钮，按实际加了几个从后往前数：
             * 有上一集 → [prev, toggle, next] 显示全 3 个；
             * 没有 → 只剩 toggle。
             * setShowActionsInCompactView 的序号从 0 数起，
             * 必须和 addAction 的顺序对齐。
             */
            val indices = mutableListOf<Int>()
            var base = 0
            if (st.hasPrev) { indices.add(base++); }
            indices.add(base++) // toggle 永远在
            if (st.hasNext) indices.add(base)
            mediaStyle.setShowActionsInCompactView(*indices.toIntArray())
            builder.setStyle(mediaStyle)
        }
        return builder.build()
    }

    /**
     * 子线程拉海报，拉到回主线程补推送。
     *
     * ## 失败不写缓存
     *
     * 早先的同步版拉失败也写缓存（null），之后同路径再也不重试。
     * 现在只有成功才写缓存；失败只清掉「正在拉」标记，
     * 下次状态变化（暂停/切集/进度推送）会再试。
     *
     * 真机实测 CDN 首拉约 1.9 秒，超时给 8 秒；
     * 拉不到不阻塞播放，只是不带图。
     */
    private fun ensurePosterLoading(posterPath: String) {
        if (posterPath.isBlank()) return
        if (cachedPosterPath == posterPath && cachedPoster != null) return
        if (posterLoadingPath == posterPath) return
        posterLoadingPath = posterPath
        Thread {
            val url = if (posterPath.startsWith("http")) posterPath else TmdbClient.IMG_POSTER + posterPath
            val bmp = runCatching {
                val req = okhttp3.Request.Builder().url(url).build()
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else resp.body?.byteStream()?.use { stream ->
                        android.graphics.BitmapFactory.decodeStream(stream)
                    }
                }
            }.getOrNull()
            mainHandler.post {
                if (posterLoadingPath == posterPath) posterLoadingPath = ""
                if (bmp != null) {
                    cachedPosterPath = posterPath
                    cachedPoster = bmp
                    /* 图到了：立刻补一次会话+通知（用户正在盯着岛看） */
                    val st = PlaybackBridge.state
                    if (st.active && st.posterPath == posterPath) {
                        pushSessionState(st)
                        notificationManager()?.notify(NOTIFICATION_ID, buildNotification(st))
                        lastPosterPath = st.posterPath
                    }
                } else {
                    android.util.Log.w("PlaybackService", "海报拉取失败 path=$posterPath")
                }
            }
        }.apply { name = "poster-load"; start() }
    }

    private fun openPlayerIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun serviceAction(action: String): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = notificationManager() ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID, "播放控制", NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "播放时的媒体控制，显示在通知栏与锁屏"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun notificationManager(): NotificationManager? =
        getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    companion object {
        private const val CHANNEL_ID = "playback_control"
        private const val NOTIFICATION_ID = 1001
        private const val SESSION_TAG = "SoPlayer"

        /** 通知上的播放/暂停按钮。 */
        private const val ACTION_TOGGLE = "app.soplayer.PLAYBACK_TOGGLE"
        private const val ACTION_NEXT = "app.soplayer.PLAYBACK_NEXT"
        private const val ACTION_PREV = "app.soplayer.PLAYBACK_PREV"

        /** 进播放页：拉起前台服务，媒体通知与岛从此可用。 */
        fun start(context: Context) {
            val intent = Intent(context, PlaybackService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { e ->
                android.util.Log.w("PlaybackService", "启动前台服务失败：${e.message}")
            }
        }

        /** 离开播放页：收掉通知并结束服务。 */
        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, PlaybackService::class.java))
            }
        }
    }
}
