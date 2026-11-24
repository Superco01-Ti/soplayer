package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext

/**
 * 设置页。
 *
 * ## 结构
 *
 * 分「外观」和「播放」两组，每组一个标题 + 若干设置项。
 * 加新设置只需往对应的 `Column` 里塞一个 `SettingItem`。
 */
@Composable
fun SettingsPage(
    viewModel: AppViewModel,
    cacheBytes: Long,
    cacheCapacity: Long,
    onClearCache: () -> Unit,
    /** 打开开发者模式。诊断用，默认关闭。 */
    onOpenDevMode: () -> Unit = {},
) {
    val colors = LocalAppColors.current
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(12.dp))
            Text(
                "设置",
                color = colors.textMain,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(18.dp))
        }

        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                /*
                 * ## 为什么必须能滚（原有缺陷）
                 *
                 * 这个 Column 原来是固定的 —— 内容超出屏幕就被裁掉，
                 * 用户看不到下面的设置项，也没法滚到那里。
                 *
                 * 早先没暴露是因为内容刚好一屏放得下。加了「AI 辅助刮削」
                 * 配置区（展开后有六七个输入项）之后，下半截直接看不见了。
                 *
                 * `weight(1f)` 让它占满剩余高度，`verticalScroll` 让内容
                 * 超出时可以滚 —— 两者缺一不可：只有 scroll 没有 weight，
                 * Column 会按内容撑高，滚不动。
                 */
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // ------------------------------------------------ 外观
            SectionTitle("外观")

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface, RoundedCornerShape(12.dp))
                    .padding(vertical = 4.dp),
            ) {
                ThemeMode.entries.forEach { mode ->
                    ThemeOption(
                        mode = mode,
                        selected = AppTheme.mode == mode,
                        onClick = { AppTheme.set(context, mode) },
                    )
                }
            }

            // ------------------------------------------------ 播放
            Spacer(Modifier.height(6.dp))
            SectionTitle("播放")

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surface, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "播放缓存",
                        color = colors.textMain,
                        fontSize = 14.sp,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = if (cacheBytes > 0) {
                            "已用 ${PlayCache.formatSize(cacheBytes)} · 上限 " +
                                PlayCache.formatSize(cacheCapacity)
                        } else {
                            "看过的片段会缓存到本地，重看秒开"
                        },
                        color = colors.textDim,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "清空",
                    color = colors.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable(onClick = onClearCache)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }

            // ------------------------------------------------ 刮削
            Spacer(Modifier.height(6.dp))
            SectionTitle("影视识别（刮削）")

            TmdbKeySection(context, colors)

            Spacer(Modifier.height(10.dp))

            AiConfigSection(context, colors)

            Spacer(Modifier.height(10.dp))

            FilmlyConfigSection(viewModel, colors)

            // ------------------------------------------------ 云解压
            Spacer(Modifier.height(6.dp))
            SectionTitle("云解压")
            ArchiveCleanSection(context, colors)

            // ------------------------------------------------ 高级
            Spacer(Modifier.height(6.dp))
            SectionTitle("高级")
            DevModeEntry(colors, onOpenDevMode)
        }
    }
}

/**
 * 开发者模式入口。
 *
 * ## 为什么放在设置页最底部
 *
 * 它是诊断工具，不是日常功能。放最后 = 不打扰普通用户，
 * 但遇到问题时又找得到（不用记什么隐藏手势）。
 *
 * 入口本身不做门槛 —— 真正的门槛是页面里的总开关，默认关闭。
 * 这比「连点七下版本号」那种彩蛋式入口更实用：
 * 用户报问题时你让他点这里就能抓到证据。
 */
@Composable
private fun DevModeEntry(colors: AppColors, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("开发者模式", color = colors.textMain, fontSize = 13.sp)
            Spacer(Modifier.height(2.dp))
            Text(
                "实时状态、应用内日志、数据文件浏览、调试开关",
                color = colors.textDim,
                fontSize = 10.sp,
            )
        }
        Text("›", color = colors.textDim, fontSize = 16.sp)
    }
}

