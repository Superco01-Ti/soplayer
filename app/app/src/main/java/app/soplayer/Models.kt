package app.soplayer

/**
 * 一条可播放的搜索结果。
 *
 * 来自上游的五元数组 [tag, title, link, netdisk, id]，
 * 但这里只保留我们真正要用的字段 —— 上游的 netdisk 标签不可信
 * （实测混进过别家域名），渠道判断改为校验 URL 的 host。
 */
data class SearchHit(
    val title: String,
    val shareUrl: String,
    val shareId: String,
    val curated: Boolean,
)

/**
 * 一个文件或文件夹条目。
 *
 * 分享和用户自己的网盘都返回这个结构 —— 两边的字段语义几乎一致，
 * 统一成一个类型可以让浏览器界面只写一份。
 *
 * `fidToken` 只有分享里的文件才有（转存时需要），网盘里的文件为空。
 */
data class DriveEntry(
    val fid: String,
    val fidToken: String,
    val name: String,
    val size: Long,
    val isDir: Boolean,
    /**
     * 网盘的 `updated_at`（毫秒）。增量扫描的判据之一。
     *
     * ## 刷新规则（实测，见 docs/STRM与增量扫描调研.md §5.3）
     *
     * | 操作 | 本字段 |
     * |---|---|
     * | 直接子项新增 / 移入 / 改名 | **刷新** |
     * | 删除 / 移出 | **不刷新** |
     * | 孙辈任何变化 | 不刷新 |
     *
     * 所以只看它会漏删除 —— 必须和 [itemCount] 一起看。
     *
     * ⚠ 别拿 `operated_at` / `update_view_at` 当变更信号：
     * 那两个是**访问时间**，播放一次就变且往上冒。
     *
     * 0 表示这个源不提供（WebDAV/SMB 目前没解析）。
     */
    val updatedAt: Long = 0,
    /**
     * 目录的直接子项数（网盘的 `include_items`）。
     *
     * 删除/移出时会 −1，而 `updated_at` 不变 —— 两个字段互补。
     * 空目录网盘不带这个字段，按 0 处理。
     *
     * -1 表示这个源不提供（WebDAV/SMB）。
     */
    val itemCount: Int = -1,
) {
    val isVideo: Boolean
        get() = !isDir && VIDEO_EXT.containsMatchIn(name)

    /** 是不是音频文件。 */
    val isAudio: Boolean
        get() = !isDir && AUDIO_EXT.containsMatchIn(name)

    /**
     * 是不是音视频媒体文件。
     *
     * ## 为什么单独加这个而不是复用 [isVideo]
     *
     * 产品上「只显示视频与音频」，所以在**识别一个目录有没有内容**时，
     * 音频和视频等价 —— 一个只有音乐专辑的目录也该显示出来。
     *
     * 但两者在**播放**上完全不同：音频走播放器没有画面，
     * 视频有。所以 `isVideo` 和 `isAudio` 都要保留，
     * 调用方各取所需，不能用 `isMedia` 一刀切。
     */
    val isMedia: Boolean
        get() = isVideo || isAudio

    /**
     * 是不是压缩包（zip/rar/7z）。
     *
     * ## 为什么要单独认它（真机需求）
     *
     * 网盘里的剧集常**按集压成压缩包**上传：
     * `余红旧事（2026）/HDR(1)/4K 高码率 HDR/01.zip ... 13.zip`。
     *
     * 这些包里就是缺的那些集。不认它们 → 详情页少十几集，
     * 用户以为资源不全。认了之后可以由云解压转成可播文件。
     *
     * ## 但不能算进 [isMedia]
     *
     * 压缩包**不能直接播**，塞进「可播放媒体」会让
     * 「这个目录有没有内容」「这条能不能点播」的判断全错。
     * 所以它是个独立的谓词，调用方按场景各取所需。
     */
    val isArchive: Boolean
        get() = !isDir && ARCHIVE_EXT.containsMatchIn(name)

    /** 是不是外挂字幕文件。 */
    val isSubtitle: Boolean
        get() = !isDir && subtitleMime() != null

    /**
     * 字幕对应的 MIME。不是字幕返回 null。
     *
     * Media3 认这三类：
     *   · `application/x-subrip`   → .srt
     *   · `text/x-ssa`             → .ass / .ssa
     *   · `text/vtt`               → .vtt
     */
    fun subtitleMime(): String? = when {
        name.endsWith(".srt", ignoreCase = true) -> "application/x-subrip"
        name.endsWith(".ass", ignoreCase = true) ||
            name.endsWith(".ssa", ignoreCase = true) -> "text/x-ssa"
        name.endsWith(".vtt", ignoreCase = true) -> "text/vtt"
        else -> null
    }

    /** 去掉扩展名的基名，用来匹配"同名字幕"。 */
    val baseName: String
        get() = name.substringBeforeLast('.', name)

    val readableSize: String
        get() = when {
            isDir || size <= 0L -> ""
            size < 1024L * 1024L -> "${size / 1024} KB"
            size < 1024L * 1024L * 1024L -> "${size / 1024 / 1024} MB"
            else -> String.format("%.1f GB", size / 1024.0 / 1024.0 / 1024.0)
        }

    companion object {
        /**
         * 视频扩展名。
         *
         * ## 不锚定结尾（真机漏收）
         *
         * 网盘里有一大类文件名是「视频本体 + 来源标注」：
         *
         * ```
         * 100_MiU_Bubble_Gum_1080p.mp4 | Bunkr
         * ```
         *
         * 早先这条正则用 `$` 锚定结尾，于是这类文件被判成非视频 ——
         * 网盘页不显示、媒体库收不到、「其他」也兜不住，
         * 用户眼里就是「视频凭空消失」。
         *
         * 去掉 `$` 后按「文件名里任意位置出现视频扩展名」判定，
         * 和 [VideoGuard.isVideoName] 口径一致。
         */
        private val VIDEO_EXT =
            Regex("""\.(mkv|mp4|mov|avi|ts|m2ts|wmv|flv|webm|rmvb|m4v)""", RegexOption.IGNORE_CASE)

        /*
         * 音频扩展名。
         *
         * 覆盖音乐和有声书两类常见格式：
         *   · 无损：flac / ape / wav / wv
         *   · 有损：mp3 / m4a / aac / ogg / opus / wma
         *
         * `m4a` 和 `m4b`（有声书）单独列出 —— 它们视频那边也认
         * `m4v`，但音频不能混进视频列表，否则播放器没画面。
         */
        private val AUDIO_EXT =
            Regex(
                """\.(mp3|flac|wav|ape|wv|m4a|m4b|aac|ogg|oga|opus|wma|aiff|dsf|dff)$""",
                RegexOption.IGNORE_CASE,
            )

        /**
         * 压缩包扩展名。
         *
         * 只收夸克云解压支持的格式（zip/rar/7z）以及常见分卷。
         * 不含 tar/gz —— 影视资源基本不用它们，列出来只会增加误判。
         */
        private val ARCHIVE_EXT =
            Regex("""\.(zip|rar|7z|zipx)$""", RegexOption.IGNORE_CASE)
    }
}

