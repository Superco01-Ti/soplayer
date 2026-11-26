package app.quarkcinema

import app.quarkcinema.AiConfig.Companion.isOffLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AI 配置的测试。
 *
 * ## 重点测什么
 *
 * [AiConfig.pickDefaultEffort] —— Master 定的档位选择规则。
 *
 * 这条规则有四档分支，很容易写错边界（尤其「次高档」是
 * `size-2` 而不是 `size-1`）。写错了不会报错，只会悄悄选错档位，
 * 表现是「AI 回复变慢」或「AI 想得不够深」—— 极难发现。
 *
 * 所以全部用表驱动测一遍。
 */
class AiConfigTest {

    // ============================================================ 档位规则

    @Test
    fun `档位 四档取次高档`() {
        /*
         * Master 的规则：超过三档时，走低于最高、高于最低。
         *
         * 四档 [minimal, low, medium, high] 的次高档是 medium。
         *
         * 注意是 size-2：size-1 是 high（最高档），我们要的是它前面那个。
         */
        assertEquals(
            "medium",
            AiConfig.pickDefaultEffort(listOf("minimal", "low", "medium", "high")),
        )
    }

    @Test
    fun `档位 五档也取次高档`() {
        assertEquals(
            "high",
            AiConfig.pickDefaultEffort(listOf("none", "low", "medium", "high", "max")),
        )
    }

    @Test
    fun `档位 三档取中间`() {
        assertEquals("medium", AiConfig.pickDefaultEffort(listOf("low", "medium", "high")))
    }

    @Test
    fun `档位 两档且含 off 时选 off`() {
        /*
         * Master 的原话：「如果只有开关思考和 high，就走关思考」。
         *
         * 两档模型的 high 是满功率思考，对刮削这种任务太重。
         */
        assertEquals("off", AiConfig.pickDefaultEffort(listOf("off", "high")))
        assertEquals("off", AiConfig.pickDefaultEffort(listOf("high", "off")))
    }

    @Test
    fun `档位 两档不含 off 时取第一档`() {
        assertEquals("low", AiConfig.pickDefaultEffort(listOf("low", "high")))
    }

    @Test
    fun `档位 一档就用它`() {
        assertEquals("medium", AiConfig.pickDefaultEffort(listOf("medium")))
        assertEquals("high", AiConfig.pickDefaultEffort(listOf("high")))
    }

    @Test
    fun `档位 空列表返回空串`() {
        assertEquals("", AiConfig.pickDefaultEffort(emptyList()))
        assertEquals("", AiConfig.pickDefaultEffort(listOf("", "  ")))
    }

    @Test
    fun `档位 各种关思考的写法都认`() {
        listOf("off", "none", "disabled", "false", "0", "no", "OFF", "None").forEach {
            assertTrue("「$it」应该被认成关思考", it.isOffLabel())
        }
        listOf("low", "medium", "high", "minimal", "max").forEach {
            assertTrue("「$it」不该被认成关思考", !it.isOffLabel())
        }
    }

    @Test
    fun `档位 提示文案能说清规则`() {
        // 四档
        assertTrue(
            AiConfig.effortHint(
                listOf("minimal", "low", "medium", "high"),
                "medium",
            ).contains("次高档"),
        )
        // 三档
        assertTrue(
            AiConfig.effortHint(listOf("low", "medium", "high"), "medium").contains("中间档"),
        )
        // 两档 + off
        assertTrue(
            AiConfig.effortHint(listOf("off", "high"), "off").contains("关掉思考"),
        )
    }

    // ============================================================ 协议默认值

    @Test
    fun `协议 默认端点正确`() {
        /*
         * OpenAI 的默认地址现在含 /v1 —— 因为大部分兼容实现的 base
         * 都写到版本号为止，[AiConfig.endpointOf] 靠这个判断要不要补。
         */
        assertEquals("https://api.openai.com/v1", AiConfig.Protocol.OPENAI.defaultBaseUrl)
        assertEquals("https://api.anthropic.com", AiConfig.Protocol.ANTHROPIC.defaultBaseUrl)
    }

    @Test
    fun `协议 标签可读`() {
        assertEquals("OpenAI 兼容", AiConfig.Protocol.OPENAI.label)
        assertEquals("Anthropic", AiConfig.Protocol.ANTHROPIC.label)
    }

    // ============================================================ 端点拼装

