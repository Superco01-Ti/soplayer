package app.soplayer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * 更新下载的后台服务。
 *
 * ## 为什么单独一个服务
 *
 * 旧路径在页面协程里下载：切到后台就停、杀进程就丢。
 * 新要求是「用户选升级后切后台仍保持自动更新」，
 * 所以下载必须住在前台服务里，进程活着就继续。
 *
 * ## 与通知的关系（Master 定）
 *
 * - 下载中：通知栏显示进度，可随时切回/继续
 * - 下载完成：**不自动弹安装**。通知更新为「点按安装」，
 *   用户点通知（或切回前台确认）才拉起安装器。
 *
 * 这就是「后台完成不自动弹出安装，除非用户切入前台或者手动点击
 * 系统通知栏才弹出安装程序」的实现方式 —— Android 本身也
 * 不允许后台直接拉 Activity（后台启动限制），所以只能这样。
 */
class UpdateDownloader : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var job: Thread? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification(0, 0, "准备下载…", done = false))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(EXTRA_URL).orEmpty()
        val version = intent?.getStringExtra(EXTRA_VERSION).orEmpty()
        if (url.isNotBlank() && job == null) {
            job = Thread {
                runDownload(url, version)
            }.apply { name = "update-download"; start() }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun runDownload(url: String, version: String) {
        var lastPct = -1
        val result = kotlinx.coroutines.runBlocking {
            WebSupport.downloadUpdateStatic(
                ctx = this@UpdateDownloader,
                url = url,
                onProgress = { done, total ->
                    /* 回喂页面行内进度（设置页手动检查时看得到） */
                    pageProgress?.invoke(done, total)
                    val pct = if (total > 0) ((done * 100) / total).toInt() else 0
                    if (pct != lastPct) {
                        lastPct = pct
                        mainHandler.post {
                            notificationManager()?.notify(
                                NOTIFICATION_ID,
                                buildNotification(done, total, null, done = false),
                            )
                        }
                    }
                },
                onStage = { stage ->
                    mainHandler.post {
                        notificationManager()?.notify(
                            NOTIFICATION_ID,
                            buildNotification(0, 0, stage, done = false),
                        )
                    }
                },
            )
        }

        result.fold(
            onSuccess = { path ->
                /* 先回喂页面结果（行内状态），再摘桥避免重复回调 */
                pageResult?.invoke(true, null)
                pageProgress = null
                pageResult = null
                mainHandler.post {
                    notificationManager()?.notify(
                        NOTIFICATION_ID,
                        buildNotification(0, 0, "下载完成，点按安装", done = true, apkPath = path),
                    )
                    stopForeground(false)
                }
            },
            onFailure = { e ->
                pageResult?.invoke(false, e.message)
                pageProgress = null
                pageResult = null
                mainHandler.post {
                    notificationManager()?.notify(
                        NOTIFICATION_ID,
                        buildNotification(0, 0, "下载失败：${e.message?.take(60) ?: "未知错误"}", done = false, failed = true),
                    )
                    stopForeground(false)
                }
                android.util.Log.w("UpdateDownloader", "更新下载失败", e)
            },
        )
        job = null
    }

    /**
     * @param stageText 阶段文案（「准备下载…」「校验安装包…」）；为 null 时按进度显示百分比
     * @param done      下载完成：通知变「点按安装」
     * @param failed    失败：通知变错误文案，点击只进 App
     * @param apkPath   完成时附带，点通知时带给 MainActivity 拉起安装
     */
    private fun buildNotification(
        doneBytes: Long,
        totalBytes: Long,
        stageText: String?,
        done: Boolean,
        failed: Boolean = false,
        apkPath: String = "",
    ): Notification {
        val pct = if (totalBytes > 0) ((doneBytes * 100) / totalBytes).toInt() else 0
        val title = when {
            done -> "新版本下载完成"
            failed -> "更新下载失败"
            else -> "正在下载更新"
        }
        val text = when {
            done -> "点按安装新版本"
            stageText != null -> stageText
            totalBytes > 0 -> "已下载 $pct%"
            else -> "下载中…"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setOngoing(!done && !failed)

        if (!done && !failed && totalBytes > 0) {
            builder.setProgress(100, pct, false)
        } else if (!done && !failed) {
            builder.setProgress(0, 0, true)
        }

        val intent = if (done && apkPath.isNotBlank()) {
            /*
             * 点通知 → 进 App 并拉起安装。
             *
             * 用 MainActivity 而不是直接 ACTION_VIEW：安装 intent
             * 需要 NEW_TASK + FileProvider，逻辑封在 installApk 里，
             * 这里只带 path extra，由 App 在前台时执行。
             */
            Intent(this, MainActivity::class.java).apply {
                action = ACTION_INSTALL
                putExtra(EXTRA_APK_PATH, apkPath)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        } else {
            Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.setContentIntent(pi)
        return builder.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = notificationManager() ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID, "应用更新", NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "更新下载进度与安装入口"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun notificationManager(): NotificationManager? =
        getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    companion object {
        private const val CHANNEL_ID = "app_update"
        private const val NOTIFICATION_ID = 1002

        const val ACTION_INSTALL = "app.soplayer.INSTALL_UPDATE"
        const val EXTRA_URL = "apk_url"
        const val EXTRA_VERSION = "version"
        const val EXTRA_APK_PATH = "apk_path"

        /**
         * 页面进度桥（进程内单例）。
         *
         * ## 为什么需要它
         *
         * 设置页手动检查更新时，页面靠 `__onUpdateProgress` 看行内进度。
         * 下载挪进后台服务后，服务只更新系统通知、不回喂页面，
         * 页面进度条就断了（真机报）。
         *
         * 这里挂一个回调：MainActivity 起下载时注册（绑到本次
         * onProgress），服务每次进度变化同时调它；
         * 结果回来（成功/失败）调一次 onResult 后自动摘掉。
         * 没注册（纯启动自动检测触发的后台下载）时静默跳过。
         */
        @Volatile
        var pageProgress: ((done: Long, total: Long) -> Unit)? = null

        @Volatile
        var pageResult: ((ok: Boolean, error: String?) -> Unit)? = null

        /** 用户选升级：拉起后台下载服务。 */
        fun start(context: Context, url: String, version: String) {
            val intent = Intent(context, UpdateDownloader::class.java).apply {
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_VERSION, version)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { e ->
                android.util.Log.w("UpdateDownloader", "启动更新服务失败：${e.message}")
            }
        }
    }
}