/**
 * 一层目录的内容。
 *
 * ## 为什么不再展平成文件列表
 *
 * 之前 `resolveShare` 会递归把整个分享树压成一个文件列表，
 * 结果是：用户看到几百个文件平铺，完全不知道哪个文件夹里是什么，
 * 也做不到「整个文件夹一次转存」。
 *
 * 现在改成按需加载一层 —— 用户点进哪个文件夹就拉哪一层。
 */
data class DirListing(
    val pwdId: String,
    val stoken: String,
    val parentFid: String,
    val entries: List<DriveEntry>,
) {
    val videos: List<DriveEntry> get() = entries.filter { it.isVideo }
    val dirs: List<DriveEntry> get() = entries.filter { it.isDir }
}

/**
 * 一条外挂字幕。
 *
 * ## 为什么要有 mimeType
 *
 * Media3 的 `SubtitleConfiguration` 必须知道格式才能选对解析器。
 * `.srt` 和 `.ass` 走完全不同的解码器，给错了字幕就完全不显示。
 *
 * ## 为什么不直接给 fid 而给 URL
 *
 * 字幕要被 Media3 的 DataSource 当普通 HTTP 资源拉取，
 * 它不认识夸克的 fid 协议。所以播放前必须换成下载地址。
 */
data class SubtitleTrack(
    val name: String,
    val url: String,
    val mimeType: String,
    val language: String?,
)

/**
 * 播放会话：媒体地址 + 能过 CDN 校验的完整 cookie。
 *
 * ## `isHls` 为什么必须探测出来
 *
 * 追剧插件的注释说 `/file/play` 返回 HLS 清单，据此一律用 HlsMediaSource。
 * 但真机实测（2026-11-17）拿到的 `video-play` 地址返回的是**直连 MP4**：
 *
 *   ```
 *   [CDN] 清单请求 HTTP 206
 *   [CDN] 内容前 80 字符:    ftypisom   isomiso2avc1mp41...
 *   ```
 *
 * `ftypisom` 是 MP4 的文件头。用 HlsMediaSource 去解析它，
 * 必然抛 `ERROR_CODE_PARSING_MANIFEST_MALFORMED`。
 *
 * 所以这里必须按实际内容分流：`#EXTM3U` 开头才是 HLS，否则当渐进式媒体。
 */
