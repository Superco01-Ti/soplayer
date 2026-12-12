package app.soplayer

import app.soplayer.AiConfig.Companion.isOffLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * AI 客户端。支持 OpenAI 与 Anthropic 两种协议。
 *
 * ## 两家的差异
 *
 * | | OpenAI | Anthropic |
 * |---|---|---|
 * | 端点 | `/v1/chat/completions` | `/v1/messages` |
 * | 认证 | `Authorization: Bearer` | `x-api-key` |
 * | 版本头 | 无 | `anthropic-version: 2023-06-01` |
 * | 系统提示 | `messages` 里 role=system | 独立的 `system` 字段 |
 * | 响应文本 | `choices[0].message.content` | `content[0].text` |
 * | 思考强度 | `reasoning_effort` | `thinking.budget_tokens` |
 *
 * ## 思考强度：两家语义完全不同
 *
 * OpenAI 的 `reasoning_effort` 是**档位名**（`low` / `medium` / `high`）。
 *
 * Anthropic 没有档位概念，它用 `thinking.budget_tokens`（思考预算 token 数）。
 * 所以要映射：
 *
 * ```
 * off    → 不传 thinking 字段
 * low    → budget_tokens = 1024
 * medium → budget_tokens = 4096
 * high   → budget_tokens = 16384
 * ```
 *
 * 这个映射是近似的 —— Anthropic 没有官方的「档位」对应关系。
 * 但用户能理解「档位」，让他填 token 数不现实。
 */
