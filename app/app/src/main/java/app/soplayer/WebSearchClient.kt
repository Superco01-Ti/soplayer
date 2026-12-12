package app.soplayer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 给 AI 刮削用的网页搜索。
 *
 * ## 为什么需要它（Master 2026-12-12）
 *
 * 很多片子在 TMDB 上没有收录，或登记名与文件名对不上
 * —— 比如《Once Upon a Time in the Middle East》在 TMDB 搜不到，
 * 但它的中文名是「欢迎来龙餐馆」，网页上能查到。
 * 没有网页核验时，AI 只能靠自身知识猜别名/译名，空缺很大。
 *
 * 有了网页搜索，AI 可以自行核验片名、别名、译名和年份，
 * 再回 TMDB 用正确名字/条目确认。
 *
 * ## 路由（谁负责搜）
 *
 * 1. **用户配置的是 DeepSeek** → 直接调用 DeepSeek 官方搜索接口
 *    `POST https://api.deepseek.com/v1/tools/search`，
 *    复用用户已填的 DeepSeek API Key，不需要额外配置。
 *    按官方计费：5 元/1000 次成功请求（空结果/失败不计费）。
 * 2. **其他模型或 DeepSeek 接口不通** → 降级到免费网页搜索
 *    （DuckDuckGo HTML），无需 key。
 *
 * 两种来源在结果里用 [WebHit.source] 明确标注，
 * AI 和日志都能看出这次核验用的是哪条路。
 *
 * ## 为什么不让模型自己决定搜几次
 *
 * 网页搜索可能计费（DeepSeek 官方），也可能被限流。
 * 上层 [ScrapeTools.Budget] 给了硬上限，靠机制不靠提示词自觉。
 */
