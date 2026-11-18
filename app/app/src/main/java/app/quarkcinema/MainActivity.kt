package app.quarkcinema

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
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
import androidx.compose.foundation.layout.fillMaxSize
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

private val Bg = Color(0xFF0B0E14)
private val Card = Color(0xFF161B26)
private val Accent = Color(0xFF5B6EF5)
private val TextMain = Color(0xFFE8EDF7)
private val TextDim = Color(0xFF8A93A6)
private val Warn = Color(0xFFFFB020)
private val Danger = Color(0xFFFF6B6B)
private val Ok = Color(0xFF3DD68C)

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
        setContent {
            Surface(modifier = Modifier.fillMaxSize(), color = Bg) {
                AppRoot(viewModel = viewModel, initialKeyword = initialKeyword)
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
     * 系统返回键先交给 ViewModel —— 否则一按返回就 finish 掉 Activity，
     * 搜索结果全丢（用户最常踩的坑）。
     *
     * 只有在搜索页才放行，让系统正常退出 App。
     */
    BackHandler(enabled = true) {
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
        try {
            val session = quark.createPlaySession(store.cookie, fid)
            busyText = null
            viewModel.goPlay(session, fid, PlayOrigin.FromDrive)
        } catch (e: Exception) {
            busyText = null
            transientError = e.message ?: "播放失败"
        }
    }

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
            onBack = { viewModel.goSearch() },
            onPlay = { entry, siblings ->
                scope.launch {
                    busyText = "正在获取播放地址…"
                    transientError = null
                    try {
                        val session = quark.createPlaySession(store.cookie, entry.fid)

                        /**
                         * 顺手找同目录字幕。
                         *
                         * 取字幕要额外发 1~3 次请求（每个文件一次下载地址），
                         * 失败不该阻断播放 —— findSubtitlesFor 内部已经
                         * 把异常吞成空列表。
                         */
                        busyText = "正在加载字幕…"
                        val subtitles = quark.findSubtitlesFor(
                            /*
                             * 用 session.cookie 而不是 store.cookie。
                             *
                             * session.cookie 是 createPlaySession 合并过
                             * set-cookie 的版本，含 `__puus` —— OSS 下载
                             * 地址的 cookie 校验需要它。
                             */
                            cookie = session.cookie,
                            videoName = entry.name,
                            siblings = siblings,
                            cacheDir = context.cacheDir,
                        )

                        val ready = session.copy(subtitles = subtitles)
                        busyText = null
                        viewModel.goPlay(ready, entry.name, PlayOrigin.FromDrive)
                    } catch (e: Exception) {
                        busyText = null
                        transientError = e.message ?: "播放失败"
                    }
                }
            },
        )

        is Screen.Play -> PlayerScreen(
            session = current.session,
            /*
             * 切换画质：重新取一次播放地址。
             *
             * 不能就地改流 —— 夸克的两个档位是两个不同的 m3u8 地址，
             * 必须重新调 `/file/play` 才能拿到另一个。
             *
             * 会短暂中断播放（重新 prepare），但这是换流不可避免的代价。
             * 不保留播放位置：用户切画质通常是从头看，或者本来就在
             * 同一位置附近。强行 seek 到旧位置反而可能失败。
             */
            onSwitchQuality = { resolution ->
                scope.launch {
                    busyText = "正在切换画质…"
                    transientError = null
                    try {
                        val next = quark.createPlaySession(
                            cookie = store.cookie,
                            fid = current.session.fid,
                            resolution = resolution,
                        )
                        // 保留已加载的字幕，免得切画质后字幕没了
                        val withSubs = next.copy(subtitles = current.session.subtitles)
                        busyText = null
                        viewModel.goPlay(withSubs, next.qualityLabel, current.origin)
                    } catch (e: Exception) {
                        busyText = null
                        transientError = e.message ?: "切换画质失败"
                    }
                }
            },
            onBack = { viewModel.onBackPressed() },
        )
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
            .imePadding()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(48.dp))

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