class AiClient(
    private val config: AiConfig,
    private val client: OkHttpClient = defaultClient(),
) {

    // ============================================================ 数据模型

    /** 一条消息。 */
    data class Message(val role: Role, val content: String) {
        enum class Role(val wire: String) {
            SYSTEM("system"),
            USER("user"),
            ASSISTANT("assistant"),
        }
    }

    /** 一次补全的结果。 */
    data class Completion(
        val text: String,
        val inputTokens: Int,
        val outputTokens: Int,
        /** 推理过程（如果模型返回了）。 */
        val reasoning: String? = null,
        /**
         * 为什么停下来。
         *
         * OpenAI 兼容：`stop` / `length` / `tool_calls` …
         * Anthropic：`end_turn` / `max_tokens` …
         *
         * ## 为什么必须带回来（真机 bug 2026-12-12）
         *
         * 模型先在 reasoning 里烧 token，正文还没输出就撞上
         * max_tokens 上限时，`content` 是空字符串，
         * 但 `finish_reason=length` 能明确证明「这是截断，
         * 不是模型没话说」。没有这个字段，调用方分不清该重试
         * 还是该放弃，只能看到一片空白。
         */
        val finishReason: String? = null,
    )

    /** 连通性测试结果。 */
    data class TestResult(
        val ok: Boolean,
        val message: String,
        /** 成功时返回模型回显的文本，用于确认模型真的在工作。 */
        val echo: String? = null,
    )

    // ============================================================ 连通性测试

    /**
     * 测连通性。
     *
     * ## 为什么发一条真请求而不是只查 `/models`
     *
     * `/models` 端点不是所有兼容实现都支持（有些代理没实现），
     * 而且它只验证认证，不验证「这个 model id 能不能用」。
     *
     * 发一条最小补全请求能一次验证三件事：
     *   1. 网络通
     *   2. key 对
     *   3. model id 存在
     *
     * 代价是一次极小的 token 消耗（约 10 个）。
     */
    suspend fun test(): TestResult = withContext(Dispatchers.IO) {
        if (!config.isReady) {
            return@withContext TestResult(
                ok = false,
                message = "还没填完：需要 API 地址、Key、模型名",
            )
        }

        try {
            val c = complete(
                messages = listOf(Message(Message.Role.USER, "回复 OK 两个字母，不要别的")),
                maxTokens = 16,
            )
            TestResult(
                ok = true,
                message = "连通正常 · 输入 ${c.inputTokens} / 输出 ${c.outputTokens} token",
                echo = c.text.trim(),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            TestResult(ok = false, message = explain(e))
        }
    }

    /**
     * 把异常翻成人话。
     *
     * ## 为什么值得单独做
     *
     * 用户看到 `HTTP 401: {"error":{"message":"Incorrect API key provided..."}}`
     * 不知道该改哪里。翻译成「Key 不对」他立刻知道。
     */
    fun explain(e: Exception): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("401") -> "Key 不对或已失效（HTTP 401）"
            msg.contains("403") -> "这个 Key 没有访问该模型的权限（HTTP 403）"
            msg.contains("404") -> "端点或模型名不对（HTTP 404）—— 检查 API 地址和模型名"
            msg.contains("429") -> "请求太频繁或额度用完（HTTP 429）"
            msg.contains("timeout", ignoreCase = true) -> "超时 —— 网络不通或地址填错"
            msg.contains("UnknownHost", ignoreCase = true) -> "域名解析不了 —— 检查 API 地址"
            msg.contains("SSL", ignoreCase = true) -> "TLS 握手失败 —— 检查地址是否 https"
            else -> msg.ifBlank { "未知错误：${e::class.simpleName}" }
        }
    }

    // ============================================================ 拉模型列表

    /**
     * 拉取这个端点支持的模型。
     *
     * ## 为什么值得做
     *
     * 用户不知道模型 id 叫什么（`deepseek-chat`？`deepseek-v4-pro`？）。
     * 让他去翻文档再抄过来，体验很差，而且抄错就是 404。
     *
     * 直接拉列表让他选，一劳永逸。
     *
     * ## 不消耗 token
     *
     * `/models` 是元数据接口，不产生推理费用。
     *
     * ## 不是所有实现都支持
     *
     * OpenAI 兼容协议里 `/models` 是**可选**的。有些代理没实现，
     * 返回 404。那时返回空列表，让用户手填 —— 不能因此判定
     * 「配置有错」。
     *
     * ## 但「不支持」和「Key 错了」必须分开（真机踩到）
     *
     * 早先任何非 2xx 都返回空列表，于是**填错 Key（401）**
     * 也被报成「这家没提供模型列表」—— 用户会以为换个服务商就行，
     * 其实是 Key 打错了。
     *
     * 现在按状态码分：
     * · 404 / 405 / 501 → 这家没实现 → 空列表（引导手填）
     * · 401 / 403 → Key 不对 → 抛出去（明确告诉用户）
     * · 其它 → 网络/服务端问题 → 抛出去
     */
    suspend fun listModels(): List<String> = withContext(Dispatchers.IO) {
        val url = AiConfig.modelsEndpointOf(config.baseUrl, config.currentProvider)
        if (url.isBlank()) return@withContext emptyList()

        val req = Request.Builder()
            .url(url)
            .apply {
                when (config.protocol) {
                    AiConfig.Protocol.OPENAI ->
                        header("Authorization", "Bearer ${config.apiKey}")
                    AiConfig.Protocol.ANTHROPIC -> {
                        header("x-api-key", config.apiKey)
                        header("anthropic-version", "2023-06-01")
                    }
                }
            }
            .get()
            .build()

        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    android.util.Log.w("Scrape", "拉模型列表失败 HTTP ${resp.code}")
                    /*
                     * 「这家没实现 /models」和「Key 错了」是两回事，
                     * 不能都报成空列表 —— 见 KDoc。
                     */
                    when (resp.code) {
                        404, 405, 501 -> return@withContext emptyList()
                        401, 403 -> throw IOException("API Key 不对或没权限（HTTP ${resp.code}）")
                        else -> throw IOException("拉模型列表失败（HTTP ${resp.code}）")
                    }
                }
                parseModelList(body)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            /*
             * 认证/网络错误要**传出去** ——
             * 用户填错 Key 时必须知道是 Key 的问题，
             * 不能报成「这家没提供模型列表」（见 KDoc）。
             */
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Scrape", "拉模型列表失败：${e.message}")
            emptyList()
        }
    }

    /**
     * 解析模型列表。
     *
     * OpenAI 格式：`{"data":[{"id":"gpt-5",...},...]}`
     * 有些兼容实现直接返回数组，两种都收。
     */
    internal fun parseModelList(json: String): List<String> {
        val out = ArrayList<String>()
        try {
            val trimmed = json.trim()
            val arr = if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                JSONObject(trimmed).optJSONArray("data")
            } ?: return emptyList()

            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifBlank { o.optString("name") }
                if (id.isNotBlank()) out.add(id)
            }
        } catch (e: Exception) {
            return emptyList()
        }
        return out.sorted()
    }

    // ============================================================ 补全

    /**
     * 发一次补全请求。
     *
     * @param maxTokens 输出上限。刮削场景的回复通常很短（几十到几百 token）
     */
    suspend fun complete(
        messages: List<Message>,
        maxTokens: Int = 1024,
        temperature: Double = 0.0,
    ): Completion = withContext(Dispatchers.IO) {
        val (url, body, req) = when (config.protocol) {
            AiConfig.Protocol.OPENAI -> buildOpenAi(messages, maxTokens, temperature)
            AiConfig.Protocol.ANTHROPIC -> buildAnthropic(messages, maxTokens, temperature)
        }

        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                /*
                 * 把响应体带进异常 —— 里面通常有具体原因
                 * （`model not found` / `invalid api key`）。
                 *
                 * 截断到 300 字符：有些代理会返回整页 HTML。
                 */
                throw RuntimeException("HTTP ${resp.code}: ${text.take(300)}")
            }
            when (config.protocol) {
                AiConfig.Protocol.OPENAI -> parseOpenAi(text)
                AiConfig.Protocol.ANTHROPIC -> parseAnthropic(text)
            }
        }
    }

    // ============================================================ OpenAI

    private fun buildOpenAi(
        messages: List<Message>,
        maxTokens: Int,
        temperature: Double,
    ): Triple<HttpUrl, String, Request> {
        /*
         * 端点由 [AiConfig.endpointOf] 统一算 —— 它知道各家 base 是否
         * 已含版本号（智谱的 `/api/coding/paas/v4` 不能再拼 /v1）。
         */
        val url = try {
            AiConfig.endpointOf(config.baseUrl, AiConfig.Protocol.OPENAI).toHttpUrl()
        } catch (e: Exception) {
            error("API 地址不合法：${config.baseUrl}")
        }

        val arr = JSONArray()
        for (m in messages) {
            arr.put(
                JSONObject()
                    .put("role", m.role.wire)
                    .put("content", m.content)
            )
        }

        val body = JSONObject()
            .put("model", config.model)
            .put("messages", arr)
            .put("max_tokens", maxTokens)
            .put("temperature", temperature)
            .apply {
                /*
                 * 思考强度。
                 *
                 * 只有非 off 且非空时才传 —— 有些模型不认这个字段，
                 * 传了会 400。
                 */
                val effort = config.effort
                if (effort.isNotBlank() && !effort.isOffLabel()) {
                    put("reasoning_effort", effort)
                }
            }
            .toString()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON))
            .build()

        return Triple(url, body, req)
    }

    private fun parseOpenAi(json: String): Completion {
        val root = JSONObject(json)
        val choices = root.optJSONArray("choices")
        val choice = choices?.optJSONObject(0)
        val msg = choice?.optJSONObject("message")
        val content = msg?.optString("content").orEmpty()

        val usage = root.optJSONObject("usage")
        return Completion(
            text = content,
            inputTokens = usage?.optInt("prompt_tokens", 0) ?: 0,
            outputTokens = usage?.optInt("completion_tokens", 0) ?: 0,
            reasoning = msg?.optString("reasoning_content")?.takeIf { it.isNotBlank() },
            finishReason = choice?.optString("finish_reason")?.takeIf { it.isNotBlank() },
        )
    }

    // ============================================================ Anthropic

    private fun buildAnthropic(
        messages: List<Message>,
        maxTokens: Int,
        temperature: Double,
    ): Triple<HttpUrl, String, Request> {
        val url = try {
            AiConfig.endpointOf(config.baseUrl, AiConfig.Protocol.ANTHROPIC).toHttpUrl()
        } catch (e: Exception) {
            error("API 地址不合法：${config.baseUrl}")
        }

        /*
         * Anthropic 的 system 是独立字段，不能放在 messages 里。
         *
         * 混进去会 400：`role: system is not supported`。
         */
        val systemText = messages.filter { it.role == Message.Role.SYSTEM }
            .joinToString("\n\n") { it.content }
            .takeIf { it.isNotBlank() }

        val arr = JSONArray()
        for (m in messages.filter { it.role != Message.Role.SYSTEM }) {
            arr.put(
                JSONObject()
                    .put("role", m.role.wire)
                    .put("content", m.content)
            )
        }

        val body = JSONObject()
            .put("model", config.model)
            .put("messages", arr)
            .put("max_tokens", maxTokens)
            .put("temperature", temperature)
            .apply {
                if (systemText != null) put("system", systemText)

                /*
                 * 思考预算。
                 *
                 * ## 硬约束：max_tokens 必须大于 budget_tokens
                 *
                 * Anthropic 文档要求 `max_tokens > thinking.budget_tokens`，
                 * 否则 400。而思考预算最小 1024。
                 *
                 * 所以传思考时要把 max_tokens 抬到预算之上 ——
                 * 否则「high 档 + max_tokens=1024」直接失败。
                 */
                val effort = config.effort
                if (effort.isNotBlank() && !effort.isOffLabel()) {
                    val budget = budgetOf(effort)
                    if (budget > 0) {
                        put("thinking", JSONObject()
                            .put("type", "enabled")
                            .put("budget_tokens", budget))
                        if (maxTokens <= budget) {
                            put("max_tokens", budget + 1024)
                        }
                    }
                }
            }
            .toString()

        val req = Request.Builder()
            .url(url)
            .header("x-api-key", config.apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON))
            .build()

        return Triple(url, body, req)
    }

    /**
     * 档位名 → 思考预算 token 数。
     *
     * Anthropic 没有「档位」，只有 token 预算。这个映射是近似的：
     *
     * | 档位 | 预算 | 大致相当于 |
     * |---|---|---|
     * | low | 1024 | 想一下 |
     * | medium | 4096 | 认真想 |
     * | high | **12000** | 使劲想（上限） |
     *
     * ## 为什么 high 封顶 12000（Master 定的）
     *
     * 早先是 16384。那个值对刮削任务太重 —— 刮削做的是
     * 「从几个候选里挑一个」，不是数学证明。
     *
     * 而且思考 token 会**挤占输出空间**：Anthropic 要求
     * `max_tokens > budget_tokens`，预算越大，留给正文的越少，
     * 成本也越高。
     *
     * 12000 足够复杂判断用，又不会失控。
     *
     * ## 最小值
     *
     * 1024 是 Anthropic 的硬下限，不能更小。
     */
    private fun budgetOf(effort: String): Int = when (effort.lowercase()) {
        "low", "minimal" -> 1024
        "medium", "mid" -> 4096
        "high", "max" -> 12_000
        else -> 4096
    }

    private fun parseAnthropic(json: String): Completion {
        val root = JSONObject(json)
        val content = root.optJSONArray("content")

        val text = StringBuilder()
        val reasoning = StringBuilder()
        if (content != null) {
            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i) ?: continue
                when (block.optString("type")) {
                    "text" -> text.append(block.optString("text"))
                    // 思考块单独收集，不混进正文
                    "thinking" -> reasoning.append(block.optString("thinking"))
                }
            }
        }

        val usage = root.optJSONObject("usage")
        return Completion(
            text = text.toString(),
            inputTokens = usage?.optInt("input_tokens", 0) ?: 0,
            outputTokens = usage?.optInt("output_tokens", 0) ?: 0,
            reasoning = reasoning.toString().takeIf { it.isNotBlank() },
            finishReason = root.optString("stop_reason")?.takeIf { it.isNotBlank() },
        )
    }

    // ============================================================ 工具

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /**
         * AI 请求的超时。
         *
         * ## 为什么必须有 callTimeout（真机 bug 2026-12-12）
         *
         * 真机实测：AI 刮削卡了 5 分钟，8 批一批都没完成，
         * 连「第 N 批失败」都没打 —— 因为**根本没抛异常，就是在干等**。
         *
         * 抓 /proc/<pid>/net/tcp 看到多个连接处于 CLOSE_WAIT
         * （st=08）、tx_queue 有积压 —— 对端已关闭连接，
         * 但 OkHttp 不会主动发现，只能等 readTimeout。
         *
         * 而 readTimeout 是 180 秒，8 批 × 6 轮 × 180 秒 = 最坏几小时。
         * 用户看到的就是「卡住不动」。
         *
         * ## 现在的取值
         *
         * · connectTimeout 20s —— 建连
         * · readTimeout 60s —— 单次读；DeepSeek 实测 3.5 秒返回，
         *   60 秒对推理型模型也够（思考型可能 20~40 秒）
         * · writeTimeout 30s —— 请求体不大
         * · **callTimeout 90s** —— 整个请求的硬上限。
         *   这是关键：无论卡在哪个环节，90 秒必然结束，
         *   失败会被 converse 的 catch 捕获并记录「第 N 批失败」。
         *
         * 宁可一批失败让其他批继续，也不要整体卡死几小时。
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