/**
 * 云解压清理设置。
 *
 * ## 只有一项开关，但文案必须说清三件事
 *
 * ① 压缩包播放会**占用网盘容量**（解压产物是真实文件）
 * ② 关闭时产物会一直留着，需要用户自己去
 *    `/SoPlay云解压` 里删
 * ③ 开启后只在**下次启动**时清理，且只删本 App 解压出来的
 *    （有账本，不碰用户自己的文件）
 *
 * 默认关闭 —— 删网盘文件是不可逆操作，必须用户主动授权。
 */
@Composable
internal fun ArchiveCleanSection(context: android.content.Context, colors: AppColors) {
    val cfg = remember { ArchiveConfig(context) }
    var on by remember { mutableStateOf(cfg.autoCleanOnStart) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surface)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "启动时自动清理解压文件",
                    color = colors.textMain,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    "关闭时不会删除任何网盘文件",
                    color = colors.textDim,
                    fontSize = 10.sp,
                )
            }
            androidx.compose.material3.Switch(
                checked = on,
                onCheckedChange = {
                    on = it
                    cfg.autoCleanOnStart = it
                },
            )
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = buildString {
                appendLine("• 播放压缩包里的视频时，App 会在网盘根目录的")
                appendLine("  「${ArchiveConfig.DIR_NAME}」下解压出真实文件，")
                appendLine("  这会占用你的网盘容量（需要 SVIP）。")
                appendLine("• 开启本项后，下次启动 App 会自动删除这些解压文件；")
                appendLine("  只删 App 自己解压出来的，不碰你原有的文件。")
                append("• 关闭时它们会一直留着，你可以进该目录手动清理。")
            },
            color = colors.textDim,
            fontSize = 10.sp,
            lineHeight = 15.sp,
        )
    }
}

/**
 * TMDB Key 配置区。
 *
 * ## 为什么做成长按编辑而不是常驻输入框
 *
 * 这个输入框填一次就不动了。常驻一个带光标的输入框在设置列表里
 * 很碍眼，还容易被误触改掉 —— 而且它占一行高度，列表里其他项
 * 都是紧凑的。
 *
 * 平时只显示状态（已配置 / 未配置），点一下才展开编辑。
 *
 * ## 为什么这里用 BasicTextField 而不是给用户跳浏览器
 *
 * 不能让用户在设置页里跳出去申请 —— 那会丢掉当前状态。
 * 所以只给说明文字和链接提示，用户自己去申请，回来粘贴。
 */
