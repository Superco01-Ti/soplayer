package app.quarkcinema

import android.content.Context
import androidx.core.content.edit

/**
 * AI 辅助刮削的配置。
 *
 * ## 走用户自填 key
 *
 * 理由和 TMDB 那边一样（见 [ScrapeConfig] 的注释）：
 *   · 内置 key 会被提取，配额共享
 *   · 单机 App 没条件做后端代理
 *
 * 支持两种接口协议，用户二选一：
 *
 * | 协议 | 端点 | 认证 |
 * |---|---|---|
 * | OpenAI | `/v1/chat/completions` | `Authorization: Bearer` |
 * | Anthropic | `/v1/messages` | `x-api-key` + `anthropic-version` |
 *
 * ## 为什么只支持这两种
 *
 * 它们已经是事实标准 —— 大量国内模型（DeepSeek、Kimi、通义、智谱）
 * 都提供 OpenAI 兼容端点。支持这两种等于覆盖了绝大多数模型，
 * 不需要为每家写一套适配。
 */
class AiConfig(
    context: Context,
    /**
     * 表单草稿：非空时优先于已保存的配置。
     *
     * ## 为什么需要它
     *
     * 用户在设置页填了 Key、还没点「保存」就点「拉取列表」或「测试连通」，
     * 这时读已保存配置必然是空的 —— 表现就是「我明明填了，却说要我先填」。
     *
     * 带草稿构造出来的实例只用于**这一次**请求：读值优先走草稿，
     * 不写盘，所以不会把没保存的半成品落进配置。
     */
    private val draft: Draft? = null,
) {
    /** 设置页表单的当前值（都可能是空串，空表示这一项沿用已保存值）。 */
    data class Draft(
        val providerId: String = "",
        val baseUrl: String = "",
        val apiKey: String = "",
        val model: String = "",
    )

    private val prefs = context.getSharedPreferences("ai_config", Context.MODE_PRIVATE)

    // ============================================================ 供应商隔离

    /**
     * 当前供应商。
     *
     * 读：优先取存下来的名字；没有（旧版本）就按 baseUrl 反推。
     *
     * ## 反推时绝不能调用 [baseUrl]（真机闪退）
     *
     * `baseUrl` 的 getter 会调 `readIsolated` → `currentProvider`，
     * 如果这里再调 `baseUrl` 就形成无限递归：
     *
     * ```
     * currentProvider → baseUrl → readIsolated → currentProvider → …
     * ```
     *
     * 旧用户没存过 `current_provider` 时必然走到这条分支 ——
     * 真机表现是点「设置」立刻栈溢出闪退。
     *
     * 正确做法：直接读**原始 prefs** 里的旧 `base_url` 字符串，
     * 绕开所有 getter。
     */
    var currentProvider: Provider
        get() {
            /* 表单里选中的服务商优先（草稿只在本次请求内有效） */
            draft?.providerId?.takeIf { it.isNotBlank() }?.let { id ->
                Provider.entries.firstOrNull { it.name == id }?.let { return it }
            }
            val saved = prefs.getString(KEY_CURRENT_PROVIDER, "").orEmpty()
            if (saved.isNotBlank()) {
                Provider.entries.firstOrNull { it.name == saved }?.let { return it }
            }
            // 直接读原始值，不走 baseUrl getter（那条路会递归回来）
            val rawBaseUrl = prefs.getString(KEY_BASE_URL, "").orEmpty()
            return detectProvider(rawBaseUrl)
        }
        set(v) = prefs.edit { putString(KEY_CURRENT_PROVIDER, v.name) }

    /**
     * 读「当前供应商」的某项配置，读不到就回落到全局旧值。
     *
     * ## 为什么保留全局回落
     *
     * 从旧版本升级上来的用户，值还躺在全局槽位里。第一次读时
     * 用全局值兜住，等用户保存一次就自动搬到按供应商的槽位。
     *
     * 这样升级无感：不会因为换了存储结构就把用户的 key 弄丢。
     */
    private fun readIsolated(field: String, legacyKey: String): String {
        val p = currentProvider.name
        val isolated = prefs.getString(perProviderKey(p, field), null)
        if (isolated != null) return isolated
        return prefs.getString(legacyKey, "").orEmpty()
    }

    private fun writeIsolated(field: String, value: String) {
        val p = currentProvider.name
        prefs.edit { putString(perProviderKey(p, field), value) }
    }

    // ============================================================ 连接

    /** 接口协议。 */
    var protocol: Protocol
        get() = when (readIsolated("protocol", KEY_PROTOCOL)) {
            "anthropic" -> Protocol.ANTHROPIC
            "openai" -> Protocol.OPENAI
            // 没存过（新装的）→ 按预设给
            else -> currentProvider.protocol
        }
        set(v) = writeIsolated("protocol", v.id)

    /**
     * API 基础地址。
     *
     * 默认值按协议给，但允许改 —— 国内模型要换成自己的端点：
     *
     * ```
     * OpenAI 官方    https://api.openai.com
     * DeepSeek       https://api.deepseek.com
     * 通义千问        https://dashscope.aliyuncs.com/compatible-mode
     * Anthropic      https://api.anthropic.com
     * ```
     *
     * 只填到域名（含可选的路径前缀），具体端点由协议决定。
     */
    var baseUrl: String
        get() {
            /* 表单填了地址就用它（没保存也要能测） */
            draft?.baseUrl?.takeIf { it.isNotBlank() }?.let { return it.trim().trimEnd('/') }
            val saved = readIsolated("base_url", KEY_BASE_URL)
            if (saved.isBlank()) {
                // 没有自己的值 → 用预设（CUSTOM 时为空，让用户自己填）
                return currentProvider.baseUrl.ifBlank { protocol.defaultBaseUrl }
            }
            /*
             * 读的时候顺手迁移旧值。
             *
             * 不写在 setter 里是因为旧值可能来自更早的版本，
             * setter 那次执行时还不存在新预设 —— 只能读时兜。
             */
            return migrateLegacyBaseUrl(saved)
        }
        set(v) = writeIsolated("base_url", v.trim().trimEnd('/'))

    /**
     * API Key。
     *
     * 按供应商隔离 —— 来回切换供应商不会互相覆盖（真机 bug：
     * 切走再切回，原来的 key 变成空串）。
     */
    var apiKey: String
        get() {
            /* 刚填进输入框、还没保存的 Key 也要能直接用 */
            draft?.apiKey?.takeIf { it.isNotBlank() }?.let { return it.trim() }
            return readIsolated("api_key", KEY_API_KEY)
        }
        set(v) = writeIsolated("api_key", v.trim())

    /**
     * 模型 id。
     *
     * 不做预设列表 —— 模型迭代太快，写死的列表半年就过期。
     * 用户自己填，填错时连通性测试会明确报错（404 或 invalid model）。
     *
     * 同样按供应商隔离：DeepSeek 填 `deepseek-chat`、
     * Kimi 填 `moonshot-v1-8k`，各自独立。
     */
    var model: String
        get() {
            draft?.model?.takeIf { it.isNotBlank() }?.let { return it.trim() }
            return readIsolated("model", KEY_MODEL)
        }
        set(v) = writeIsolated("model", v.trim())

    /** 是否已配置到可以用的程度。 */
    val isReady: Boolean
        get() = apiKey.isNotBlank() && model.isNotBlank() && baseUrl.isNotBlank()

    // ============================================================ 上下文

    /**
     * 最大上下文 token 数。
     *
     * 0 表示「用模型默认」。
     *
     * ## 为什么让用户填而不是我们猜
     *
     * 同一个模型在不同供应商那里上下文上限不同（DeepSeek 官方 64K，
     * 某些代理给 32K）。猜错会导致请求被拒，或者浪费额度。
     *
     * 给个保守默认值（见 [DEFAULT_CONTEXT]），用户知道自己模型多大就改。
     */
    var maxContext: Int
        get() = prefs.getInt(KEY_MAX_CONTEXT, DEFAULT_CONTEXT)
        set(v) = prefs.edit { putInt(KEY_MAX_CONTEXT, v.coerceIn(0, 2_000_000)) }

    // ============================================================ 思考档位

    /**
     * 用户可选的思考档位。
     *
     * 存成字符串列表，因为不同模型的档位名不同：
     *
     * ```
     * OpenAI gpt-5    minimal / low / medium / high
     * Anthropic       off / low / medium / high
     * 某些国内模型     只有 on / off
     * ```
     */
    var effortOptions: List<String>
        get() = prefs.getString(KEY_EFFORTS, "").orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { defaultEfforts() }
        set(v) = prefs.edit { putString(KEY_EFFORTS, v.joinToString(",")) }

    /**
     * 实际使用的思考档位。
     *
     * 默认值由 [pickDefaultEffort] 决定，用户可覆盖。
     * 存空串表示「按规则自动选」。
     */
    var effort: String
        get() = prefs.getString(KEY_EFFORT, "").orEmpty().ifBlank {
            pickDefaultEffort(effortOptions)
        }
        set(v) = prefs.edit { putString(KEY_EFFORT, v.trim()) }

    /** 用户是不是显式选过档位（false 说明还在用自动规则）。 */
    val effortIsAuto: Boolean
        get() = prefs.getString(KEY_EFFORT, "").orEmpty().isBlank()

    private fun defaultEfforts(): List<String> = when (protocol) {
        Protocol.OPENAI -> listOf("minimal", "low", "medium", "high")
        Protocol.ANTHROPIC -> listOf("off", "low", "medium", "high")
    }

    // ============================================================ 连通性测试

    /**
     * 上一次连通性测试的结果。
     *
     * 按供应商隔离：在 A 家测通了，切到 B 家不该显示「测试通过」——
     * 那是 A 的结论，B 的 key 可能根本填错了。
     */
    var lastTestOk: Boolean
        get() = prefs.getBoolean(
            perProviderKey(currentProvider.name, "test_ok"),
            prefs.getBoolean(KEY_TEST_OK, false),
        )
        set(v) = prefs.edit { putBoolean(perProviderKey(currentProvider.name, "test_ok"), v) }

    var lastTestMessage: String
        get() = prefs.getString(
            perProviderKey(currentProvider.name, "test_msg"),
            prefs.getString(KEY_TEST_MSG, ""),
        ).orEmpty()
        set(v) = prefs.edit { putString(perProviderKey(currentProvider.name, "test_msg"), v) }

    var lastTestAt: Long
        get() = prefs.getLong(
            perProviderKey(currentProvider.name, "test_at"),
            prefs.getLong(KEY_TEST_AT, 0L),
        )
        set(v) = prefs.edit { putLong(perProviderKey(currentProvider.name, "test_at"), v) }

    // ============================================================ 枚举

    enum class Protocol(val id: String, val label: String, val defaultBaseUrl: String) {
        OPENAI("openai", "OpenAI 兼容", "https://api.openai.com/v1"),
        ANTHROPIC("anthropic", "Anthropic", "https://api.anthropic.com"),
    }

    /**
     * 各家服务商的预设端点。
     *
     * ## 数据来源
     *
     * **不是猜的** —— 全部抄自 DSH 自己的 provider 预设表
     * （`app.asar` 里的 `defaultBaseURL`），那是经过实际使用验证的。
     *
     * 早先我按印象写过 `https://open.bigmodel.cn/api/paas/v4`，
     * 查了才发现智谱的编程端点其实是 `/api/coding/paas/v4` ——
     * 差一个 `coding` 段。
     *
     * ## 关于「base 是否已含版本号」
     *
     * 各家不统一，这是最容易错的地方：
     *
     * ```
     * OpenAI      https://api.openai.com/v1        ← 已含 /v1
     * 智谱         https://open.bigmodel.cn/api/coding/paas/v4   ← 已含 /v4
     * Anthropic   https://api.anthropic.com        ← 不含版本
     * ```
     *
     * 所以不能盲目拼 `/v1/chat/completions` —— 见 [endpointOf]。
     */
    enum class Provider(
        val label: String,
        val baseUrl: String,
        val protocol: Protocol,
        /** 模型列表接口是否可用（不是所有兼容实现都实现了 /models）。 */
        val supportsModelList: Boolean = true,
        /**
         * 这家是否提供模型列表。
         *
         * null = 不提供（Anthropic 的 `/v1/models` 返回格式不同，
         * 我们的解析器收不了）。其余走 `base + /models`。
         *
         * ## base 的来源
         *
         * 抄自 DSH 自己用的 pi-ai 预设表
         * （`@deepseek-ai/dsh-llm-pi-ai` 里的 `defaultBaseURL`）——
         * 那是经过实际使用验证的，比自己记的准。
         */
        val modelsPath: String? = "models",
    ) {
        OPENAI("OpenAI 官方", "https://api.openai.com/v1", Protocol.OPENAI),
        ANTHROPIC("Anthropic 官方", "https://api.anthropic.com", Protocol.ANTHROPIC, modelsPath = null),

        /* DeepSeek 的 base 不带版本段 —— 官方端点就是 GET /models */
        DEEPSEEK("DeepSeek", "https://api.deepseek.com", Protocol.OPENAI, modelsPath = "models"),
        ZHIPU("智谱 GLM", "https://open.bigmodel.cn/api/coding/paas/v4", Protocol.OPENAI, modelsPath = "models"),
        MOONSHOT("月之暗面 Kimi", "https://api.moonshot.cn/v1", Protocol.OPENAI),
        MINIMAX("MiniMax", "https://api.minimaxi.com/v1", Protocol.OPENAI),
        STEPFUN("阶跃星辰", "https://api.stepfun.com/v1", Protocol.OPENAI),

        /*
         * 聚合平台 —— 一个 key 用多家模型，对用户来说最省事。
         */
        SILICONFLOW("硅基流动", "https://api.siliconflow.cn/v1", Protocol.OPENAI),
        OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", Protocol.OPENAI),

        /** 用户自己填。 */
        CUSTOM("自定义", "", Protocol.OPENAI, modelsPath = null),
    }

    companion object {
        private const val KEY_PROTOCOL = "protocol"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_MAX_CONTEXT = "max_context"
        private const val KEY_EFFORTS = "effort_options"
        private const val KEY_EFFORT = "effort"
        private const val KEY_TEST_OK = "test_ok"
        private const val KEY_TEST_MSG = "test_message"
        private const val KEY_TEST_AT = "test_at"

        /**
         * 当前选中的供应商（[Provider.name]）。
         *
         * 有了它才能知道「现在这套 key/baseUrl/model 属于谁」，
         * 也才能在切换时把上一家的配置存回去。
         */
        private const val KEY_CURRENT_PROVIDER = "current_provider"

        /**
         * 按供应商隔离的前缀。
         *
         * 最终存成 `p:<供应商名>:api_key` 这种形式。
         *
         * ## 为什么必须隔离（Master 报的真机 bug）
         *
         * 早先 key / baseUrl / model / protocol 都是**全局单份**。
         * 用户切到别的供应商、点了保存，`save()` 就把那一家（往往
         * 还没填 key）的值写进同一个槽位 —— 再切回 DeepSeek 时
         * key 已经变成空串，只能重填。
         *
         * 真机证据（切回后）：
         * ```
         * api_key = ""      ← 被覆盖成空
         * model   = ""      ← 同样被冲掉
         * test_ok = true    ← 说明之前明明测通过
         * ```
         *
         * 隔离后每家各存一份，来回切互不影响。
         */
        private const val PREFIX = "p:"

        /** 存到 prefs 里用的键。 */
        internal fun perProviderKey(provider: String, field: String): String =
            "$PREFIX$provider:$field"

        /**
         * 按地址反推是哪家服务商。
         *
         * ## 为什么放在配置层而不是 UI
         *
         * `currentProvider` 的兜底逻辑要用它（旧版本没存供应商名，
         * 只能靠已经存下的 baseUrl 反推）。UI 也应该用它，
         * 不该各写一份 —— 两份判断迟早会分叉。
         *
         * 空地址当 DeepSeek：那是绝大多数用户的第一选择，
         * 也是旧版本的隐含默认。
         */
        fun detectProvider(baseUrl: String): Provider {
            if (baseUrl.isBlank()) return Provider.DEEPSEEK
            return Provider.entries.firstOrNull {
                it != Provider.CUSTOM && it.baseUrl.isNotBlank() && it.baseUrl == baseUrl
            } ?: Provider.CUSTOM
        }

        /** 保守的上下文默认值。够跑一轮刮削，又不会被大多数模型拒绝。 */
        const val DEFAULT_CONTEXT = 32_000

        /**
         * 把旧版保存的地址升级成新版预设。
         *
         * ## 为什么需要
         *
         * 早期版本的预设表里 OpenAI 是 `https://api.openai.com`
         * （不带 `/v1`），后来改成 `https://api.openai.com/v1`。
         *
         * 用户设备上存的是旧值 —— 反推服务商时匹配不上，
         * 界面显示「自定义」，而且端点拼装会多补一个 `/v1`
         * （虽然结果碰巧正确，但语义已经乱了）。
         *
         * ## 怎么迁移
         *
         * 只认「去掉末尾 /v数字 后与某个预设相同」的情况。
         * 用户手动改过的地址不会被误伤 —— 它匹配不上任何预设。
         */
        fun migrateLegacyBaseUrl(saved: String): String {
            val s = saved.trim().trimEnd('/')
            if (s.isBlank()) return saved

            // 已经是新预设，原样返回
            if (Provider.entries.any { it.baseUrl.isNotBlank() && it.baseUrl == s }) return s

            // 去掉末尾版本号后再匹配
            val withoutVersion = s.replace(Regex("""/v\d+$"""), "")
            val match = Provider.entries.firstOrNull {
                it != Provider.CUSTOM && it.baseUrl.isNotBlank() &&
                    it.baseUrl.trimEnd('/').replace(Regex("""/v\d+$"""), "") == withoutVersion
            } ?: return saved

            return match.baseUrl
        }

        /**
         * 拼出完整的 API 端点。
         *
         * ## 规则：**OpenAI 兼容协议永不补版本段**
         *
         * 早先这里是「base 末尾没有 `/vN` 就补 `/v1`」，
         * 结果 DeepSeek 被拼成 `/v1/chat/completions` → 404。
         *
         * 而 **DeepSeek 对不存在的路径也返回 401**（不是 404）——
         * 「路径错」被伪装成「key 不对」，用户完全摸不着头脑
         * （真机踩到：正确的 key 也报 401）。
         *
         * 权威依据是 DSH 自己用的 pi-ai：它把 `baseURL` 交给
         * OpenAI 官方 SDK，由 SDK 拼 `baseURL + /chat/completions` ——
         * **不补 /v1**。而 DSH 的 deepseek base 是
         * `https://api.deepseek.com`（不带版本），实际请求
         * `https://api.deepseek.com/chat/completions`。
         *
         * 所以规则统一成：
         *
         * ```
         * OpenAI    base = https://api.openai.com/v1
         *          → https://api.openai.com/v1/chat/completions
         *
         * DeepSeek base = https://api.deepseek.com
         *          → https://api.deepseek.com/chat/completions
         *
         * 智谱     base = https://open.bigmodel.cn/api/coding/paas/v4
         *          → https://open.bigmodel.cn/api/coding/paas/v4/chat/completions
         *          （base 自带 v4，再拼 /v1 会 404）
         * ```
         *
         * Anthropic 是另一套协议，路径固定带 `/v1`：
         *
         * ```
         * Anthropic base = https://api.anthropic.com
         *          → https://api.anthropic.com/v1/messages
         * ```
         */
        fun endpointOf(baseUrl: String, protocol: Protocol): String {
            val base = baseUrl.trim().trimEnd('/')
            if (base.isBlank()) return ""

            return when (protocol) {
                Protocol.OPENAI -> "$base/chat/completions"
                Protocol.ANTHROPIC -> {
                    val hasVersion = Regex("""/v\d+$""").containsMatchIn(base)
                    val path = if (hasVersion) "messages" else "v1/messages"
                    "$base/$path"
                }
            }
        }

        /**
         * 模型列表端点。
         *
         * 只对 OpenAI 兼容协议有意义 —— Anthropic 的 `/v1/models`
         * 返回格式不同，暂时不用。
         *
         * ## 规则与 [endpointOf] 一致：**不补版本段**
         *
         * DeepSeek 官方是 `GET /models`（不带 `/v1`），
         * 早先按「没有版本就补 /v1」的规则拼成 `/v1/models` → 404，
         * 而 DeepSeek 对不存在的路径也回 401 —— 伪装成 key 不对。
         *
         * @param baseUrl 用户填的 base（可能与预设不同）
         * @param provider 当前服务商（决定要不要支持模型列表）
         */
        fun modelsEndpointOf(baseUrl: String, provider: Provider): String {
            val base = baseUrl.trim().trimEnd('/')
            if (base.isBlank()) return ""
            /* 这家不提供模型列表（Anthropic 格式不同） */
            if (provider.modelsPath == null) return ""
            return "$base/models"
        }

        /**
         * 按规则挑默认思考档位。
         *
         * ## 规则（Master 定的）
         *
         * | 档位数 | 选哪个 | 理由 |
         * |---|---|---|
         * | ≥4 | **次高档** | 低于最高（省额度、更快），高于最低（不糊弄） |
         * | 3 | **中间档** | 不偏不倚 |
         * | 2 且含 off | **off** | 只有「关思考 + high」时，关掉 |
         * | 2 其他 | 第一档 | 没有明确中间态，取保守的 |
         * | 1 | 唯一那档 | — |
         * | 0 | 空串 | 模型不支持思考参数 |
         *
         * ## 为什么次高档而不是最高档
         *
         * 刮削是「从几个候选里挑一个」，不需要最强的推理。
         * 最高档慢、贵，而且容易过度思考 —— 它会纠结
         * 「这个文件名到底是什么意思」纠结很久，而答案其实很明显。
         *
         * 但也不能用最低档：那档位通常连基本的指令遵循都打折，
         * 会出现「明明给了候选却选了不存在的那个」。
         *
         * ## 为什么两档且含 off 时选 off
         *
         * 两档模型（如某些 Anthropic 配置）的 `high` 是满功率思考，
         * 对刮削这种任务太重。关掉思考反而更快更稳。
         */
        fun pickDefaultEffort(options: List<String>): String {
            val opts = options.filter { it.isNotBlank() }
            return when {
                opts.isEmpty() -> ""
                opts.size == 1 -> opts[0]
                opts.size == 2 -> {
                    /*
                     * 两档：如果其中一个是「关思考」，选它。
                     *
                     * 判断依据不只看字面 off —— 有些模型叫 none / disabled。
                     */
                    val off = opts.firstOrNull { it.isOffLabel() }
                    off ?: opts[0]
                }
                opts.size == 3 -> opts[1]
                else -> {
                    /*
                     * ≥4 档：次高档。
                     *
                     * 注意是 size-2 而不是 size-1：
                     * size-1 是最高档，我们要的是它前面那个。
                     */
                    opts[opts.size - 2]
                }
            }
        }

        /** 这个档位名是不是表示「关掉思考」。 */
        fun String.isOffLabel(): Boolean {
            val s = trim().lowercase()
            return s in setOf("off", "none", "disabled", "false", "0", "no")
        }

        /** 次高档的语义名，用于界面提示。 */
        fun effortHint(options: List<String>, picked: String): String {
            val opts = options.filter { it.isNotBlank() }
            return when {
                opts.isEmpty() -> "模型不支持思考档位"
                opts.size == 1 -> "只有一档，固定用「$picked」"
                opts.size == 2 && picked.isOffLabel() -> "两档模型，默认关掉思考"
                opts.size == 2 -> "两档模型，取「$picked」"
                opts.size == 3 -> "三档模型，取中间档「$picked」"
                else -> "多档模型，取次高档「$picked」（低于最高，高于最低）"
            }
        }
    }
}