    @Test
    fun `端点 OpenAI 兼容永不补版本段`() {
        /*
         * ## 规则：base 原样 + `/chat/completions`
         *
         * 权威依据是 DSH 自己的 pi-ai：它把 baseURL 交给 OpenAI 官方 SDK，
         * 由 SDK 拼 `baseURL + /chat/completions`，**不补 /v1**。
         *
         * 而 DSH 的 deepseek base 是 `https://api.deepseek.com`（不带版本），
         * 实际请求 `https://api.deepseek.com/chat/completions`。
         *
         * 早先按「没有版本就补 /v1」的规则会拼成 `/v1/chat/completions` ——
         * DeepSeek 对不存在的路径也回 401，于是「路径错」被伪装成
         * 「key 不对」（真机踩到：正确 key 也报 401）。
         *
         * Anthropic 是另一套协议，路径固定带 `/v1`。
         */
        val cases = listOf(
            Triple(
                "https://api.openai.com/v1",
                AiConfig.Protocol.OPENAI,
                "https://api.openai.com/v1/chat/completions",
            ),
            Triple(
                "https://open.bigmodel.cn/api/coding/paas/v4",
                AiConfig.Protocol.OPENAI,
                "https://open.bigmodel.cn/api/coding/paas/v4/chat/completions",
            ),
            /* DeepSeek base 不带版本 → 不补，直接拼 */
            Triple(
                "https://api.deepseek.com",
                AiConfig.Protocol.OPENAI,
                "https://api.deepseek.com/chat/completions",
            ),
            Triple(
                "https://api.anthropic.com",
                AiConfig.Protocol.ANTHROPIC,
                "https://api.anthropic.com/v1/messages",
            ),
            Triple(
                "https://api.moonshot.cn/v1/",
                AiConfig.Protocol.OPENAI,
                "https://api.moonshot.cn/v1/chat/completions",
            ),
        )

        for ((base, protocol, expected) in cases) {
            assertEquals(expected, AiConfig.endpointOf(base, protocol))
        }
    }

    @Test
    fun `端点 空地址返回空`() {
        assertEquals("", AiConfig.endpointOf("", AiConfig.Protocol.OPENAI))
        assertEquals("", AiConfig.endpointOf("   ", AiConfig.Protocol.OPENAI))
    }

    @Test
    fun `模型列表端点 base 原样加 models`() {
        assertEquals(
            "https://api.openai.com/v1/models",
            AiConfig.modelsEndpointOf("https://api.openai.com/v1", AiConfig.Provider.OPENAI),
        )
        /* DeepSeek 官方是 GET /models（不带 /v1） */
        assertEquals(
            "https://api.deepseek.com/models",
            AiConfig.modelsEndpointOf("https://api.deepseek.com", AiConfig.Provider.DEEPSEEK),
        )
        assertEquals(
            "https://open.bigmodel.cn/api/coding/paas/v4/models",
            AiConfig.modelsEndpointOf(
                "https://open.bigmodel.cn/api/coding/paas/v4",
                AiConfig.Provider.ZHIPU,
            ),
        )
    }

    @Test
    fun `模型列表端点 不支持的服务商返回空`() {
        assertEquals(
            "",
            AiConfig.modelsEndpointOf("https://api.anthropic.com", AiConfig.Provider.ANTHROPIC),
        )
        assertEquals("", AiConfig.modelsEndpointOf("https://x.example", AiConfig.Provider.CUSTOM))
    }

    // ============================================================ 预设表

    @Test
    fun `预设 每家地址非空且是 https`() {
        /*
         * ## 这份表的数据来源
         *
         * 不是凭印象写的 —— 全部抄自 DSH 自己的 provider 预设表
         * （`app.asar` 里的 `defaultBaseURL`），经过实际使用验证。
         *
         * 早先我按印象写过智谱的 `https://open.bigmodel.cn/api/paas/v4`，
         * 查了才发现编程端点其实是 `/api/coding/paas/v4`。
         */
        AiConfig.Provider.entries
            .filter { it != AiConfig.Provider.CUSTOM }
            .forEach { p ->
                assertTrue("${p.label} 的地址不该为空", p.baseUrl.isNotBlank())
                assertTrue("${p.label} 应该用 https", p.baseUrl.startsWith("https://"))
            }
    }

    @Test
    fun `预设 地址不重复`() {
        val urls = AiConfig.Provider.entries
            .filter { it != AiConfig.Provider.CUSTOM }
            .map { it.baseUrl }
        assertEquals("不该有两个服务商共用同一地址", urls.size, urls.distinct().size)
    }

    @Test
    fun `预设 包含主流国内外服务商`() {
        val labels = AiConfig.Provider.entries.map { it.label }
        listOf(
            "DeepSeek", "智谱 GLM", "月之暗面 Kimi", "MiniMax", "阶跃星辰",
            "OpenAI 官方", "Anthropic 官方",
        ).forEach {
            assertTrue("应该有「$it」", labels.contains(it))
        }
    }

    @Test
    fun `预设 每家的端点能正常拼出来`() {
        // 这条守的是「预设表 + endpointOf」的配合
        AiConfig.Provider.entries
            .filter { it != AiConfig.Provider.CUSTOM }
            .forEach { p ->
                val url = AiConfig.endpointOf(p.baseUrl, p.protocol)
                assertTrue("${p.label} 的端点不该为空", url.isNotBlank())
                assertTrue(
                    "${p.label} 的端点不该有重复的版本段：$url",
                    !Regex("""/v\d+/v\d+/""").containsMatchIn(url),
                )
            }
    }