class WebSearchClient(
    private val config: AiConfig,
    private val client: OkHttpClient = defaultClient(),
) {

    /** 一条网页搜索结果。字段对齐 DeepSeek 官方与免费源的交集。 */
    data class WebHit(
        val title: String,
        val url: String,
        val snippet: String = "",
        /** 长摘要（官方接口有；免费源没有就空串）。 */
        val summary: String = "",
        /** 这条是从哪来的：deepseek-search / duckduckgo / bing。 */
        val source: String,
    )

    /** 一次网页搜索的结账。失败不抛异常，带分类回来。 */
    sealed interface WebOutcome {
        data class Ok(val hits: List<WebHit>, val elapsedMs: Long) : WebOutcome
        data class Failed(val message: String, val elapsedMs: Long) : WebOutcome
    }

    /** 当前配置是不是 DeepSeek 官方（能走官方 Search 的前提）。 */
    private fun isDeepSeekOfficial(): Boolean {
        if (config.currentProvider == AiConfig.Provider.DEEPSEEK) return true
        val base = config.baseUrl.trim().lowercase()
        return base.contains("api.deepseek.com")
    }

    /**
     * 搜一个关键词。
     *
     * @param query 搜索词。调用方（提示词）应只用片名本身，不要带修饰词。
     * @param count 最多几条（1～10，上层预算已限频，这里只做形状收敛）。
     */
    suspend fun search(query: String, count: Int = 5): WebOutcome =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.isBlank()) {
                return@withContext WebOutcome.Failed("关键词为空", 0)
            }
            val n = count.coerceIn(1, 10)

            // 1) DeepSeek 官方优先
            if (isDeepSeekOfficial() && config.apiKey.isNotBlank()) {
                val ds = searchDeepSeek(q, n)
                if (ds is WebOutcome.Ok && ds.hits.isNotEmpty()) return@withContext ds
                android.util.Log.w(
                    "WebSearch",
                    "DeepSeek 官方搜索未命中/失败，降级免费源：${(ds as? WebOutcome.Failed)?.message ?: "空结果"}",
                )
            }

            // 2) 免费源降级
            searchFree(q, n)
        }

    // ============================================================ DeepSeek 官方

    private fun searchDeepSeek(query: String, count: Int): WebOutcome {
        val startedAt = System.currentTimeMillis()
        return try {
            val body = JSONObject()
                .put("query", query)
                .put("count", count)
                .put("need_content", false)
                .toString()
            val req = Request.Builder()
                .url("https://api.deepseek.com/v1/tools/search")
                .header("Authorization", "Bearer ${config.apiKey}")
                .header("Content-Type", "application/json")
                .post(body.toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                val elapsed = System.currentTimeMillis() - startedAt
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = runCatching {
                        JSONObject(text).optJSONObject("error")?.optString("message")
                    }.getOrNull().takeUnless { it.isNullOrBlank() } ?: text.take(160)
                    android.util.Log.w(
                        "WebSearch",
                        "deepseek-search HTTP ${resp.code} ${elapsed}ms：$msg",
                    )
                    return WebOutcome.Failed("deepseek-search HTTP ${resp.code}：$msg", elapsed)
                }
                val arr = JSONObject(text).optJSONArray("results")
                val hits = ArrayList<WebHit>()
                if (arr != null) {
                    for (i in 0 until minOf(arr.length(), count)) {
                        val o = arr.optJSONObject(i) ?: continue
                        val title = o.optString("title")
                        val url = o.optString("url")
                        if (title.isBlank() && url.isBlank()) continue
                        hits.add(
                            WebHit(
                                title = title,
                                url = url,
                                snippet = o.optString("snippet"),
                                summary = o.optString("summary"),
                                source = "deepseek-search",
                            )
                        )
                    }
                }
                android.util.Log.d(
                    "WebSearch",
                    "deepseek-search ${elapsed}ms hits=${hits.size} q=$query",
                )
                if (hits.isEmpty()) {
                    WebOutcome.Failed("deepseek-search 无结果", elapsed)
                } else {
                    WebOutcome.Ok(hits, elapsed)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startedAt
            android.util.Log.w("WebSearch", "deepseek-search 失败 ${elapsed}ms：${e.message}", e)
            WebOutcome.Failed("deepseek-search 失败：${e.message ?: e::class.java.simpleName}", elapsed)
        }
    }

    // ============================================================ 免费源

    /**
     * 免费网页搜索降级。
     *
     * ## 选源顺序（真机实测 2026-12-12）
     *
     * 1. Bing 网页搜索（`www.bing.com/search`）—— 手机上 0.68 秒有响应。
     * 2. DuckDuckGo HTML（`html.duckduckgo.com`）—— 同一手机上超时无响应，
     *    国内基本不可达；放后面兜底，避免每次都先白等一个 callTimeout。
     *
     * 两个都失败时返回带两边原因的失败信息，不静默吞掉。
     */
    private fun searchFree(query: String, count: Int): WebOutcome {
        val startedAt = System.currentTimeMillis()
        val errors = ArrayList<String>()

        val bing = runCatching { searchBing(query, count) }
        bing.onSuccess { hits ->
            if (hits.isNotEmpty()) {
                val elapsed = Systemcurrent(startedAt)
                android.util.Log.d("WebSearch", "bing ${elapsed}ms hits=${hits.size} q=$query")
                return WebOutcome.Ok(hits, elapsed)
            }
        }.onFailure { e ->
            errors.add("bing：${e.message ?: e::class.java.simpleName}")
        }
        if (bing.getOrNull().isNullOrEmpty()) {
            errors.add("bing：空结果")
        }

        val ddg = runCatching { searchDuckDuckGo(query, count) }
        ddg.onSuccess { hits ->
            if (hits.isNotEmpty()) {
                val elapsed = Systemcurrent(startedAt)
                android.util.Log.d("WebSearch", "duckduckgo ${elapsed}ms hits=${hits.size} q=$query")
                return WebOutcome.Ok(hits, elapsed)
            }
        }.onFailure { e ->
            errors.add("duckduckgo：${e.message ?: e::class.java.simpleName}")
        }
        if (ddg.getOrNull().isNullOrEmpty()) {
            errors.add("duckduckgo：空结果")
        }

        val elapsed = Systemcurrent(startedAt)
        val msg = "免费网页搜索均无结果/q=$query；" + errors.joinToString("；")
        android.util.Log.w("WebSearch", msg)
        return WebOutcome.Failed(msg, elapsed)
    }

    private fun Systemcurrent(startedAt: Long): Long = System.currentTimeMillis() - startedAt

    /** DuckDuckGo HTML 版结果页解析（result__a / result__snippet）。 */
    private fun searchDuckDuckGo(query: String, count: Int): List<WebHit> {
        val url = "https://html.duckduckgo.com/html/?q=" +
            java.net.URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val html = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            val hits = ArrayList<WebHit>()
            val linkRe = Regex("""<a[^>]+class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
            val snipRe = Regex("""<a[^>]+class="result__snippet"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
            val links = linkRe.findAll(html).toList()
            val snippets = snipRe.findAll(html).map { stripTags(it.groupValues[1]) }.toList()
            for ((i, m) in links.take(count).withIndex()) {
                val href = m.groupValues[1]
                val title = stripTags(m.groupValues[2])
                hits.add(
                    WebHit(
                        title = title,
                        url = decodeDuckUrl(href),
                        snippet = snippets.getOrNull(i).orEmpty(),
                        source = "duckduckgo",
                    )
                )
            }
            return hits
        }
    }

    /** Bing 网页搜索结果页解析（b_caption / b_tpcn 标题链接）。 */
    private fun searchBing(query: String, count: Int): List<WebHit> {
        val url = "https://www.bing.com/search?q=" +
            java.net.URLEncoder.encode(query, "UTF-8") + "&count=" + (count + 2)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val html = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            val hits = ArrayList<WebHit>()
            // <li class="b_algo"> 块：标题在 <h2><a href="...">title</a></h2>，摘要在 <p>
            val blockRe = Regex("""<li class="b_algo".*?</li>""", RegexOption.DOT_MATCHES_ALL)
            val titleRe = Regex("""<h2><a[^>]+href="([^"]+)"[^>]*>(.*?)</a></h2>""", RegexOption.DOT_MATCHES_ALL)
            val descRe = Regex("""<p[^>]*>(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
            for (block in blockRe.findAll(html)) {
                if (hits.size >= count) break
                val b = block.value
                val t = titleRe.find(b) ?: continue
                val desc = descRe.find(b)?.groupValues?.getOrNull(1).orEmpty()
                hits.add(
                    WebHit(
                        title = stripTags(t.groupValues[2]),
                        url = t.groupValues[1],
                        snippet = stripTags(desc),
                        source = "bing",
                    )
                )
            }
            return hits
        }
    }

    /** DuckDuckGo 跳转链接（//duckduckgo.com/l/?uddg=...）还原真实 URL。 */
    private fun decodeDuckUrl(href: String): String {
        val m = Regex("""uddg=([^&]+)""").find(href) ?: return href
        return runCatching {
            java.net.URLDecoder.decode(m.groupValues[1], "UTF-8")
        }.getOrDefault(href)
    }

    /** 去掉 HTML 标签与常见实体，给 AI 看纯文本。 */
    private fun stripTags(s: String): String =
        s.replace(Regex("<[^>]+>"), "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("""\s+"""), " ")
            .trim()

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /**
         * 网页搜索专用客户端：比模型请求短得多。
         *
         * 搜索应该 10 秒内有结果；慢源直接放弃换下一个，
         * 不给整轮刮削拖几个 callTimeout。
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
