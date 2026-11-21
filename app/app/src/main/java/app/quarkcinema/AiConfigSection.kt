package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * AI 配置区。
 *
 * ## 三块
 *
 * 1. **连接**：协议、地址、Key、模型名 + 连通性测试
 * 2. **上下文**：最大 token 数
 * 3. **思考强度**：档位选择（默认值按规则自动算）
 *
 * ## 为什么测试按钮这么重要
 *
 * 用户填的东西有四种可能出错：地址、Key、模型名、网络。
 * 没有测试按钮的话，他只能等到刮削失败才知道，而且不知道错在哪。
 *
 * 测试按钮发一条最小请求，一次验证全部三件事，并把
 * HTTP 401/404/429 翻译成人话。
 */
@Composable
fun AiConfigSection(
    context: android.content.Context,
    colors: AppColors,
) {
    val config = remember(context) { AiConfig(context) }
    val scope = rememberCoroutineScope()

    var protocol by remember { mutableStateOf(config.protocol) }
    var baseUrl by remember { mutableStateOf(config.baseUrl) }
    var apiKey by remember { mutableStateOf(config.apiKey) }
    var model by remember { mutableStateOf(config.model) }
    var maxContext by remember { mutableStateOf(config.maxContext) }
    var efforts by remember { mutableStateOf(config.effortOptions) }
    var effort by remember { mutableStateOf(config.effort) }
    var effortAuto by remember { mutableStateOf(config.effortIsAuto) }

    var editing by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testMsg by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf<Boolean?>(null) }

    fun save() {
        config.protocol = protocol
        config.baseUrl = baseUrl
        config.apiKey = apiKey
        config.model = model
        config.maxContext = maxContext
        config.effortOptions = efforts
        config.effort = if (effortAuto) "" else effort
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        // ------------------------------------------------ 标题行
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("AI 辅助刮削", color = colors.textMain, fontSize = 14.sp)
                Spacer(Modifier.height(3.dp))
                Text(
                    text = when {
                        !config.isReady -> "未配置 · 用你自己的 API Key"
                        config.lastTestOk -> "已配置 · 上次测试通过"
                        else -> "已配置 · 建议测一下连通性"
                    },
                    color = if (config.isReady && config.lastTestOk) colors.success else colors.textDim,
                    fontSize = 11.sp,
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
                        } else {
                            editing = true
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }

        if (!editing) return@Column

        Spacer(Modifier.height(12.dp))

        // ------------------------------------------------ 协议
        FieldLabel("接口协议", colors)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AiConfig.Protocol.entries.forEach { p ->
                val on = protocol == p
                Text(
                    text = p.label,
                    color = if (on) Color.White else colors.textDim,
                    fontSize = 11.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier
                        .background(
                            if (on) colors.accent else colors.surfaceHigh,
                            RoundedCornerShape(8.dp),
                        )
                        .clickable {
                            protocol = p
                            /*
                             * 换协议时把地址重置成该协议的默认值 ——
                             * 否则 OpenAI 的地址会带到 Anthropic 上，必然 404。
                             *
                             * 但如果用户改过地址（不是默认值），保留他的。
                             */
                            if (baseUrl.isBlank() ||
                                AiConfig.Protocol.entries.any { it.defaultBaseUrl == baseUrl }
                            ) {
                                baseUrl = p.defaultBaseUrl
                            }
                            // 档位也重置成该协议的默认集
                            efforts = when (p) {
                                AiConfig.Protocol.OPENAI ->
                                    listOf("minimal", "low", "medium", "high")
                                AiConfig.Protocol.ANTHROPIC ->
                                    listOf("off", "low", "medium", "high")
                            }
                            effortAuto = true
                            effort = AiConfig.pickDefaultEffort(efforts)
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // ------------------------------------------------ 地址
        FieldLabel("API 地址", colors)
        AiTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            hint = protocol.defaultBaseUrl,
            colors = colors,
        )
        Text(
            text = "国内模型填自己的端点，如 https://api.deepseek.com",
            color = colors.textDim.copy(alpha = 0.7f),
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 3.dp),
        )

        Spacer(Modifier.height(10.dp))

        // ------------------------------------------------ Key
        FieldLabel("API Key", colors)
        AiTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            hint = if (protocol == AiConfig.Protocol.ANTHROPIC) "sk-ant-..." else "sk-...",
            colors = colors,
            masked = true,
        )

        Spacer(Modifier.height(10.dp))

        // ------------------------------------------------ 模型
        FieldLabel("模型名", colors)
        AiTextField(
            value = model,
            onValueChange = { model = it },
            hint = when (protocol) {
                AiConfig.Protocol.OPENAI -> "如 gpt-5、deepseek-chat"
                AiConfig.Protocol.ANTHROPIC -> "如 claude-sonnet-4-5"
            },
            colors = colors,
        )
        Text(
            text = "不预设列表 —— 模型迭代太快，写死的列表半年就过期",
            color = colors.textDim.copy(alpha = 0.7f),
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 3.dp),
        )

        Spacer(Modifier.height(10.dp))

        // ------------------------------------------------ 上下文
        FieldLabel("最大上下文（token）", colors)
        AiTextField(
            value = maxContext.toString(),
            onValueChange = { maxContext = it.toIntOrNull() ?: AiConfig.DEFAULT_CONTEXT },
            hint = AiConfig.DEFAULT_CONTEXT.toString(),
            colors = colors,
            numeric = true,
        )
        Text(
            text = "填 0 用模型默认。同一个模型不同供应商上限不同，猜错会被拒",
            color = colors.textDim.copy(alpha = 0.7f),
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 3.dp),
        )

        Spacer(Modifier.height(12.dp))

        // ------------------------------------------------ 思考强度
        FieldLabel("思考强度", colors)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            efforts.forEach { e ->
                val on = effort == e
                Text(
                    text = effortLabelOf(e),
                    color = if (on) Color.White else colors.textDim,
                    fontSize = 11.sp,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier
                        .background(
                            if (on) colors.accent else colors.surfaceHigh,
                            RoundedCornerShape(8.dp),
                        )
                        .clickable {
                            effort = e
                            effortAuto = false
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (effortAuto) {
                "自动：" + AiConfig.effortHint(efforts, AiConfig.pickDefaultEffort(efforts))
            } else {
                "已手动选择「${effortLabelOf(effort)}」"
            },
            color = colors.textDim,
            fontSize = 9.sp,
        )

        Spacer(Modifier.height(14.dp))

        // ------------------------------------------------ 测试按钮
        Row(verticalAlignment = Alignment.CenterVertically) {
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
                    .padding(horizontal = 14.dp, vertical = 8.dp),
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
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = TextStyle(
            color = colors.textMain,
            fontSize = 12.sp,
        ),
        cursorBrush = SolidColor(colors.accent),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = if (numeric) {
                androidx.compose.ui.text.input.KeyboardType.Number
            } else {
                androidx.compose.ui.text.input.KeyboardType.Text
            },
            /*
             * Key 输入框关掉自动纠错和联想 ——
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

/** 档位名的中文显示。 */
private fun effortLabelOf(e: String): String = when (e.lowercase()) {
    "off", "none", "disabled" -> "关思考"
    "minimal" -> "极低"
    "low" -> "低"
    "medium", "mid" -> "中"
    "high" -> "高"
    "max" -> "最高"
    else -> e
}