    // ============================================================ 模型列表解析

    @Test
    fun `模型列表 解析 OpenAI 格式`() {
        val json = """{"object":"list","data":[
            {"id":"gpt-5","object":"model"},
            {"id":"gpt-5-mini","object":"model"}
        ]}"""
        val list = parseModels(json)
        assertEquals(listOf("gpt-5", "gpt-5-mini"), list)
    }

    @Test
    fun `模型列表 兼容直接返回数组`() {
        val json = """[{"id":"deepseek-chat"},{"id":"deepseek-reasoner"}]"""
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), parseModels(json))
    }

    @Test
    fun `模型列表 坏 JSON 返回空`() {
        assertEquals(emptyList<String>(), parseModels("{ 坏掉"))
        assertEquals(emptyList<String>(), parseModels(""))
    }

    @Test
    fun `模型列表 结果排序`() {
        val json = """{"data":[{"id":"z-model"},{"id":"a-model"}]}"""
        assertEquals(listOf("a-model", "z-model"), parseModels(json))
    }

    /** 复刻 [AiClient.parseModelList]。 */
    private fun parseModels(json: String): List<String> {
        val out = ArrayList<String>()
        try {
            val trimmed = json.trim()
            if (trimmed.isEmpty()) return emptyList()
            val arr = if (trimmed.startsWith("[")) {
                org.json.JSONArray(trimmed)
            } else {
                org.json.JSONObject(trimmed).optJSONArray("data")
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

    @Test
    fun `迁移 旧版地址升级成新预设`() {
        /*
         * ## 真实场景
         *
         * 早期版本 OpenAI 预设是 `https://api.openai.com`（不带 /v1），
         * 后来改成带 /v1。用户设备上存的是旧值 ——
         * 不迁移的话反推服务商会失败，界面显示「自定义」。
         *
         * 真机上就踩到了：设备存 `https://api.openai.com`，
         * 界面显示「自定义」而不是「OpenAI 官方」。
         */
        assertEquals(
            "https://api.openai.com/v1",
            AiConfig.migrateLegacyBaseUrl("https://api.openai.com"),
        )
        assertEquals(
            "https://api.openai.com/v1",
            AiConfig.migrateLegacyBaseUrl("https://api.openai.com/"),
        )
    }

    @Test
    fun `迁移 已是新预设时原样返回`() {
        assertEquals(
            "https://api.deepseek.com",
            AiConfig.migrateLegacyBaseUrl("https://api.deepseek.com"),
        )
        assertEquals(
            "https://open.bigmodel.cn/api/coding/paas/v4",
            AiConfig.migrateLegacyBaseUrl("https://open.bigmodel.cn/api/coding/paas/v4"),
        )
    }

    @Test
    fun `迁移 用户自定义地址不误伤`() {
        /*
         * 用户自己填的地址匹配不上任何预设，必须原样保留 ——
         * 迁移不能把自定义端点改掉。
         */
        val custom = "https://my-own-proxy.example.com/v1"
        assertEquals(custom, AiConfig.migrateLegacyBaseUrl(custom))

        val another = "https://llm.internal.company.com/api"
        assertEquals(another, AiConfig.migrateLegacyBaseUrl(another))
    }

    @Test
    fun `迁移 空值不炸`() {
        assertEquals("", AiConfig.migrateLegacyBaseUrl(""))
    }

    // ============================================================ 思考预算映射

    @Test
    fun `思考预算 Anthropic 档位映射`() {
        /*
         * Anthropic 没有档位概念，只有 budget_tokens。
         * 这个映射是近似的，但要保证单调递增。
         *
         * high 封顶 12000（Master 定的）—— 早先 16384 对刮削太重，
         * 而且思考 token 会挤占输出空间（Anthropic 要求
         * max_tokens > budget_tokens）。
         */
        assertEquals(1024, anthropicBudgetOf("low"))
        assertEquals(4096, anthropicBudgetOf("medium"))
        assertEquals(12000, anthropicBudgetOf("high"))
        // 未知档位给中间值，不炸
        assertEquals(4096, anthropicBudgetOf("whatever"))
    }

    @Test
    fun `思考预算 high 不超过 12000`() {
        // 守住上限，防止将来改回去
        assertTrue(
            "high 档不该超过 12000",
            anthropicBudgetOf("high") <= 12_000,
        )
        assertTrue("max 档同上", anthropicBudgetOf("max") <= 12_000)
    }

    @Test
    fun `思考预算 单调递增`() {
        val low = anthropicBudgetOf("low")
        val med = anthropicBudgetOf("medium")
        val high = anthropicBudgetOf("high")
        assertTrue("low < medium", low < med)
        assertTrue("medium < high", med < high)
    }

    /** 复刻 [AiClient.budgetOf]。 */
    private fun anthropicBudgetOf(effort: String): Int = when (effort.lowercase()) {
        "low", "minimal" -> 1024
        "medium", "mid" -> 4096
        "high", "max" -> 12_000
        else -> 4096
    }
}