data class PlaySession(
    val mediaUrl: String,
    val cookie: String,
    val isHls: Boolean,
    val durationMs: Long,
    /** 实际会播出的宽（来自 video_list，可能小于原文件）。 */
    val width: Int,
    /** 实际会播出的高。 */
    val height: Int,
    /**
     * 这个播放会话对应的文件 fid。
     *
     * 进度记忆拿它当主键 —— 片名会重复（不同清晰度、不同季集），
     * 文件名也可能被规范化过，只有 fid 是稳定的。
     */
    val fid: String,
    /**
     * 同目录里匹配到的外挂字幕。
     *
     * 内封字幕不在这里 —— 那些由 Media3 从容器里自动识别，
     * 走 `player.currentTracks` 读，不需要 URL。
     */
    val subtitles: List<SubtitleTrack> = emptyList(),

    // ---------------------------------------------------------------- 画质信息

    /** 实际流的码率 kbps。 */
    val actualBitrate: Int = 0,
    /** 原文件的宽。用来和实际值对比，判断有没有被降质。 */
    val originalWidth: Int = 0,
    val originalHeight: Int = 0,
    val originalBitrate: Int = 0,
    /** 原文件字节数。和流的 size 比对是判断转码最可靠的依据。 */
    val originalSizeBytes: Long = 0L,
    /**
     * 夸克给的是不是原文件。
     *
     * `false` 表示夸克返回了**预生成的转码流**（分辨率/码率都低于原文件）。
     * 这是服务端行为，客户端无法改变 —— 只能在 UI 上如实告知用户，
     * 免得他以为是播放器的问题。
     */
    val isOriginal: Boolean = true,
    /** 请求时用的画质档位：`raw` 或 `low`。 */
    val resolution: String = "raw",
    /**
     * 播放这个流要用的 UA。
     *
     * 原文件（PDS 直链）必须用客户端 UA；转码流用普通浏览器 UA 即可。
     * 每个 Range 请求都要带同一个，否则 CDN 可能判成异常客户端。
     */
    val userAgent: String = QuarkApi.USER_AGENT,
    /** 原文件总字节数，0 表示未知（转码清单不报告）。 */
    val totalBytes: Long = 0L,
    /**
     * 视频文件名（含扩展名）。
     *
     * ## 保留原因
     *
     * Media3 时代它用来决定容器解析器（`.mp4` → Mp4Extractor），
     * 避免 sniff 导致首屏退回单连接。
     *
     * 换到 LibVLC 后不需要这个推测了 —— VLC 自己认容器。
     * 现在它只作为元信息保留，`Mp4Probe` 之类需要时可直接读。
     */
    val fileName: String = "",
    /**
     * 是否直连播放（不经 LocalMediaProxy）。
     *
     * 夸克需要代理代带超长 cookie（VLC 3.x 传不出），所以是 false。
     * WebDAV / SMB 的 URL 自带鉴权或无需 header，VLC 能直接读，
     * 设 true 跳过代理。
     */
    val directPlay: Boolean = false,
    /** 直连时 VLC 要带的 header（如 WebDAV 的 Authorization）。 */
    val directHeaders: Map<String, String> = emptyMap(),
    /**
     * 来源资源源 id。播放器加载选集列表/切集时靠它找回正确的源。
     * 默认 quark 保持旧行为。
     */
    val sourceId: String = SourceRegistry.QUARK_ID,
    /**
     * 列目录/切集用的文件标识（裸路径，**不带** sourceId 前缀）。
     *
     * [fid] 带前缀是为进度记忆跨源隔离；但列目录和切集要用裸路径，
     * 否则外部源会把 `webdav:1:` 前缀拼进 URL。默认 = fid（夸克）。
     */
    val playlistFid: String = fid,
    /**
     * 直连源的元信息探测能力：文件总长 + 任意区间读取。
     *
     * 夸克用 LocalMediaProxy.readRange；WebDAV/SMB 用各自的 Range 读取。
     * VlcPlayerScreen 靠它在起播后读文件头，识别分辨率/HDR/杜比。
     * null = 无探测能力（探测会跳过，只显示 VLC 给的信息）。
     */
    val probeSize: Long = 0L,
    val probeReader: ((offset: Long, length: Int) -> ByteArray)? = null,
    /**
     * 预置播放列表（可选）。
     *
     * 在线源（jianpian）没有网盘目录可列，集列表在播放时一次性拿到，
     * 直接把它塞进来 —— VlcPlayerScreen 有这个值就不再走 PlaylistLoader。
     * 网盘源保持 null，维持原逻辑。
     */
    val embeddedPlaylist: List<Playlist.Item>? = null,
    /**
     * 完整海报 URL（可选）。
     *
     * 在线源没有绑定表可查，海报只在建会话时那个 `posterUrl` 里有，
     * 不存进会话就丢了。网盘/本机源保持空串（海报路径走绑定查询）。
     * 播放页优先用它，通知/灵动岛闭环用。
     */
    val posterUrl: String = "",
) {
    /** 画质摘要，直接显示给用户，例如 `1920×1080 · 2024kbps · 原画`。 */
    val qualityLabel: String
        get() = buildString {
            if (width > 0 && height > 0) append("${width}×$height")
            if (actualBitrate > 0) {
                if (isNotEmpty()) append(" · ")
                append("${actualBitrate}kbps")
            }
            if (isNotEmpty()) append(" · ")
            append(if (isOriginal) "原画" else "转码")
        }
}

