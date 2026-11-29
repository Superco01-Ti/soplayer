package app.quarkcinema

import android.content.Context
import android.net.Uri
import android.util.Log
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia

/**
 * LibVLC 引擎的单例持有者。
 *
 * ## 为什么必须单例
 *
 * `LibVLC` 是**重型原生对象**：它内部跑着整个 libvlc 实例（解复用器、
 * 解码器、网络栈）。每 new 一次就是几 MB 原生内存 + 一堆线程。
 *
 * 播放页进出频繁，如果跟着 Compose 重组去 new，几个来回就 OOM。
 * 所以整个进程只持有一个，用 `INSTANCE` 懒加载。
 *
 * ## 为什么不用 Application 里初始化
 *
 * 用户可能从不打开播放页 —— 那时初始化 40MB 的引擎纯属浪费启动时间
 * 和内存。懒加载让它只在真正要播时才付出代价。
 */
object VlcEngine {

    private const val TAG = "VlcEngine"

    @Volatile
    private var libVlc: LibVLC? = null

    /*
     * 当前实例是用什么字幕参数建的。
     *
     * `sub-text-scale` / `sub-margin` 是 VLC 的全局选项，
     * 改了必须重建整个引擎。记下当前值才能判断「要不要重建」。
     */
    @Volatile
    private var currentSubtitleScale: Float = 1f

    @Volatile
    private var currentSubtitleMargin: Float = 0f

