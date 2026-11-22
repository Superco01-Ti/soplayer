package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.io.File

/**
 * 开发者模式。
 *
 * ## 这个页面解决什么
 *
 * 刮削、增量同步、播放这些链路全依赖网络和网盘状态，出问题时
 * **光看主界面猜不出来**。以前只能靠 `adb logcat`，那要求连着电脑。
 *
 * 这里把诊断能力搬进 App：
 *
 * | Tab | 干什么 |
 * |---|---|
 * | 状态 | 索引/绑定的实时数字，这次走了全量还是增量 |
 * | 日志 | 应用内日志，可暂停/清空/复制 |
 * | 文件 | 浏览 App 私有目录，看落盘的 JSON 对不对 |
 * | 调试 | 强制走某条分支，快速验证 |
 *
 * ## 默认关闭
 *
 * 日志采集常驻内存，对性能有实际影响。关着时这个页面
 * 只显示一个开关，不做任何采集。
 */
@Composable
fun DevModePage(
    viewModel: AppViewModel,
    /** 夸克 API。调试接口自己绑刮削依赖时要用。 */
    quark: QuarkApi,
    /** 当前 cookie。闭包 —— 登录态会刷新。 */
    cookieOf: () -> String,
    onBack: () -> Unit,
) {
    val colors = LocalAppColors.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val cfg = remember { DevMode(ctx) }

    var enabled by remember { mutableStateOf(cfg.enabled) }
    var tab by remember { mutableStateOf(0) }

    /*
     * 绑定调试服务的实现。
     *
     * 在这里（而不是 Application）是因为需要 ViewModel 和 components，
     * 它们都挂在 Activity 上。每次进页面都重新绑一次，避免持有旧实例。
     */
    LaunchedEffect(Unit) {
        DevServerHolder.attach(
            ctx,
            DevHandlers(
                context = ctx.applicationContext,
                components = viewModel.scrape,
                viewModel = viewModel,
                quark = quark,
                cookieOf = cookieOf,
            ),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding(),
    ) {
        // ------------------------------------------------ 顶栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "←",
                color = colors.textMain,
                fontSize = 20.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onBack() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "开发者模式",
                color = colors.textMain,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
        }

        if (!enabled) {
            // 关闭态：只给开关和说明，不做任何采集
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .padding(16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "启用开发者模式",
                        color = colors.textMain,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = enabled, onCheckedChange = {
                        enabled = it
                        cfg.enabled = it
                    })
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "开启后可以在应用内查看运行时状态、抓取日志、浏览数据文件。" +
                        "日志采集会常驻内存并持续写入，对性能有轻微影响，日常使用建议关闭。",
                    color = colors.textDim,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
            }
            return@Column
        }

        // ------------------------------------------------ Tab 条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf("状态", "日志", "文件", "调试").forEachIndexed { i, name ->
                val on = i == tab
                Text(
                    name,
                    color = if (on) colors.accent else colors.textDim,
                    fontSize = 13.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (on) colors.accent.copy(alpha = 0.12f) else Color.Transparent)
                        .clickable { tab = i }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        when (tab) {
            0 -> StatusTab(viewModel, ctx, colors, cfg) { enabled = false; cfg.enabled = false }
            1 -> LogTab(colors, cfg)
            2 -> FileTab(ctx, colors)
            else -> DebugTab(colors, cfg)
        }
    }
}

// ============================================================ 状态

