package app.soplayer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * TMDB 客户端。
 *
 * ## 法律边界（别随手改）
 *
 * 《TMDB API Terms of Use》的要求，逐条对应到实现：
 *
 * | 条款 | 落地 |
 * |---|---|
 * | 必须署名 + 声明未获认可 | UI 层放声明，见 [ATTRIBUTION] |
 * | 缓存不得超 6 个月 | 调用方的缓存层负责，本类不缓存 |
 * | 禁止用于 AI/ML 训练 | 不喂给它任何训练用途 |
 * | 商业用途需单独协议 | 详见 TMDB 官方条款 |
 *
 * ## 语言感知：最容易踩的坑
 *
 * TMDB 的 `language` 参数**只影响返回的显示字段，不影响搜索匹配**。
 *
 * 具体表现：用 `language=zh-CN` 搜 `VisionQuest`，返回的 `name`
 * 是中文译名「幻影任务」—— 和文件名对不上。如果比对只看 `name`，
 * 会误判成「没搜到」，然后再去试别的语言，白跑一轮。
 *
 * 所以比对必须用 `original_title` / `original_name`（原文名）。
 * 本地化名只用于展示。
 *
 * ## 搜索策略：两轮，最多 2 次请求
 *
 * ```
 * 1. language=zh-CN   → 中文剧走这条
 * 2. language=en-US   → 英文剧、中文搜不到的走这条
 * ```
 *
 * 两轮都拿到结果时，按 `original_title` 与文件名的接近程度选。
 *
 * ## 两种凭证，一个入口（自动识别）
 *
 * TMDB 给两样东西，都能用来认证**同一个账号**，功能等价：
 *
 * | 名字 | 形态 | 认证方式 |
 * |---|---|---|
 * | API Key (v3 auth) | 32 位十六进制 | `?api_key=xxx` 查询参数 |
 * | API Read Access Token (v4) | `eyJ` 开头的 JWT | `Authorization: Bearer xxx` 头 |
 *
 * **不设两个输入框。** 两个框会让用户以为「两个都要填」，
 * 而实际上它们是二选一。用户手里通常只有其中一个 ——
 * TMDB 页面上 v4 token 更显眼，很多人复制的是它。
 *
 * 所以按前缀自动判断，用户粘哪个都行。
 *
 * 这两种方式都实测验证过（2026-11，同一个账号）：
 * v3 走查询参数、v4 走 Bearer 头，返回结果完全一致。
 */