    /**
     * 取引擎实例，没有就造一个。
     *
     * ## 参数从哪来（对照网易爆米花 VlcPlayerImpl.s()）
     *
     * 下面这两条是**中文环境必须**的，不加会出问题：
     *
     * · `--subsdec-encoding=GB18030`
     *   国内字幕大量是 GBK/GB18030 编码。VLC 默认按 UTF-8 解，
     *   中文全是乱码。写死 GB18030 是因为它**向下兼容 GBK、GB2312**，
     *   而 UTF-8 字幕 VLC 会自己嗅探 BOM 正确识别 ——
     *   所以这一条只帮忙、不添乱。
     *
     * · `--no-http-ua-check`
     *   某些 CDN 会拿 UA 做校验。夸克客户端 UA 是我们拿原文件的
     *   关键（见 QuarkApi.DOWNLOAD_USER_AGENT），不能被 VLC 自己的
     *   UA 覆盖或改写。
     *
     * 其余参数保持默认 —— 少一个参数少一个坑。
     */
    fun get(
        context: Context,
        /**
         * 内嵌字幕字号倍数。与当前实例不一致时会重建引擎。
         *
         * 默认 1.0 = 不干预（VLC 用自己的默认字号）。
         */
        subtitleScale: Float = 1f,
        /** 内嵌字幕位置（0 贴底 ~ 1 抬起）。 */
        subtitleMarginRatio: Float = 0f,
    ): LibVLC {
        /*
         * 参数没变 → 复用现有实例。
         *
         * ## 为什么要比对而不是无条件返回
         *
         * 字幕字号/位置是 LibVLC 的**全局选项**，改了必须重建实例。
         * 但其他所有场景（进播放页、切集、切解码模式）都不该重建 ——
         * 重建 LibVLC 要重新加载 native 库，几百毫秒且会丢掉所有状态。
         *
         * 所以只在「字幕参数真的变了」时才重建。
         */
        synchronized(this) {
            val existing = libVlc
            if (existing != null &&
                kotlin.math.abs(currentSubtitleScale - subtitleScale) < 0.01f &&
                kotlin.math.abs(currentSubtitleMargin - subtitleMarginRatio) < 0.01f
            ) {
                return existing
            }

            if (existing != null) {
                Log.i(
                    TAG,
                    "字幕参数变化（字号 $currentSubtitleScale→$subtitleScale，" +
                        "位置 $currentSubtitleMargin→$subtitleMarginRatio），重建引擎",
                )
                runCatching { existing.release() }
                libVlc = null
            }

            currentSubtitleScale = subtitleScale
            currentSubtitleMargin = subtitleMarginRatio
        }

        synchronized(this) {
            libVlc?.let { return it }

            /*
             * 参数表。
             *
             * ## 教训：写错一个参数名，整个引擎起不来
             *
             * VLC 对未知 option 是**硬失败**（不是忽略）：
             *
             *   VLC-std: vlc: unknown option or missing mandatory argument
             *            `--no-http-ua-check'
             *   → IllegalStateException: can't create LibVLC instance
             *
             * 而报错离真因很远 —— Java 层只能看到一个没有 cause 的
             * IllegalStateException，真正的原因在 VLC-std 标签的 native 日志里。
             *
             * `--no-http-ua-check` 是网易爆米花**魔改版 VLC**才有的开关，
             * 官方 3.7.7 没有。所以这里只写官方一定认的参数。
             */
            val options = arrayListOf(
                // 中文必须：GB18030 兼容 GBK/GB2312，UTF-8 由 VLC 自行嗅探
                "--subsdec-encoding=GB18030",
            )

            /*
             * ## 试过但走不通：隧道播放（--mediacodec-tunneled-playback）
             *
             * 杜比视界 Profile 5 在非隧道模式下颜色不对（紫绿）。真机对照
             * 实验找到了「正确」的路径：
             *
             * | 播放器 | 解码器 | 输出队列 | 画面 |
             * |---|---|---|---|
             * | Just Player（Media3） | c2.qti.dv.decoder | DQin:0/0 | ✅ 正确 |
             * | 我们（VLC，非隧道） | c2.qti.dv.decoder | DQin:120/120 | ❌ 紫绿 |
             *
             * 差别不在解码器，在输出路径：隧道模式下解码器直连 Surface，
             * 由 Codec2 的 Dolby filter 还原 IPTPQc2；非隧道下 VLC 拿到
             * 裸 buffer 但不懂 IPTPQc2（3.0 的 libplacebo 连
             * `PL_COLOR_SYSTEM_DOLBYVISION` 都没有），只能当 YCbCr 解。
             *
             * **但 VLC 3.0 的隧道实现是半成品**，加上这个参数后：
             *
             *   VLC: AMediaCodec.configure failed
             *   VLC: StartMediaCodec failed
             *
             * 原因：`mediacodec_ndk.c` 只设了 `feature-tunneled-playback=1`，
             * 但没有 `audio-session-id`（隧道模式的 A/V 同步靠 AudioTrack
             * 的 session），也没有 MediaSync 驱动渲染时机 —— 这两块
             * VideoLAN 在 VLC 4.0 才补齐。所以这条路要通，得自己给
             * VLC 3.0 补 Java 层 AudioTrack session 传递 + native 侧
             * setInt32("audio-session-id") + MediaSync，工作量另算。
             *
             * 当前选择：不启用隧道，保持可用；DV Profile 5 的色彩问题
             * 见 docs/杜比视界.md 的「已知边界」。
             */

            /*
             * 内嵌字幕字号 —— `--freetype-rel-fontsize`。
             *
             * ## 这个值的语义是反的（真机三轮才确认）
             *
             * **数值越小，字幕越大。** 按常理写「档位↑ → 数值↑」会导致
             * 用户点 A+ 反而变小，实测连续两轮都是反的。
             *
             * 原因：VLC 用它算「一行能塞多少字」，数值小 = 字少 = 字大。
             *
             * 所以 `subtitleScale` 传进来时已经是反算过的值
             * （见 `SubtitlePrefs.embeddedScaleOf`，那里是减法）。
             * 这里只做**取整 + 夹紧**，不再做任何换算。
             *
             * | 面板档位 | 传进去的 rel | 实际效果 |
             * |---|---|---|
             * | -4 | 48 | 最小 |
             * | 0 | 24 | 基准（默认） |
             * | +4 | 0 → 夹到 5 | 最大 |
             *
             * ## 排查弯路（教训写在 docs/架构.md）
             *
             * 中途一度认定「标准 LibVLC 做不到」，还查了 VLC 4 文档和
             * Stremio issue 准备放弃。**那个结论是错的** —— 当时
             * `attachViews(subtitles=true)` 让字幕层被挤进 1dp 的 stub，
             * 画面偏移、字幕异常，选项效果被异常状态完全掩盖。
             *
             * 改回 `subtitles=false`、画面恢复正常后，同一个选项立刻生效。
             * **结论：先确保基线正常，再测变量。**
             */
            if (subtitleScale > 0f) {
                val rel = subtitleScale.toInt().coerceIn(5, 80)
                options.add("--freetype-rel-fontsize=$rel")
                Log.i(TAG, "字幕字号 freetype-rel-fontsize=$rel（越小越大）")
            }
            if (subtitleMarginRatio > 0.01f) {
                /*
                 * `sub-margin` 是**像素**，VLC 按渲染窗口高度解释。
                 *
                 * 用 1080 作基准乘比例：位置本来就不需要像素级精确，
                 * 用户要的是「抬起来一点」这个效果。
                 */
                val marginPx = (1080 * subtitleMarginRatio * 0.3f).toInt()
                if (marginPx > 0) options.add("--sub-margin=$marginPx")
            }

            Log.i(TAG, "创建 LibVLC 实例，参数=$options")
            val engine = LibVLC(context.applicationContext, options)
            libVlc = engine
            Log.i(TAG, "LibVLC 就绪：${LibVLC.version()}")
            return engine
        }
    }

