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
     * 已做节流（见 [PROGRESS_THROTTLE_MS]），不会因为上游推得密
     * 就把重组打成幻灯片。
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
         * 上一次回调的时间戳。
         *
         * 上游一批可能推几十条、也可能一秒推好几批。不节流的话
         * 每次新增都 setState → 重组，几十次下来界面反而更卡。
         * 400ms 是「肉眼感觉连贯、又不浪费」的折中。
         */
        var lastEmitAt = 0L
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
                     * 节流后回调。
                     *
                     * 两个条件都要满足才吐：距上次够久、且确实有新增。
                     * 只看时间不看数量的话，上游发一堆重复 URL 时会
                     * 白回调好几次（列表内容没变，却触发重组）。
                     */
                    if (onProgress != null && hits.size > lastEmitCount) {
                        val now = System.currentTimeMillis()
                        if (now - lastEmitAt >= PROGRESS_THROTTLE_MS) {
                            lastEmitAt = now
                            lastEmitCount = hits.size
                            onProgress(sortHits(hits.values))
                        }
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

    companion object {
        const val UPSTREAM = "https://www.kuakeku.com"
        const val USER_AGENT = "quarkcinema/0.1 (android)"

        /**
         * 流式回调的最小间隔。
         *
         * 上游一批可能推几十条、也可能一秒推好几批。不节流的话
         * 每次新增都 setState → 重组，几十次下来界面反而更卡。
         */
        private const val PROGRESS_THROTTLE_MS = 400L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
