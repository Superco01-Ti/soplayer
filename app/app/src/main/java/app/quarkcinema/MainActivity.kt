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

    val cacheInfo = if (cacheBytes > 0) {
        "已用 ${PlayCache.formatSize(cacheBytes)} · 上限 " +
            PlayCache.formatSize(PlayCache.capacityBytes(context))
    } else {
        "看过的片段会缓存到本地，重看秒开"
    }    // 登录态变化要能触发重组，所以单独用一个版本号
    var sessionVersion by remember { mutableStateOf(0) }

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
            store.saveSession(cookie, account)
            sessionVersion += 1
            transientError = null
        }
    }

    fun runSearch() {
        val term = viewModel.keyword.trim()
        if (term.isEmpty()) return
        scope.launch {
            viewModel.updateSearchState(SearchState.Loading)
            transientError = null
            val started = System.currentTimeMillis()
            try {
                val hits = kuakeku.search(term)
                viewModel.updateSearchState(
                    SearchState.Success(hits, System.currentTimeMillis() - started)
                )
                // 落盘，供切后台被回收后恢复
                viewModel.rememberSearch(term, hits)
            } catch (e: Exception) {
                viewModel.updateSearchState(SearchState.Failure(e.message ?: "搜索失败"))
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
    ) {
        busyText = "正在获取播放地址…"
        transientError = null
        try {
            val session = quark.createPlaySession(store.cookie, fid)

            /*
             * 找同目录字幕。
             *
             * 取字幕要额外发几次请求（查父目录 + 每个文件一次下载地址），
             * 失败不该阻断播放 —— 这里兜一层空列表。
             *
             * cookie 用 session.cookie 而不是 store.cookie：
             * 前者是合并过 set-cookie 的版本，含 `__puus`，
             * OSS 下载地址的 cookie 校验需要它。
             */
            busyText = "正在加载字幕…"

            // 深链路径没有文件名和目录清单，先补齐
            val name = displayName ?: quark.fileNameOf(store.cookie, fid)
            val peers = siblings ?: quark.siblingsOf(store.cookie, fid)

            val subs = try {
                quark.findSubtitlesFor(
                    cookie = session.cookie,
                    videoName = name,
                    siblings = peers,
                    cacheDir = context.cacheDir,
                )
            } catch (e: Exception) {
                Log.w("MainActivity", "找字幕失败（不影响播放）：${e.message}")
                emptyList()
            }

            val ready = session.copy(subtitles = subs)
            busyText = null
            viewModel.goPlay(ready, name, PlayOrigin.FromDrive)
        } catch (e: Exception) {
            busyText = null
            transientError = e.message ?: "播放失败"
        }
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
                    store = store,
                    sessionVersion = sessionVersion,
                    // 未登录时点这条会直接拉起登录 —— 用户不需要知道 cookie 是什么
                    onLogin = launchLogin,
                    onLogout = {
                        store.clear()
                        sessionVersion += 1
                    },
                    transientError = transientError,
                    onOpenHit = { hit ->
                        if (!store.hasCookie) {
                            transientError = "请先登录夸克网盘"
                            launchLogin()
                        } else {
                            viewModel.goFiles(hit)
                        }
                    },
                    onOpenDrive = {
                        if (!store.hasCookie) {
                            transientError = "请先登录夸克网盘"
                            launchLogin()
                        } else {
                            viewModel.goDrive()
                        }
                    },
                    cacheBytes = cacheBytes,
                    cacheInfo = cacheInfo,
                    onClearCache = {
                        scope.launch {
                            busyText = "正在清理播放缓存…"
                            try {
                                /*
                                 * 在 IO 线程做 —— deleteRecursively 可能几 GB，
                                 * 主线程做会卡住界面几百毫秒到几秒。
                                 */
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
                    onUnsupported = { provider ->
                        transientError = "${provider.label}还没接入，暂时只能用夸克"
                    },
                )

                is Screen.Settings -> SettingsPage(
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
                            )
                        }
                    },
                )

                is Screen.Play -> VlcPlayerScreen(
                    session = current.session,
                    displayName = current.title,
                    onBack = { viewModel.onBackPressed() },
                    api = quark,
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
                            playVideo(fid = fid, siblings = null, displayName = name)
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
    store: CookieStore,
    sessionVersion: Int,
    onLogin: () -> Unit,
    onLogout: () -> Unit,
    transientError: String?,
    onOpenHit: (SearchHit) -> Unit,
    onOpenDrive: () -> Unit,
    /** 播放缓存占用的字节数。0 表示没缓存过。 */
    cacheBytes: Long,
    /** 缓存占用的人话描述，例如 `已用 1.2 GB / 上限 8.0 GB`。 */
    cacheInfo: String,
    /** 清空播放缓存（只清视频分片，不动字幕和登录态）。 */
    onClearCache: () -> Unit,
) {
    // sessionVersion 参与读取，保证登录态变化后这里会重组
    val loggedIn = remember(sessionVersion) { store.hasCookie }
    val label = remember(sessionVersion, loggedIn) { store.displayLabel }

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

        Text("夸克影视", color = TextMain, fontSize = 26.sp, fontWeight = FontWeight.Bold)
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

        Spacer(Modifier.height(12.dp))

        // 账号卡片：未登录 -> 引导登录；已登录 -> 显示昵称与退出
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Card, RoundedCornerShape(10.dp))
                .clickable { if (!loggedIn) onLogin() }
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(if (loggedIn) Ok else Danger, RoundedCornerShape(4.dp))
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    color = if (loggedIn) TextMain else Warn,
                    fontSize = 13.sp,
                    fontWeight = if (loggedIn) FontWeight.Normal else FontWeight.Medium,
                )
                if (!loggedIn) {
                    Text("点击登录你自己的夸克网盘", color = TextDim, fontSize = 11.sp)
                }
            }
            if (loggedIn) {
                TextButton(onClick = onLogout) {
                    Text("退出", color = TextDim, fontSize = 12.sp)
                }
            } else {
                Box(
                    modifier = Modifier
                        .background(Accent, RoundedCornerShape(8.dp))
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text("登录", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // 「我的网盘」入口 —— 播放只在这里发生
        if (loggedIn) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Card, RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenDrive)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("📁", fontSize = 15.sp)
                Spacer(Modifier.width(10.dp))
                Text(
                    "我的网盘",
                    color = TextMain,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                Text("播放已转存的内容", color = TextDim, fontSize = 11.sp)
                Spacer(Modifier.width(6.dp))
                Text("›", color = TextDim, fontSize = 16.sp)
            }

            /*
             * 播放缓存管理。
             *
             * ## 为什么单独做一行而不是塞进设置页
             *
             * 网盘播放会缓存看过的片段，占几百 MB 到几 GB。
             * 用户需要能随时看到占了多少、随时清掉 —— 藏进二级菜单
             * 的话，等他发现空间不够时已经找不到入口了。
             *
             * ## 清空范围（重要）
             *
             * 只清 `play-cache`（视频分片），不动字幕缓存、登录态、
             * 搜索缓存。见 PlayCache.clear 里的 assertSafeTarget。
             */
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Card, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("💾", fontSize = 15.sp)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("播放缓存", color = TextMain, fontSize = 13.sp)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        cacheInfo,
                        color = TextDim,
                        fontSize = 11.sp,
                    )
                }
                Text(
                    "清空",
                    color = if (cacheBytes > 0) Accent else TextDim,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .clickable(enabled = cacheBytes > 0) { onClearCache() }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }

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




