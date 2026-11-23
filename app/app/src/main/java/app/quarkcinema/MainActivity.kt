package app.quarkcinema

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * 配色一律从主题读，不写死。
 *
 * ## 为什么用 @Composable getter 而不是字段
 *
 * 这些名字在 SearchPage 里被引用了二十多处。全改成 `colors.xxx`
 * 是一次大面积无意义 diff，还容易漏一处就留下一个写死的深色。
 *
 * 定义成 `@Composable get()` 之后调用点一个字都不用动：
 * 读 `TextMain` 时进组合、拿当前主题的值。换主题整棵树重组，
 * 颜色自然跟着换。
 *
 * 前提是只在 composable 上下文里读 —— 本文件确实如此。
 */
private val Bg: Color @Composable get() = LocalAppColors.current.bg
private val Card: Color @Composable get() = LocalAppColors.current.surface
private val Accent: Color @Composable get() = LocalAppColors.current.accent
private val TextMain: Color @Composable get() = LocalAppColors.current.textMain
private val TextDim: Color @Composable get() = LocalAppColors.current.textDim
private val Warn: Color @Composable get() = LocalAppColors.current.warning
private val Danger: Color @Composable get() = LocalAppColors.current.danger
private val Ok: Color @Composable get() = LocalAppColors.current.success

class MainActivity : ComponentActivity() {

    /**
     * 启动时可以直接带一个关键词，用于自动化测试与将来的分享跳转。
     *
     * `adb shell am start -n app.quarkcinema/.MainActivity -e keyword 繁花`
     *
     * 原因是 adb 的 `input text` 传不了中文 —— 设备没装 ADBKeyboard 时
     * 没法用模拟输入验证搜索。走 Intent extra 绕开这个限制。
     */
    private var initialKeyword: String = ""

    private val viewModel: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        /*
         * 载入播放器可调参数。
         *
         * 必须在任何 Composable 读 PlayerConfig 之前完成，
         * 否则首帧会用默认值、然后闪一下变成配置值。
         */
        PlayerConfig.load(this)

        /*
         * 恢复「上次同步走了哪条路」。
         *
         * 开发者模式最常用的场景是「刚才刮削不对劲，打开看看」——
         * 而那时往往已经重启过 App。不落盘的话这里只会显示「未运行」。
         */
        SyncTrace.attach(this)

        /*
         * 开启免编译调参通道（仅 debug）。
         *
         *   adb shell am broadcast -a app.qc.config --es k subtitleScale --ef v 1.4
         *
         * 改完立刻生效，省掉一轮 50 秒的编译+安装+起播。
         */
        ConfigChannel.install(this)

        /**
         * 只有系统回收进程后重建时才恢复状态。
         *
         * savedInstanceState 为 null 说明是全新启动（用户主动杀 app 后
         * 重开、或首装）—— 那种情况用户期望干净开始，只保留登录态。
         */
        viewModel.restoreIfRecreated(savedInstanceState != null)

        initialKeyword = intent?.getStringExtra(EXTRA_KEYWORD).orEmpty()

        /**
         * 直接播放某个 fid。
         *
         * 用途有两个：
         *   1. 深链：从别处带着 fid 跳进来直接播（将来网页/分享会用到）
         *   2. 排查问题时不依赖点击坐标 —— 自动化脚本能确定性地复现播放
         *
         * `adb shell am start -n app.quarkcinema/.MainActivity -e playFid <fid>`
         */
        intent?.getStringExtra(EXTRA_PLAY_FID)?.takeIf { it.isNotBlank() }?.let {
            viewModel.requestDirectPlay(it)
        }