@Composable
private fun StatusTab(
    viewModel: AppViewModel,
    ctx: android.content.Context,
    colors: AppColors,
    cfg: DevMode,
    onDisable: () -> Unit,
) {
    var snap by remember { mutableStateOf<RuntimeSnapshot?>(null) }
    var tick by remember { mutableStateOf(0) }

    // 每秒刷新一次 —— 诊断时数字要跟得上
    LaunchedEffect(tick) {
        snap = RuntimeSnapshot.capture(ctx, viewModel.scrape)
        delay(1000)
        tick++
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        val s = snap
        if (s == null) {
            Text("读取中…", color = colors.textDim, fontSize = 12.sp)
            return@Column
        }

        Card(colors) {
            Text("网盘索引", color = colors.textMain, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Kv("节点总数", "${s.indexNodes}", colors)
            Kv("目录", "${s.indexDirs}", colors)
            Kv("媒体文件", "${s.indexMediaFiles}", colors)
            Kv("索引大小", DevFiles.sizeLabel(s.indexBytes), colors)
            Kv("上次同步", s.lastSyncedLabel, colors)
        }

        Spacer(Modifier.height(10.dp))

        Card(colors) {
            Text("识别结果", color = colors.textMain, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Kv("剧集绑定", "${s.seriesBindings}", colors)
            Kv("文件绑定", "${s.fileBindings}", colors)
            Kv("绑定大小", DevFiles.sizeLabel(s.bindingsBytes), colors)
        }

        Spacer(Modifier.height(10.dp))

        Card(colors) {
            Text("上次同步走哪条路", color = colors.textMain, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(
                s.lastSyncMode,
                color = if (s.lastSyncMode.contains("增量")) colors.success else colors.warning,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            if (s.lastSyncDetail.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(s.lastSyncDetail, color = colors.textDim, fontSize = 10.sp, lineHeight = 15.sp)
            }
        }

        Spacer(Modifier.height(10.dp))

        Card(colors) {
            Text("设备", color = colors.textMain, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                DevFiles.deviceInfo(),
                color = colors.textDim,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 15.sp,
            )
        }

        Spacer(Modifier.height(14.dp))

        Text(
            "关闭开发者模式",
            color = colors.warning,
            fontSize = 12.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(colors.surface)
                .clickable { onDisable() }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        )
        Spacer(Modifier.height(20.dp))
    }
}

// ============================================================ 日志

@Composable
private fun LogTab(colors: AppColors, cfg: DevMode) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var lines by remember { mutableStateOf(DevLog.tail(300)) }
    var paused by remember { mutableStateOf(false) }
    var persist by remember { mutableStateOf(cfg.persistLogs) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(tick, paused) {
        if (!paused) lines = DevLog.tail(300)
        delay(700)
        tick++
    }

    // 落盘开关生效
    LaunchedEffect(persist) {
        cfg.persistLogs = persist
        DevLog.setPersistFile(if (persist) DevMode.logFile(ctx) else null)
    }

    val listState = rememberLazyListState()

    // 有新日志就滚到底
    LaunchedEffect(lines.size) {
        if (!paused && lines.isNotEmpty()) {
            listState.scrollToItem(lines.size - 1)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (paused) "继续" else "暂停",
                color = colors.accent,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surface)
                    .clickable { paused = !paused }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "清空",
                color = colors.accent,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surface)
                    .clickable { DevLog.clear(); lines = emptyList() }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (persist) "停止落盘" else "落盘",
                color = if (persist) colors.success else colors.accent,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surface)
                    .clickable { persist = !persist }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
            Spacer(Modifier.weight(1f))
            Text("${lines.size} 行", color = colors.textDim, fontSize = 10.sp)
        }

        if (lines.isEmpty()) {
            Text(
                "还没有日志。触发一次刮削或播放，这里会出现内部过程记录。",
                color = colors.textDim,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            return@Column
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF101014))
                .padding(8.dp),
        ) {
            items(lines) { line ->
                Text(
                    line,
                    color = when {
                        line.contains(" E/") -> Color(0xFFFF6B6B)
                        line.contains(" W/") -> Color(0xFFFFC857)
                        else -> Color(0xFF9AE6B4)
                    },
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 13.sp,
                )
            }
        }
    }
}

// ============================================================ 文件

@Composable
private fun FileTab(ctx: android.content.Context, colors: AppColors) {
    var path by remember { mutableStateOf<String?>(null) }
    var items by remember { mutableStateOf<List<DevFiles.Item>>(emptyList()) }
    var content by remember { mutableStateOf<String?>(null) }

    // 默认展示 files 目录
    LaunchedEffect(path) {
        val p = path
        if (p == null) {
            items = DevFiles.roots(ctx).flatMap { (label, dir) ->
                DevFiles.list(ctx, dir.absolutePath)
            }
            content = null
        } else {
            items = DevFiles.list(ctx, p)
            content = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp),
    ) {
        // 面包屑
        Text(
            path?.replace(ctx.filesDir.absolutePath, "files")
                ?.replace(ctx.cacheDir.absolutePath, "cache")
                ?: "files / cache",
            color = colors.textDim,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(vertical = 6.dp),
        )

        if (path != null) {
            Text(
                "← 返回上级",
                color = colors.accent,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        val parent = File(path!!).parentFile
                        val root = DevFiles.roots(ctx).any { it.second.absolutePath == parent?.absolutePath }
                        path = if (root || parent == null) null else parent.absolutePath
                    }
                    .padding(vertical = 8.dp),
            )
        }

        val c = content
        if (c != null) {
            Text(
                c,
                color = colors.textMain,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 13.sp,
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .background(Color(0xFF101014))
                    .padding(8.dp),
            )
            return@Column
        }

        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(items) { it ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (it.isDir) {
                                path = it.path
                            } else {
                                content = DevFiles.readText(ctx, it.path)
                                    ?.let { raw -> DevFiles.prettyJson(raw) }
                                    ?: "（无法读取：二进制或过大）"
                            }
                        }
                        .padding(vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (it.isDir) "📁" else "📄",
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        it.name,
                        color = colors.textMain,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (it.isDir) "" else DevFiles.sizeLabel(it.size),
                        color = colors.textDim,
                        fontSize = 9.sp,
                    )
                }
            }
        }
    }
}