    /** 进程退出时释放（正常不调用，交给系统）。 */
    fun release() {
        synchronized(this) {
            runCatching { libVlc?.release() }
            libVlc = null
        }
    }
}

/**
 * 一次播放所需的全部参数。
 *
 * 把 [PlaySession] 转成 VLC 能吃的形式 —— VLC 不认识我们的模型，
 * 但它认识「url + headers + 字幕列表」这三样东西。
 */
data class VlcPlayRequest(
    /** 媒体直链。 */
    val url: String,
    /**
     * 已打开的文件描述符（本机 media 的 content:// 用）。
     *
     * 非空时优先用它建 Media —— LibVLC 对 content URI 无能为力，
     * 而 `/proc/self/fd/N` 路径实测也打不开，只有 fd 构造能读到。
     * 调用方负责在播放期间保持它打开。
     */
    val fileDescriptor: java.io.FileDescriptor? = null,
    /** 要带的 HTTP 头（cookie / UA / referer）。 */
    val headers: Map<String, String>,
    /** 外挂字幕（本地 file:// 路径 + 显示名）。 */
    val subtitles: List<VlcSubtitle>,
    /** 起播位置（毫秒）。 */
    val startMs: Long = 0L,
    /**
     * 解码模式。
     *
     * 由 `DecoderPreference.resolve()` 决定 —— 它会按设备能力
     * 和片源编码自动选择或降级（见 DecoderMode.kt）。
     */
    val decoderMode: DecoderMode = DecoderMode.HARDWARE,

    /**
     * 内嵌字幕的字号倍数。
     *
     * ## 为什么内嵌字幕的字号要走 Media 选项
     *
     * 外挂字幕由 `SubtitleCues` + Compose 渲染，字号直接是
     * `Text(fontSize = ...)`，改了就变。
     *
     * 内嵌字幕的字节在容器内部，我们取不出来，只能让 VLC 自己画。
     * VLC 的字号只能通过 `:sub-text-scale` 控制，而这是 **Media 选项**
     * —— 只在打开媒体时读一次，运行时改不了。
     *
     * 所以内嵌字幕调字号会触发播放器重建（进度保留，见 decoderEpoch）。
     * 这是引擎限制，不是设计缺陷。
     */
    val subtitleScale: Float = 1f,

    /**
     * 内嵌字幕距底部的比例（0 = 贴底，1 = 抬到画面中部）。
     *
     * 映射到 VLC 的 `:sub-margin`（单位是像素，按画面高度的百分比算）。
     */
    val subtitleMarginRatio: Float = 0f,
)

/** 一条外挂字幕。 */
data class VlcSubtitle(
    /** 本地字幕文件路径（file:// 或绝对路径都行）。 */
    val path: String,
    /** 显示名，给选单用。 */
    val label: String,
)

