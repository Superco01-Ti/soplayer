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
class AiConfig(context: Context) {

    private val prefs = context.getSharedPreferences("ai_config", Context.MODE_PRIVATE)

    // ============================================================ 连接

    /** 接口协议。 */
    var protocol: Protocol
        get() = when (prefs.getString(KEY_PROTOCOL, null)) {
            "anthropic" -> Protocol.ANTHROPIC
            else -> Protocol.OPENAI
        }
        set(v) = prefs.edit { putString(KEY_PROTOCOL, v.id) }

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
            val saved = prefs.getString(KEY_BASE_URL, "").orEmpty()
            if (saved.isBlank()) return protocol.defaultBaseUrl
            /*
             * 读的时候顺手迁移旧值。
             *
             * 不写在 setter 里是因为旧值可能来自更早的版本，
             * setter 那次执行时还不存在新预设 —— 只能读时兜。
             */
            return migrateLegacyBaseUrl(saved)
        }
        set(v) = prefs.edit { putString(KEY_BASE_URL, v.trim().trimEnd('/')) }

    /** API Key。 */
    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "").orEmpty()
        set(v) = prefs.edit { putString(KEY_API_KEY, v.trim()) }

    /**
     * 模型 id。
     *
     * 不做预设列表 —— 模型迭代太快，写死的列表半年就过期。
     * 用户自己填，填错时连通性测试会明确报错（404 或 invalid model）。
     */
    var model: String
        get() = prefs.getString(KEY_MODEL, "").orEmpty()
        set(v) = prefs.edit { putString(KEY_MODEL, v.trim()) }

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

    /** 上一次连通性测试的结果。 */
    var lastTestOk: Boolean
        get() = prefs.getBoolean(KEY_TEST_OK, false)
        set(v) = prefs.edit { putBoolean(KEY_TEST_OK, v) }

    var lastTestMessage: String
        get() = prefs.getString(KEY_TEST_MSG, "").orEmpty()
        set(v) = prefs.edit { putString(KEY_TEST_MSG, v) }

    var lastTestAt: Long
        get() = prefs.getLong(KEY_TEST_AT, 0L)
        set(v) = prefs.edit { putLong(KEY_TEST_AT, v) }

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
    ) {
        OPENAI("OpenAI 官方", "https://api.openai.com/v1", Protocol.OPENAI),
        ANTHROPIC("Anthropic 官方", "https://api.anthropic.com", Protocol.ANTHROPIC),

        DEEPSEEK("DeepSeek", "https://api.deepseek.com", Protocol.OPENAI),
        ZHIPU("智谱 GLM", "https://open.bigmodel.cn/api/coding/paas/v4", Protocol.OPENAI),
        MOONSHOT("月之暗面 Kimi", "https://api.moonshot.cn/v1", Protocol.OPENAI),
        MINIMAX("MiniMax", "https://api.minimaxi.com/v1", Protocol.OPENAI),
        STEPFUN("阶跃星辰", "https://api.stepfun.com/v1", Protocol.OPENAI),

        /*
         * 聚合平台 —— 一个 key 用多家模型，对用户来说最省事。
         */
        SILICONFLOW("硅基流动", "https://api.siliconflow.cn/v1", Protocol.OPENAI),
        OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", Protocol.OPENAI),

        /** 用户自己填。 */
        CUSTOM("自定义", "", Protocol.OPENAI),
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
         * ## 为什么要判断 base 里有没有版本号
         *
         * 各家不统一：
         *
         * ```
         * OpenAI      base = https://api.openai.com/v1
         *              → https://api.openai.com/v1/chat/completions
         *
         * 智谱         base = https://open.bigmodel.cn/api/coding/paas/v4
         *              → https://open.bigmodel.cn/api/coding/paas/v4/chat/completions
         *              （**不能**再拼 /v1，否则 404）
         *
         * Anthropic   base = https://api.anthropic.com
         *              → https://api.anthropic.com/v1/messages
         * ```
         *
         * 判断依据：base 末尾是否已经有 `v数字` 段。
         * 有就当已含版本，没有才补。
         */
        fun endpointOf(baseUrl: String, protocol: Protocol): String {
            val base = baseUrl.trim().trimEnd('/')
            if (base.isBlank()) return ""

            val hasVersion = Regex("""/v\d+$""").containsMatchIn(base)

            return when (protocol) {
                Protocol.OPENAI -> {
                    val path = if (hasVersion) "chat/completions" else "v1/chat/completions"
                    "$base/$path"
                }
                Protocol.ANTHROPIC -> {
                    val path = if (hasVersion) "messages" else "v1/messages"
                    "$base/$path"
                }
            }
        }

        /**
         * 模型列表端点。
         *
         * 只对 OpenAI 兼容协议有意义 —— Anthropic 也有 `/v1/models`
         * 但返回格式不同，暂时不用。
         */
        fun modelsEndpointOf(baseUrl: String): String {
            val base = baseUrl.trim().trimEnd('/')
            if (base.isBlank()) return ""
            val hasVersion = Regex("""/v\d+$""").containsMatchIn(base)
            return if (hasVersion) "$base/models" else "$base/v1/models"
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
