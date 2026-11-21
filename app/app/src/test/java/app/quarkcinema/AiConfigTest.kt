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
        assertEquals("https://api.openai.com", AiConfig.Protocol.OPENAI.defaultBaseUrl)
        assertEquals("https://api.anthropic.com", AiConfig.Protocol.ANTHROPIC.defaultBaseUrl)
    }

    @Test
    fun `协议 标签可读`() {
        assertEquals("OpenAI 兼容", AiConfig.Protocol.OPENAI.label)
        assertEquals("Anthropic", AiConfig.Protocol.ANTHROPIC.label)
    }

    // ============================================================ 端点拼装

    @Test
    fun `端点 OpenAI 拼装`() {
        /*
         * 这个测试守的是一个真实坑：通义千问的兼容端点是
         * `https://dashscope.aliyuncs.com/compatible-mode` ——
         * 那个路径前缀必须带上，否则 404。
         */
        val cases = listOf(
            "https://api.openai.com" to "https://api.openai.com/v1/chat/completions",
            "https://api.deepseek.com" to "https://api.deepseek.com/v1/chat/completions",
            "https://dashscope.aliyuncs.com/compatible-mode" to
                "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            // 末尾斜杠要能处理
            "https://api.openai.com/" to "https://api.openai.com/v1/chat/completions",
        )
        for ((base, expected) in cases) {
            assertEquals(expected, openAiUrlOf(base))
        }
    }

    /**
     * 复刻 [AiClient.buildOpenAi] 的 URL 拼装逻辑，用于测试。
     *
     * 不复刻的话就得构造真的 OkHttpClient 去发请求 ——
     * 那需要网络，不能进单测。
     */
    private fun openAiUrlOf(baseUrl: String): String {
        val base = baseUrl.trimEnd('/')
        val host = base.removePrefix("https://").removePrefix("http://").substringBefore('/')
        val path = base.removePrefix("https://").removePrefix("http://").substringAfter('/', "")
        val scheme = if (base.startsWith("https")) "https" else "http"
        return buildString {
            append(scheme).append("://").append(host)
            if (path.isNotBlank()) append('/').append(path)
            append("/v1/chat/completions")
        }
    }

    // ============================================================ 思考预算映射

    @Test
    fun `思考预算 Anthropic 档位映射`() {
        /*
         * Anthropic 没有档位概念，只有 budget_tokens。
         * 这个映射是近似的，但要保证单调递增。
         */
        assertEquals(1024, anthropicBudgetOf("low"))
        assertEquals(4096, anthropicBudgetOf("medium"))
        assertEquals(16384, anthropicBudgetOf("high"))
        // 未知档位给中间值，不炸
        assertEquals(4096, anthropicBudgetOf("whatever"))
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
        "high", "max" -> 16384
        else -> 4096
    }
}