/**
 * VLC 媒体构造工具。
 *
 * 把 [VlcPlayRequest] 变成配好参数和字幕的 [Media]。
 * 单独抽出来是因为它是**纯函数**，不碰播放状态，方便单独验证。
 */
object VlcMediaFactory {

    private const val TAG = "VlcMediaFactory"

    /**
     * 网络缓冲（毫秒）。
     *
     * ## 这个值怎么定的
     *
     * 网易爆米花默认 1500ms（`network_cache` 偏好项）。
     * 我们跟着用同一个量级 —— 太低（<500ms）在 CDN 抖动时会频繁卡顿，
     * 太高（>5000ms）会让「点开就播」的体感变差、拖动响应也迟钝。
     *
     * 1500ms 对夸克这种偶发慢节点的场景够用：它给了引擎
     * 1.5 秒的追赶窗口，短暂掉速不会立刻断流。
     */
    private const val NETWORK_CACHING_MS = 1500

    /**
     * 造 Media。
     *
     * @param onUrlExpired 直链过期时的续期回调。VLC 发现 403/过期
     *   会调它要新地址 —— 这是「播到一半直链过期」能不中断的关键。
     *   （我们这版先不接，留接口位。）
     */
    fun create(
        libVlc: LibVLC,
        request: VlcPlayRequest,
    ): Media {
        /*
         * 有 FileDescriptor 就走 fd 构造：LibVLC 自己处理描述符，
         * 不需要 /proc/self/fd 路径（实测那条路在本机 media 上打不开）。
         * 本机音视频（MediaStore 的 content://）走的就是这条。
         */
        val media = request.fileDescriptor?.let { fd ->
            Media(libVlc, fd)
        } ?: Media(libVlc, Uri.parse(request.url))

        // ---------------------------------------------------------- 基本参数
        media.addOption(":network-caching=$NETWORK_CACHING_MS")

        /*
         * 解码模式。
         *
         * ## 学自爆米花 + LibVLC 官方（反编译 `Media.setHWDecoderEnabled`）
         *
         * 官方对硬解的处理不是写死一个 `--avcodec-hw`，而是拼
         * `:codec=<模块>[,all]`：
         *
         * ```
         * 纯软解     :codec=all
         * 硬解优先   :codec=mediacodec_ndk,all     ← all 是软解兜底
         * 强制硬解   :codec=mediacodec_ndk
         * ```
         *
         * `mediacodec_ndk` 是 Android 5+ 的模块名（更早用 `mediacodec_jni`）。
         *
         * 这项必须在 `setMedia` 之前加，VLC 只在打开媒体时读一次。
         */
        DecoderOptions.forMode(request.decoderMode).forEach { opt ->
            media.addOption(opt)
        }
        android.util.Log.i(
            "VlcMediaFactory",
            "解码模式=${request.decoderMode.label} " +
                "选项=${DecoderOptions.forMode(request.decoderMode)}",
        )

        /*
         * 内嵌字幕的字号与位置**不在这里设**。
         *
         * ## 真机验证：Media 选项对字幕渲染无效
         *
         * 试过 `media.addOption(":sub-text-scale=0.8")`，
         * 日志确认选项进了 Media（`全部选项: 字号=0.8`），
         * 但画面字幕**毫无变化**。
         *
         * 原因：这两个是 VLC 的**全局选项**（`--sub-text-scale`），
         * 在初始化字幕渲染器时从全局配置读，不看 media 的选项表。
         *
         * 所以它们移到 `VlcEngine.get()` 的 LibVLC 构造参数里了 ——
         * 代价是改字号要重建引擎，但这是唯一生效的路径。
         */

        /*
         * 本地地址不走系统代理。
         *
         * ## 症状
         *
         * VLC 会读 Android 的系统代理配置，然后对**所有** http 请求
         * 先"查询代理"：
         *
         *   libvlc stream: querying proxy for http://127.0.0.1:33045/...
         *   libvlc input: Destroying the input for 'media.mp4'
         *
         * 于是播放器连自己的本地代理都连不上 —— 表现是「代理明明
         * 起着、日志里一次请求都没有」。
         *
         * 只在 Media 这一层禁用，不动引擎全局 —— 全局 `--no-http-proxy`
         * 会让某些网络环境下的**外网**访问也失去代理，那是另一个坑。
         */
        if (request.url.contains("127.0.0.1") || request.url.contains("localhost")) {
            media.addOption(":no-http-proxy")
        }

        /*
         * Header 怎么传。
         *
         * ## 踩过的坑（真机日志，两轮）
         *
         * **第一轮**：照网易爆米花的写法，所有 header 编码后用逗号拼成
         * 一个 `:http-extra-header`。结果 VLC 的请求里**一个 Cookie 都没有**：
         *
         *   GET /FYmmLJte/... HTTP/1.1
         *   Host: dl-pc-zb-j.drive.quark.cn
         *   User-Agent: quark-cloud-drive/2.5.20 ...
         *   Range: bytes=0-
         *                                        ← Cookie 缺失
         *   → HTTP 412 Precondition Failed
         *
         * **第二轮**：改成每个 header 一条 `:http-extra-header`。
         * 日志显示我们的代码跑了（`header Cookie（1791 字节）`），
         * 但 VLC 报 `HTTP connection failure` —— 连接都没建立。
         *
         * ## 结论：VLC 3.x 的 `:http-extra-header` 不可靠
         *
         * 它对超长值（夸克 cookie 1791 字节）和多次追加都处理不好。
         * 这正是网易爆米花**自己接管 HTTP 层**（OkClient + OkHttp）
         * 的根本原因 —— 不是他们想炫技，是这条路走不通。
         *
         * ## 现在怎么办：cookie 走 VLC 的 cookie-jar
         *
         * VLC 支持 `:http-cookie-jar` 指向一个 Netscape 格式的
         * cookie 文件。这条路是 VLC 自己的标准机制，长度不受
         * option 限制。见 [writeCookieJar]。
         */
        request.headers.forEach { (key, value) ->
            if (key.equals("User-Agent", ignoreCase = true)) return@forEach
            media.addOption(":http-extra-header=$key: $value")
            Log.d(TAG, "header $key（${value.length} 字节）")
        }

        // UA 单独一条 —— VLC 有专用参数，比塞进 extra-header 更可靠
        request.headers["User-Agent"]?.let {
            media.addOption(":http-user-agent=$it")
        }

        /*
         * Cookie 走 cookie-jar 文件。
         *
         * 夸克的 CDN 只认 `__puus`（由 /file/download 的响应下发），
         * 而它加上其余 cookie 一共 1791 字节 —— 塞不进 option。
         */
        request.headers["Cookie"]?.let { cookie ->
            val jar = writeCookieJar(request.url, cookie)
            if (jar != null) {
                media.addOption(":http-cookie-jar=$jar")
                // 让 VLC 用这个 jar 并允许写回
                media.addOption(":http-referrer=https://pan.quark.cn/")
                Log.i(TAG, "cookie-jar 已挂：$jar")
            }
        }

        // 续播：VLC 自己会跳到这个秒数，不用我们 seek
        if (request.startMs > 0L) {
            media.addOption(":start-time=${request.startMs / 1000.0}")
        }

        /*
         * 挂外挂字幕。
         *
         * ## 这是整个迁移的核心理由
         *
         * Media3 里我们为了挂一条外挂字幕写了 400 行自定义
         * ProgressiveMediaExtractor，踩了 4 个崩溃（位置冲突、
         * 格式不支持、seek 越界、NAL 长度错乱）。
         *
         * VLC 就一行 `addSlave`。字幕的解析、编码识别、时间轴对齐、
         * ASS 特效渲染，全是引擎内部的事。
         */
        request.subtitles.forEachIndexed { index, sub ->
            try {
                /*
                 * URI 只转一次。
                 *
                 * ## 踩过的坑
                 *
                 * `SubtitleTrack.url` 来自 `QuarkApi`，已经是
                 * `file:///data/.../xxx.ass` 形式。
                 *
                 * 早先这里又套了一层 `Uri.fromFile(File(path))`，
                 * 结果拼出 `file:///file:///data/...` —— VLC 打不开，
                 * 而且它**不会报错**，只是静默地没有字幕。
                 * 表现就是「字幕挂上了、轨道列表里也有，但画面上没有」。
                 *
                 * 现在按是否已带 scheme 分流。
                 */
                val uri = if (sub.path.startsWith("file://")) {
                    sub.path
                } else {
                    android.net.Uri.fromFile(java.io.File(sub.path)).toString()
                }
                media.addSlave(
                    IMedia.Slave(IMedia.Slave.Type.Subtitle, index + 1, uri)
                )
                Log.i(TAG, "挂字幕[${index + 1}] ${sub.label} → $uri")
            } catch (e: Exception) {
                Log.w(TAG, "挂字幕失败 ${sub.label}: ${e.message}")
            }
        }

        /*
         * 立刻回读，确认 slave 真的挂上了。
         *
         * ## 为什么必须验
         *
         * `addSlave` 是**静默失败**的：URI 格式不对、type 值不对，
         * VLC 都不报错。真机上我们见过「挂了两条、轨道 0 条」——
         * 光看 addSlave 的日志会误以为成功。
         *
         * `getSlaves()` 回读的是引擎内部真实状态，这才算证据。
         */
        runCatching {
            val slaves = media.slaves
            Log.i(
                TAG,
                "slave 回读 ${slaves?.size ?: 0} 条: " +
                    (slaves?.joinToString { "type=${it.type} pri=${it.priority} ${it.uri}" } ?: "null"),
            )
        }.onFailure {
            Log.w(TAG, "slave 回读失败: ${it.message}")
        }

        return media
    }