        enableEdgeToEdge()
        // 主题是长期偏好，启动时读一次
        AppTheme.load(this)
        setContent {
            /*
             * 主题包裹。
             *
             * `LocalAppColors` 用 staticCompositionLocalOf 提供，
             * 换主题时整棵树重组一次 —— 这正是我们要的效果，
             * 而 static 版本比 dynamic 版本在这个场景下更省。
             */
            val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
            val colors = AppTheme.resolve(systemDark)

            androidx.compose.runtime.CompositionLocalProvider(
                LocalAppColors provides colors,
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = colors.bg) {
                    AppRoot(viewModel = viewModel, initialKeyword = initialKeyword)
                }
            }
        }
    }

    /**
     * App 已在运行时又收到新 intent（深链二次触发）。
     *
     * 不加这个的话，`am start` 一句 "intent has been delivered to currently
     * running top-most instance" 就把深链吞了 —— 表现是"点了没反应"，
     * 排查时极易误判成代码没生效。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val fid = intent.getStringExtra(EXTRA_PLAY_FID)
        android.util.Log.d("MainActivity", "onNewIntent fid=$fid")
        fid?.takeIf { it.isNotBlank() }?.let {
            viewModel.requestDirectPlay(it)
            android.util.Log.d("MainActivity", "requestDirectPlay tick=${viewModel.directPlayTick}")
        }
    }

    companion object {
        const val EXTRA_KEYWORD = "keyword"
        const val EXTRA_PLAY_FID = "playFid"
    }
}

@Composable
private fun AppRoot(viewModel: AppViewModel, initialKeyword: String = "") {
    val context = androidx.compose.ui.platform.LocalContext.current
    val store = remember { CookieStore(context) }
    val kuakeku = remember { KuakekuClient() }
    val quark = remember { QuarkApi() }
    val registry = remember { SourceRegistry(context, quark) { store.cookie } }
    /*
     * 夸克昵称给源标签用（`夸克 · 零一`）。
     * registry 不持有 CookieStore，由这里注入取值方式。
     */
    remember(store) { registry.nicknameOf = { store.nickname } }

    val scope = rememberCoroutineScope()

    var busyText by remember { mutableStateOf<String?>(null) }
    var transientError by remember { mutableStateOf<String?>(null) }

    /*
     * 播放缓存占用。
     *
     * 进入首页时量一次、清理后再量一次。不做定时刷新 ——
     * 播放过程中这个数字一直在变，实时显示反而让人盯着看它跳动，
     * 而用户真正需要的只是「占了多少、要不要清」。
     */
    var cacheBytes by remember { mutableStateOf(0L) }

    LaunchedEffect(Unit) {
        cacheBytes = withContext(Dispatchers.IO) { PlayCache.usedBytes(context) }
    }

    /*
     * 启动时的云解压清理（可选功能）。
     *
     * ## 三个前提，缺一不跑
     *
     * ① 用户**明确勾选**了开关（默认关闭）
     * ② 已登录夸克（清理要走网盘接口）
     * ③ 账本里确实有自己解压出来的记录
     *
     * ## 为什么放在启动
     *
     * 解压产物只在「看那部片」期间有用。下次打开 App 时它们
     * 既占容量又没意义 —— 这是最自然的清理时机，也符合
     * 「播完后清理」的语义（播完 → 退出 → 下次启动清掉）。
     *
     * 静默执行、不打断用户；失败也不提示（下次启动再试）。
     */
    LaunchedEffect(Unit) {
        val cfg = ArchiveConfig(context)
        if (!cfg.autoCleanOnStart) return@LaunchedEffect
        if (!store.hasCookie) return@LaunchedEffect

        val ledger = ArchiveLedger(context)
        if (ledger.count() == 0) return@LaunchedEffect

        withContext(Dispatchers.IO) {
            runCatching {
                val svc = ArchiveService(context, quark, ledger)
                val n = svc.cleanAll(store.cookie)
                if (n > 0) Log.i("Archive", "启动清理：删掉 $n 个云解压产物")
            }.onFailure {
                Log.w("Archive", "启动清理失败（下次再试）：${it.message}")
            }
        }
    }

    val cacheInfo = if (cacheBytes > 0) {
        "已用 ${PlayCache.formatSize(cacheBytes)} · 上限 " +
            PlayCache.formatSize(PlayCache.capacityBytes(context))
    } else {
        "看过的片段会缓存到本地，重看秒开"
    }    // 登录态变化要能触发重组，所以单独用一个版本号
    var sessionVersion by remember { mutableStateOf(0) }

    /*
     * 把源列表绑给 ViewModel / ScrapeRunner。
     *
     * ## 为什么放在 Activity 层而不是媒体库页
     *
     * 用户删掉一个源（比如移除 WebDAV）后，媒体库不该再显示它的内容 ——
     * 绑定表里的 `webdav:1` 记录还留着（保留历史），但点进去源都没了。
     *
     * 如果绑定放在媒体库页里，只有进过那个页面才生效：用户删完源
     * 直接回媒体库，看到的还是旧数据。放在这里，任何页面读到的
     * 都是当前真实源列表。
     */
    LaunchedEffect(sessionVersion) {
        viewModel.bindScrapeSources { registry.all() }
    }

    /*
     * 调试服务在 Activity 层 attach。
     *
     * ## 为什么不放在开发者模式页
     *
     * 那个页面要手动进入才 attach —— 意味着「App 刚启动时
     * 调不到接口」，而这恰恰是最需要观察的时候（启动即刮削）。
     *
     * 放在这里，只要用户在设置里开过开关，启动就自动监听。
     */
    LaunchedEffect(Unit) {
        DevServerHolder.attach(
            context,
            DevHandlers(
                context = context.applicationContext,
                components = viewModel.scrape,
                viewModel = viewModel,
                quark = quark,
                cookieOf = { store.cookie },
            ),
        )
    }

    /**
     * 系统返回键的逐级回退。
     *
     * ## 之前为什么退不出 App
     *
     * 上一版是 `BackHandler(enabled = true) { viewModel.onBackPressed() }` ——
     * 无条件拦截，并且**丢掉了返回值**。
     *
     * `onBackPressed()` 返回 false 的意思是「我不处理，交给系统」，
     * 但因为 BackHandler 已经把事件吃下来了，系统永远收不到 ——
     * 表现就是：在主页按返回、滑动返回，全都没反应，App 卡在那里。
     *
     * ## 现在的判据：只在自己还有退路时才拦截
     *
     * `canGoBack` 为 true（在播放页/网盘/子目录）→ 拦截，逐级后退。
     * 为 false（已在搜索主页）→ **不注册 BackHandler**，让系统的
     * 返回手势/返回键正常退出 App。
     *
     * 这样「逐级返回」和「回到桌面」两个诉求都满足。
     */
    val canGoBack = viewModel.canGoBack()

    BackHandler(enabled = canGoBack) {
        viewModel.onBackPressed()
    }

    /** 登录走独立 Activity（WebView + 输入法在 Compose 里不工作）。 */
    val launchLogin = rememberLoginLauncher { cookie ->
        scope.launch {
            val account = SessionProbe.probe(cookie)
            /*
             * 会员与容量单独取一次。
             *
             * 它和账号信息不在同一个接口上 —— `/account/info` 只给
             * 昵称头像，会员类型和容量在 `drive-member-h.quark.cn`。
             * 失败不阻断登录（返回 null），只是少显示容量那一行。
             */
            val member = SessionProbe.fetchMember(cookie)
            store.saveSession(cookie, account, member)
            sessionVersion += 1
            transientError = null
        }
    }

    /**
     * 当前正在跑的搜索任务。
     *
     * ## 为什么必须留一个引用
     *
     * 流式搜索会持续几十秒。用户中途改词再搜一次，旧任务不会自己停 ——
     * 两个流同时往同一个 `searchState` 里写，界面就会来回跳，
     * 最后停在谁那儿全看时序。
     *
     * 这是流式改造**之前**就存在的隐患（只是当时搜索是一次性的、
     * 窗口很短），流式把它放大了。
     */
    var searchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun runSearch() {
        val term = viewModel.keyword.trim()
        if (term.isEmpty()) return
        /*
         * 先取消上一个 —— 见 searchJob 的说明。
         * 取消要在 scope.launch 之前，否则新旧会短暂并存。
         */
        searchJob?.cancel()

        /*
         * ## stale-while-revalidate
         *
         * 上游聚合热门片要 22 秒，这 22 秒让用户盯着转圈是不可接受的。
         *
         * 所以分两步：
         *   1. 有缓存 → **立刻**显示（哪怕过期），并标注「刷新中」
         *   2. 无论有没有缓存 → 后台继续拉新，拿到后整体替换
         *
         * 关键：**缓存不是终点，只是起点**。结果实时变化（上游会
         * 源源不断加新分享），只读缓存会让用户永远看到旧列表。
         *
         * 缓存里的链接可能已失效（分享被删/改权限），所以显示时
         * 带一句提示；用户点开报错会自己重搜，比空等 22 秒好。
         */
        val cached = SearchCache.load(context, term)

        searchJob = scope.launch {
            transientError = null
            val started = System.currentTimeMillis()

            if (cached != null) {
                viewModel.updateSearchState(
                    SearchState.Success(
                        hits = cached.hits,
                        elapsedMs = cached.ageMs,
                        streaming = true,
                    )
                )
            } else {
                viewModel.updateSearchState(SearchState.Loading)
            }

            try {
                val hits = kuakeku.search(term) { partial ->
                    /*
                     * 收到一批就上屏。
                     *
                     * 用 `Success(streaming = true)` 而不是 `Loading`：
                     * Loading 会把已有结果清空，用户就会看到列表
                     * 「出来→消失→再出来」的闪动。
                     *
                     * 回调在 IO 线程，但这里只写不读 —— Compose 的
                     * MutableState 写入本身线程安全。
                     */
                    viewModel.updateSearchState(
                        SearchState.Success(
                            hits = partial,
                            elapsedMs = System.currentTimeMillis() - started,
                            streaming = true,
                        )
                    )
                }
                // 流结束：标记完成
                viewModel.updateSearchState(
                    SearchState.Success(
                        hits = hits,
                        elapsedMs = System.currentTimeMillis() - started,
                        streaming = false,
                    )
                )
                // 落盘，供下次 stale-while-revalidate 用
                viewModel.rememberSearch(term, hits)
            } catch (e: kotlinx.coroutines.CancellationException) {
                /*
                 * 被新搜索顶掉了，正常情况。
                 *
                 * 必须重新抛出 —— 吞掉会让协程以为正常结束，
                 * 上层结构化的取消语义就断了。
                 */
                throw e
            } catch (e: Exception) {
                /*
                 * 刷新失败但手里有缓存 → **不要**把界面打成失败态。
                 *
                 * 用户已经看到可用的列表了，一句「搜索失败」把它
                 * 抹掉是负优化。只在完全没结果时才报错。
                 */
                if (cached == null) {
                    viewModel.updateSearchState(SearchState.Failure(e.message ?: "搜索失败"))
                } else {
                    viewModel.updateSearchState(
                        SearchState.Success(
                            hits = cached.hits,
                            elapsedMs = cached.ageMs,
                            streaming = false,
                        )
                    )
                    transientError = "刷新失败（${e.message ?: "网络异常"}），显示的是缓存结果"
                }
            }
        }
    }

    LaunchedEffect(initialKeyword) {
        if (initialKeyword.isNotBlank()) {
            viewModel.updateKeyword(initialKeyword)
            runSearch()
        }
    }

    /**
     * 取播放地址 + 找同目录字幕，然后进播放页。
     *
     * ## 为什么抽出来
     *
     * 之前这里有两份几乎一样的代码：
     *   · 「我的网盘」列表点击 → 取地址 + 找字幕
     *   · 深链（playFid）→ **只取地址，不找字幕**
     *
     * 结果是从深链进去的视频永远没有字幕（复活男就是这么暴露的）。
     * 这种分叉不能靠"记得两边都改"来维护 —— 合并成一处。
     *
     * ## siblings 的作用
     *
     * 字幕靠「同目录其它文件」匹配，拿不到目录清单就没法找。
     * 深链只有 fid 没有目录信息，所以要自己查一次父目录。
     *
     * @param siblings 已知的同目录条目。null 表示需要自己查（深链路径）
     * @param displayName 列表里显示的名字。null 时用文件名
     */

    suspend fun playVideo(
        fid: String,
        siblings: List<DriveEntry>?,
        displayName: String?,
        sourceId: String = SourceRegistry.QUARK_ID,
        /**
         * 播放来源，决定退出播放页回到哪。
         *
         * null 时按 [PlayOrigin.FromDrive] 处理（网盘页点播的常规路径）。
         * 从媒体库海报墙/作品详情进来的必须显式传
         * [PlayOrigin.FromLibrary] —— 否则退出去会落到网盘页，
         * 而用户上一跳根本不是那里。
         */
        origin: PlayOrigin? = null,
    ) {
        busyText = "正在获取播放地址…"
        transientError = null
        try {
            val source = registry.get(sourceId)
                ?: throw IllegalStateException("资源源不可用：$sourceId")

            /*
             * 夸克要单独找字幕：session.cookie 含合并过的 __puus，
             * OSS 下载地址校验需要它，而且这一步和 source.playOf 分开
             * 才能复用深链补齐逻辑。外部源（WebDAV/SMB）没有外挂字幕，
             * source.playOf 已返回可播的 session。
             */
            val session: PlaySession
            val name: String
            if (sourceId == SourceRegistry.QUARK_ID) {
                val cookie = store.cookie
                val base = quark.createPlaySession(cookie, fid)
                busyText = "正在加载字幕…"
                val n = displayName ?: quark.fileNameOf(cookie, fid)
                val peers = siblings ?: quark.siblingsOf(cookie, fid)
                val subs = try {
                    quark.findSubtitlesFor(
                        cookie = base.cookie, videoName = n,
                        siblings = peers, cacheDir = context.cacheDir,
                    )
                } catch (e: Exception) {
                    Log.w("MainActivity", "找字幕失败（不影响播放）：${e.message}")
                    emptyList()
                }
                session = base.copy(subtitles = subs, fileName = n)
                name = n
            } else {
                session = source.playOf(fid, siblings)
                name = displayName ?: source.displayNameOf(fid)
            }

            busyText = null
            viewModel.goPlay(session, name, origin ?: PlayOrigin.FromDrive(sourceId))
        } catch (e: Exception) {
            busyText = null
            transientError = e.message ?: "播放失败"
        }
    }

    /**
     * 用户在选集面板里选定了具体文件 → 播放。
     *
     * ## 设计被纠正过（记下来）
     *
     * 最初这里是 `playSource(source)`：列目录、排序、**自动播第一个**。
     * Master 指出「播放来源应可选，而非强制指定」。
     *
     * 那个做法的问题：
     *   · 用户点播放，结果放了第 1 集 —— 而他想看第 5 集
     *   · 按文件名排序在真实命名下经常不准
     *     （`第10集` 会排在 `第2集` 前面）
     *   · 一个剧集目录可能有 60 个文件，直接开播等于替用户猜
     *
     * 现在改成：点资源 → 弹 [EpisodePickerSheet] → 用户自己选 → 到这里。
     *
     * @param siblings 选集面板当时看到的**完整列表**（含子目录之外的其他文件），
     *        传给播放器用于字幕匹配和选集面板
     */
    suspend fun playChosen(file: DriveEntry, siblings: List<DriveEntry>) {
        playVideo(
            fid = file.fid,
            siblings = siblings,
            displayName = file.name,
        )
    }
    /**
     * 处理深链直接播放。
     *
     * key 用 `viewModel.directPlayFid` 而不是 Unit —— 这样 App 已在运行时
     * 再次收到深链（onNewIntent）也能重新触发。用 Unit 的话只在首次组合
     * 跑一次，第二次深链会被静默吞掉。
     */
    LaunchedEffect(viewModel.directPlayTick) {
        if (viewModel.directPlayTick == 0) return@LaunchedEffect
        val fid = viewModel.consumeDirectPlay() ?: return@LaunchedEffect
        if (!store.hasCookie) {
            transientError = "请先登录夸克网盘"
            launchLogin()
            return@LaunchedEffect
        }
        busyText = "正在获取播放地址…"
        playVideo(fid = fid, siblings = null, displayName = null)
    }


    /*
     * 页面容器。
     *
     * ## 为什么底部导航放在这里而不是每个页面自己画
     *
     * 根页（搜索/网盘/设置）要带导航栏，子页（目录/文件/播放器）
     * 不能带 —— 集中在一处分发，判断一次就够了。
     * 让每个页面自己关心「我该不该有导航栏」是重复且容易漏的。
     */
    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f)) {
            when (val current = viewModel.screen) {
                is Screen.Search -> SearchPage(
                    keyword = viewModel.keyword,
                    onKeywordChange = { viewModel.updateKeyword(it) },
                    onSearch = { runSearch() },
                    state = viewModel.searchState,
                    transientError = transientError,
                    onOpenHit = { hit ->
                        if (!store.hasCookie) {
                            transientError = "请先登录夸克网盘"
                            launchLogin()
                        } else {
                            viewModel.goFiles(hit)
                        }
                    },
                )

                /*
                 * 「我的网盘」账号总览。
                 *
                 * 未登录时点夸克卡 → 拉起登录；已登录点进去 → 目录浏览。
                 * 未接入的盘给一句提示，不假装能用。
                 */
                is Screen.Accounts -> AccountsPage(
                    store = store,
                    sessionVersion = sessionVersion,
                    onLogin = launchLogin,
                    onLogout = {
                        store.clear()
                        sessionVersion += 1
                    },
                    onOpenDrive = { viewModel.goDrive() },
                    onOpenLibrary = { viewModel.goLibrary() },
                    onUnsupported = { provider ->
                        transientError = "${provider.label}还没接入，暂时只能用夸克"
                    },
                    onOpenSource = { sid -> viewModel.goDrive(sid) },
                )

                is Screen.Settings -> SettingsPage(
                    viewModel = viewModel,
                    cacheBytes = cacheBytes,
                    cacheCapacity = PlayCache.capacityBytes(context),
                    onClearCache = {
                        scope.launch {
                            busyText = "正在清理播放缓存…"
                            try {
                                val freed = withContext(Dispatchers.IO) { PlayCache.clear(context) }
                                cacheBytes = PlayCache.usedBytes(context)
                                busyText = null
                                transientError = if (freed > 0) {
                                    "已清理 ${PlayCache.formatSize(freed)} 播放缓存"
                                } else {
                                    "播放缓存本来就是空的"
                                }
                            } catch (e: Exception) {
                                busyText = null
                                transientError = "清理失败：${e.message}"
                            }
                        }
                    },
                    onOpenDevMode = { viewModel.goDevMode() },
                )

                is Screen.DevMode -> DevModePage(
                    viewModel = viewModel,
                    quark = quark,
                    cookieOf = { store.cookie },
                    onBack = { viewModel.onBackPressed() },
                )

                is Screen.OtherMedia -> OtherMediaPage(
                    viewModel = viewModel,
                    components = viewModel.scrape,
                    /*
                     * 列出某个目录的内容。
                     *
                     * 目录型「其他」条目点进去要看到里面的视频让用户选，
                     * 不是直接播第一个 —— 他不知道里面有啥。
                     */
                    listDir = { fid -> quark.listDrive(store.cookie, fid) },
                    /*
                     * 取缩略图：走夸克的 thumbnail 接口（302 到 CDN 拿 WebP）。
                     *
                     * 这里只负责拿字节，存本地由页面调 ThumbStore.save。
                     * 缓存命中根本不会调到这里 —— 所以这个 lambda
                     * 可以无脑发网络请求，不用自己判重。
                     */
                    fetchThumb = { fid -> quark.fetchThumbnail(store.cookie, fid) },
                    onBack = { viewModel.onBackPressed() },
                    onPlay = { fid, name, sourceId ->
                        scope.launch {
                            try {
                                playVideo(
                                    fid = fid,
                                    siblings = null,
                                    displayName = name,
                                    sourceId = sourceId,
                                    origin = PlayOrigin.FromOther,
                                )
                            } catch (e: Exception) {
                                busyText = null
                                transientError = "打开失败：${e.message}"
                            }
                        }
                    },
                )

                is Screen.Files -> FilesPage(
                    hit = current.hit,
                    quark = quark,
                    store = store,
                    viewModel = viewModel,
                    // 返回到搜索页：保留结果，不重搜
                    onBack = { viewModel.goSearch() },
                )

                is Screen.Drive -> DrivePage(
                    quark = quark,
                    source = registry.get(current.sourceId)
                        ?: QuarkSource(quark) { store.cookie },
                    store = store,
                    viewModel = viewModel,
                    /* 上一级是账号总览，不是搜索页 —— 用户是从账号卡点进来的 */
                    onBack = { viewModel.goAccounts() },
                    onPlay = { entry, siblings ->
                        scope.launch {
                            playVideo(
                                fid = entry.fid,
                                siblings = siblings,
                                displayName = entry.name,
                                sourceId = current.sourceId,
                            )
                        }
                    },
                )

                is Screen.Library -> MediaLibraryPage(
                    viewModel = viewModel,
                    quark = quark,
                    cookie = store.cookie,
                    registry = registry,
                    onBack = { viewModel.onBackPressed() },
                    onOpenWork = { viewModel.goWorkDetail(it) },
                    onOpenOther = { viewModel.goOtherMedia() },
                    listDir = { fid -> quark.listDrive(store.cookie, fid) },
                )

                is Screen.WorkDetail -> {
                    /*
                     * 选集面板的状态挂在这一层。
                     *
                     * 挂在详情页外面而不是 WorkDetailPage 里面：
                     * 面板要盖住整页，而详情页是一个 LazyColumn ——
                     * 在它内部叠面板会被裁剪。
                     */
                    var picking by remember(current.work.tmdbId) {
                        mutableStateOf<MediaLibrary.Source?>(null)
                    }

                    WorkDetailPage(
                        work = current.work,
                        onBack = { viewModel.onBackPressed() },
                        sourceLabelOf = { sid -> registry.labelOf(sid) },
                        /*
                         * 按季拉集名/剧照。
                         *
                         * 复用 ViewModel 的 scrape 组件里的 TmdbClient —— 那是一个
                         * 实例，UA/备援域名都配好了。拉不到时页面自动回退成
                         * 只显示集号，不影响播放。
                         */
                        episodeInfoOf = { tvId, season ->
                            viewModel.scrape.tmdb?.seasonEpisodes(tvId, season)
                                ?: emptyList()
                        },
                        infoCache = viewModel.scrape.episodeInfos,
                        onPlaySource = { source ->
                            /*
                             * 两种资源两种走法。
                             *
                             * 目录资源 → 弹选集（里面有很多集，让用户挑）
                             * 单文件资源 → 直接播（它就是一个文件，没有选集的概念）
                             *
                             * 散装目录（云收藏）里的每个文件都是独立的一部片，
                             * 弹「选集」毫无意义 —— 那个面板里只有它自己。
                             */
                            if (source.isFile) {
                                scope.launch {
                                    playVideo(
                                        fid = source.dirFid,
                                        siblings = null,
                                        displayName = source.dirName,
                                        sourceId = source.provider,
                                        // 从作品详情点播 → 退回来还在详情页
                                        origin = PlayOrigin.FromLibrary(current.work),
                                    )
                                }
                            } else {
                                picking = source
                            }
                        },
                        onPlayVariant = { variant ->
                            /*
                             * 两种变体两种走法。
                             *
                             * 普通视频 → 直接播（拿到播放地址即可）
                             * 压缩包   → 先云解压成真实文件，再播解压出来的那个
                             *
                             * 解压要几十秒，期间用 busyText 告诉用户
                             * 在干什么；失败就把原因显示出来，不能静默。
                             */
                            scope.launch {
                                if (!variant.isArchive) {
                                    playVideo(
                                        fid = variant.fileFid,
                                        siblings = null,
                                        displayName = variant.fileName,
                                        sourceId = variant.provider,
                                        origin = PlayOrigin.FromLibrary(current.work),
                                    )
                                    return@launch
                                }

                                busyText = "正在云解压 ${variant.fileName}…"
                                try {
                                    val svc = ArchiveService(
                                        context,
                                        quark,
                                        ArchiveLedger(context),
                                    )
                                    val vids = withContext(Dispatchers.IO) {
                                        svc.extractAndFindVideo(
                                            cookie = store.cookie,
                                            archiveFid = variant.fileFid,
                                            archiveName = variant.fileName,
                                            onProgress = { msg -> busyText = msg },
                                        )
                                    }
                                    val video = vids.firstOrNull()
                                    if (video == null) {
                                        transientError =
                                            "解压成功但里面没找到视频：${variant.fileName}"
                                        return@launch
                                    }
                                    playVideo(
                                        fid = video.fid,
                                        siblings = vids,
                                        displayName = video.name,
                                        sourceId = variant.provider,
                                        origin = PlayOrigin.FromLibrary(current.work),
                                    )
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    /*
                                     * 解压失败是常态分支而不是异常：
                                     * 需要 SVIP、超额、并发限流都会走到这里。
                                     * 所以给完整原因，别只说「失败」。
                                     */
                                    transientError = "云解压失败：${e.message}"
                                } finally {
                                    busyText = null
                                }
                            }
                        },
                    )

                    picking?.let { source ->
                        val pickSource = registry.get(source.provider)
                        EpisodePickerSheet(
                            source = source,
                            loadEntries = { fid ->
                                pickSource?.listDir(fid)
                                    ?: quark.listDrive(store.cookie, fid)
                            },
                            onPick = { file, siblings ->
                                picking = null
                                scope.launch {
                                    playVideo(
                                        fid = file.fid,
                                        siblings = siblings,
                                        displayName = file.name,
                                        sourceId = source.provider,
                                        origin = PlayOrigin.FromLibrary(current.work),
                                    )
                                }
                            },
                            onDismiss = { picking = null },
                        )
                    }
                }

                is Screen.Play -> VlcPlayerScreen(
                    session = current.session,
                    displayName = current.title,
                    onBack = { viewModel.onBackPressed() },
                    api = quark,
                    listDir = { fid ->
                        val src = registry.get(current.session.sourceId)
                        if (current.session.sourceId == SourceRegistry.QUARK_ID) {
                            quark.siblingsOf(store.cookie, fid)
                        } else {
                            src?.listDir(fid) ?: emptyList()
                        }
                    },
                    /*
                     * 切集。
                     *
                     * 复用 `playVideo` —— 它已经做全了「取会话 + 找字幕 + 进播放页」。
                     * 不传 siblings：换集后目录可能不同（跨季），让它自己查更保险；
                     * 而且这一步本来就要等网络，多一次列目录不额外拖慢体感。
                     *
                     * 起一个独立协程：`onPickEpisode` 是普通回调，
                     * 不能直接 suspend。
                     */
                    onPickEpisode = { fid, name ->
                        scope.launch {
                            /*
                             * 切集沿用当前播放来源 —— 否则从媒体库进来、
                             * 切一集之后退出会莫名落到网盘页。
                             */
                            playVideo(
                                fid = fid, siblings = null, displayName = name,
                                sourceId = current.session.sourceId,
                                origin = current.origin,
                            )
                        }
                    },
                )
            }
        }

        /*
         * 底部导航。
         *
         * 只在三个根页出现；子页（目录、文件、播放器）让内容占满 ——
         * 看片和翻目录时多一条栏就是多一条干扰。
         */
        viewModel.screen.tabOf()?.let { activeTab ->
            AppBottomBar(
                current = activeTab,
                onSelect = { tab ->
                    when (tab) {
                        Tab.SEARCH -> viewModel.goSearch()
                        Tab.ACCOUNTS -> viewModel.goAccounts()
                        Tab.SETTINGS -> viewModel.goSettings()
                    }
                },
            )
        }
    }

    // 全局遮罩：转存 / 取播放地址期间挡住交互，避免重复点击
    val overlay = viewModel.savingText ?: busyText
    overlay?.let { text ->
        Box(
            modifier = Modifier.fillMaxSize().background(Color(0xCC000000)),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Accent)
                Spacer(Modifier.height(16.dp))
                Text(text, color = TextMain, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun SearchPage(
    keyword: String,
    onKeywordChange: (String) -> Unit,
    onSearch: () -> Unit,
    state: SearchState,
    transientError: String?,
    onOpenHit: (SearchHit) -> Unit,
) {
    /**
     * imePadding：软键盘弹出时把整列往上顶，列表才不会被遮住。
     *
     * 没有它，键盘会盖住结果列表 —— 用户看不见也点不到列表项，
     * 表现就是"点了没反应"。
     */
    Column(
        modifier = Modifier
            .fillMaxSize()
            /*
             * 让开系统状态栏。
             *
             * `enableEdgeToEdge()` 让内容铺到状态栏底下，不退避的话
             * 标题会被信号/电量压住，刘海屏上还会被挖孔切掉。
             *
             * 用 `statusBarsPadding()` 而不是写死一个 Spacer 高度：
             * 状态栏高度在不同设备/不同系统版本上差别不小（刘海、
             * 挖孔、平板），读真实 inset 才不会错位。
             */
            .statusBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(12.dp))

        /*
         * 标题读资源而不是硬编码。
         *
         * 早先这里写死 "夸克影视"，改名时得满代码找 —— 现在收敛到
         * `strings.xml` 一处：中文名定下来只改那一个文件，
         * 代码一行都不用动。
         */
        Text(
            stringResource(R.string.app_name),
            color = TextMain,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(4.dp))
        Text("搜片 → 转存 → 播放", color = TextDim, fontSize = 13.sp)

        Spacer(Modifier.height(20.dp))

        // 搜索框
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Card, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Search, contentDescription = null, tint = TextDim, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (keyword.isEmpty()) {
                    Text("剧名 / 片名", color = TextDim, fontSize = 15.sp)
                }
                BasicTextField(
                    value = keyword,
                    onValueChange = onKeywordChange,
                    singleLine = true,
                    textStyle = TextStyle(color = TextMain, fontSize = 15.sp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            TextButton(onClick = onSearch) {
                Text("搜索", color = Accent, fontWeight = FontWeight.SemiBold)
            }
        }

        /*
         * 这里只留搜索框。
         *
         * ## 为什么搬走了三块内容
         *
         * 早先这一页同时挂着「账号卡 + 我的网盘入口 + 播放缓存 + 搜索结果」。
         * 加了底部导航之后它们各有归属：
         *
         * | 原来在搜索页 | 现在 |
         * |---|---|
         * | 登录态卡片 | 网盘 Tab（账号中心，能管多个盘） |
         * | 我的网盘入口 | 网盘 Tab（点账号卡进目录） |
         * | 播放缓存 | 设置 Tab → 播放 |
         *
         * 留着会有两份入口、两处状态，改一处忘一处就是 bug。
         * 搜索页的职责收敛成一句话：**给我一个输入框和结果列表**。
         */

        transientError?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = Danger, fontSize = 12.sp)
        }

        Spacer(Modifier.height(16.dp))

        when (state) {
            is SearchState.Idle -> CenterHint("输入片名开始搜索")

            is SearchState.Loading -> Box(
                modifier = Modifier.fillMaxWidth().padding(top = 40.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Accent)
                    Spacer(Modifier.height(12.dp))
                    Text("正在搜索，上游较慢时可能要 20 秒…", color = TextDim, fontSize = 12.sp)
                }
            }

            is SearchState.Failure -> CenterHint(state.message, Danger)

            is SearchState.Success -> {
                if (state.hits.isEmpty()) {
                    CenterHint("没有找到可播放的夸克资源")
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${state.hits.size} 个资源", color = TextDim, fontSize = 12.sp)
                        /*
                         * 流式进行中：显示「仍在加载」。
                         *
                         * 没有这句的话，用户看到 20 条就以为搜完了，
                         * 结果列表还在往下长，会觉得界面在乱跳。
                         */
                        if (state.streaming) {
                            Spacer(Modifier.width(8.dp))
                            CircularProgressIndicator(
                                color = Accent,
                                strokeWidth = 1.5.dp,
                                modifier = Modifier.size(11.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text("仍在加载", color = Accent, fontSize = 11.sp)
                        }
                        Spacer(Modifier.weight(1f))
                        Text("${state.elapsedMs / 1000.0}s", color = TextDim, fontSize = 12.sp)
                    }
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(state.hits, key = { it.shareUrl }) { hit ->
                            HitRow(hit) { onOpenHit(hit) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HitRow(hit: SearchHit, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Card, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                hit.title,
                color = TextMain,
                fontSize = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Row {
                if (hit.curated) {
                    Text("★ 推荐", color = Warn, fontSize = 10.sp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(hit.shareId, color = TextDim, fontSize = 10.sp)
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .background(Accent, RoundedCornerShape(8.dp))
                .padding(horizontal = 14.dp, vertical = 7.dp),
        ) {
            Text("打开", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun CenterHint(text: String, color: Color = TextDim) {
    Box(modifier = Modifier.fillMaxWidth().padding(top = 60.dp), contentAlignment = Alignment.Center) {
        Text(text, color = color, fontSize = 13.sp)
    }
}




