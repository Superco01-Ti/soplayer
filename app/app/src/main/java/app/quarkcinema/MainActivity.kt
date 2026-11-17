package app.quarkcinema

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import kotlinx.coroutines.launch

private val Bg = Color(0xFF0B0E14)
private val Card = Color(0xFF161B26)
private val Accent = Color(0xFF5B6EF5)
private val TextMain = Color(0xFFE8EDF7)
private val TextDim = Color(0xFF8A93A6)
private val Warn = Color(0xFFFFB020)
private val Danger = Color(0xFFFF6B6B)

class MainActivity : ComponentActivity() {

    /**
     * 启动时可以直接带一个关键词，用于自动化测试与将来的分享跳转。
     *
     * `adb shell am start -n app.quarkcinema/.MainActivity -e keyword 繁花`
     *
     * 这么做的原因是 adb 的 `input text` 传不了中文 —— 没有 ADBKeyboard
     * 就没法用模拟输入的方式验证搜索。走 Intent extra 绕开这个限制，
     * 顺带把「从别处带片名进来」这个真实功能一起做掉。
     */
    private var initialKeyword: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialKeyword = intent?.getStringExtra(EXTRA_KEYWORD).orEmpty()
        enableEdgeToEdge()
        setContent {
            Surface(modifier = Modifier.fillMaxSize(), color = Bg) {
                AppRoot(initialKeyword = initialKeyword)
            }
        }
    }

    companion object {
        const val EXTRA_KEYWORD = "keyword"
    }
}

/** 当前在哪一页。 */
private sealed interface Screen {
    data object Search : Screen
    data class Files(val hit: SearchHit) : Screen
    data class Play(val session: PlaySession, val title: String) : Screen
}

@Composable
private fun AppRoot(initialKeyword: String = "") {
    val context = androidx.compose.ui.platform.LocalContext.current
    val store = remember { CookieStore(context) }
    val kuakeku = remember { KuakekuClient() }
    val quark = remember { QuarkApi() }
    val scope = rememberCoroutineScope()

    var screen by remember { mutableStateOf<Screen>(Screen.Search) }
    var keyword by remember { mutableStateOf(initialKeyword) }
    var state by remember { mutableStateOf<SearchState>(SearchState.Idle) }
    var cookieDraft by remember { mutableStateOf("") }
    var showCookieEditor by remember { mutableStateOf(false) }
    var busyText by remember { mutableStateOf<String?>(null) }
    var transientError by remember { mutableStateOf<String?>(null) }

    fun runSearch() {
        val term = keyword.trim()
        if (term.isEmpty()) return
        scope.launch {
            state = SearchState.Loading
            transientError = null
            val started = System.currentTimeMillis()
            try {
                val hits = kuakeku.search(term)
                state = SearchState.Success(hits, System.currentTimeMillis() - started)
            } catch (e: Exception) {
                state = SearchState.Failure(e.message ?: "搜索失败")
            }
        }
    }

    // 带关键词启动时自动搜一次，省掉一次手工点击。
    LaunchedEffect(initialKeyword) {
        if (initialKeyword.isNotBlank()) runSearch()
    }

    when (val current = screen) {
        is Screen.Search -> SearchPage(
            keyword = keyword,
            onKeywordChange = { keyword = it },
            onSearch = { runSearch() },
            state = state,
            store = store,
            showCookieEditor = showCookieEditor,
            cookieDraft = cookieDraft,
            onCookieDraftChange = { cookieDraft = it },
            onToggleCookieEditor = { showCookieEditor = !showCookieEditor },
            onSaveCookie = {
                store.cookie = cookieDraft
                cookieDraft = ""
                showCookieEditor = false
                transientError = null
            },
            transientError = transientError,
            onOpenHit = { hit -> screen = Screen.Files(hit) },
        )

        is Screen.Files -> FilesPage(
            hit = current.hit,
            quark = quark,
            store = store,
            onBack = { screen = Screen.Search },
            onPlay = { share, file ->
                scope.launch {
                    busyText = "正在转存 ${file.name.take(24)}…"
                    transientError = null
                    try {
                        val saved = quark.saveToDrive(store.cookie, share, file)
                        busyText = "正在获取播放地址…"
                        val session = quark.createPlaySession(store.cookie, saved.fid)
                        busyText = null
                        screen = Screen.Play(session, saved.name)
                    } catch (e: Exception) {
                        busyText = null
                        transientError = e.message ?: "播放失败"
                    }
                }
            },
        )

        is Screen.Play -> PlayerScreen(
            session = current.session,
            onBack = { screen = Screen.Search },
        )
    }

    // 全屏遮罩：转存/取地址期间挡住交互，避免重复点击。
    busyText?.let { text ->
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
    showCookieEditor: Boolean,
    cookieDraft: String,
    onCookieDraftChange: (String) -> Unit,
    onToggleCookieEditor: () -> Unit,
    onSaveCookie: () -> Unit,
    transientError: String?,
    onOpenHit: (SearchHit) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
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

        // 凭据状态条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Card, RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(if (store.hasCookie) Color(0xFF3DD68C) else Danger, RoundedCornerShape(4.dp))
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (store.hasCookie) "已配置登录态" else "未配置登录态（无法转存）",
                color = if (store.hasCookie) TextDim else Warn,
                fontSize = 12.sp,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onToggleCookieEditor) {
                Text(if (showCookieEditor) "收起" else "设置", color = Accent, fontSize = 12.sp)
            }
        }

        if (showCookieEditor) {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Card, RoundedCornerShape(10.dp))
                    .padding(12.dp),
            ) {
                Text(
                    "从浏览器登录 pan.quark.cn 后，复制请求头里的 Cookie 整串粘贴到这里。",
                    color = TextDim,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(72.dp)
                        .background(Bg, RoundedCornerShape(8.dp))
                        .padding(8.dp),
                ) {
                    if (cookieDraft.isEmpty()) {
                        Text("粘贴 cookie…", color = TextDim, fontSize = 12.sp)
                    }
                    BasicTextField(
                        value = cookieDraft,
                        onValueChange = onCookieDraftChange,
                        textStyle = TextStyle(color = TextMain, fontSize = 12.sp),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                    TextButton(onClick = onSaveCookie) {
                        Text("保存", color = Accent, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (store.hasCookie) {
                    Text("当前：${store.maskedPreview}", color = TextDim, fontSize = 10.sp)
                }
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