class TmdbClient(
    /** v3 的 32 位十六进制 key，或 v4 的 `eyJ` 开头 token。两种都接受。 */
    credential: String,
    private val client: OkHttpClient = defaultClient(),
    /**
     * API 主机列表，按优先级排列。
     *
     * ## 为什么要多个（真机实测 2026-11）
     *
     * TMDB 有**两个官方域名**，国内可达性完全不同：
     *
     * | 域名 | 无代理实测 |
     * |---|---|
     * | `api.tmdb.org` | ✅ 200，1.1 秒 |
     * | `api.themoviedb.org` | ❌ 超时 15 秒 |
     *
     * 早先硬编码 `api.themoviedb.org` —— 关掉代理后整个刮削不可用。
     *
     * ## 降级策略
     *
     * 按顺序试，第一个成功的就用它，并**记住**（后续请求直接走它，
     * 不用每次都等超时）。失败的会被跳过，但不会永久拉黑 ——
     * 网络环境会变（开关代理），下次会话重新试。
     */
    hosts: List<String> = DEFAULT_HOSTS,
) {

    private val apiKey: String = credential.trim()

    /**
     * 候选主机。
     *
     * 用户可以通过 [ScrapeConfig.tmdbHost] 覆盖，比如填自己的反代。
     */
    private val candidateHosts: List<String> = hosts.ifEmpty { DEFAULT_HOSTS }

    /**
     * 当前选中的主机。null 表示还没试出来。
     *
     * 用 `@Volatile` 是因为它被多个协程读写（搜索是并发跑的），
     * 需要保证可见性。
     */
    @Volatile
    private var activeHost: String? = null

    /**
     * 是不是 v4 的 Bearer token。
     *
     * ## 为什么用前缀判断而不是长度
     *
     * JWT 是 `header.payload.signature` 三段 base64url，**长度可变**
     * （payload 里含账号 id、时间戳，长度不固定）。而 v3 key 的长度
     * 也不保证永远是 32 —— 用长度判断早晚出错。
     *
     * `eyJ` 是 base64url 编码的 `{"`（JWT header 的开头必然是
     * `{"alg":...`），这是 JWT 的稳定特征，不会误判。
     */
    private val isV4Token: Boolean = apiKey.startsWith("eyJ")

    /**
     * 构造一个带认证的请求。
     *
     * 两种凭证的认证位置**不同且互斥**：
     *   · v3 → 查询参数 `api_key`
     *   · v4 → 请求头 `Authorization: Bearer`
     *
     * 不能两个都加：v4 请求里带 `api_key` 参数不会报错，但 TMDB
     * 会按无效 key 处理，返回 401 —— 那种失败很难从错误信息里
     * 看出真实原因。
     */
    private fun buildRequest(urlBuilder: HttpUrl.Builder): Request {
        val url: HttpUrl
        val req = Request.Builder().header("Accept", "application/json")

        if (isV4Token) {
            url = urlBuilder.build()
            req.header("Authorization", "Bearer $apiKey")
        } else {
            url = urlBuilder.addQueryParameter("api_key", apiKey).build()
        }

        return req.url(url).get().build()
    }

    /**
     * 按候选顺序发请求，第一个成功的就用它。
     *
     * ## 为什么不只是「换个域名重试」
     *
     * 这个降级有两层意义：
     *
     * 1. **容错**：某个域名在当前网络下不通（DNS 污染、超时）
     * 2. **选优**：记住第一个成功的，后续请求直接走它，
     *    不用每次都先等 15 秒超时
     *
     * ## 失败的定义
     *
     * 只看「有没有拿到 HTTP 响应」：
     *   · 连不上 / 超时 / DNS 失败 → 换下一个域名
     *   · 拿到 401 / 404 这类**业务错误** → 不再换
     *     （换域名也一样，key 不对就是不对）
     *
     * @param pathBuilder 给定 host 后构造完整 URL
     * @param onBody 拿到成功响应后的解析
     */
    /**
     * 一次 TMDB 请求的失败分类。
     *
     * ## 为什么必须有（真机 bug 2026-12-12）
     *
     * 早先所有失败都归一成 `null`，上层（尤其 AI 工具层）只能说
     * 「TMDB 没有这个条目」或笼统失败。实测日志里唯一的 TMDB
     * 失败是一条 `HTTP 404 status_code=34` —— 这是 `DETAIL`
     * 用错了 mediaType 或 id，不是网络不可用。
     * 把 404、401、429、5xx、超时全压成 null，AI 只剩降级到
     * 自身知识编 tmdbId=0，于是多部片子全是「TMDB 不可用」。
     *
     * 分类后每一类走不同处理：
     *   · [NotFound]（404）→ 不重试、不熔断；DETAIL 层换 mediaType 再试
     *   · [Auth]（401/403）→ 不重试、不熔断（key 的问题，重试无用）
     *   · [RateLimited]（429）→ 尊重 Retry-After，退避后同 host 重试 1 次
     *   · [ServerError]（5xx）→ 同 host 重试 1 次，再换下一个 host
     *   · [Network]（超时/DNS/重置）→ 同 host 重试 1 次，再换下一个 host；
     *     全部 host 都网络失败才计入熔断
     *
     * 熔断只计 Network/ServerError 全失败，404/401 绝不进计数 ——
     * 否则一次错 id 就误判「TMDB 不可用」60 秒。
     */
    sealed interface FetchFailure {
        val host: String
        val elapsedMs: Long

        data class NotFound(
            override val host: String,
            override val elapsedMs: Long,
            val code: Int = 404,
        ) : FetchFailure

        data class Auth(
            override val host: String,
            override val elapsedMs: Long,
            val code: Int,
        ) : FetchFailure

        data class RateLimited(
            override val host: String,
            override val elapsedMs: Long,
            val retryAfterMs: Long,
        ) : FetchFailure

        data class ServerError(
            override val host: String,
            override val elapsedMs: Long,
            val code: Int,
        ) : FetchFailure

        data class Network(
            override val host: String,
            override val elapsedMs: Long,
            val message: String?,
        ) : FetchFailure

        /** 说人话版，给 AI 工具层和界面文案用。 */
        fun describe(): String = when (this) {
            is NotFound -> "TMDB 无此条目（HTTP $code，${elapsedMs}ms，$host）"
            is Auth -> "TMDB 凭证被拒（HTTP $code，${elapsedMs}ms，$host）"
            is RateLimited -> "TMDB 限流（429，${elapsedMs}ms，$host，建议 ${retryAfterMs}ms 后重试）"
            is ServerError -> "TMDB 服务端错误（HTTP $code，${elapsedMs}ms，$host）"
            is Network -> "TMDB 网络失败（${elapsedMs}ms，$host${if (message.isNullOrBlank()) "" else "：$message"}）"
        }

        /** 是否属于「网络真不通」，可以进熔断计数。 */
        val countsToBreaker: Boolean
            get() = this is Network || this is ServerError
    }

    /**
     * 最近一次 TMDB 失败的分类结果。
     *
     * 请求层已经把 null 的原因写进日志了，但上层（AI 工具回执、
     * 界面失败文案）拿不到 —— 它们只看到 null。
     * 存一份最近失败，供 [com.app.soplayer.ScrapeTools] 之类上层
     * 把「真不可用 / 只是 404 / key 被拒」写给 AI 和用户。
     *
     * 单请求内同步写入、调用后立刻读（同一协程链），不需要复杂同步；
     * 用 @Volatile 保证跨协程可见即可。
     */
    @Volatile
    var lastFailure: FetchFailure? = null
        private set

    private suspend fun <T> requestWithFallback(
        pathBuilder: (host: String) -> HttpUrl.Builder,
        onBody: (body: String) -> T,
    ): T? = withContext(Dispatchers.IO) {
        /*
         * 熔断：连续失败太多次就本轮直接放弃，不再逐个目录等超时。
         *
         * ## 为什么必须有（真机实测）
         *
         * 网络到不了 TMDB 时，每个目录都要走一遍「试两个域名」：
         * 第一个连接被拒很快，第二个**吃满 10 秒 connectTimeout**。
         * 19 个目录 = 3 分多钟白等，用户看到的是「卡在 15/19、识别 0 部」，
         * 最后还整个失败 —— 体验上就是「卡死」。
         *
         * 连续 3 次全域名网络失败，基本可以确定当前网络到不了 TMDB，
         * 再试只是继续浪费用户时间。直接返回 null 让上层降级
         * （按文件名识别 / 跳过），比干等有用。
         *
         * 注意：只有 Network/ServerError 全失败才熔断（见 [FetchFailure.countsToBreaker]）。
         * 404（错 id）和 401（key 问题）不进计数，否则一次业务错误就误熔断 60 秒，
         * 后面所有片子都被误报「TMDB 不可用」——这正是 2026-12-12 的 bug 现象。
         *
         * 冷却 60 秒：网络恢复（比如用户开了代理）后能自动重新尝试。
         */
        if (System.currentTimeMillis() < trippedUntil) {
            lastFailure = FetchFailure.Network(
                host = candidateHosts.firstOrNull().orEmpty(),
                elapsedMs = 0,
                message = "熔断冷却中（${(trippedUntil - System.currentTimeMillis()).coerceAtLeast(0)}ms）",
            )
            android.util.Log.w("Scrape", "TMDB 熔断中，跳过请求：${lastFailure?.describe()}")
            return@withContext null
        }

        /*
         * 主机顺序：当前选中的 → 其他候选，**跳过刚刚失败的**。
         *
         * ## 为什么要跳过刚失败的（真机实测）
         *
         * 本机网络下 `api.themoviedb.org` 完全不通（连 ping 都没响应），
         * 而 `api.tmdb.org` 正常（curl 0.8 秒拿到 401，说明链路通）。
         *
         * 但早先 `activeHost` 只在**成功**时更新 —— 不通的域名没有任何
         * 记忆，于是每个目录都要重新试它一次、吃满连接超时。
         * 19 个目录就是白等一两分钟，表现成「卡在 15/19、识别 0 部」。
         *
         * 记下「这个 host 刚刚失败」，冷却期内直接跳过它。
         */
        val now = System.currentTimeMillis()
        val current = activeHost
        val ordered = if (current != null) {
            listOf(current) + candidateHosts.filter { it != current }
        } else {
            candidateHosts
        }
        val order = ordered.filter { host ->
            val until = synchronized(breakerLock) { hostDownUntil[host] } ?: 0L
            now >= until
        }.ifEmpty {
            /* 全都在冷却里 → 还是试一遍，别把用户彻底卡死 */
            ordered
        }

        var lastNetFailure: FetchFailure? = null

        for (host in order) {
            var attempt = 0
            while (attempt < MAX_ATTEMPTS_PER_HOST) {
                attempt++
                val startedAt = System.currentTimeMillis()
                try {
                    val req = buildRequest(pathBuilder(host))
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        val elapsed = System.currentTimeMillis() - startedAt

                        if (resp.isSuccessful) {
                            activeHost = host
                            /* 成功了 → 清掉失败计数，历史抖动不该累积成误熔断 */
                            synchronized(breakerLock) { consecutiveFailures = 0 }
                            lastFailure = null
                            android.util.Log.d(
                                "Scrape",
                                "TMDB $host HTTP ${resp.code} ${elapsed}ms attempt=$attempt",
                            )
                            return@withContext onBody(body)
                        }

                        val failure: FetchFailure = when {
                            resp.code == 404 -> FetchFailure.NotFound(host, elapsed, resp.code)
                            resp.code == 401 || resp.code == 403 ->
                                FetchFailure.Auth(host, elapsed, resp.code)
                            resp.code == 429 -> FetchFailure.RateLimited(
                                host, elapsed,
                                retryAfterMs = parseRetryAfterMs(resp.header("Retry-After")),
                            )
                            resp.code >= 500 -> FetchFailure.ServerError(host, elapsed, resp.code)
                            else -> FetchFailure.ServerError(host, elapsed, resp.code)
                        }
                        lastFailure = failure
                        android.util.Log.w(
                            "Scrape",
                            "TMDB $host 返回 HTTP ${resp.code} ${elapsed}ms attempt=$attempt/" +
                                "$MAX_ATTEMPTS_PER_HOST：${body.take(120)}",
                        )

                        when (failure) {
                            is FetchFailure.NotFound, is FetchFailure.Auth -> {
                                // 业务错误：换域名/同域名重试都是同样的错，直接结束。
                                // 清空失败计数不更新（不进熔断），只把分类留给上层。
                                return@withContext null
                            }
                            is FetchFailure.RateLimited -> {
                                if (attempt < MAX_ATTEMPTS_PER_HOST) {
                                    val wait = failure.retryAfterMs.coerceIn(300L, 5_000L)
                                    android.util.Log.w("Scrape", "TMDB $host 限流，退避 ${wait}ms 后重试")
                                    kotlinx.coroutines.delay(wait)
                                    continue
                                }
                                lastNetFailure = failure
                                break
                            }
                            is FetchFailure.ServerError -> {
                                if (attempt < MAX_ATTEMPTS_PER_HOST) {
                                    android.util.Log.w("Scrape", "TMDB $host HTTP ${failure.code}，退避重试")
                                    kotlinx.coroutines.delay(500L)
                                    continue
                                }
                                lastNetFailure = failure
                                break
                            }
                            is FetchFailure.Network -> {
                                // 走不到这里（网络异常在 catch），占位防穷举告警
                                lastNetFailure = failure
                                break
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val elapsed = System.currentTimeMillis() - startedAt
                    val failure = FetchFailure.Network(host, elapsed, e.message)
                    lastFailure = failure
                    lastNetFailure = failure
                    /*
                     * 网络层失败（DNS / 超时 / 连接重置）→ 本轮先记下原因；
                     * 同 host 还能重试就重试，试完再记「暂时不通」并换下一个。
                     */
                    android.util.Log.w(
                        "Scrape",
                        "TMDB $host 不可达 ${elapsed}ms attempt=$attempt/$MAX_ATTEMPTS_PER_HOST：${e.message}",
                    )
                    if (attempt < MAX_ATTEMPTS_PER_HOST) {
                        kotlinx.coroutines.delay(400L)
                        continue
                    }
                    synchronized(breakerLock) {
                        hostDownUntil[host] = System.currentTimeMillis() + HOST_DOWN_COOLDOWN_MS
                    }
                    break
                }
            }
        }

        /*
         * 所有域名都失败 → 按分类决定是否熔断。
         *
         * 只有 Network/ServerError 全失败才进熔断计数；
         * 404/401 已在上面提前 return，不会走到这里。
         *
         * 用 synchronized 是因为扫描是多协程并发的，
         * 计数不能丢（丢了熔断就不生效，又变成逐个等超时）。
         */
        val netFailure = lastNetFailure
        if (netFailure != null && netFailure.countsToBreaker) {
            lastFailure = netFailure
            synchronized(breakerLock) {
                consecutiveFailures++
                if (consecutiveFailures >= BREAKER_THRESHOLD) {
                    trippedUntil = System.currentTimeMillis() + BREAKER_COOLDOWN_MS
                    consecutiveFailures = 0
                    android.util.Log.w(
                        "Scrape",
                        "TMDB 连续 $BREAKER_THRESHOLD 次全部域名网络失败，熔断 ${BREAKER_COOLDOWN_MS / 1000} 秒",
                    )
                }
            }
        }
        null
    }

    /** 解析 `Retry-After`（秒数或 HTTP 日期；只认秒数，日期按默认 1s）。 */
    private fun parseRetryAfterMs(header: String?): Long {
        val seconds = header?.trim()?.toLongOrNull() ?: return 1_000L
        return (seconds * 1000L).coerceIn(300L, 5_000L)
    }

    /** 熔断状态：连续失败次数与冷却截止时刻。 */
    private var consecutiveFailures = 0
    private var trippedUntil = 0L

    /**
     * 单个 host 的「暂时别用」截止时刻。
     *
     * 和整轮熔断不同：熔断是「全都到不了」的兜底；
     * 这里是「这个域名不通、那个域名还行」的精细跳过。
     * 真机就是这种情况 —— themoviedb.org 不通，tmdb.org 正常。
     */
    private val hostDownUntil = HashMap<String, Long>()
    private val breakerLock = Any()

    /** 本轮是否处于熔断中（供上层决定要不要跳过识别）。 */
    fun isTmdbUnreachable(): Boolean = System.currentTimeMillis() < trippedUntil

    // ============================================================ 数据模型

    /**
     * 一个候选条目。
     *
     * 字段刻意精简 —— 只要匹配用得上的。海报、简介这些属于
     * 「详情」接口，不在搜索结果里拿。
     */
    data class Candidate(
        val id: Int,
        /** 按请求语言本地化的名字。展示用。 */
        val localizedName: String,
        /** 原文名。**比对用这个**。 */
        val originalName: String,
        /** 2 = 电影，3 = 剧集 */
        val mediaType: Int,
        val year: Int?,
        /** 热度。多个候选分数接近时用来打破平局。 */
        val popularity: Double,
        /**
         * 类型 id 列表。来自搜索响应的 `genre_ids`。
         *
         * ## 为什么搜索也要它（Master 要的「类型精确到综艺」）
         *
         * 搜索结果里综艺和剧集的 mediaType 都是 3，光看 mediaType
         * 分不出来 —— 「披荆斩棘」在搜索列表里会显示成「剧集」。
         *
         * 实测 TMDB 搜索响应带 `genre_ids`：
         * ```
         * 披荆斩棘   genre_ids=[10764]        ← 真人秀
         * 凡人修仙传 genre_ids=[16, 10759]    ← 动画
         * ```
         * 所以不额外发请求就能标对。
         */
        val genreIds: List<Int> = emptyList(),
        /**
         * 海报路径。搜索响应自带 `poster_path`，存下来给手动认领面板
         * 直接显示缩略图 —— 用户靠海报一眼认出「我要的是 2026 电影版
         * 还是 1997 剧集版」，不用等进详情。
         */
        val posterPath: String? = null,
    ) {
        val isTv: Boolean get() = mediaType == 3

        /**
         * 是不是综艺（真人秀）。
         *
         * 判据和 [Detail.isVariety] 一致：genre 含 10764。
         * 搜索响应没有 `type` 字段，只有 genre —— 够用了。
         */
        val isVariety: Boolean get() = isTv && GENRE_REALITY in genreIds

        /** 展示用的类型文案：综艺 / 电影 / 剧集。 */
        val typeLabel: String
            get() = when {
                !isTv -> "电影"
                isVariety -> "综艺"
                else -> "剧集"
            }
    }

    /**
     * 一次搜索的结果。
     *
     * @param candidates 已按匹配分数从高到低排序
     * @param scored     带分数的候选（内部用）
     */
    data class SearchResult(
        val candidates: List<Candidate>,
        val query: String,
        val language: String,
    ) {
        val best: Candidate? get() = candidates.firstOrNull()
        val isEmpty: Boolean get() = candidates.isEmpty()
    }

    // ============================================================ 搜索

    /**
     * 搜索剧集。
     *
     * @param query 候选片名（来自 [NameParser] 的某个 candidate）
     * @param year  文件名里解析出的年份，用于消歧
     */
    suspend fun searchTv(query: String, year: Int? = null): List<Candidate> =
        search(query, tv = true, year = year)

    /** 搜索电影。 */
    suspend fun searchMovie(query: String, year: Int? = null): List<Candidate> =
        search(query, tv = false, year = year)

    /**
     * 两轮语言搜索，返回合并后的结果。
     *
     * ## 为什么合并而不是「先中文，空了才试英文」
     *
     * 有些英文剧在 zh-CN 下也能搜到（返回中文译名），但
     * `original_name` 和文件名完全一致 —— 这种情况中文那轮就够了。
     *
     * 但有些剧中文译名和原名差太远，中文那轮虽然返回了结果，
     * 却排不到前面。所以两轮都跑，按 `original_name` 相似度统一排序，
     * 谁更像谁在前。
     *
     * 代价是最多 2 次请求。相比每集都重新搜（24 集 × 2 = 48 次），
     * 这点开销不算什么 —— 而且调用方缓存后一次目录只跑一次。
     */
    suspend fun searchBothLanguages(
        query: String,
        tv: Boolean,
        year: Int? = null,
    ): List<Candidate> {
        /*
         * 两轮搜索都用 runCatching 兜住。
         *
         * ## 为什么这里必须留日志（踩过）
         *
         * 早先只有 `runCatching { ... }.getOrDefault(emptyList())` ——
         * 异常被吞得干干净净。真机上表现为「搜索返回 0 条」，
         * 完全看不出是网络问题、key 问题还是 JSON 解析问题。
         *
         * 排查时我在上层加了探针，但上层只能看到「0 条」，
         * 看不到原因 —— 白花了两轮编译装机。
         *
         * 所以失败必须留痕，哪怕调用方不关心。
         */
        val zh = try {
            search(query, tv, year, language = "zh-CN")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Scrape", "TMDB zh-CN 搜索「$query」失败：${e.message}")
            emptyList()
        }

        val en = try {
            search(query, tv, year, language = "en-US")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Scrape", "TMDB en-US 搜索「$query」失败：${e.message}")
            emptyList()
        }

        /*
         * 按 id 去重：同一条目在两轮里都会返回，但 localizedName 不同。
         * 保留先出现的那份（中文轮的，名字更适合展示）。
         */
        val seen = HashSet<Int>()
        val merged = ArrayList<Candidate>(zh.size + en.size)
        for (c in zh + en) {
            if (seen.add(c.id)) merged.add(c)
        }
        return merged
    }

    private suspend fun search(
        query: String,
        tv: Boolean,
        year: Int?,
        language: String = "zh-CN",
    ): List<Candidate> {
        val found = requestWithFallback(
            pathBuilder = { host ->
                HttpUrl.Builder()
                    .scheme("https")
                    .host(host)
                    .addPathSegment("3")
                    .addPathSegment("search")
                    .addPathSegment(if (tv) "tv" else "movie")
                    .addQueryParameter("query", query)
                    .addQueryParameter("language", language)
                    .addQueryParameter("include_adult", "false")
                    .apply {
                        if (year != null) {
                            // 剧集用 first_air_date_year，电影用 year —— TMDB 的两个接口
                            // 参数名不一样，混用会静默失效（不报错，只是筛不掉）
                            if (tv) addQueryParameter("first_air_date_year", year.toString())
                            else addQueryParameter("year", year.toString())
                        }
                    }
            },
            onBody = { body -> parseSearch(body, if (tv) 3 else 2) },
        )

        /*
         * 全都不通时返回空列表而不是抛异常。
         *
         * 调用方（刮削降级链）本来就把「搜不到」和「网络挂了」
         * 当成同一件事处理 —— 都是「这一级没结果，往下走」。
         */
        return found ?: emptyList()
    }

    /**
     * 解析搜索结果。
     *
     * 单独抽出来是为了能喂固定 JSON 做单测 —— 不用真打网络。
     */
    internal fun parseSearch(json: String, mediaType: Int): List<Candidate> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return emptyList()
        }

        val arr = root.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<Candidate>(arr.length())

        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optInt("id", 0)
            if (id == 0) continue

            // 剧集用 name/first_air_date，电影用 title/release_date
            val localized = if (mediaType == 3) {
                o.optString("name")
            } else {
                o.optString("title")
            }
            val original = if (mediaType == 3) {
                o.optString("original_name").ifEmpty { localized }
            } else {
                o.optString("original_title").ifEmpty { localized }
            }
            if (localized.isEmpty() && original.isEmpty()) continue

            val dateStr = if (mediaType == 3) {
                o.optString("first_air_date")
            } else {
                o.optString("release_date")
            }

            out.add(
                Candidate(
                    id = id,
                    localizedName = localized,
                    originalName = original,
                    mediaType = mediaType,
                    year = parseYear(dateStr),
                    popularity = o.optDouble("popularity", 0.0),
                    /*
                     * genre_ids 用来区分综艺和剧集。
                     *
                     * 两者 mediaType 都是 3，只看它就分不出来 ——
                     * 「披荆斩棘」会显示成「剧集」。实测搜索响应
                     * 带 genre_ids=[10764]，不额外发请求就能标对。
                     */
                    posterPath = o.optString("poster_path").takeIf { it.isNotBlank() },
                    genreIds = buildList {
                        o.optJSONArray("genre_ids")?.let { g ->
                            for (j in 0 until g.length()) {
                                val v = g.optInt(j, 0)
                                if (v > 0) add(v)
                            }
                        }
                    },
                )
            )
        }

        return out
    }

    private fun parseYear(date: String): Int? {
        if (date.length < 4) return null
        return date.substring(0, 4).toIntOrNull()
    }

    // ============================================================ 打分

    /**
     * 给候选打分，用于从多个同名条目里挑最可能的。
     *
     * ## 评分维度
     *
     * | 维度 | 分数 | 理由 |
     * |---|---|---|
     * | 原文名与查询串完全相同 | +100 | 最强信号 |
     * | 原文名忽略大小写/空格后相同 | +90 | |
     * | 原文名互含 | +50 | `让子弹飞` vs `让子弹飞一会儿` |
     * | 年份命中 | +40 | 几乎一锤定音 |
     * | 年份差 1 年 | +20 | 跨年上映很正常 |
     * | 热度归一化 | +0~10 | 只在分数接近时打破平局 |
     * | 类型不符 | 直接排除 | 调用方指定要 tv 还是 movie |
     *
     * ## 为什么热度只占这么点
     *
     * 热度高的往往是新片/大片。如果给它高权重，搜「Crash」时
     * 热门的 2004 版会压倒用户真正要的 1996 版。热度只该在
     * 其他信号完全相同时起作用。
     */
    fun score(query: String, year: Int?, c: Candidate): Double {
        var s = 0.0

        val q = normalizeForCompare(query)
        val orig = normalizeForCompare(c.originalName)
        val local = normalizeForCompare(c.localizedName)

        // 名字匹配：原文名优先（这是语言感知的核心）
        when {
            orig == q -> s += 100
            local == q -> s += 95
            orig.contains(q) || q.contains(orig) -> s += 50
            local.contains(q) || q.contains(local) -> s += 45
        }

        // 年份
        if (year != null && c.year != null) {
            val diff = kotlin.math.abs(year - c.year)
            s += when {
                diff == 0 -> 40.0
                diff <= 1 -> 20.0
                // 差 2 年以上基本可以认为不是同一部
                else -> -30.0
            }
        }

        // 热度（归一化到 0~10），只在其他信号相同时起作用
        s += (c.popularity.coerceIn(0.0, 1000.0) / 100.0).coerceAtMost(10.0)

        return s
    }

    /**
     * 归一化用于比较。
     *
     * 只做**最小必要**的处理：小写、去空格、去常见标点。
     * 不做同义词、不做繁简转换 —— 那些属于「猜测」，一旦猜错
     * 反而把正确的候选排下去。
     */
    private fun normalizeForCompare(s: String): String {
        return s.lowercase()
            .replace(Regex("""[\s._\-:：·，,。！!？?'"（）()\[\]【】]"""), "")
    }

    /**
     * 排序并返回最佳候选。
     */
    fun rank(query: String, year: Int?, candidates: List<Candidate>): List<Candidate> {
        return candidates.sortedByDescending { score(query, year, it) }
    }

    // ============================================================ 详情

    /**
     * 剧集详情里的季列表。
     *
     * 用 `/tv/{id}` 而不是 `/tv/{id}/season/{n}` —— 前者一次拿到
     * 所有季的概要，够用来判断「有没有这一季」。
     */
    suspend fun tvSeasons(tvId: Int, language: String = "zh-CN"): List<SeasonInfo> =
        requestWithFallback(
            pathBuilder = { host ->
                HttpUrl.Builder()
                    .scheme("https")
                    .host(host)
                    .addPathSegment("3")
                    .addPathSegment("tv")
                    .addPathSegment(tvId.toString())
                    .addQueryParameter("language", language)
            },
            onBody = { body -> parseSeasons(body) },
        ) ?: emptyList()

    /**
     * 一季的概要。
     *
     * @param airDate 首播日期（`yyyy-MM-dd`）。按年份匹配季号要用它 ——
     *        综艺的季名常是「2025」而不是「第 5 季」，但 air_date 一定对。
     */
    data class SeasonInfo(
        val number: Int,
        val episodeCount: Int,
        val name: String,
        val airDate: String? = null,
    )

    /**
     * 按年份找季号。
     *
     * ## 为什么需要（真机：披荆斩棘2025 显示成第 1 季）
     *
     * 综艺的季在 TMDB 里是这样：
     *
     * ```
     * S1  第 1 季   2021-08-12
     * S5  2025     2025-08-08     ← 用户手里这个
     * S6  2026     2026-08-15
     * ```
     *
     * 目录名「披荆斩棘2025」里的年份是 2025，但原代码一律当第 1 季，
     * 结果 2025 那季被标成第 1 季 —— 用户看到的季号是错的。
     *
     * 判据优先级：
     * 1. 季名里含年份（`2025` 季名就叫 2025）
     * 2. 首播日期年份
     *
     * @return 匹配到的季号；找不到返回 null（调用方退回默认季）
     */
    fun seasonOfYear(seasons: List<SeasonInfo>, year: Int): Int? {
        if (year <= 0) return null
        // ① 季名就是年份（综艺最常见）
        seasons.firstOrNull { it.name.trim() == year.toString() }?.let { return it.number }
        // ② 季名含年份
        seasons.firstOrNull { it.name.contains(year.toString()) }?.let { return it.number }
        // ③ 首播日期年份
        seasons.firstOrNull { it.airDate?.startsWith(year.toString()) == true }?.let { return it.number }
        return null
    }
    // ============================================================ 单季集列表

    /**
     * 一集的概要。
     *
     * AI 用它验证「第 5 集到底存不存在」「这一集的标题和文件名对得上吗」。
     */
    data class EpisodeInfo(
        val number: Int,
        val name: String,
        val overview: String,
        val airDate: String?,
        val runtime: Int?,
        /** 该集剧照的相对路径。选集格子上用。 */
        val stillPath: String? = null,
    ) {
        val stillUrl: String? get() = stillPath?.let { "$IMG_STILL$it" }
    }

    /**
     * 某一季的全部集。
     *
     * ## 为什么 AI 需要它
     *
     * AI 的知识有截止时间。2026 年的《幻视任务》它可能完全不知道，
     * 但它可以：
     *
     * ```
     * 1. 搜 TMDB → 拿到 tvId=213375、共 8 集
     * 2. 拉第 1 季的集列表 → 确认第 1~8 集的标题
     * 3. 拿文件名里的 "No.Strings" 去比对 → 确认是第 1 集
     * ```
     *
     * 有了这个接口，AI 能**自己验证**而不是凭记忆猜。
     */
    suspend fun seasonEpisodes(
        tvId: Int,
        seasonNumber: Int,
        language: String = "zh-CN",
    ): List<EpisodeInfo> = requestWithFallback(
        pathBuilder = { host ->
            HttpUrl.Builder()
                .scheme("https")
                .host(host)
                .addPathSegment("3")
                .addPathSegment("tv")
                .addPathSegment(tvId.toString())
                .addPathSegment("season")
                .addPathSegment(seasonNumber.toString())
                .addQueryParameter("language", language)
        },
        onBody = { body -> parseEpisodes(body) },
    ) ?: emptyList()

    internal fun parseEpisodes(json: String): List<EpisodeInfo> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return emptyList()
        }
        val arr = root.optJSONArray("episodes") ?: return emptyList()
        val out = ArrayList<EpisodeInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val n = o.optInt("episode_number", -1)
            if (n < 0) continue
            out.add(
                EpisodeInfo(
                    number = n,
                    name = o.optString("name"),
                    overview = o.optString("overview"),
                    airDate = o.optString("air_date").takeIf { it.isNotBlank() },
                    runtime = o.optInt("runtime", 0).takeIf { it > 0 },
                    stillPath = o.optString("still_path").takeIf { it.isNotBlank() },
                )
            )
        }
        return out
    }

    internal fun parseSeasons(json: String): List<SeasonInfo> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return emptyList()
        }
        val arr = root.optJSONArray("seasons") ?: return emptyList()
        val out = ArrayList<SeasonInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val n = o.optInt("season_number", -1)
            if (n < 0) continue
            out.add(
                SeasonInfo(
                    number = n,
                    episodeCount = o.optInt("episode_count", 0),
                    name = o.optString("name"),
                    // 按年份匹配季号要用它（综艺季名是「2025」不是「第5季」）
                    airDate = o.optString("air_date").takeIf { it.isNotBlank() },
                )
            )
        }
        return out
    }

    // ============================================================ 详情

    /**
     * 详情里的骨架字段。
     *
     * 只取聚合页和详情页真正要显示的 —— 海报、简介、评分、时长。
     * 演职员、关键词、相似推荐这些等真要用时再加。
     *
     * @param posterPath TMDB 的相对路径（`/abc.jpg`），要自己拼 CDN 前缀。
     *        null 表示该条目没海报 —— 聚合页要能优雅处理这种情况
     * @param runtime 电影是时长（分钟）；剧集是**单集平均时长**
     */
    data class Detail(
        val id: Int,
        val mediaType: Int,
        val title: String,
        val originalTitle: String,
        val year: Int?,
        val overview: String,
        val posterPath: String?,
        val backdropPath: String?,
        val voteAverage: Double,
        val runtime: Int?,
        val episodeCount: Int?,
        val seasonCount: Int?,
        /**
         * TMDB 的 `type` 字段。综艺是 `Reality`（强标记）。
         * 电影没有这个字段，剧集才有。
         */
        val showType: String? = null,
        /**
         * 类型 id。10764 = 真人秀/综艺。
         *
         * 和 [showType] 一起判断综艺：任一命中即算。
         * 国产综艺 TMDB 未必标 type=Reality，但 genre 通常有 10764。
         */
        val genreIds: List<Int> = emptyList(),
        /**
         * 头图候选（海报 + 横版大图），详情页顶部 3 张轮换用。
         *
         * 来自 `append_to_response=images`。TMDB 一部片常有上百张，
         * 这里只留投票最高的前几张（见 parseDetail），控制体积。
         *
         * 顺序：backdrop 优先（横图铺头图不变形），海报兜底。
         */
        val galleryPaths: List<String> = emptyList(),
        /**
         * 演职员（取前若干）。来自 `append_to_response=credits`。
         *
         * 只存头像路径 + 名字 + 角色 —— 详情页要的就是这些，
         * 存整个 credits 响应会把几百 KB 塞进绑定缓存。
         */
        val cast: List<CastInfo> = emptyList(),
        /**
         * 导演（credits.crew 里 job=Director 的第一个）。
         *
         * 手动认领面板用它区分同名作品 —— 用户一看导演就知道
         * 哪个是 2026 电影版、哪个是 1997 剧集版。
         */
        val director: String? = null,
    ) {
        // 海报墙格子小，w500 够；头图铺满屏宽，必须 w1280
        val posterUrl: String? get() = posterPath?.let { "$IMG_POSTER$it" }
        val backdropUrl: String? get() = backdropPath?.let { "$IMG_BACKDROP$it" }

        /** 头图完整 URL（w1280，匹配详情页 320dp 高的显示区域）。 */
        val galleryUrls: List<String> get() = galleryPaths.mapNotNull { path ->
            path.takeIf { it.isNotBlank() }?.let { "$IMG_BACKDROP$it" }
        }

        /** 是不是综艺（真人秀）。 */
        val isVariety: Boolean
            get() = showType.equals("Reality", true) || GENRE_REALITY in genreIds
    }

    /** 演职员摘要（头像 + 名字 + 角色）。 */
    data class CastInfo(
        val id: Int,
        val name: String,
        val character: String,
        /** TMDB 头像相对路径。 */
        val profilePath: String?,
    ) {
        val avatarUrl: String? get() = profilePath?.let { "$IMG_AVATAR$it" }
        val profileUrl: String get() = "https://www.themoviedb.org/person/$id"
    }

    /**
     * 请求一条详情。
     *
     * 剧集的集数在 `/tv/{id}` 主响应里（搜索结果里没有）。
     *
     * ## 为什么一次 append 两样（而不是详情页再发请求）
     *
     * `images` 和 `credits` 详情页都要用。分开请求 = 每部片多两次
     * 往返，而 append 只是让主响应大一点 —— 一次拿全，零额外请求。
     *
     * `include_image_language` 必须显式带上：TMDB 默认只回英文和
     * 无语言图，国产片的中文海报会被漏掉（实测凡人修仙传 150 张
     * 海报里最好的几张都是 zh）。
     */
    suspend fun detail(
        id: Int,
        mediaType: Int,
        language: String = "zh-CN",
    ): Detail? {
        /*
         * 先按传入的 mediaType 请求；404 时换另一种 type 再试一次。
         *
         * ## 为什么必须换（真机 bug 2026-12-12）
         *
         * AI 经常把 2（电影）/3（剧集）说反，或者 SEARCH 返回的
         * mediaType 与 DETAIL 期望的对不上。TMDB 对错误组合直接
         * 回 404 `status_code=34`。早先代码把 404 一律当「不可用」，
         * AI 只能降级用自身知识编 tmdbId=0，多部片子全变未验证。
         *
         * 换 type 只多一次请求，就能分清「type 说错了」和
         * 「这个 id 真不存在」。
         */
        return detailOnce(id, mediaType, language)
            ?: detailOnce(id, if (mediaType == 3) 2 else 3, language)
    }

    /** 只用当前协程上下文发一次 DETAIL（不换 type）。 */
    private suspend fun detailOnce(
        id: Int,
        mediaType: Int,
        language: String,
    ): Detail? = requestWithFallback(
        pathBuilder = { host ->
            HttpUrl.Builder()
                .scheme("https")
                .host(host)
                .addPathSegment("3")
                .addPathSegment(if (mediaType == 3) "tv" else "movie")
                .addPathSegment(id.toString())
                .addQueryParameter("language", language)
                .addQueryParameter("append_to_response", "images,credits")
                .addQueryParameter("include_image_language", "zh,en,null")
        },
        onBody = { body -> parseDetail(body, mediaType) },
    )

    internal fun parseDetail(json: String, mediaType: Int): Detail? {
        val o = try {
            JSONObject(json)
        } catch (e: Exception) {
            return null
        }
        val id = o.optInt("id", 0)
        if (id == 0) return null

        val isTv = mediaType == 3
        val title = if (isTv) o.optString("name") else o.optString("title")
        val original = if (isTv) {
            o.optString("original_name").ifEmpty { title }
        } else {
            o.optString("original_title").ifEmpty { title }
        }
        val dateStr = if (isTv) {
            o.optString("first_air_date")
        } else {
            o.optString("release_date")
        }

        return Detail(
            id = id,
            mediaType = mediaType,
            title = title,
            originalTitle = original,
            year = if (dateStr.length >= 4) dateStr.substring(0, 4).toIntOrNull() else null,
            overview = o.optString("overview"),
            // 空串要归成 null —— optString 对 null 返回 ""
            posterPath = o.optString("poster_path").takeIf { it.isNotBlank() },
            backdropPath = o.optString("backdrop_path").takeIf { it.isNotBlank() },
            voteAverage = o.optDouble("vote_average", 0.0),
            /*
             * 电影用 `runtime`，剧集用 `episode_run_time`（数组取第一个）。
             * 剧集这个字段经常是空数组 —— 那就给 null，
             * 别编个默认值：界面上不显示比显示「0 分钟」强。
             */
            runtime = if (isTv) {
                o.optJSONArray("episode_run_time")
                    ?.takeIf { it.length() > 0 }
                    ?.optInt(0, 0)
                    ?.takeIf { it > 0 }
            } else {
                o.optInt("runtime", 0).takeIf { it > 0 }
            },
            episodeCount = o.optInt("number_of_episodes", 0).takeIf { it > 0 },
            seasonCount = if (isTv) {
                o.optInt("number_of_seasons", 0).takeIf { it > 0 }
            } else {
                null
            },
            // 综艺识别：type=Reality 或 genre 含 10764
            showType = o.optString("type").takeIf { it.isNotBlank() },
            genreIds = buildList {
                o.optJSONArray("genres")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.optInt("id", 0)?.let { if (it > 0) add(it) }
                    }
                }
            },
            // 头图候选 + 演职员：主响应里 append 带回来的，零额外请求
            galleryPaths = parseGallery(o.optJSONObject("images")),
            cast = parseCast(o.optJSONObject("credits")),
            director = parseDirector(o.optJSONObject("credits")),
        )
    }

    /**
     * 从 images 里挑头图候选。
     *
     * ## 为什么最多 3 张（不是全部 150 张）
     *
     * TMDB 一部片常有上百张海报/横图，全存进 Meta 会让缓存膨胀几十倍，
     * 而详情页只需要 3 张轮换。按社区投票降序取，横图优先（铺头图
     * 不变形），横图不够再用海报补，最后加主 poster/backdrop 保底。
     */
    private fun parseGallery(images: JSONObject?): List<String> {
        if (images == null) return emptyList()
        fun pathsOf(key: String): List<String> {
            val arr = images.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { o ->
                    val path = o.optString("file_path")
                    val votes = o.optInt("vote_count", 0)
                    path.takeIf { it.isNotBlank() }?.let { votes to it }
                }
            }.sortedByDescending { it.first }.map { it.second }
        }

        val backdrops = pathsOf("backdrops")
        val posters = pathsOf("posters")
        return (backdrops + posters).distinct().take(GALLERY_SIZE)
    }

    /** 演职员：按 TMDB 给的顺序（主角在前），取前若干。 */
    private fun parseCast(credits: JSONObject?): List<CastInfo> {
        val arr = credits?.optJSONArray("cast") ?: return emptyList()
        return (0 until minOf(arr.length(), CAST_SIZE)).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = o.optString("name")
            if (name.isBlank()) return@mapNotNull null
            CastInfo(
                id = o.optInt("id", 0),
                name = name,
                character = o.optString("character").ifBlank {
                    o.optString("known_for_department")
                },
                profilePath = o.optString("profile_path").takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * 导演：credits.crew 里 job=Director 的第一个。
     *
     * 剧集可能没有 crew（TMDB 电视剧详情常常不给），返回 null，
     * 面板上就不显示「导演」这一行 —— 不编造。
     */
    private fun parseDirector(credits: JSONObject?): String? {
        val arr = credits?.optJSONArray("crew") ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (!o.optString("job").equals("Director", true)) continue
            val name = o.optString("name")
            if (name.isNotBlank()) return name
        }
        return null
    }

    // ============================================================ 公司

    companion object {
        /** TMDB genre id：真人秀/综艺。 */
        /**
         * TMDB genre id：真人秀/综艺。
         *
         * internal 而不是 private：`Candidate.isVariety` 也要用它 ——
         * 搜索结果的类型标签得靠它区分综艺和剧集。
         */
        internal const val GENRE_REALITY = 10764

        /** 详情页头图轮换张数。 */
        private const val GALLERY_SIZE = 3

        /**
         * 演职员头像列表最多存几个。
         *
         * 从 12 放宽到 20：真机实测凡人修仙传 TMDB 有 34 人，
         * 12 个截断得太多；而横滑列表本来就该让人多划几个。
         * 20 是「够看又不撑爆缓存」的折中 —— 每条只存 id/名字/
         * 角色/头像路径四个字段，20 条也就几 KB。
         */
        private const val CAST_SIZE = 20

        /**
         * 默认 API 主机，按优先级排列。
         *
         * ## 顺序为什么是这个（2026-11 真机实测，无代理）
         *
         * | 域名 | 结果 |
         * |---|---|
         * | `api.tmdb.org` | ✅ 200，1.1 秒 |
         * | `api.themoviedb.org` | ❌ 超时 15 秒 |
         *
         * `api.tmdb.org` 是 TMDB 的**官方域名之一**，返回的数据和
         * `api.themoviedb.org` 完全一样 —— 不是第三方镜像，
         * 所以不存在「镜像数据过期」的风险。
         *
         * 国内无代理时只有前者通，所以它排第一。
         * 后者留作备选：有代理的环境下两者都通。
         *
         * 实测命令（手机直连，无代理）：
         * ```
         * curl -s -o /dev/null -w '%{http_code} %{time_total}s' \
         *   'https://api.tmdb.org/3/movie/14161?api_key=...'
         * → 200 1.104419s
         * ```
         */
        val DEFAULT_HOSTS = listOf(
            "api.tmdb.org",
            "api.themoviedb.org",
        )

        /**
         * 连续几次「全部域名都失败」后熔断。
         *
         * 3 次足够判定「当前网络到不了 TMDB」——单次抖动不该熔断，
         * 但连着 3 次两个域名都不通，再试就是纯浪费用户时间。
         */
        private const val BREAKER_THRESHOLD = 3

        /**
         * 单个 host 上最多试几次（含首次）。
         *
         * 只对 429/5xx/网络异常重试；404/401 立刻结束不重试。
         * 2 次意味着「抖一下还能救回来」，再多只会把一轮刮削拖慢。
         */
        private const val MAX_ATTEMPTS_PER_HOST = 2

        /**
         * 熔断冷却时长。
         *
         * 60 秒：用户中途开代理 / 换网络后，最多等一分钟就能自动恢复，
         * 不用重启 App。太短则熔断没意义（又变成反复等超时）。
         */
        private const val BREAKER_COOLDOWN_MS = 60_000L

        /**
         * 单个域名失败后，多久内不再尝试它。
         *
         * 5 分钟：足够覆盖一轮刮削，又不会久到「网络其实已经恢复、
         * App 还在用旧判断」。比整轮熔断的 60 秒长，因为单域名不通
         * 通常是持续性的（DNS 污染 / 运营商拦截），不是瞬时抖动。
         */
        private const val HOST_DOWN_COOLDOWN_MS = 5 * 60_000L

        /*
         * TMDB 图片尺寸按用途分级。
         *
         * 之前所有图一律 w500，结果详情页 320dp 高的头图拿到的是
         * 500x281 —— 铺在 1280px 宽的屏幕上放大近 3 倍，糊得明显。
         *
         * 真机实测「流氓读书会」头图各档位字节数：
         *   w500     46 KB   500x281   ← 原来用的，糊
         *   w780     98 KB   780x439
         *   w1280   206 KB  1280x720   ← 头图用它，正好匹配屏宽
         *   original 557 KB  2000x1125 ← 太大，不值
         *
         * 选_sizes 的原则：显示区域需要多大就拿多大，不多拿一字节。
         */
        private const val IMAGE_CDN = "https://image.tmdb.org/t/p/"
        const val IMG_POSTER = IMAGE_CDN + "w500"     // 海报墙格子
        const val IMG_BACKDROP = IMAGE_CDN + "w1280"  // 详情页头图
        const val IMG_STILL = IMAGE_CDN + "w780"      // 选集剧照
        const val IMG_AVATAR = IMAGE_CDN + "w185"     // 演职员头像

        /**
         * 必须显示在 UI 上的署名声明。
         *
         * TMDB 条款第 3 条原文要求：
         *
         * > This [website, program, service, application, product] uses
         * > TMDB and the TMDB APIs but is not endorsed, certified, or
         * > otherwise approved by TMDB.
         *
         * 不给会被视为违约，不只是「不好看」。
         */
        const val ATTRIBUTION =
            "本应用使用 TMDB 与 TMDB API，但未获 TMDB 认可、认证或批准。"

        /**
         * TMDB 用的 HTTP 客户端。
         *
         * ## 连接超时 6 秒（真机实测后从 10 秒收紧）
         *
         * 到不了 TMDB 时，每个域名都要吃满连接超时。两个域名 × 每个目录，
         * 10 秒的代价是「19 个目录白等 3 分钟」。6 秒在正常移动网络下
         * 建连绰绰有余（实测通的时候 1.1 秒内完成），
         * 卡住时能少等 40%。
         *
         * ## 不设 callTimeout
         *
         * 搜索响应正常在 2 秒内；readTimeout 15 秒足够兜住慢响应，
         * 再给 callTimeout 只会让「慢但能成」的请求被误杀。
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
