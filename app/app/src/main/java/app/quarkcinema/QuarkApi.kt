package app.quarkcinema

import android.util.Log
import kotlinx.coroutines.CancellationException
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

    suspend fun resolveShare(cookie: String, shareUrl: String): DirListing =
        withContext(Dispatchers.IO) {
            val pwdId = shareIdOf(shareUrl) ?: throw IOException("这不是一个夸克分享链接")
            val stoken = fetchStoken(cookie, pwdId)
            listShareDir(cookie, pwdId, stoken, "0")
        }

    /** 分享可能带提取码，这里只处理无密码的（上游聚合的分享基本都无密码）。 */
    private suspend fun fetchStoken(cookie: String, pwdId: String): String {
        val tokenPayload = driveJson(
            cookie = cookie,
            path = "/share/sharepage/token",
            method = "POST",
            body = JSONObject().put("pwd_id", pwdId).put("passcode", ""),
        )
        val stoken = tokenPayload.optJSONObject("data")?.optString("stoken").orEmpty()
        if (tokenPayload.optInt("status") != 200 || stoken.isEmpty()) {
            throw IOException(
                tokenPayload.optString("message").ifEmpty { "分享失效或需要提取码" }
            )
        }
        return stoken
    }

    /**
     * 拉取分享里**某一层**的目录内容。
     *
     * 不递归：用户点进文件夹才拉下一层。这样几十集的剧集不会一次性
     * 堆成几百行，用户也能看清结构。
     */
    suspend fun listShareDir(
        cookie: String,
        pwdId: String,
        stoken: String,
        pdirFid: String,
    ): DirListing = withContext(Dispatchers.IO) {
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

        val list = payload.optJSONObject("data")?.optJSONArray("list")
            ?: throw IOException(payload.optString("message").ifEmpty { "读取目录失败" })

        val entries = ArrayList<DriveEntry>(list.length())
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val fid = item.optString("fid")
            if (fid.isEmpty()) continue
            entries.add(
                DriveEntry(
                    fid = fid,
                    fidToken = item.optString("share_fid_token"),
                    name = item.optString("file_name"),
                    size = item.optLong("size"),
                    isDir = item.optBoolean("dir"),
                )
            )
        }

        DirListing(pwdId, stoken, pdirFid, sortEntries(entries))
    }

    // ---------------------------------------------------------------- 浏览自己的网盘

    /**
     * 列出自己网盘里某一层的内容。
     *
     * 这是「我的网盘」页的数据源 —— 用户转存完的片子在这里才能播放。
     *
     * 与分享的区别：
     *   · 走 `/file/sort` 而不是 `/share/sharepage/detail`
     *   · `pdir_fid=0` 表示根目录
     *   · 没有 stoken / fidToken
     */
    suspend fun listDrive(
        cookie: String,
        pdirFid: String = "0",
    ): List<DriveEntry> = withContext(Dispatchers.IO) {
        val payload = driveJson(
            cookie = cookie,
            path = "/file/sort",
            query = mapOf(
                "pdir_fid" to pdirFid,
                "_page" to "1",
                "_size" to "200",
                "_fetch_total" to "1",
                "_sort" to "file_type:asc,updated_at:desc",
            ),
        )

        val list = payload.optJSONObject("data")?.optJSONArray("list")
            ?: throw IOException(payload.optString("message").ifEmpty { "读取网盘失败" })

        val entries = ArrayList<DriveEntry>(list.length())
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val fid = item.optString("fid")
            if (fid.isEmpty()) continue
            entries.add(
                DriveEntry(
                    fid = fid,
                    fidToken = "",
                    name = item.optString("file_name"),
                    size = item.optLong("size"),
                    // `/file/sort` 里目录的 file_type 是 0，文件是 1
                    isDir = item.optBoolean("dir") || item.optInt("file_type") == 0,
                    updatedAt = item.optLong("updated_at"),
                    itemCount = item.optInt("include_items", 0),
                )
            )
        }

        sortEntries(entries)
    }

    /**
     * 批量取目录指纹（增量扫描的 L0 层）。
     *
     * ## 为什么需要它
     *
     * 判断「一个目录变了没有」如果靠 `listDrive`，就是一次完整列目录 ——
     * 和真正去列没区别。这个接口一次能问 50 个目录的
     * `(updated_at, include_items)`，是唯一**与库大小无关**的判据层。
     *
     * 实测（见 docs/STRM与增量扫描调研.md §5.7）：
     * - 路径必须**带前导斜杠**：`/来自：分享`，裸名字回 0 条
     * - 一次最多 50 个，51 个报 `Bad Parameter: [fids size limit]`
     * - **只认目录**，文件路径拿不到（文件还得列父目录）
     * - 不存在的路径直接不回（不会报错）
     *
     * @param paths 相对网盘根的路径，如 `/来自：分享/伟大的长征`
     * @return path → 指纹。没回来的路径不在结果里
     */
    suspend fun pathList(
        cookie: String,
        paths: List<String>,
    ): Map<String, DriveEntry> = withContext(Dispatchers.IO) {
        if (paths.isEmpty()) return@withContext emptyMap()

        val out = HashMap<String, DriveEntry>(paths.size)
        // 接口上限 50，硬切
        for (chunk in paths.chunked(PATH_LIST_LIMIT)) {
            val payload = try {
                driveJson(
                    cookie = cookie,
                    path = "/file/info/path_list",
                    method = "POST",
                    body = JSONObject()
                        .put("file_path", org.json.JSONArray(chunk))
                        .put("namespace", "0"),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                /*
                 * 单批失败不能让整轮增量崩 —— 调用方拿到「没回来」的路径，
                 * 会退化成「这个目录需要列」。
                 */
                continue
            }

            val arr = payload.optJSONArray("data") ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val fid = o.optString("fid")
                val path = o.optString("file_path")
                if (fid.isEmpty() || path.isEmpty()) continue
                out[path] = DriveEntry(
                    fid = fid,
                    fidToken = "",
                    name = o.optString("file_name"),
                    size = o.optLong("size"),
                    isDir = o.optBoolean("dir") || o.optInt("file_type") == 0,
                    updatedAt = o.optLong("updated_at"),
                    itemCount = o.optInt("include_items", 0),
                )
            }
        }
        out
    }

    /**
     * 查一个文件所在目录的**其它条目**。
     *
     * ## 为什么需要
     *
     * 字幕是靠「同目录文件名匹配」找到的。从列表点进去时有 `siblings`，
     * 但深链（`playFid`）只有一个 fid —— 没有目录清单就找不到字幕，
     * 表现就是「深链进播放页永远没有字幕」。
     *
     * 这里用两次请求补上：
     *   ① `/file/info?fid=` → 拿到 `pdir_fid`（父目录）和 `file_name`
     *   ② `/file/sort?pdir_fid=` → 该目录下的所有条目
     *
     * ## 失败返回空列表
     *
     * 字幕是锦上添花，查不到就不查 —— 不能让播放失败。
     */
    suspend fun siblingsOf(cookie: String, fid: String): List<DriveEntry> =
        withContext(Dispatchers.IO) {
            try {
                val info = driveJson(
                    cookie = cookie,
                    path = "/file/info",
                    query = mapOf("fid" to fid),
                )
                val data = info.optJSONObject("data") ?: return@withContext emptyList()
                val pdirFid = data.optString("pdir_fid")
                if (pdirFid.isEmpty()) return@withContext emptyList()

                listDrive(cookie, pdirFid)
            } catch (e: Exception) {
                Log.w(TAG, "查同目录条目失败（不影响播放）：${e.message}")
                emptyList()
            }
        }

    /**
     * 查一个文件的文件名。
     *
     * 深链只有 fid，字幕匹配需要文件名（拿它去掉扩展名当 base）。
     */
    suspend fun fileNameOf(cookie: String, fid: String): String =
        withContext(Dispatchers.IO) {
            try {
                val info = driveJson(
                    cookie = cookie,
                    path = "/file/info",
                    query = mapOf("fid" to fid),
                )
                info.optJSONObject("data")?.optString("file_name").orEmpty()
            } catch (e: Exception) {
                ""
            }
        }

    /** 目录优先、再按名称排，符合文件管理器的习惯。 */
    private fun sortEntries(input: List<DriveEntry>): List<DriveEntry> =        input.sortedWith(
            compareByDescending<DriveEntry> { it.isDir }.thenBy { it.name }
        )

    /**
     * 取一个文件（非视频）的下载直链。
     *
     * 字幕文件没法像视频那样走 `/file/play`，得用 `/file/download`：
     * 它能拿到一个 OSS 签名地址（`download_url`），有时效、可直连。
     *
     * 实测（2026-11-18）：字幕 `.srt` 调这个接口返回 200，
     * `download_url` 里带 `Expires` 和 `Signature`，属于标准 OSS 预签名。
     *
     * 不是所有条目都有 `download_url`。目录、超大文件、或服务端判定
     * 需要走打包下载的，这个字段可能缺 —— 返回 null 让上层跳过，
     * 不要当成错误把整个播放打断。
     */
    suspend fun fetchDownloadUrl(cookie: String, fid: String): String? =
        withContext(Dispatchers.IO) {
            try {
                val payload = driveJson(
                    cookie = cookie,
                    path = "/file/download",
                    method = "POST",
                    body = JSONObject().put("fids", JSONArray().put(fid)),
                )

                if (payload.optInt("status") != 200) return@withContext null

                val list = payload.optJSONArray("data") ?: return@withContext null
                val first = list.optJSONObject(0) ?: return@withContext null
                first.optString("download_url").takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                // 字幕取不到不该阻断播放
                null
            }
        }

    /**
     * 从目录条目里挑出和视频匹配的字幕，**转成 UTF-8 落地**后返回。
     *
     * ## 匹配规则为什么这么严
     *
     * 只看「前缀相同」会误配：视频 `A.mkv` 和字幕 `A1.chs.srt`
     * 前缀都含 A，但它们不是一对。一个目录里几十集的时候，
     * 误配的字幕比没有字幕更糟 —— 用户看到的是别的片子的台词。
     *
     * 所以要求前缀之后紧跟分隔符（`. _ -` 空格），或者完全同名。
     * 这是字幕命名的主流形态（`片名.chs.srt`），也足够排掉 A / A1。
     *
     * ## 为什么要全部候选而不是只取一个
     *
     * 同一部片常有多语言字幕（chs/cht/eng），自动猜错不如让用户选。
     * 最多给 3 条，再多菜单就没法看了。
     *
     * ## 为什么在这里转码而不是交给 Media3
     *
     * Media3 一律按 UTF-8 解析字幕，而中文 SRT 大量是 GBK。
     * 必须在喂给它之前把编码归一化，详见 [SubtitleTranscoder]。
     *
     * @param cacheDir 通常传 `context.cacheDir`
     */
    suspend fun findSubtitlesFor(
        cookie: String,
        videoName: String,
        siblings: List<DriveEntry>,
        cacheDir: java.io.File,
    ): List<SubtitleTrack> = withContext(Dispatchers.IO) {
        val videoBase = videoName.substringBeforeLast('.', videoName)

        /*
         * 诊断日志：字幕匹配是「静默跳过」的设计（失败不阻断播放），
         * 代价是出错时完全看不出卡在哪一步。
         *
         * 这三行分别对应三个环节，缺哪个就能定位到哪：
         *   ① siblings 里有没有字幕文件
         *   ② 名字匹配有没有通过
         *   ③ 下载+转码有没有成功
         */
        val subCandidates = siblings.filter { it.isSubtitle }
        Log.i(
            TAG,
            "字幕匹配：视频='$videoBase' 同目录字幕=${subCandidates.size} " +
                "总条目=${siblings.size}",
        )
        subCandidates.forEach {
            Log.i(TAG, "  候选 '${it.baseName}' 匹配=${isSubtitleFor(videoBase, it.baseName)}")
        }

        val matched = subCandidates
            .filter { isSubtitleFor(videoBase, it.baseName) }
            /*
             * 排个序再取前 3 条。
             *
             * ## 顺序为什么重要
             *
             * 第一条会被标成「默认选中」（见 PlayerScreen 的注释），
             * 所以第一个位置决定用户打开就看到哪条字幕。
             *
             * ASS 优先于 SRT：ASS 能表达字体、颜色、特效、定位，
             * 是 ASS 压制组的成品；同一部片的 SRT 通常只是纯文本版本。
             * 同格式时按名字排，保证结果稳定（不随网盘返回顺序变）。
             */
            .sortedWith(
                compareByDescending<DriveEntry> { it.name.endsWith(".ass", true) || it.name.endsWith(".ssa", true) }
                    .thenBy { it.name }
            )
            .take(3)

        Log.i(TAG, "通过匹配的=${matched.size}")

        matched.mapNotNull { sub ->
            val mime = sub.subtitleMime()
            if (mime == null) {
                Log.w(TAG, "  ${sub.name} 没有可用 mime，跳过")
                return@mapNotNull null
            }
            val url = fetchDownloadUrl(cookie, sub.fid)
            if (url == null) {
                Log.w(TAG, "  ${sub.name} 取下载地址失败，跳过")
                return@mapNotNull null
            }

            /*
             * 下载原始字节并转成 UTF-8。
             *
             * 任何一步失败就跳过这条字幕 —— 字幕是锦上添花，
             * 不能因为它下载失败让整个播放流程挂掉。
             */
            val raw = downloadBytes(url, cookie)
            if (raw == null) {
                Log.w(TAG, "  ${sub.name} 下载字节失败，跳过")
                return@mapNotNull null
            }
            val file = try {
                SubtitleTranscoder.toUtf8File(cacheDir, raw, sub.fid)
            } catch (e: Exception) {
                Log.w(TAG, "  ${sub.name} 转码失败：${e.message}")
                return@mapNotNull null
            }

            Log.i(
                TAG,
                "  字幕就绪 ${sub.name} ${raw.size}B -> ${file.length()}B (UTF-8)",
            )

            SubtitleTrack(
                name = sub.name,
                // 改成本地文件：Media3 的 DefaultDataSource 支持 file://
                url = "file://" + file.absolutePath,
                mimeType = mime,
                language = guessLanguage(sub.name),
            )
        }
    }

    /**
     * 下载一个 URL 的原始字节。
     *
     * OSS 的预签名地址本身带鉴权参数，但服务端还有一层 cookie 校验
     * （`require login [auth miss]`），所以必须带 cookie。
     * 传进来的是**已含 `__puus`** 的合并 cookie（PlaySession.cookie）。
     */
    private suspend fun downloadBytes(url: String, cookie: String): ByteArray? =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("user-agent", USER_AGENT)
                    .header("referer", "https://pan.quark.cn/")
                    .header("cookie", cookie)
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    response.body?.bytes()
                }
            } catch (e: Exception) {
                null
            }
        }

    /** 判断一条字幕是不是某个视频的。规则见 [findSubtitlesFor] 的注释。 */
    private fun isSubtitleFor(videoBase: String, subBase: String): Boolean {
        if (strictMatch(videoBase, subBase)) return true

        /**
         * 字幕标了集数时，视频必须标同一个集数。
         *
         * 拦住这个误配：
         *   视频 `蜘蛛侠.S01.mkv`（整季） + 字幕 `蜘蛛侠.S01E01.srt`（单集）
         * 否则看整季却只显示第一集的台词。
         *
         * 也拦住「整部电影配上某一集字幕」这种更糟的情况。
         */
        val subEpisode = EPISODE_MARK.find(subBase)?.value
        if (subEpisode != null) {
            return videoBase.contains(subEpisode, ignoreCase = true)
        }

        /**
         * 宽松规则：片名主体相同，且视频名里**没有集数标记**。
         *
         * 覆盖这个常见形态：
         *   视频 `蜘蛛侠.2026.1080p.mkv` + 字幕 `蜘蛛侠.chs.srt`
         * 视频带品质信息、字幕只带语言，严格规则匹配不上。
         *
         * 但为什么要求「视频无集数标记」：
         *   `蜘蛛侠.S01E01` 和 `蜘蛛侠.S01E02` 主体都是「蜘蛛侠」，
         *   不拦就会被配成一对，用户看第 1 集却显示第 2 集的台词。
         *   有集数标记时只信严格规则。
         */
        val videoTitle = videoBase.substringBefore('.').substringBefore(' ')
        val subTitle = subBase.substringBefore('.').substringBefore(' ')
        if (videoTitle.isEmpty() || subTitle.isEmpty()) return false
        if (!videoTitle.equals(subTitle, ignoreCase = true)) return false

        return !EPISODE_MARK.containsMatchIn(videoBase)
    }

    /** 严格匹配：完全同名，或前缀之后紧跟分隔符。 */
    private fun strictMatch(videoBase: String, subBase: String): Boolean {
        if (subBase.equals(videoBase, ignoreCase = true)) return true

        if (subBase.length > videoBase.length &&
            subBase.startsWith(videoBase, ignoreCase = true) &&
            subBase[videoBase.length] in NAME_SEPARATORS
        ) {
            return true
        }

        if (videoBase.length > subBase.length &&
            videoBase.startsWith(subBase, ignoreCase = true) &&
            videoBase[subBase.length] in NAME_SEPARATORS
        ) {
            return true
        }

        return false
    }

    /** 从文件名猜语言标签，只为在选择菜单里显示得好看些。 */
    private fun guessLanguage(name: String): String? {
        val lower = name.lowercase()
        return when {
            lower.contains("chs") || lower.contains("zh-cn") ||
                lower.contains("简体") || lower.contains("sc") -> "中文"
            lower.contains("cht") || lower.contains("zh-tw") ||
                lower.contains("繁體") || lower.contains("繁体") -> "繁體"
            lower.contains("eng") || lower.contains(".en.") -> "English"
            lower.contains("jpn") || lower.contains("jp") -> "日本語"
            else -> null
        }
    }

    // ---------------------------------------------------------------- 转存

    /**
     * 把分享里的一个条目（文件或整个文件夹）转存到自己网盘根目录。
     *
     * 支持文件夹：`fid_list` 里放目录 fid 时夸克会把整个目录搬过来，
     * 且**保持文件夹结构**（真机实测确认，不会摊平）。
     *
     * ## 判重为什么用 fid 集合比对，而不是按名字查
     *
     * 旧实现是 `findByName(cookie, entry.name)`，但那个查询只取根目录
     * **前 100 条**。后果：网盘根目录超过 100 个条目后，已存在的文件
     * 查不到 → 重复转存 → 空间翻倍。条目少时测不出来，量级上去才暴露。
     *
     * 顺带解决了另一个坑：按名字判重会把**别处的同名片**误当成「已转存」，
     * 用户以为存好了，点开播的是另一部。
     *
     * fid 是服务端主键，不受名字撞车、`_size` 上限、文件名规范化影响。
     *
     * ## 已知盲区
     *
     * diff 有天然盲区：**转存期间别用其他设备动这个网盘**，否则新增的
     * 可能不是这次转存的，会被误判成"已成功"。
     */
    suspend fun saveToDrive(
        cookie: String,
        listing: DirListing,
        entry: DriveEntry,
        toPdirFid: String = "0",
    ): String = saveToDriveBatch(cookie, listing, listOf(entry), toPdirFid)

    /**
     * 批量转存（夸克原生能力：`fid_list` 本身是数组）。
     *
     * 用户可以在分享目录里多选文件夹/视频，一次提交 —— 磁盘上
     * 只发一个任务，不搞 N 次循环请求。逐项转存的历史路径
     * [saveToDrive] 委托到这里，两者行为一致。
     */
    suspend fun saveToDriveBatch(
        cookie: String,
        listing: DirListing,
        entries: List<DriveEntry>,
        toPdirFid: String = "0",
    ): String = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) throw IOException("没有要转存的条目")
        // 1) 转存前快照：目标目录全部 fid
        val before = listAll(cookie, toPdirFid).map { it.fid }.toHashSet()

        // 2) 提交转存任务：fid_list 一次放全部
        val body = JSONObject()
            .put("fid_list", JSONArray().also { arr -> entries.forEach { arr.put(it.fid) } })
            .put("fid_token_list", JSONArray().also { arr -> entries.forEach { arr.put(it.fidToken) } })
            .put("to_pdir_fid", toPdirFid)
            .put("pwd_id", listing.pwdId)
            .put("stoken", listing.stoken)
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

        // 4) 转存后 diff：目标目录里新出现的 fid 就是这次存进去的
        val after = listAll(cookie, toPdirFid)
        val added = after.filter { it.fid !in before }
        if (added.isNotEmpty()) {
            return@withContext if (added.size == 1) added.first().name else "已转存 ${added.size} 项"
        }

        // 5) 没有新增，但同名条目已在盘里 —— 幂等，算成功
        val wantedNames = entries.map { it.name }.toSet()
        val already = after.filter { it.name in wantedNames }
        if (already.isNotEmpty()) {
            return@withContext if (already.size == 1) already.first().name else "已转存 ${already.size} 项"
        }

        throw IOException("转存完成但没能在目标文件夹里找到所选条目")
    }

    /**
     * 重命名文件或文件夹。
     *
     * ## 接口
     *
     * `POST /file/rename`，body 里 `fid` 指目标、`file_name` 是新名字。
     *
     * ## 与「创建的坑」有关的三条校验
     *
     * 这里**在发请求前**先把明显不合法的名字挡掉。理由不是洁癖 ——
     * 夸克对非法名字的报错是一条笼统的 `code=23000`，看不出是
     * 「名字里有 /」还是「重名」，用户只会看到「重命名失败」，
     * 然后反复试。
     *
     * 本地判掉这三件，把话说清楚：
     *   · 空名字
     *   · 含路径分隔符 `/`（会被当成路径）
     *   · 含 `\0`（部分系统上会截断）
     *
     * 重名没法本地判（要列同目录对比），交给服务端。
     *
     * ## 扩展名
     *
     * **不强制保留**。用户可能真想改扩展名（比如把 `.txt` 改成
     * `.srt`），替他拦下来反而是自作聪明。UI 层会给出提示，
     * 但不阻止。
     */
    suspend fun rename(
        cookie: String,
        fid: String,
        newName: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val name = newName.trim()

        require(name.isNotEmpty()) { "名字不能为空" }
        require(!name.contains('/')) { "名字不能包含 /" }
        require(!name.contains('\u0000')) { "名字包含非法字符" }

        val payload = driveJson(
            cookie = cookie,
            path = "/file/rename",
            method = "POST",
            body = JSONObject()
                .put("fid", fid)
                .put("file_name", name),
        )

        /*
         * 成功判据是 `code == 0`。
         *
         * 不看 `success` —— 夸克这个字段在不同接口上语义不一致，
         * 有的接口失败时也回 true。`code` 才是可靠的。
         */
        val code = payload.optInt("code", -1)
        if (code != 0) {
            val msg = payload.optString("message").ifEmpty { "重命名失败" }
            throw IOException("$msg（code=$code）")
        }
        true
    }

    // ============================================================ 云解压

    /**
     * 提交云解压任务。
     *
     * ## 接口来源
     *
     * 夸克网页端私有接口，行为可参照社区实现
     * （quark-auto-save 的 `auto_unarchive.py`）。没有官方文档，
     * 字段随时可能变 —— 调用方应把它当成可失效的能力，
     * 失败要有清晰降级，不能当成崩溃。
     *
     * ## 解压产物落在哪
     *
     * `to_pdir_fid` 指定的目录下，**自动建一个与压缩包同名的子目录**。
     * 这是真实网盘文件，占用户容量 —— 所以调用方必须落账本、
     * 并在合适时机精确删除（见 ArchiveLedger）。
     *
     * @param pwd 加密包的密码，空串表示不提供
     * @return task_id，用于 [pollUnarchive]
     */
    suspend fun unarchive(
        cookie: String,
        fid: String,
        toPdirFid: String = "0",
        pwd: String = "",
    ): String = withContext(Dispatchers.IO) {
        val payload = driveJson(
            cookie = cookie,
            path = "/archive/unarchive",
            method = "POST",
            body = JSONObject()
                .put("fid", fid)
                .put("to_pdir_fid", toPdirFid)
                /*
                 * conflict_mode=3：同名时自动重命名。
                 *
                 * 不能覆盖（那会毁掉用户已有文件），也不能失败
                 * （用户会以为功能坏了）。重命名最安全。
                 */
                .put("conflict_mode", 3)
                .put("suffix_type", 0)
                .put("pwd", pwd)
                .put("select_mode", 0),
        )

        val code = payload.optInt("code", -1)
        if (code != 0) {
            val msg = payload.optString("message").ifEmpty { "云解压失败" }
            throw IOException("$msg（code=$code）")
        }
        payload.optJSONObject("data")?.optString("task_id").orEmpty()
            .ifEmpty { throw IOException("云解压没返回 task_id") }
    }

    /**
     * 查询解压任务。
     *
     * @return 任务状态 + 解压产物目录（完成时）
     */
    suspend fun pollUnarchive(cookie: String, taskId: String): UnarchiveTask =
        withContext(Dispatchers.IO) {
            val payload = driveJson(
                cookie = cookie,
                path = "/task",
                query = mapOf(
                    "task_id" to taskId,
                    "retry_index" to "0",
                ),
            )

            val code = payload.optInt("code", -1)
            if (code != 0) {
                return@withContext UnarchiveTask(
                    status = UnarchiveTask.Status.FAILED,
                    message = payload.optString("message").ifEmpty { "查询任务失败" },
                )
            }

            val data = payload.optJSONObject("data")
            val rawStatus = data?.optInt("status", -1) ?: -1
            val status = when (rawStatus) {
                0, 1 -> UnarchiveTask.Status.RUNNING
                2 -> UnarchiveTask.Status.DONE
                3 -> UnarchiveTask.Status.FAILED
                else -> UnarchiveTask.Status.RUNNING
            }

            /*
             * 完成时直接给出解压产物的 fid。
             *
             * 有这个就不必再去根目录搜同名目录 —— 省一次请求，
             * 也避免「同名目录有多个」时认错（那会导致清理时
             * 删掉用户自己的同名目录，是绝对要避免的事故）。
             */
            val produced = ArrayList<DriveEntry>()
            data?.optJSONObject("unarchive_result")?.optJSONArray("list")?.let { list ->
                for (i in 0 until list.length()) {
                    val o = list.optJSONObject(i) ?: continue
                    val pfid = o.optString("fid")
                    if (pfid.isEmpty()) continue
                    produced.add(
                        DriveEntry(
                            fid = pfid,
                            fidToken = "",
                            name = o.optString("file_name"),
                            size = 0L,
                            isDir = true,
                        )
                    )
                }
            }

            UnarchiveTask(
                status = status,
                produced = produced,
                message = data?.optString("task_title").orEmpty(),
            )
        }

    /**
     * 创建一个目录（存在则返回它的 fid）。
     *
     * 云解压的 `to_pdir_fid` 需要一个真实目录 fid，
     * 所以第一次用之前要先确保专用目录存在。
     */
    suspend fun ensureDir(cookie: String, parentFid: String, name: String): String =
        withContext(Dispatchers.IO) {
            // 先看父目录下有没有同名的
            listAll(cookie, parentFid).firstOrNull { it.isDir && it.name == name }
                ?.let { return@withContext it.fid }

            val payload = driveJson(
                cookie = cookie,
                path = "/file",
                method = "POST",
                body = JSONObject()
                    .put("pdir_fid", parentFid)
                    .put("file_name", name)
                    .put("dir_path", "")
                    .put("dir_init_lock", false),
            )
            val code = payload.optInt("code", -1)
            if (code != 0) {
                val msg = payload.optString("message").ifEmpty { "创建目录失败" }
                throw IOException("$msg（code=$code）")
            }
            payload.optJSONObject("data")?.optString("fid").orEmpty()
                .ifEmpty { throw IOException("创建目录没返回 fid") }
        }

    /**
     * 删除文件/目录（**只用于删自己解压出来的产物**）。
     *
     * ## 安全约束（写死在调用侧）
     *
     * 这里只提供「按 fid 删」的原子操作。调用方**必须**保证
     * fid 来自解压任务返回的 `unarchive_result`，并且记在账本里。
     * 绝不允许传入用户自己的 fid，也绝不允许按目录名批量删。
     *
     * @return 成功删除的数量
     */
    suspend fun deleteFids(cookie: String, fids: List<String>): Int =
        withContext(Dispatchers.IO) {
            if (fids.isEmpty()) return@withContext 0
            val payload = driveJson(
                cookie = cookie,
                path = "/file/delete",
                method = "POST",
                body = JSONObject()
                    .put("action_type", 2)
                    .put("filelist", org.json.JSONArray(fids))
                    .put("exclude_fids", org.json.JSONArray()),
            )
            val code = payload.optInt("code", -1)
            if (code != 0) {
                val msg = payload.optString("message").ifEmpty { "删除失败" }
                throw IOException("$msg（code=$code）")
            }
            fids.size
        }

    /**
     * 列出某个目录的全部条目，自动翻页。
     *
     * 为什么必须翻页：`/file/sort` 单页最多 100 条，只查第一页会让
     * 目录条目多时「查重」和「diff」双双失效。
     *
     * 用「返回条数 < 每页大小」判断到底，不依赖 `_total` 字段 ——
     * 那个字段在不同接口里含义不完全一致，用实际长度更稳。
     *
     * @param pdirFid 目录 fid，`"0"` 是根目录
     */
    suspend fun listAll(cookie: String, pdirFid: String = "0"): List<DriveEntry> {
        val all = mutableListOf<DriveEntry>()

        for (page in 1..MAX_LIST_PAGES) {
            val payload = driveJson(
                cookie = cookie,
                path = "/file/sort",
                query = mapOf(
                    "pdir_fid" to pdirFid,
                    "_page" to page.toString(),
                    "_size" to LIST_PAGE_SIZE.toString(),
                    "_fetch_total" to "1",
                    "_sort" to "file_type:asc,updated_at:desc",
                ),
            )

            val list = payload.optJSONObject("data")?.optJSONArray("list") ?: break

            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val fid = item.optString("fid")
                if (fid.isEmpty()) continue
                all.add(
                    DriveEntry(
                        fid = fid,
                        fidToken = "",
                        name = item.optString("file_name"),
                        size = item.optLong("size"),
                        isDir = item.optBoolean("dir") || item.optInt("file_type") == 0,
                    )
                )
            }

            // 不满一页说明已经是最后一页
            if (list.length() < LIST_PAGE_SIZE) break
        }

        return all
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
     * 建播放会话。
     *
     * ## 优先原文件，拿不到才回退转码流
     *
     * 这是画质的关键分叉。夸克有两条完全不同的取流路径：
     *
     * ### ① `/file/download` → 原文件（首选）
     *
     * 返回 `dl-*.pds.quark.cn` 的直链，`Content-Type: video/mp4`，
     * 总字节数与原文件**完全相等**。实测 3.04GB 的片子拿到
     * `Content-Range: bytes 0-4095/3260445630`，正是原文件。
     *
     * **但必须用客户端 UA** —— 这是踩过的坑：
     *   浏览器 UA  → `code=23018 download file size limit`（20MB 以上全拒）
     *   客户端 UA  → 直接给直链，无大小限制
     *
     * 夸克用 UA 区分「网页用户」和「客户端用户」，网页端被故意限制，
     * 逼你装客户端。用 `quark-cloud-drive/2.5.20 ... Electron` 这个 UA
     * 就等同于是客户端在请求。OpenList / AList 用的也是同一个 UA，
     * 所以 NextPlayer 那条链路能播原画。
     *
     * ### ② `/file/play` → 转码流（回退）
     *
     * 返回 m3u8，可能是预生成的转码版本。实测有些片子
     * `video_list` 给 1440x810 / 1123kbps，而原文件是 1920x1080 / 2728kbps。
     * 只在 ① 失败时用。
     *
     * ## 什么时候 ① 会失败
     *
     * - 非会员账号可能被限
     * - 极少数文件类型夸克不允许直出
     * 失败不抛异常，静默回退 —— 能播比高画质重要。
     */
    suspend fun createPlaySession(
        cookie: String,
        fid: String,
        resolution: String = "raw",
    ): PlaySession = withContext(Dispatchers.IO) {
        Log.i(TAG, "createPlaySession fid=$fid 先试原文件")
        // 先试原文件
        fetchOriginalSession(cookie, fid)?.let {
            Log.i(TAG, "✅ 原文件路径成功：${it.totalBytes} 字节")
            return@withContext it
        }

        Log.w(TAG, "原文件路径失败，回退转码流")
        // 回退：转码流
        fetchTranscodedSession(cookie, fid, resolution).also {
            Log.i(TAG, "转码流路径：${it.width}x${it.height} isOriginal=${it.isOriginal}")
        }
    }

    /**
     * 尝试直接拿原文件。
     *
     * 成功返回 PlaySession（isOriginal=true），失败返回 null。
     *
     * ## 为什么用客户端 UA
     *
     * 见 [createPlaySession] 的注释 —— 浏览器 UA 会被 20MB 大小限制挡住。
     */
    private suspend fun fetchOriginalSession(
        cookie: String,
        fid: String,
    ): PlaySession? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$API_BASE/file/download?pr=ucpro&fr=pc")
                .headers(downloadHeaders(cookie))
                .post(
                    JSONObject().put("fids", JSONArray().put(fid)).toString()
                        .toRequestBody(JSON_MEDIA)
                )
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null

                val text = response.body?.string() ?: return@withContext null
                val payload = try {
                    JSONObject(text)
                } catch (e: Exception) {
                    return@withContext null
                }
                if (payload.optInt("status") != 200) return@withContext null

                val item = payload.optJSONArray("data")?.optJSONObject(0)
                    ?: return@withContext null
                val downloadUrl = item.optString("download_url").takeIf { it.isNotEmpty() }
                    ?: return@withContext null

                // 合并 set-cookie：媒体请求需要 __puus
                val mergedCookie = mergeCookies(cookie, response)

                /*
                 * 探测确实能播。
                 *
                 * 不做这一步就直接交给播放器，可能拿到一个 403 页面
                 * 或者过期的地址 —— 那时报错已经离真因很远了。
                 */
                val probe = probeMedia(downloadUrl, mergedCookie)
                if (!probe.usable) {
                    Log.w(TAG, "原文件探测失败（HTTP ${probe.status}），回退转码流")
                    return@withContext null
                }

                /*
                 * 顺带取元信息（时长、分辨率）。
                 *
                 * 原文件路径没有 `/file/play` 那套 meta，但我们的 UI
                 * 依赖时长做进度条和续播。从 `/file/play` 单独取一次
                 * meta 很浪费（多一次请求），改用文件列表里已有的 size
                 * 加上 player 自己解析出的 duration。
                 *
                 * 这里只填能确定的：总字节数。时长交给播放器。
                 */
                PlaySession(
                    mediaUrl = downloadUrl,
                    cookie = mergedCookie,
                    isHls = false,
                    durationMs = 0L,
                    width = 0,
                    height = 0,
                    fid = fid,
                    isOriginal = true,
                    resolution = "raw",
                    userAgent = DOWNLOAD_USER_AGENT,
                    totalBytes = probe.totalBytes,
                    /*
                     * 文件名和容器类型都是这个响应白送的。
                     *
                     * 有扩展名就不用 sniff 猜容器 —— 外挂字幕要注入
                     * 视频流时必须知道用哪个解析器，靠猜的话
                     * Media3 得读连续文件头，会把并行拉流逼回单连接。
                     */
                    fileName = item.optString("file_name"),
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "取原文件失败：${e.message}")
            null
        }
    }

    /**
     * 回退路径：走 `/file/play` 拿转码流。
     *
     * 这是最初的实现，保留作为兼容兜底。
     */
    private suspend fun fetchTranscodedSession(
        cookie: String,
        fid: String,
        resolution: String,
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
            val meta = data.optJSONObject("meta")
            val mergedCookie = mergeCookies(cookie, response)

            /**
             * 探测这个地址到底是 HLS 清单还是直连媒体文件。
             *
             * 不能靠 URL 猜 —— 实测同一个 `video-play` 前缀，
             * 有时返回 `#EXTM3U` 开头的 m3u8，有时直接返回 MP4
             * （`ftypisom` 头）。用错解析器就是
             * `ERROR_CODE_PARSING_MANIFEST_MALFORMED`。
             *
             * 只取前 1KB，代价很小；取不到就按非 HLS 处理，
             * 让 ExoPlayer 走渐进式解析。
             */
            val isHls = probeIsHls(manifest, mergedCookie)

            /*
             * 解析 video_list 拿到**实际会播出的画质**。
             *
             * meta 是原文件的参数，video_list 才是真正下发的流。
             * 两者不一致时说明夸克给的是转码流 —— 实测证据：
             *
             *   1819MB 的片子：video_list 1920x1080 / 2024kbps /
             *     format="mov,mp4,..." / size=1907205681（= 原文件大小）
             *     -> 直接给原文件 ✅
             *
             *   3109MB 的片子：video_list 1440x810 / 1123kbps /
             *     format="m3u8" / size=1374703526（原文件 3260445630）
             *     -> 给了预生成的转码流 ⚠️
             *
             * 判据用 size 比对而不是分辨率：有些片子原文件本身就是
             * 1440x810，只看分辨率会误报。
             */
            val stream = data.optJSONArray("video_list")?.optJSONObject(0)
            val streamSize = stream?.optLong("size") ?: 0L
            val fileSize = data.optLong("size")
            val isM3u8 = stream?.optString("format")?.contains("m3u8") == true

            /*
             * 是不是原文件。
             *
             * 三个条件同时成立才算：
             *   ① 流大小 == 文件大小（转码必然改变大小）
             *   ② 不是 m3u8 转码格式
             *   ③ 尺寸与 meta 一致（兜底）
             */
            val isOriginal = !isM3u8 &&
                streamSize > 0L &&
                fileSize > 0L &&
                streamSize == fileSize &&
                stream?.optInt("width") == meta?.optInt("width")

            PlaySession(
                mediaUrl = manifest,
                cookie = mergedCookie,
                isHls = isHls,
                durationMs = meta?.optLong("duration") ?: 0L,
                width = stream?.optInt("width") ?: meta?.optInt("width") ?: 0,
                height = stream?.optInt("height") ?: meta?.optInt("height") ?: 0,
                fid = fid,
                actualBitrate = stream?.optInt("bitrate") ?: (meta?.optInt("bitrate") ?: 0),
                originalWidth = meta?.optInt("width") ?: 0,
                originalHeight = meta?.optInt("height") ?: 0,
                originalBitrate = meta?.optInt("bitrate") ?: 0,
                originalSizeBytes = fileSize,
                isOriginal = isOriginal,
                resolution = resolution,
            )
        }
    }

    /**
     * 取地址开头的一小段，判断是不是 m3u8。
     *
     * 判据是内容而不是扩展名：HLS 清单一定以 `#EXTM3U` 开头；
     * MP4 则是二进制，`ftyp` 在第 4~8 字节。
     */
    private suspend fun probeIsHls(url: String, cookie: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("user-agent", USER_AGENT)
                    .header("referer", "https://pan.quark.cn/")
                    .header("cookie", cookie)
                    .header("range", "bytes=0-1023")
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) return@withContext false
                    val bytes = response.body?.bytes() ?: return@withContext false
                    val head = String(bytes, Charsets.UTF_8).trimStart()
                    head.startsWith("#EXTM3U")
                }
            } catch (e: Exception) {
                // 探测失败不阻断播放，交给 ExoPlayer 按渐进式试
                false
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

    /**
     * 下载类接口的请求头 —— 用客户端 UA。
     *
     * `/file/download` 对浏览器 UA 有大小限制（code=23018），
     * 换成客户端 UA 才放行。详见 [DOWNLOAD_USER_AGENT]。
     */
    private fun downloadHeaders(cookie: String): Headers = Headers.Builder()
        .add("user-agent", DOWNLOAD_USER_AGENT)
        .add("origin", "https://pan.quark.cn")
        .add("referer", "https://pan.quark.cn/")
        .add("accept", "application/json, text/plain, */*")
        .add("cookie", cookie)
        .build()

    /**
     * 把响应下发的 set-cookie 并进现有 cookie。
     *
     * 关键是 `__puus` —— CDN 和 PDS 都认它，缺了会 403。
     */
    private fun mergeCookies(cookie: String, response: okhttp3.Response): String {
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
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** 探测结果。 */
    private data class MediaProbe(
        val usable: Boolean,
        val status: Int,
        val totalBytes: Long,
    )

    /**
     * 探测一个媒体地址是否真的能播。
     *
     * 只取前 1KB。判据：
     *   ① HTTP 200 或 206
     *   ② 拿到 total size（原文件才有，转码清单是 chunked）
     *   ③ 不是 HTML/XML 错误页（403 页面常常 200 回来）
     *
     * 不做这一步就把地址交给播放器，出错时离真因太远 ——
     * 用户只会看到「播放失败」，不知道是地址过期还是权限问题。
     */
    private suspend fun probeMedia(url: String, cookie: String): MediaProbe =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("user-agent", DOWNLOAD_USER_AGENT)
                    .header("referer", "https://pan.quark.cn/")
                    .header("cookie", cookie)
                    .header("range", "bytes=0-1023")
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        return@withContext MediaProbe(false, response.code, 0L)
                    }
                    val bytes = response.body?.bytes() ?: return@withContext MediaProbe(
                        false, response.code, 0L,
                    )

                    // 取总大小：Content-Range 形如 "bytes 0-1023/3260445630"
                    val range = response.header("Content-Range").orEmpty()
                    val total = range.substringAfterLast('/', "0").toLongOrNull() ?: 0L

                    /*
                     * 错误页识别。
                     *
                     * PDS 在鉴权失败时会返回 200 + 一个 XML/HTML 错误体，
                     * 不检查就会被当成媒体文件，播放器报看不懂的解码错误。
                     */
                    val head = String(bytes, Charsets.ISO_8859_1).trimStart()
                    val looksLikeError = head.startsWith("<?xml") ||
                        head.startsWith("<!DOCTYPE") ||
                        head.startsWith("<html") ||
                        head.startsWith("{")

                    MediaProbe(
                        usable = !looksLikeError && total > 0L,
                        status = response.code,
                        totalBytes = total,
                    )
                }
            } catch (e: Exception) {
                MediaProbe(false, 0, 0L)
            }
        }

    /**
     * 下载一个视频的缩略图字节。
     *
     * ## 三步链路（真机实测，见 docs/分类细化设计.md）
     *
     * ```
     * GET /file/video/thumbnail?fid=xxx   带 __puus
     *   → 302 Location: https://thumb-c-zb.drive.quark.cn/...?auth_key=...
     *   → 那个 CDN 地址**不带任何凭证**也返回 200 + image/webp
     * ```
     *
     * ## 为什么必须先有 __puus（踩了很久的坑）
     *
     * 不带它时这个接口固定返回：
     *
     * ```
     * 401 {"code":31001,"message":"require login [auth miss]"}
     * ```
     *
     * 而同一个 cookie 下 `/file/sort` 是 200 —— 所以不是 cookie 过期。
     *
     * 真相来自 AList 的 PR#9596：`__puus` 约 3 小时过期，
     * 且**夸克只在请求不带它时才重新签发**。所以只要手上没有
     * `__puus`，服务端就会在任意 API 的响应头里 `Set-Cookie` 发一个。
     * 拿到后整个缩略图链路才通。
     *
     * @return WebP 字节；任何一步失败返回 null（调用方回退占位图）
     */
    suspend fun fetchThumbnail(
        cookie: String,
        fid: String,
    ): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val ck = cookieWithPuus(cookie)
            val url = "$API_BASE/file/video/thumbnail?fid=$fid"

            /*
             * 手动跟随重定向：OkHttp 默认会跟，但我们需要在跟之前
             * 拿一次 Set-Cookie（有些跳转本身也会刷新 __puus），
             * 而且 CDN 那一步不需要带 cookie —— 带着反而多泄露一次登录态。
             */
            val req = Request.Builder().url(url).headers(baseHeaders(ck)).build()

            client.newCall(req).execute().use { resp ->
                capturePuus(resp)

                val target = when (resp.code) {
                    in 300..399 -> resp.header("Location")
                    200 -> null      // 直接给字节了（少见，但别当错）
                    else -> null
                }

                // 情况 A：直接返回图片字节
                if (target == null && resp.isSuccessful) {
                    val ct = resp.header("Content-Type").orEmpty()
                    if (ct.startsWith("image/")) {
                        return@use resp.body?.bytes()
                    }
                    // 不是图片 → 大概率是 401 JSON，走失败路径
                    return@use null
                }

                if (target == null) {
                    Log.w("Quark", "缩略图失败 HTTP ${resp.code} fid=$fid")
                    return@use null
                }

                // 情况 B：302 → CDN。**这一步不带 cookie**
                val cdnReq = Request.Builder().url(target)
                    .header("user-agent", USER_AGENT)
                    .build()
                client.newCall(cdnReq).execute().use { img ->
                    if (!img.isSuccessful) {
                        Log.w("Quark", "缩略图 CDN 失败 HTTP ${img.code} fid=$fid")
                        return@use null
                    }
                    img.body?.bytes()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Quark", "取缩略图异常 fid=$fid：${e.message}")
            null
        }
    }

    /*
     * ────────────────────────────── __puus 管理 ──────────────────────────────
     *
     * 一个进程内缓存 + 一个「没有就去要」的补充动作。刻意不持久化到磁盘：
     * 它 3 小时就过期，落盘的收益抵不上「磁盘里存着一份过期值、
     * 而代码以为有效从而不去刷新」的风险。
     */

    @Volatile
    private var cachedPuus: String? = null

    /** 从响应头里捡 `__puus`（夸克只在不带它时下发）。 */
    private fun capturePuus(resp: okhttp3.Response) {
        try {
            for (h in resp.headers.values("Set-Cookie")) {
                val m = Regex("__puus=([^;\\s]+)").find(h) ?: continue
                cachedPuus = m.groupValues[1]
                return
            }
        } catch (e: Exception) {
            // 拿不到就算了，不影响主流程
        }
    }

    /**
     * 拿到一个带 `__puus` 的 cookie。
     *
     * 有缓存就用缓存；没有就发一次最轻的请求让服务端下发。
     * 用 `/config` 而不是 `/file/sort`：它不需要参数、不读用户数据。
     */
    private suspend fun cookieWithPuus(cookie: String): String {
        val have = cachedPuus
        if (have != null && "__puus=" in cookie) {
            // cookie 里已经带了，别重复加
            return cookie
        }

        if (have == null) {
            try {
                val req = Request.Builder()
                    .url("$API_BASE/config?pr=ucpro&fr=pc")
                    .headers(baseHeaders(cookie))
                    .build()
                client.newCall(req).execute().use { resp ->
                    capturePuus(resp)
                }
            } catch (e: Exception) {
                Log.w("Quark", "取 __puus 失败：${e.message}")
            }
        }

        val puus = cachedPuus ?: return cookie
        if ("__puus=" in cookie) return cookie
        return cookie.trimEnd(';', ' ') + "; __puus=" + puus
    }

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
            /*
             * 顺手捡 __puus。
             *
             * 夸克只在不带它时下发，所以正常业务请求（列目录、指纹）
             * 天然就会触发 Set-Cookie —— 我们只要别把响应头丢掉，
             * 缩略图那边就不用额外发一次"要 token"的请求。
             */
            capturePuus(response)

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

        /**
         * 客户端 UA —— 拿原文件的关键。
         *
         * ## 为什么必须用这个
         *
         * 夸克用 UA 区分「网页用户」和「客户端用户」，并且**故意限制网页端**：
         *
         *   `/file/download` + 浏览器 UA
         *     → `code=23018 download file size limit`（实测 20MB 以上全拒）
         *
         *   `/file/download` + 这个客户端 UA
         *     → 直接返回 `dl-*.pds.quark.cn` 直链，无大小限制
         *
         * 挡住网页端是商业策略（逼装客户端），不是技术限制。
         * 用一个声明自己是客户端 Electron 外壳的 UA 就绕过了。
         *
         * OpenList / AList 用的就是这串（见其 quark 驱动 meta.go），
         * 所以 NextPlayer 那条链路能播原画 —— 我们之前一直用浏览器 UA，
         * 才误判成「夸克只给转码流」。
         *
         * ## 会被封吗
         *
         * 它声明的是夸克自己的官方客户端身份，不是伪装第三方。
         * 但这是对服务端策略的规避，万一夸克改了判定规则会失效 ——
         * 届时自动回退到 `/file/play` 的转码流，功能不受影响，只是画质降级。
         */
        const val DOWNLOAD_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 " +
                "Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch"

        private const val TAG = "QuarkApi"

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /**
         * `/file/sort` 单页大小。
         *
         * 100 是夸克这个接口的常见上限；用「返回条数 < 本值」判断是否到底。
         */
        private const val LIST_PAGE_SIZE = 100

        /**
         * 翻页上限，防止服务端异常时死循环。
         *
         * 20 页 × 100 = 2000 个条目。真超过这个量级，判重已经不是
         * 最该关心的问题了 —— 用户该先整理网盘。
         */
        private const val MAX_LIST_PAGES = 20

        /**
         * `/file/info/path_list` 单次最多问多少个路径。
         *
         * 实测 51 个报 `Bad Parameter: [fids size limit]`，
         * 所以 50 是硬上限（见 docs/STRM与增量扫描调研.md §5.7）。
         */
        private const val PATH_LIST_LIMIT = 50

        /** 文件名里常见的分隔符，用于字幕匹配。 */
        private const val NAME_SEPARATORS = "._- "

        /**
         * 集数标记。出现这些就说明是剧集，不能靠"片名相同"宽松匹配。
         *
         * 覆盖：S01E01 / e01 / 第 3 集 / 第3话 / EP02
         */
        private val EPISODE_MARK =
            Regex("""(?i)(S\d{1,2}E\d{1,3}|EP?\d{1,3}|第\s*\d+\s*[集话期])""")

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