/** 搜索结果页要展示的状态。 */
sealed interface SearchState {
    data object Idle : SearchState
    data object Loading : SearchState

    /**
     * 有结果了。
     *
     * @param streaming 是否还在接收上游 —— 流式搜索时会先给一批结果
     *   让用户马上能点，随后继续追加。
     *
     *   为什么用同一个 `Success` 而不是单开一个 `Streaming` 状态：
     *   两者的渲染逻辑**完全一样**（都是列表），只差标题栏一句提示。
     *   单开状态会让 UI 里出现两个几乎相同的分支，改一处漏一处。
     */
    data class Success(
        val hits: List<SearchHit>,
        val elapsedMs: Long,
        val streaming: Boolean = false,
    ) : SearchState

    data class Failure(val message: String) : SearchState
}

/**
 * 当前在哪一页。
 *
 * ## 两层结构
 *
 * ```
 * 底部 Tab（有导航栏）       子页（没有导航栏）
 * ─────────────────────      ────────────────────
 * Search    搜索              Files   分享文件列表
 * Accounts  我的网盘          Drive   网盘目录浏览
 * Settings  设置              Play    播放器
 * ```
 *
 * 根页之间切换靠底部导航，不走返回栈；子页返回回到它们的入口。
 *
 * `Play` 里带 `origin` 是刻意的：从播放页返回应该回到**来源页**
 * （搜索流程回文件列表，网盘流程回网盘），而不是一路跳回搜索。
 */
sealed interface Screen {
    // ---------------------------------------------------- 底部 Tab 根页

    data object Search : Screen

    /**
     * 在线源搜索结果页（荐片）。
     *
     * 从在线播放返回时回到这里，而不是搜索主页 ——
     * 用户是从在线源结果点进播放的，要能看到刚才的列表。
     * WebView 恢复靠 sessionStorage 里的 so_search_state（source=online）。
     */
    data object OnlineSearch : Screen

    /** 在线播放历史：用户自己播过的资源记录（非推荐、非发现）。 */
    data object OnlineHistory : Screen

    /** 在线作品详情：从播放历史点进来，workId 定位。 */
    data class OnlineDetail(val workId: String) : Screen

    /** 我的网盘：账号总览，点进去才到 [Drive]。 */
    data object Accounts : Screen

    data object Settings : Screen

    /**
     * 媒体库：刮削结果的聚合海报墙（海报墙 Tab 的根页）。
     *
     * ## 为什么从「网盘子页」提成根 Tab（2026-11-25）
     *
     * 原先是藏在网盘管理页里的一张子页，理由是「依赖刮削结果，没内容时是空页」。
     * 但真机实测下来这个理由站不住：海报墙是**看片的主入口**，
     * 每天都要点；网盘管理是**配置**，装好一次就不动了。
     * 把高频入口折进低频页里，等于每次看片都要多跳两层。
     *
     * 设计稿也是四 Tab（搜索 / 媒体库 / 网盘 / 设置），这里对齐。
     * 空态由页面自己处理（`MediaLibraryPage` 已有引导态），不需要靠藏入口规避。
     */
    data object Library : Screen

    // ---------------------------------------------------- 子页

    data class Files(val hit: SearchHit) : Screen

    /**
     * 网盘目录浏览。
     *
     * @param sourceId 资源源 id（[SourceRegistry.QUARK_ID] 或外部源 id）。
     *   带 id 才能区分夸克/WebDAV/SMB，返回时回到正确的源。
     */
    data class Drive(val sourceId: String = "quark") : Screen