@Composable
private fun TmdbKeySection(
    context: android.content.Context,
    colors: AppColors,
) {
    val config = remember(context) { ScrapeConfig(context) }
    var key by remember { mutableStateOf(config.tmdbApiKey) }
    var editing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val configured = key.isNotBlank()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("TMDB 凭证", color = colors.textMain, fontSize = 14.sp)
                Spacer(Modifier.height(3.dp))
                Text(
                    text = when {
                        !configured -> "未配置 · 影视识别不可用（不影响播放）"
                        else -> {
                            // 显示识别出的是哪种凭证 —— 让用户确认「我贴对了」
                            val kind = config.authKind()
                            "已配置${if (kind != null) "（${kind.label}）" else ""} · 刮削功能可用"
                        }
                    },
                    color = when {
                        !configured -> colors.textDim
                        config.authKind() == null -> colors.warning
                        else -> colors.success
                    },
                    fontSize = 11.sp,
                )
            }
            Text(
                text = if (editing) "取消" else if (configured) "修改" else "填写",
                color = colors.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clickable {
                        editing = !editing
                        error = null
                        if (editing) key = config.tmdbApiKey
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }

        if (!configured && !editing) {
            Spacer(Modifier.height(8.dp))
            /*
             * 明确说「两种都行、二选一」。
             *
             * TMDB 页面上有两个东西（API 密钥 / 读访问令牌），
             * 用户很容易以为要填两个、或者纠结填哪个。
             * 用一句话消掉这个疑虑，比让人去试更省事。
             */
            Text(
                text = "「API 密钥」或「读访问令牌」任填一个即可，两种都支持",
                color = colors.textDim.copy(alpha = 0.75f),
                fontSize = 10.sp,
            )
        }

        if (editing) {
            Spacer(Modifier.height(12.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.bg, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 11.dp),
            ) {
                BasicTextField(
                    value = key,
                    onValueChange = {
                        key = it
                        error = null
                    },
                    textStyle = TextStyle(color = colors.textMain, fontSize = 12.sp),
                    cursorBrush = SolidColor(colors.accent),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (key.isEmpty()) {
                    Text(
                        "粘贴 API 密钥（32 位）或读访问令牌（eyJ 开头）",
                        color = colors.textDim.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                    )
                }
            }

            error?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, color = colors.danger, fontSize = 11.sp)
            }

            Spacer(Modifier.height(10.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .background(colors.accentSolid, RoundedCornerShape(7.dp))
                        .clickable {
                            val k = key.trim()
                            when {
                                k.isEmpty() -> {
                                    config.tmdbApiKey = ""
                                    editing = false
                                }
                                !config.looksValid(k) -> {
                                    error = "认不出这是哪种凭证：应为 32 位十六进制（API 密钥）" +
                                        "或 eyJ 开头的长串（读访问令牌）"
                                }
                                else -> {
                                    config.tmdbApiKey = k
                                    editing = false
                                }
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text("保存", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }

                Spacer(Modifier.width(12.dp))

                Text(
                    text = "免费申请：themoviedb.org → 设置 → API",
                    color = colors.textDim,
                    fontSize = 10.sp,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        /*
         * 署名声明。
         *
         * TMDB 条款第 3 条是**硬要求**，不是「最好有」：
         *
         *   This [website, program, service, application, product] uses
         *   TMDB and the TMDB APIs but is not endorsed, certified, or
         *   otherwise approved by TMDB.
         *
         * 只在配置了 key 之后显示 —— 没启用这个功能时说这句反而莫名其妙。
         */
        if (configured) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = TmdbClient.ATTRIBUTION,
                color = colors.textDim.copy(alpha = 0.7f),
                fontSize = 9.sp,
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    val colors = LocalAppColors.current
    Text(
        text = text,
        color = colors.textDim,
        fontSize = 11.sp,
        modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
    )
}

/**
 * 一个主题选项。
 *
 * ## 为什么是单选列表而不是开关
 *
 * 「跟随系统」这个值不是一个布尔能表达的 —— 用开关只能做
 * 「深色/浅色」二选一，丢了第三种状态。列表天然支持 N 选一。
 */
@Composable
private fun ThemeOption(
    mode: ThemeMode,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalAppColors.current
    // 这一套自己的配色（不是当前生效的）—— 用来画小色样
    val preview = mode.colors

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        /*
         * 色板小样（Master 挑主题要看这个）。
         *
         * 三个点：底色 / 卡片色 / 强调色。
         * 不画这三个的话，设置页只剩一串文字，来回切才能对比 ——
         * 挑主题这件事上「并排看」比「切着看」效率高得多。
         */
        Row(
            modifier = Modifier
                .background(preview.surface, RoundedCornerShape(8.dp))
                .padding(horizontal = 5.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Box(
                Modifier.size(9.dp).background(preview.bg, RoundedCornerShape(2.dp)),
            )
            Box(
                Modifier.size(9.dp).background(preview.accent, RoundedCornerShape(2.dp)),
            )
            Box(
                Modifier.size(9.dp).background(preview.surfaceHigh, RoundedCornerShape(2.dp)),
            )
        }

        Spacer(Modifier.width(11.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                mode.label,
                color = colors.textMain,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                mode.description,
                color = colors.textDim,
                fontSize = 10.sp,
            )
        }
        // 选中指示：实心圆点 vs 空心圈
        Box(
            modifier = Modifier
                .size(18.dp)
                .background(
                    if (selected) colors.accent else colors.surfaceHigh,
                    RoundedCornerShape(9.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(colors.bg, RoundedCornerShape(4.dp)),
                )
            }
        }
    }
}