// ============================================================ 调试

@Composable
private fun DebugTab(colors: AppColors, cfg: DevMode) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var forceFull by remember { mutableStateOf(cfg.forceFullSync) }
    var forceInc by remember { mutableStateOf(cfg.forceIncremental) }
    var serverOn by remember { mutableStateOf(DevServerHolder.isRunning) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        // ------------------------------------------------ 调试接口
        Card(colors) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "调试接口",
                        color = colors.textMain,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "把状态、日志、刮削、文件都暴露成 HTTP 接口，改代码不用重装",
                        color = colors.textDim,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                    )
                }
                Switch(checked = serverOn, onCheckedChange = { on ->
                    serverOn = on
                    DevServerHolder.setEnabled(ctx, on)
                })
            }

            if (serverOn) {
                Spacer(Modifier.height(10.dp))
                val port = DevServer.DEFAULT_PORT
                Text(
                    "监听 127.0.0.1:$port（仅本机，局域网访问不到）",
                    color = colors.success,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "电脑上执行：\n" +
                        "adb forward tcp:$port tcp:$port\n" +
                        "curl http://127.0.0.1:$port/state\n\n" +
                        "接口清单：\n" +
                        "GET  /state              运行时状态\n" +
                        "GET  /logs?n=200         最近日志\n" +
                        "GET  /sync               上次同步方式\n" +
                        "POST /scrape?mode=auto   触发刮削\n" +
                        "GET  /files?path=...     列目录\n" +
                        "GET  /file?path=...      读文件\n" +
                        "GET  /config             读配置\n" +
                        "POST /config?key=&value= 改配置",
                    color = colors.textDim,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 14.sp,
                )
                DevServerHolder.lastError?.let { e ->
                    Spacer(Modifier.height(6.dp))
                    Text("启动失败：$e", color = colors.warning, fontSize = 10.sp)
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        Card(colors) {
            Text("强制同步方式", color = colors.textMain, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "默认按「有快照就走增量」自动判断。这里可以强制走某一条，" +
                    "用来验证增量到底生效没有。两个都开时以全量为准。",
                color = colors.textDim,
                fontSize = 10.sp,
                lineHeight = 15.sp,
            )
            Spacer(Modifier.height(10.dp))
            ToggleRow(
                "强制全量同步",
                "每次都完整列目录。慢，但一定是准的。",
                forceFull,
                colors,
            ) {
                forceFull = it
                cfg.forceFullSync = it
                if (it) { forceInc = false; cfg.forceIncremental = false }
            }
            Spacer(Modifier.height(8.dp))
            ToggleRow(
                "强制增量同步",
                "即使快照为空也尝试增量。用来验证增量分支能跑通。",
                forceInc,
                colors,
            ) {
                forceInc = it
                cfg.forceIncremental = it
                if (it) { forceFull = false; cfg.forceFullSync = false }
            }
        }

        Spacer(Modifier.height(10.dp))

        Card(colors) {
            Text("说明", color = colors.textMain, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(
                "增量同步靠夸克目录的两个字段判断变动：\n\n" +
                    "· updated_at —— 新增/移入/改名时刷新，删除时不刷新\n" +
                    "· include_items —— 子项数，删除时 −1\n\n" +
                    "两个一起看才不漏。另有 5.5 秒节流：短时间内的改名" +
                    "不会刷新父目录，所以本轮变过的目录下一轮会再确认一次。",
                color = colors.textDim,
                fontSize = 10.sp,
                lineHeight = 16.sp,
            )
        }

        Spacer(Modifier.height(20.dp))
    }
}

// ============================================================ 小组件

@Composable
private fun Card(colors: AppColors, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .padding(14.dp),
        content = content,
    )
}

@Composable
private fun Kv(k: String, v: String, colors: AppColors) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
    ) {
        Text(k, color = colors.textDim, fontSize = 11.sp, modifier = Modifier.weight(1f))
        Text(
            v,
            color = colors.textMain,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    desc: String,
    on: Boolean,
    colors: AppColors,
    onChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = colors.textMain, fontSize = 13.sp)
            Text(desc, color = colors.textDim, fontSize = 10.sp, lineHeight = 14.sp)
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = on, onCheckedChange = onChange)
    }
}