    /**
     * 一部作品的详情。
     *
     * 带着整个 `Work` 而不是只带 tmdbId：详情页要立刻显示海报和标题，
     * 重新查一遍会让页面先空一帧。
     */
    data class WorkDetail(val work: MediaLibrary.Work) : Screen

    /** 播放。`origin` 决定返回时去哪。 */
    data class Play(
        val session: PlaySession,
        val title: String,
        val origin: PlayOrigin,
    ) : Screen

    /**
     * 开发者模式。
     *
     * 诊断用：实时状态、应用内日志、数据文件浏览、调试开关。
     * 从设置页底部进入，页面内另有总开关（默认关闭）。
     */
    data object DevMode : Screen

    /**
     * 「其他」视频分页。
     *
     * 非影视的媒体（识别不出来的视频），不进首页海报墙 ——
     * 首页只给一个入口，点进来这里是缩略图网格。
     */
    data object OtherMedia : Screen
}

/**
 * 是不是底部导航的根页。
 *
 * 根页才显示导航栏；进到子页（目录、文件、播放器）时让内容占满。
 * 四个 Tab 对齐设计稿：搜索 / 媒体库 / 网盘 / 设置。
 */
val Screen.isTabRoot: Boolean
    get() = this is Screen.Search ||
        this is Screen.Library ||
        this is Screen.Accounts ||
        this is Screen.Settings

/**
 * 这个 Screen 对应设计稿里的哪个 HTML。
 *
 * ## 为什么要显式映射
 *
 * WebView 的起始页由 `Screen` 决定（深链、进程恢复、从播放页退回来都要落对页）。
 * 枚举名和文件名不是一一对得上（`Accounts` ↔ `drive.html`、
 * `Library` ↔ `home.html`），靠猜会在改名时静默失配，所以写死在一处。
 *
 * 播放页不在这里 —— 它是原生的，不走 WebView。
 */
fun Screen.webPageName(): String = when (this) {
    is Screen.Search -> "index.html"
    is Screen.OnlineSearch -> "search.html"
    is Screen.OnlineHistory -> "online-history.html"
    /* 带 id：从播放返回时 WebView 重建要靠它重新拉详情数据 */
    is Screen.OnlineDetail -> "online-detail.html?id=$workId"
    is Screen.Library -> "home.html"
    is Screen.Accounts -> "drive.html"
    is Screen.Settings -> "settings.html"
    is Screen.Drive -> "drive-files.html"
    is Screen.Files -> "search.html"
    is Screen.WorkDetail -> "detail.html"
    is Screen.OtherMedia -> "other.html"
    is Screen.DevMode -> "dev.html"
    is Screen.Play -> "home.html" // 兜底；播放页不走 WebView
}

/** 播放页的来源，用于决定返回目标。 */
sealed interface PlayOrigin {
    data class FromShare(val hit: SearchHit) : PlayOrigin
    /** @param sourceId 来源资源源，返回时回到对应的网盘页。 */
    data class FromDrive(val sourceId: String = "quark") : PlayOrigin

    /**
     * 从媒体库进入播放。
     *
     * 返回目标按 Master 的规则：**回媒体库，不回网盘页** ——
     * 用户是从海报墙点进来的，网盘页从来不是他的上一跳。
     *
     * @param work 带作品对象时回到该作品的详情页（用户是经详情进来的）；
     *        null 时回到媒体库海报墙。
     */
    data class FromLibrary(val work: MediaLibrary.Work? = null) : PlayOrigin

    /**
     * 从「其他视频」分页进入播放。
     *
     * 返回目标是那个分页，不是媒体库 —— 用户在那儿翻自己的
     * 录屏/教程，播完要继续找下一个。
     */
    data object FromOther : PlayOrigin

    /**
     * 从在线源（荐片）进入播放。
     *
     * 返回目标：搜索页（在线源结果页）—— 用户是从搜索结果点进来的。
     * @param workId 作品 id，返回后可定位回该作品
     */
    /**
     * 从在线源进的播放。
     * @param back 从详情页进播放时带上它，返回就回详情；从搜索进则留空回搜索。
     */
    data class FromOnline(
        val workId: String = "",
        val back: Screen.OnlineDetail? = null,
    ) : PlayOrigin

    /**
     * 从系统「用其他应用打开」进来的外部媒体（本 App 注册为播放器）。
     *
     * 没有网盘上下文，播完回媒体库让用户继续在 App 里操作。
     */
    data class FromExternal(val uri: String = "") : PlayOrigin
}
