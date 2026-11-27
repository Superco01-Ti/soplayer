package app.quarkcinema

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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

    /**
     * 流式搜索。
     *
     * ## 为什么要回调而不是返回 Flow
     *
     * 调用方只有一个（`runSearch`），用回调节省一层 Flow 收集的样板。
     * 真出现第二个调用方时再改 Flow 不迟。
     *
     * ## onProgress 的语义
     *
     * 每收到上游一批新结果就回调一次，**传的是当前累计的全量列表**
     * 而不是增量 —— 调用方直接 `setState` 就行，不用自己合并。
     *
     * 不按时间节流：只要去重后确实有新增就立刻回调 ——
     * Master 明确要「来一条显一条」的流式体验。
     *
     * @param onProgress 有新增时回调，参数是当前累计结果
     * @return 全部结果（已排序），流结束后返回
     */
    suspend fun search(
        keyword: String,
        onProgress: ((List<SearchHit>) -> Unit)? = null,
    ): List<SearchHit> = withContext(Dispatchers.IO) {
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
        /*
         * 耗时分段计时。
         *
         * 真机实测「上游 2.2 秒推完、界面 17.5 秒才出」，差了 15 秒。
         * 光看结果时间说不清慢在哪一段，所以把三个节点各记一笔：
         *
         *   · connect  —— DNS + TCP + TLS，公共网络下波动最大
         *   · firstByte —— 首帧到达，上游自己的排队时间
         *   · done     —— 流结束
         */
        val t0 = System.currentTimeMillis()
        var tFirstByte = 0L

        /*
         * 已回调过的条数。
         *
         * Master 明确要求：只要收到哪怕 1 条新资源就**立刻**显示，
         * 不攒批、不按时间节流 —— 流式就该是收到即吐。
         * 早先这里有 400ms 节流 + 时间窗，会把刚到的结果压住，
         * 表现成「干等半天、然后一下全出来」，已移除。
         *
         * 页面侧重绘是整体重建（innerHTML=''），上游推得密时
         * 浏览器会合并同一帧内的多次写入，不会真的一帧画几十次。
         */
        var lastEmitCount = 0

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

                    if (tFirstByte == 0L) {
                        tFirstByte = System.currentTimeMillis()
                        android.util.Log.i(
                            "Kuakeku",
                            "首帧 ${tFirstByte - t0}ms",
                        )
                    }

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

                    /*
                     * 收到即吐：只要有新增（去重后确实多了条），立刻回调。
                     * 不再按时间节流 —— Master 要的就是「来一条显一条」。
                     */
                    if (onProgress != null && hits.size > lastEmitCount) {
                        lastEmitCount = hits.size
                        onProgress(sortHits(hits.values))
                    }
                }
            }
        }

        val all = sortHits(hits.values)
        /*
         * 流结束后再补一次 —— 节流可能把最后几批吞掉了。
         * 不补的话用户会看到「还在加载」然后突然全出来，
         * 丢失了流式本该有的收尾感。
         */
        if (onProgress != null && all.size > lastEmitCount) {
            onProgress(all)
        }
        android.util.Log.i(
            "Kuakeku",
            "完成：共 ${all.size} 条，总 ${System.currentTimeMillis() - t0}ms，" +
                "首帧 ${if (tFirstByte > 0) tFirstByte - t0 else -1}ms",
        )
        all
    }

    /** 热词优先，其余保持上游顺序。流式过程中也会调用，必须轻量。 */
    private fun sortHits(values: Collection<SearchHit>): List<SearchHit> =
        values.sortedByDescending { it.curated }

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

    /**
     * 检测一条分享链接是否有效（上游 kuakeku.com /api/link_check 的能力）。
     *
     * 返回 null 表示「未知」（超时/异常）—— 前端遇到未知不动它，
     * 只有明确 valid=false 才屏蔽，避免误杀。
     *
     * ## 为什么单条方法、不做批量
     *
     * 上游接口一次只收一条 url；流式屏蔽要的是「检测出一条就隐藏一条」，
     * 由调用方串行调度、逐条推给页面，比攒批更贴体验。
     */
    suspend fun checkLink(url: String, netdiskName: String): Boolean? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        val body = org.json.JSONObject()
            .put("url", url)
            .put("netdisk_name", netdiskName)
            .toString()
        val request = Request.Builder()
            .url("$UPSTREAM/api/link_check")
            .header("Content-Type", "application/json")
            .header("user-agent", USER_AGENT)
            .post(body.toRequestBody("application/json".toMediaTypeOrNull()))
            .build()
        runCatching {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val data = org.json.JSONObject(resp.body?.string().orEmpty())
                if (!data.optBoolean("success", false)) return@withContext null
                when (data.opt("valid")) {
                    true -> true
                    false -> false
                    else -> null  /* null / 缺失 = 未知 */
                }
            }
        }.getOrNull()
    }

    companion object {
        const val UPSTREAM = "https://www.kuakeku.com"
        const val USER_AGENT = "soplayer/0.1 (android)"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
