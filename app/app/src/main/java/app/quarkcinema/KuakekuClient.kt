package app.quarkcinema

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * 上游检索客户端。
 *
 * ## 协议
 *
 * `GET /api/search_stream?keyword=…` 返回 SSE，每行 `data: {…}`：
 *   · `{type:'initial'|'update', results: [[tag, title, link, netdisk, id], …]}`
 *   · `{type:'end'}` 收尾
 *
 * ## 超时为什么放这么宽
 *
 * 实测上游忙时能慢到 40 秒才把整条流传完，中间还有较长空档。
 * 手机端从公共网络发起，比服务器更容易受干扰，所以：
 *   · 连接/读取超时都给到 30s
 *   · 整体不设硬上限，靠 readTimeout 兜底
 *
 * ## 只认夸克分享
 *
 * 上游的 netdisk 字段标着「夸克网盘」，但实测混进过别家域名。
 * 与其信标签，不如校验 URL 的 host —— 错了就是打不开，不如早拒。
 */
class KuakekuClient(
    private val client: OkHttpClient = defaultClient(),
) {

    suspend fun search(keyword: String): List<SearchHit> = withContext(Dispatchers.IO) {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        val url = "$UPSTREAM/api/search_stream?keyword=" +
            java.net.URLEncoder.encode(trimmed, "UTF-8")

        val request = Request.Builder()
            .url(url)
            .header("accept", "text/event-stream")
            .header("user-agent", USER_AGENT)
            .build()

        val hits = LinkedHashMap<String, SearchHit>()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("上游返回 HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("上游没有返回内容")

            // 按行流式读取：不等整条流结束就能先把结果填进界面。
            body.source().use { source ->
                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue

                    val payload = line.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue

                    val frame = try {
                        JSONObject(payload)
                    } catch (e: Exception) {
                        continue
                    }

                    if (frame.optString("type") == "end") break

                    val results = frame.optJSONArray("results") ?: continue
                    for (i in 0 until results.length()) {
                        val item = results.optJSONArray(i) ?: continue
                        if (item.length() < 4) continue

                        val tag = item.optString(0)
                        val title = item.optString(1)
                        val link = item.optString(2)

                        val hit = normalize(tag, title, link) ?: continue
                        // 同一链接被重复推送时，留标题更长的那个。
                        val existing = hits[hit.shareUrl]
                        if (existing == null || hit.title.length > existing.title.length) {
                            hits[hit.shareUrl] = hit
                        }
                    }
                }
            }
        }

        // 热词优先，其余保持上游顺序。
        hits.values.sortedByDescending { it.curated }
    }

    /** 只收 pan.quark.cn/s/xxx，其余丢弃。 */
    private fun normalize(tag: String, rawTitle: String, rawLink: String): SearchHit? {
        val link = rawLink.trim()
        if (!link.startsWith("http")) return null

        val parsed = try {
            URL(link)
        } catch (e: Exception) {
            return null
        }

        if (!parsed.host.matches(Regex("""(^|\.)pan\.quark\.cn""", RegexOption.IGNORE_CASE))) return null
        val segments = parsed.path.split("/").filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "s") return null

        return SearchHit(
            title = rawTitle.trim().ifEmpty { link },
            shareUrl = link,
            shareId = segments[1],
            curated = tag == "hot",
        )
    }

    companion object {
        const val UPSTREAM = "https://www.kuakeku.com"
        const val USER_AGENT = "quarkcinema/0.1 (android)"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
