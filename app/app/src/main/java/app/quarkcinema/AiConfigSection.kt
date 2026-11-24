package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * AI 功能配置区（实验性）。
 *
 * ## 为什么叫「AI 功能」而不是「AI 辅助刮削」
 *
 * 刮削只是第一个用途。之后还要接字幕润色 —— 那时标题就叫
 * 「AI 辅助刮削」会显得名不副实。
 *
 * 现在就叫「AI 功能」，底下小字说明当前和将来的用途。
 *
 * ## 三块
 *
 * 1. **连接**：服务商（下拉预设 + 自定义）、Key、模型（可拉取列表）
 * 2. **上下文**：最大 token 数
 * 3. **思考强度**：英文档位名
 */
@Composable
fun AiConfigSection(
    context: android.content.Context,
    colors: AppColors,
) {
    val config = remember(context) { AiConfig(context) }
    val scope = rememberCoroutineScope()

    var provider by remember { mutableStateOf(detectProvider(config.baseUrl)) }
    var protocol by remember { mutableStateOf(config.protocol) }
    var baseUrl by remember { mutableStateOf(config.baseUrl) }
    var apiKey by remember { mutableStateOf(config.apiKey) }
    var model by remember { mutableStateOf(config.model) }

    /*
     * ## 为什么这里存 String 而不是 Int（真机 bug）
     *
     * 早先是 `var maxContext by remember { mutableStateOf(config.maxContext) }`，
     * 然后在 onValueChange 里 `it.toIntOrNull() ?: DEFAULT`。
     *
     * 后果：用户想把 32000 改成 64000，先删掉几个字符 → 变成 `320`，
     * 再删 → `""` → `toIntOrNull()` 返回 null → 立刻跳回 32000。
     * **输入框被锁死，一个字都改不了。**
     *
     * 输入框的状态必须是「用户打出来的原始文本」，不是解析后的值。
     * 解析只发生在保存和失焦时。
     */
    var maxContextText by remember { mutableStateOf(config.maxContext.toString()) }
    var efforts by remember { mutableStateOf(config.effortOptions) }

    /*
     * 思考强度也存 String。
     *
     * 理由同 maxContextText：手动输入时用户可能先删空再重打，
     * 存解析后的值会让输入框跳回旧内容。
     *
     * ## 为什么不再是「一组档位按钮」
     *
     * 档位名因模型而异 —— 有的叫 `max`，有的叫 `xhigh`，
     * 有的只认 `none`。写死一组按钮必然有模型对不上。
     *
     * 所以收敛成「自动 / 手动输入」两选一：
     * 自动按规则从预设里挑，手动填什么就传什么。
     */
    var effortText by remember { mutableStateOf(config.effort) }
    var effortAuto by remember { mutableStateOf(config.effortIsAuto) }

    /* Key 默认隐藏，用户可临时显示来核对。 */
    var keyVisible by remember { mutableStateOf(false) }

    /* 保存后的短暂反馈。 */
    var savedTip by remember { mutableStateOf(false) }

    var editing by remember { mutableStateOf(false) }
    var showProviderMenu by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testMsg by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf<Boolean?>(null) }

    var loadingModels by remember { mutableStateOf(false) }
    var modelOptions by remember { mutableStateOf<List<String>>(emptyList()) }
    var showModelMenu by remember { mutableStateOf(false) }

    fun save() {
        config.protocol = protocol
        config.baseUrl = baseUrl
        config.apiKey = apiKey
        config.model = model
        /*
         * 解析放在保存时。
         *
         * 空串或非法值回落到默认，但不改输入框里的文本 ——
         * 用户可能只是想清空重打。
         */
        config.maxContext = maxContextText.toIntOrNull() ?: AiConfig.DEFAULT_CONTEXT
        config.effortOptions = efforts
        config.effort = if (effortAuto) "" else effortText
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        // ------------------------------------------------ 标题
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("AI 功能", color = colors.textMain, fontSize = 14.sp)
                    Spacer(Modifier.width(6.dp))
                    /*
                     * 实验性标签。
                     *
                     * 这不是免责声明式的敷衍 —— 这功能确实还没跑过
                     * 完整链路，标出来是对用户诚实。
                     */
                    Text(
                        text = "实验性",
                        color = colors.warning,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .background(
                                colors.warning.copy(alpha = 0.12f),
                                RoundedCornerShape(4.dp),
                            )
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "接入自己的模型 API，辅助刮削与字幕生成",
                    color = colors.textDim,
                    fontSize = 10.sp,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = when {
                        !config.isReady -> "未配置"
                        config.lastTestOk -> "已配置 · 上次测试通过"
                        else -> "已配置 · 建议测一下连通性"
                    },
                    color = if (config.isReady && config.lastTestOk) colors.success else colors.textDim,
                    fontSize = 10.sp,
                )
            }
            Text(
                text = if (editing) "收起" else "配置",
                color = colors.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clickable {
                        if (editing) {
                            save()
                            editing = false
                            showProviderMenu = false
                            showModelMenu = false
                        } else {
                            editing = true
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }

        if (!editing) return@Column

        Spacer(Modifier.height(12.dp))

        // ------------------------------------------------ 服务商
        FieldLabel("服务商", colors)
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceHigh, RoundedCornerShape(8.dp))
                    .clickable {
                        showProviderMenu = !showProviderMenu
                        showModelMenu = false
                    }
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = provider.label,
                    color = colors.textMain,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (showProviderMenu) "▲" else "▼",
                    color = colors.textDim,
                    fontSize = 9.sp,
                )
            }

            if (showProviderMenu) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .padding(top = 34.dp)
                        .background(colors.surface, RoundedCornerShape(8.dp))
                        .verticalScroll(rememberScrollState()),
                ) {
                    AiConfig.Provider.entries.forEach { p ->
                        val on = p == provider
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    /*
                                     * 切供应商的完整流程（真机 bug 的核心修复）。
                                     *
                                     * ## 必须先把当前这家存回去
                                     *
                                     * 用户可能改了 key / 模型但**还没点保存**。
                                     * 直接切走的话，那些输入只活在 Compose 的
                                     * remember 状态里，一切换就丢 —— 而旧代码
                                     * 还会因为共用同一个存储槽，把下一家的空值
                                     * 覆盖上去，于是「切回来 key 就没了」。
                                     *
                                     * 所以：先把内存里的值落到**旧供应商**名下。
                                     */
                                    val prev = provider
                                    if (p != prev) {
                                        config.currentProvider = prev
                                        config.baseUrl = baseUrl.ifBlank { config.baseUrl }
                                        config.apiKey = apiKey
                                        config.model = model
                                        config.protocol = protocol
                                    }

                                    // 切到新供应商
                                    provider = p
                                    config.currentProvider = p
                                    showProviderMenu = false

                                    /*
                                     * 读回这家自己的配置。
                                     *
                                     * 没配置过（首次选它）就是空串 +
                                     * 预设地址，用户接着填即可。
                                     */
                                    baseUrl = config.baseUrl
                                    protocol = config.protocol
                                    apiKey = config.apiKey
                                    model = config.model

                                    // 思考档位跟着协议走
                                    efforts = defaultEffortsOf(config.protocol)
                                    effortAuto = true
                                    effortText = AiConfig.pickDefaultEffort(efforts)

                                    // 换服务商后模型列表作废
                                    modelOptions = emptyList()
                                    // 测试结论也作废（那是别的供应商的）
                                    testMsg = null
                                    testOk = null
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = p.label,
                                color = if (on) colors.accent else colors.textMain,
                                fontSize = 12.sp,
                                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                            )
                            if (on) Text("✓", color = colors.accent, fontSize = 11.sp)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // ------------------------------------------------ 地址（可编辑）
        FieldLabel("API 地址", colors)
        AiTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            hint = "https://api.example.com/v1",
            colors = colors,
        )
        Text(
            text = "已按服务商预填，可自己改",
            color = colors.textDim.copy(alpha = 0.7f),
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 3.dp),
        )

        Spacer(Modifier.height(10.dp))

        // ------------------------------------------------ Key
        Row(verticalAlignment = Alignment.CenterVertically) {
            FieldLabel("API Key", colors)
            Spacer(Modifier.weight(1f))
            /*
             * 显示/隐藏开关。
             *
             * 默认隐藏（防止旁人瞥见），但给用户核对的能力 ——
             * 贴错一个字符的 key 报 401，看不到就没法自查。
             */
            Text(
                text = if (keyVisible) "隐藏" else "显示",
                color = colors.accent,
                fontSize = 9.sp,
                modifier = Modifier
                    .clickable { keyVisible = !keyVisible }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
        AiTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            hint = "sk-...",
            colors = colors,
            masked = true,
            visible = keyVisible,
        )

        Spacer(Modifier.height(10.dp))

        // ------------------------------------------------ 模型
        Row(verticalAlignment = Alignment.CenterVertically) {
            FieldLabel("模型名", colors)
            Spacer(Modifier.weight(1f))
            Text(
                text = if (loadingModels) "拉取中…" else "拉取列表",
                color = if (loadingModels) colors.textDim else colors.accent,
                fontSize = 9.sp,
                modifier = Modifier
                    .clickable(enabled = !loadingModels) {
                        save()
                        loadingModels = true
                        scope.launch {
                            val list = AiClient(config).listModels()
                            modelOptions = list
                            loadingModels = false
                            if (list.isEmpty()) {
                                testMsg = "这个端点没提供模型列表，请手填模型名"
                                testOk = null
                            } else {
                                showModelMenu = true
                            }
                        }
                    }
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
        Box {
            AiTextField(
                value = model,
                onValueChange = { model = it },
                hint = "如 deepseek-chat",
                colors = colors,
            )
            if (showModelMenu && modelOptions.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .padding(top = 38.dp)
                        .background(colors.surface, RoundedCornerShape(8.dp))
                        .verticalScroll(rememberScrollState()),
                ) {
                    modelOptions.forEach { m ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    model = m
                                    showModelMenu = false
                                }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = m,
                                color = if (m == model) colors.accent else colors.textMain,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (m == model) Text("✓", color = colors.accent, fontSize = 10.sp)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // ------------------------------------------------ 上下文
        FieldLabel("最大上下文（token）", colors)
        AiTextField(
            value = maxContextText,
            onValueChange = { maxContextText = it.filter { c -> c.isDigit() } },
            hint = AiConfig.DEFAULT_CONTEXT.toString(),
            colors = colors,
            numeric = true,
        )
        Text(
            text = "填 0 用模型默认。同一模型不同供应商上限不同，猜错会被拒",
            color = colors.textDim.copy(alpha = 0.7f),
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 3.dp),
        )

        Spacer(Modifier.height(12.dp))

        // ------------------------------------------------ 思考强度
        /*
         * ## 为什么收敛成「自动 / 手动输入」
         *
         * 早先是把档位名做成一组按钮（minimal / low / medium / high）。
         * 问题：档位名因模型而异 —— 有的叫 `max`，有的叫 `xhigh`，
         * 有的只认 `none`。写死一组按钮必然有模型对不上。
         *
         * 改成：默认「自动」（按规则从预设里挑），
         * 需要精确控制时手动填 —— 填什么就传什么，不猜。
         */
        FieldLabel("Reasoning effort", colors)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "自动",
                color = if (effortAuto) Color.White else colors.textDim,
                fontSize = 11.sp,
                fontWeight = if (effortAuto) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier
                    .background(
                        if (effortAuto) colors.accent else colors.surfaceHigh,
                        RoundedCornerShape(8.dp),
                    )
                    .clickable {
                        effortAuto = true
                        effortText = AiConfig.pickDefaultEffort(efforts)
                    }
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            )
            Text(
                text = "手动输入",
                color = if (!effortAuto) Color.White else colors.textDim,
                fontSize = 11.sp,
                fontWeight = if (!effortAuto) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier
                    .background(
                        if (!effortAuto) colors.accent else colors.surfaceHigh,
                        RoundedCornerShape(8.dp),
                    )
                    .clickable {
                        effortAuto = false
                        if (effortText.isBlank()) {
                            effortText = AiConfig.pickDefaultEffort(efforts)
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }

        Spacer(Modifier.height(6.dp))

        if (effortAuto) {
            Text(
                text = AiConfig.effortHint(efforts, AiConfig.pickDefaultEffort(efforts)),
                color = colors.textDim,
                fontSize = 9.sp,
            )
        } else {
            AiTextField(
                value = effortText,
                onValueChange = { effortText = it.trim() },
                hint = "如 high、max、xhigh",
                colors = colors,
            )
            Text(
                text = "填什么就传什么。留空则不传这个参数",
                color = colors.textDim.copy(alpha = 0.7f),
                fontSize = 9.sp,
                modifier = Modifier.padding(top = 3.dp),
            )
        }

        Spacer(Modifier.height(14.dp))

        // ------------------------------------------------ 保存 + 测试
        /*
         * ## 为什么要有显式的保存按钮
         *
         * 早先只靠「收起」隐式保存 —— 用户填完不知道有没有存上，
         * 也不敢收起（怕丢），于是停在那里反复确认。
         *
         * 显式保存给一个确定的反馈。保存后提示一下，
         * 让他知道「可以了」。
         */
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (savedTip) "已保存" else "保存",
                color = if (savedTip) colors.success else Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .background(
                        if (savedTip) colors.success.copy(alpha = 0.15f) else colors.accent,
                        RoundedCornerShape(8.dp),
                    )
                    .clickable {
                        save()
                        savedTip = true
                        scope.launch {
                            kotlinx.coroutines.delay(1600)
                            savedTip = false
                        }
                    }
                    .padding(horizontal = 18.dp, vertical = 9.dp),
            )

            Text(
                text = if (testing) "测试中…" else "测试连通性",
                color = if (testing) colors.textDim else colors.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .background(colors.surfaceHigh, RoundedCornerShape(8.dp))
                    .clickable(enabled = !testing) {
                        save()
                        testing = true
                        testMsg = null
                        testOk = null
                        scope.launch {
                            val r = AiClient(config).test()
                            config.lastTestOk = r.ok
                            config.lastTestMessage = r.message
                            config.lastTestAt = System.currentTimeMillis()
                            testOk = r.ok
                            testMsg = if (r.echo != null) "${r.message}\n模型回复：${r.echo}" else r.message
                            testing = false
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            )

            if (testing) {
                Spacer(Modifier.width(10.dp))
                CircularProgressIndicator(
                    modifier = Modifier.width(14.dp).height(14.dp),
                    color = colors.accent,
                    strokeWidth = 2.dp,
                )
            }
        }

        /*
         * 消耗提示。
         *
         * Master 明确要求告知用户。诚实说明：测试会发一条极小的
         * 真实请求（约 10 token），而不是假装它免费。
         */
        Text(
            text = "测试会发一条极小请求，仅消耗少量 token",
            color = colors.textDim.copy(alpha = 0.7f),
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 6.dp),
        )

        testMsg?.let { msg ->
            Spacer(Modifier.height(8.dp))
            Text(
                text = msg,
                color = when (testOk) {
                    true -> colors.success
                    false -> colors.danger
                    null -> colors.textDim
                },
                fontSize = 10.sp,
                lineHeight = 15.sp,
            )
        }
    }
}

/**
 * 按地址反推是哪家服务商。
 *
 * 实现收在 [AiConfig.detectProvider] —— 配置层也要用它
 * （旧版本没存供应商名时靠 baseUrl 反推），两处共用一份。
 */
private fun detectProvider(baseUrl: String): AiConfig.Provider =
    AiConfig.detectProvider(baseUrl)

private fun defaultEffortsOf(protocol: AiConfig.Protocol): List<String> = when (protocol) {
    AiConfig.Protocol.OPENAI -> listOf("minimal", "low", "medium", "high")
    AiConfig.Protocol.ANTHROPIC -> listOf("off", "low", "medium", "high")
}

@Composable
private fun FieldLabel(text: String, colors: AppColors) {
    Text(
        text = text,
        color = colors.textDim,
        fontSize = 10.sp,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}

@Composable
private fun AiTextField(
    value: String,
    onValueChange: (String) -> Unit,
    hint: String,
    colors: AppColors,
    masked: Boolean = false,
    numeric: Boolean = false,
    visible: Boolean = true,
) {
    /*
     * ## masked 的真正实现（之前是假的）
     *
     * 早先 `masked = true` 只做了 `autoCorrectEnabled = false` ——
     * 那只是关掉键盘自动纠错，**字符照样明文显示**。
     *
     * 真机上填完 key 一眼能看到整串，旁边的人扫一眼就记住了。
     *
     * 现在：masked 时把字符替换成圆点，配 `visualTransformation`。
     * 另外给个「显示/隐藏」开关，让用户能核对有没有贴错。
     */
    val transformation = if (masked && !visible) {
        androidx.compose.ui.text.input.PasswordVisualTransformation()
    } else {
        androidx.compose.ui.text.input.VisualTransformation.None
    }

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = TextStyle(color = colors.textMain, fontSize = 12.sp),
        cursorBrush = SolidColor(colors.accent),
        visualTransformation = transformation,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = if (numeric) {
                androidx.compose.ui.text.input.KeyboardType.Number
            } else {
                androidx.compose.ui.text.input.KeyboardType.Text
            },
            /*
             * 密码框关掉自动纠错和联想 ——
             * 键盘把 `sk-xxx` 自动改成 `Sk-xxx` 会直接导致 401。
             */
            autoCorrectEnabled = !masked,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceHigh, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 9.dp),
        decorationBox = { inner ->
            if (value.isEmpty()) {
                Text(hint, color = colors.textDim.copy(alpha = 0.6f), fontSize = 12.sp)
            }
            inner()
        },
    )
}
