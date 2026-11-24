package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AI 配置按供应商隔离。
 *
 * ## 真机现场（Master 报的）
 *
 * 「AI 功能的 api key 配置没有持久化，我切换了一下供应商，又切回
 * 我原来的 deepseek，结果 apikey 消失了。」
 *
 * 设备实际数据：
 * ```
 * api_key  = ""        ← 被覆盖成空
 * model    = ""        ← 同样被冲掉
 * test_ok  = true      ← 说明之前明明测通过
 * base_url = https://api.deepseek.com
 * ```
 *
 * ## 根因
 *
 * key / baseUrl / model / protocol 都只有**全局一份**。切到别家
 * （往往还没填 key）点保存，`save()` 就把空值写进同一个槽位 ——
 * 再切回来只剩空串。
 *
 * ## 修法
 *
 * 按供应商名隔离存储：`p:DEEPSEEK:api_key` / `p:OPENAI:api_key`…
 * 来回切互不影响。
 *
 * 这组测试锁的是「键的构造规则」——它是隔离能成立的唯一前提。
 */
class AiConfigIsolationTest {

    @Test
    fun `不同供应商的键必须不同`() {
        val deepseek = AiConfig.perProviderKey("DEEPSEEK", "api_key")
        val openai = AiConfig.perProviderKey("OPENAI", "api_key")

        assertNotEquals(
            "两家共用一个键 = 回到 bug 现场",
            deepseek,
            openai,
        )
        assertEquals("p:DEEPSEEK:api_key", deepseek)
        assertEquals("p:OPENAI:api_key", openai)
    }

    @Test
    fun `同供应商不同字段的键必须不同`() {
        val key = AiConfig.perProviderKey("DEEPSEEK", "api_key")
        val model = AiConfig.perProviderKey("DEEPSEEK", "model")

        assertNotEquals("key 不能覆盖 model", key, model)
    }

    @Test
    fun `隔离键和旧全局键不冲突`() {
        /*
         * 旧版本存的键是裸名 `api_key` / `base_url`。
         * 新键必须带前缀，否则升级时会把旧值覆盖掉 ——
         * 用户会以为自己的 key 又丢了。
         */
        val legacyKeys = listOf(
            "api_key", "base_url", "model", "protocol",
            "test_ok", "test_message", "test_at",
        )
        for (legacy in legacyKeys) {
            val isolated = AiConfig.perProviderKey("DEEPSEEK", legacy)
            assertTrue(
                "隔离键「$isolated」不能等于旧键「$legacy」",
                isolated != legacy,
            )
            assertTrue(
                "隔离键「$isolated」必须带前缀，便于一次性清空某家配置",
                isolated.startsWith("p:"),
            )
        }
    }

    @Test
    fun `按地址反推供应商`() {
        assertEquals(
            AiConfig.Provider.DEEPSEEK,
            AiConfig.detectProvider("https://api.deepseek.com"),
        )
        assertEquals(
            AiConfig.Provider.OPENAI,
            AiConfig.detectProvider("https://api.openai.com/v1"),
        )
        // 空地址当 DeepSeek：旧版本的隐含默认
        assertEquals(AiConfig.Provider.DEEPSEEK, AiConfig.detectProvider(""))
        // 认不出 → 自定义，不能瞎猜成某一家
        assertEquals(
            AiConfig.Provider.CUSTOM,
            AiConfig.detectProvider("https://my-own-endpoint.example/v1"),
        )
    }

    @Test
    fun `切回原供应商能找回原来的键`() {
        /*
         * 模拟真机操作序列：
         *   1. 在 DeepSeek 填了 key
         *   2. 切到 OpenAI（没填 key）
         *   3. 切回 DeepSeek
         *
         * 用一张 map 模拟 prefs，验证第 3 步读到的还是第 1 步的值。
         */
        val prefs = HashMap<String, String>()
        fun put(provider: String, field: String, v: String) {
            prefs[AiConfig.perProviderKey(provider, field)] = v
        }
        fun get(provider: String, field: String): String? =
            prefs[AiConfig.perProviderKey(provider, field)]

        // 1. DeepSeek 填 key
        put("DEEPSEEK", "api_key", "sk-deepseek-xxx")
        put("DEEPSEEK", "model", "deepseek-chat")

        // 2. 切到 OpenAI，什么也没填（不写任何键）

        // 3. 切回 DeepSeek
        assertEquals(
            "切了一圈回来 key 必须还在",
            "sk-deepseek-xxx",
            get("DEEPSEEK", "api_key"),
        )
        assertEquals("deepseek-chat", get("DEEPSEEK", "model"))
        assertEquals(
            "OpenAI 那边仍然是空的，两者互不影响",
            null,
            get("OPENAI", "api_key"),
        )
    }

    @Test
    fun `在第二家填的键不会污染第一家`() {
        val prefs = HashMap<String, String>()
        fun put(provider: String, field: String, v: String) {
            prefs[AiConfig.perProviderKey(provider, field)] = v
        }

        put("DEEPSEEK", "api_key", "sk-ds")
        put("OPENAI", "api_key", "sk-oa")

        assertEquals("sk-ds", prefs[AiConfig.perProviderKey("DEEPSEEK", "api_key")])
        assertEquals("sk-oa", prefs[AiConfig.perProviderKey("OPENAI", "api_key")])
        assertEquals("两条独立记录", 2, prefs.size)
    }
}