    /**
     * 把 cookie 字符串写成 Netscape 格式的 cookie-jar 文件。
     *
     * ## 为什么要落到文件
     *
     * VLC 3.x 的 `:http-extra-header` 对超长值（夸克 cookie 1791 字节）
     * 会整条丢弃或让连接失败 —— 真机两轮验证过（见 [create] 的注释）。
     *
     * cookie-jar 是 VLC 的标准机制：它自己读文件、自己管理 cookie，
     * 长度不受 option 限制，也不会有转义问题。
     *
     * ## Netscape 格式
     *
     * 每行 7 个制表符分隔的字段：
     *   domain  flag  path  secure  expiry  name  value
     *
     * 以 `# Netscape HTTP Cookie File` 开头。VLC（libcurl 系）
     * 认这个格式。
     *
     * @return jar 文件的绝对路径，写失败返回 null
     */
    private fun writeCookieJar(url: String, cookie: String): String? {
        return try {
            val host = java.net.URI(url).host ?: return null
            val file = java.io.File(
                System.getProperty("java.io.tmpdir"),
                "vlc-cookie-${host.hashCode()}.txt",
            )

            val sb = StringBuilder()
            sb.append("# Netscape HTTP Cookie File\n")

            cookie.split(";").forEach { part ->
                val trimmed = part.trim()
                if (trimmed.isEmpty()) return@forEach

                val eq = trimmed.indexOf('=')
                if (eq <= 0) return@forEach

                val name = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                if (name.isEmpty()) return@forEach

                /*
                 * domain 用前缀点让 cookie 对整个域生效。
                 *
                 * flag=TRUE 表示「包含子域」，这样 CDN 的
                 * dl-pc-zb-j.drive.quark.cn 也能命中 .quark.cn 的 cookie。
                 *
                 * expiry 给 0 表示会话 cookie —— 我们的直链本来
                 * 就是临时的，播完即弃。
                 */
                sb.append("\t".repeat(0))
                sb.append(".quark.cn").append('\t')
                sb.append("TRUE").append('\t')       // 含子域
                sb.append("/").append('\t')
                sb.append("FALSE").append('\t')      // 非 https-only
                sb.append("0").append('\t')          // 会话级
                sb.append(name).append('\t')
                sb.append(value).append('\n')
            }

            file.writeText(sb.toString())
            Log.i(TAG, "cookie-jar 写入 ${file.absolutePath}（${sb.length} 字节）")
            file.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "写 cookie-jar 失败: ${e.message}")
            null
        }
    }
}










