package app.quarkcinema

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 夸克网盘 API。
 *
 * 移植自 dsh-zhuiju 里已跑通的实现（`lib/quark-auth.js`），
 * 只保留原型需要的三个能力：解析分享、转存、取播放会话。
 *
 * ## 关键事实（都是实测结论，不要"优化"掉）
 *
 * 1. `/file/play` 返回的是 **HLS 清单（m3u8）**，不是单个视频文件。
 *    这也是它没有 Range、直接丢给播放器只显示 00:00 的原因。
 *
 * 2. 播放响应会下发 `__puus` cookie，**CDN 只认它**。
 *    少它一律 412 precondition failed，带上就 200。
 *    所以必须把响应里的 set-cookie 并进现有 cookie 再交给播放器。
 *
 * 3. `resolution` 只接受 `raw` 和 `low` 两个值。
 *    用别的值（origin/high/1080…）服务端回 500 inner error。
 *
 * 4. 必须先转存到自己网盘才能取播放地址。
 *    直接拿分享里的 fid 去调 `/file/play`，服务端回 500。
 */
class QuarkApi(
    private val client: OkHttpClient = KuakekuClient.defaultClient(),
) {

    // ---------------------------------------------------------------- 解析分享

    suspend fun resolveShare(cookie: String, shareUrl: String): ResolvedShare =
        withContext(Dispatchers.IO) {
            val pwdId = shareIdOf(shareUrl) ?: throw IOException("这不是一个夸克分享链接")

            val tokenPayload = driveJson(
                cookie = cookie,
                path = "/share/sharepage/token",
                method = "POST",
                body = JSONObject().put("pwd_id", pwdId).put("passcode", ""),
            )
            val stoken = tokenPayload.optJSONObject("data")?.optString("stoken").orEmpty()
            if (tokenPayload.optInt("status") != 200 || stoken.isEmpty()) {
                throw IOException(tokenPayload.optString("message").ifEmpty { "分享失效或需要提取码" })
            }

            val files = mutableListOf<ShareFile>()
            walkShare(cookie, pwdId, stoken, "0", 0, files)

            ResolvedShare(pwdId = pwdId, stoken = stoken, files = files)
        }

    private suspend fun walkShare(
        cookie: String,
        pwdId: String,
        stoken: String,
        pdirFid: String,
        depth: Int,
        out: MutableList<ShareFile>,
    ) {
        if (depth > 6) return

        val payload = driveJson(
            cookie = cookie,
            path = "/share/sharepage/detail",
            query = mapOf(
                "pwd_id" to pwdId,
                "stoken" to stoken,
                "pdir_fid" to pdirFid,
                "force" to "0",
                "_page" to "1",
                "_size" to "200",
                "_fetch_banner" to "0",
                "_fetch_share" to "1",
                "_fetch_total" to "1",
                "_sort" to "file_type:asc,file_name:asc",
            ),
        )

        val list = payload.optJSONObject("data")?.optJSONArray("list") ?: return

        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val fid = item.optString("fid")
            if (fid.isEmpty()) continue

            if (item.optBoolean("dir")) {
                walkShare(cookie, pwdId, stoken, fid, depth + 1, out)
                continue
            }

            out.add(
                ShareFile(
                    fid = fid,
                    fidToken = item.optString("share_fid_token"),
                    name = item.optString("file_name"),
                    size = item.optLong("size"),
                )
            )
        }
    }

    // ---------------------------------------------------------------- 转存

    /**
     * 把分享里的单个文件转存到自己网盘，返回落盘后的 fid。
     *
     * 转存前先按文件名查根目录：同名就直接复用，不重复转存。
     * 70GB 的文件转存一次很久，也不能把空间撑爆。
     */
    suspend fun saveToDrive(
        cookie: String,
        share: ResolvedShare,
        file: ShareFile,
    ): ShareFile = withContext(Dispatchers.IO) {
        // 1) 已有同名文件就复用
        findByPath(cookie, file.name)?.let { return@withContext it }

        // 2) 提交转存任务
        val body = JSONObject()
            .put("fid_list", JSONArray().put(file.fid))
            .put("fid_token_list", JSONArray().put(file.fidToken))
            .put("to_pdir_fid", "0")
            .put("pwd_id", share.pwdId)
            .put("stoken", share.stoken)
            .put("pdir_fid", "0")
            .put("scene", "link")

        val payload = driveJson(
            cookie = cookie,
            path = "/share/sharepage/save",
            method = "POST",
            body = body,
        )

        if (payload.optInt("status") == 401 || payload.optInt("code") == 31001) {
            throw IOException("登录已失效，无法转存")
        }
        if (payload.optInt("status") != 200) {
            throw IOException(payload.optString("message").ifEmpty { "转存失败" })
        }

        // 3) 任务可能异步，有 task_id 就等它
        val taskId = payload.optJSONObject("data")?.optString("task_id").orEmpty()
        if (taskId.isNotEmpty()) waitTask(cookie, taskId)

        // 4) 落盘后再按名字找一次
        findByPath(cookie, file.name)
            ?: throw IOException("转存完成但没能在网盘里找到该文件")
    }

    private suspend fun findByPath(cookie: String, name: String): ShareFile? {
        val payload = driveJson(
            cookie = cookie,
            path = "/file/sort",
            query = mapOf(
                "pdir_fid" to "0",
                "_page" to "1",
                "_size" to "100",
                "_fetch_total" to "1",
                "_sort" to "updated_at:desc",
            ),
        )

        val list = payload.optJSONObject("data")?.optJSONArray("list") ?: return null
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("file_name") == name) {
                return ShareFile(
                    fid = item.optString("fid"),
                    fidToken = "",
                    name = item.optString("file_name"),
                    size = item.optLong("size"),
                )
            }
        }
        return null
    }

    /** 轮询转存任务。状态约定：2 = 成功，3 = 失败。 */
    private suspend fun waitTask(cookie: String, taskId: String) {
        val deadline = System.currentTimeMillis() + 60_000
        var retry = 0
        while (System.currentTimeMillis() < deadline) {
            val payload = driveJson(
                cookie = cookie,
                path = "/task",
                query = mapOf("task_id" to taskId, "retry_index" to retry.toString()),
            )
            val data = payload.optJSONObject("data")
            when (data?.optInt("status")) {
                2 -> return
                3 -> throw IOException(data.optString("message").ifEmpty { "转存任务失败" })
            }
            retry += 1
            delay(1200)
        }
        throw IOException("转存超时")
    }

    // ---------------------------------------------------------------- 播放

    /**
     * 建播放会话：HLS 清单地址 + 含 `__puus` 的完整 cookie。
     *
     * 这个函数是整个播放链路的关键。它一次性把「清单地址」和
     * 「能过 CDN 校验的 cookie」都拿到，后续每个分片请求都要带同一份。
     */
    suspend fun createPlaySession(
        cookie: String,
        fid: String,
        resolution: String = "raw",
    ): PlaySession = withContext(Dispatchers.IO) {
        val url = buildString {
            append(API_BASE).append("/file/play")
            append("?pr=ucpro&fr=pc")
            append("&fid=").append(URLEncoder.encode(fid, "UTF-8"))
            append("&resolution=").append(URLEncoder.encode(resolution, "UTF-8"))
        }

        val request = Request.Builder()
            .url(url)
            .headers(baseHeaders(cookie))
            .build()

        client.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: throw IOException("播放接口没有返回内容")

            val payload = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw IOException("播放接口返回非 JSON (HTTP ${response.code})")
            }

            if (payload.optInt("status") == 401 || payload.optInt("code") == 31001) {
                throw IOException("登录已失效，无法获取播放地址")
            }
            if (payload.optInt("status") != 200) {
                throw IOException(payload.optString("message").ifEmpty { "没能取到播放地址" })
            }

            val data = payload.optJSONObject("data") ?: JSONObject()

            // 清单地址藏在返回体里的某个 url 字段，特征是包含 video-play。
            val manifest = Regex(""""url":"([^"]+)"""")
                .findAll(data.toString())
                .map { it.groupValues[1].replace("\\/", "/") }
                .firstOrNull { it.contains("video-play") }
                ?: throw IOException("播放接口没有返回清单地址")

            // 把响应下发的 cookie（关键是 __puus）并进现有 cookie。
            val merged = linkedMapOf<String, String>()
            cookie.split(";").forEach { pair ->
                val index = pair.indexOf('=')
                if (index > 0) {
                    merged[pair.substring(0, index).trim()] = pair.substring(index + 1).trim()
                }
            }
            response.headers("set-cookie").forEach { raw ->
                val first = raw.substringBefore(';')
                val index = first.indexOf('=')
                if (index > 0) {
                    merged[first.substring(0, index).trim()] = first.substring(index + 1).trim()
                }
            }

            val meta = data.optJSONObject("meta")

            PlaySession(
                manifestUrl = manifest,
                cookie = merged.entries.joinToString("; ") { "${it.key}=${it.value}" },
                durationMs = meta?.optLong("duration") ?: 0L,
                width = meta?.optInt("width") ?: 0,
                height = meta?.optInt("height") ?: 0,
            )
        }
    }

    // ---------------------------------------------------------------- HTTP 底座

    private fun baseHeaders(cookie: String): Headers = Headers.Builder()
        .add("user-agent", USER_AGENT)
        .add("origin", "https://pan.quark.cn")
        .add("referer", "https://pan.quark.cn/")
        .add("accept", "application/json, text/plain, */*")
        .add("cookie", cookie)
        .build()

    private suspend fun driveJson(
        cookie: String,
        path: String,
        method: String = "GET",
        query: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val url = buildString {
            append(API_BASE).append(path)
            append("?pr=ucpro&fr=pc")
            query.forEach { (k, v) ->
                append("&").append(k).append("=").append(URLEncoder.encode(v, "UTF-8"))
            }
        }

        val builder = Request.Builder().url(url).headers(baseHeaders(cookie))

        when (method) {
            "POST" -> builder.post(
                (body ?: JSONObject()).toString().toRequestBody(JSON_MEDIA)
            )
            else -> builder.get()
        }

        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            try {
                JSONObject(text)
            } catch (e: Exception) {
                throw IOException("接口 $path 返回非 JSON (HTTP ${response.code})")
            }
        }
    }

    companion object {
        const val API_BASE = "https://drive-pc.quark.cn/1/clouddrive"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** 从分享链接里取 pwd_id。 */
        fun shareIdOf(shareUrl: String): String? {
            val index = shareUrl.indexOf("/s/")
            if (index < 0) return null
            val tail = shareUrl.substring(index + 3)
            val id = tail.substringBefore('?').substringBefore('/').substringBefore('&')
            return id.ifEmpty { null }
        }
    }
}
