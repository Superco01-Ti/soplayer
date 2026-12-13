package app.soplayer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Web 页面需要、后端已有的那几项「杂项能力」。
 *
 * ## 为什么要单独一层
 *
 * 这些能力分属不同的 Store / Api（AI 配置在 [AiConfig]，缩略图在
 * [ThumbStore] + [QuarkApi]，自建源在 [ExternalSourceStore]…），
 * 桥接层要一个个转发的话，[WebUiHost] 会长出一堆形状各异的回调。
 *
 * 这里收一层：**每个方法对应一个页面动作**，输入输出都是页面要的形状，
 * 桥接层只负责转发和回调。
 */
class WebSupport(
    private val viewModel: AppViewModel,
    private val quark: QuarkApi,
) {

    private fun ctx(): Context = viewModel.getApplication()

    // ============================================================ AI 配置

    /**
     * AI 配置现状 → JSON（设置页填表单用）。
     *
     * 只回显配置的**状态**，不回 apiKey 明文 ——
     * 页面上的 Key 输入框显示掩码，用户改了就填新的。
     */
    fun aiConfig(): String = runCatching {
        val cfg = AiConfig(ctx())
        JSONObject().apply {
            put("ok", true)
            put("provider", cfg.currentProvider.name)
            put("protocol", cfg.protocol.id)
            put("baseUrl", cfg.baseUrl)
            put("model", cfg.model)
            put("isReady", cfg.isReady)
            put("hasKey", cfg.apiKey.isNotBlank())
            put("lastTestOk", cfg.lastTestOk)
            put("lastTestMessage", cfg.lastTestMessage)
            put("lastTestAt", cfg.lastTestAt)
            /* 预设服务商：页面的下拉框要 */
            put("providers", JSONArray().also { arr ->
                AiConfig.Provider.entries.forEach { p ->
                    arr.put(JSONObject().apply {
                        put("id", p.name)
                        put("label", p.label)
                        put("defaultBaseUrl", p.baseUrl)
                        put("supportsModelList", p.supportsModelList)
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 保存 AI 配置。
     *
     * @param providerId 服务商 id（OPENAI / DEEPSEEK…）
     * @param baseUrl 自定义端点，空 = 用预设
     * @param apiKey 空 = 不改（保留原值）
     * @param model 模型名
     */
    fun saveAiConfig(
        providerId: String,
        baseUrl: String,
        apiKey: String,
        model: String,
    ): String = runCatching {
        val cfg = AiConfig(ctx())
        val prov = AiConfig.Provider.entries.firstOrNull { it.name == providerId }
            ?: throw IllegalArgumentException("不认识的服务商")
        cfg.currentProvider = prov
        if (baseUrl.isNotBlank()) cfg.baseUrl = baseUrl
        if (apiKey.isNotBlank()) cfg.apiKey = apiKey
        if (model.isNotBlank()) cfg.model = model
        JSONObject().apply {
            put("ok", true)
            put("isReady", cfg.isReady)
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 连通性测试（设置页「测试连通性」按钮）。
     *
     * 成功 → 带上服务端回显的耗时；失败 → 把原因说清楚。
     */
    suspend fun testAiConfig(
        providerId: String = "",
        baseUrl: String = "",
        apiKey: String = "",
        model: String = "",
    ): String = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = AiConfig(ctx(), AiConfig.Draft(providerId, baseUrl, apiKey, model))
            /* 端点 + Key 是底线；模型名允许为空（见下方退化） */
            if (cfg.baseUrl.isBlank() || cfg.apiKey.isBlank()) {
                return@runCatching err("先填接口地址和 API Key")
            }
            val client = AiClient(cfg)
            /*
             * 没填模型名时不做补全测试。
             *
             * 补全请求必须带 model，硬发只会得到 400/404，看起来像
             * 「配置错了」其实只是还没选模型。这里退化成拉一次 /models：
             * 同样能验证「网络通 + Key 对」，而且不消耗 token。
             */
            val r = if (cfg.model.isBlank()) {
                runCatching {
                    val models = client.listModels()
                    AiClient.TestResult(
                        ok = true,
                        message = "认证正常（拉到 ${models.size} 个模型）· 选好模型名后可再测完整连通",
                        echo = null,
                    )
                }.getOrElse { e ->
                    /* getOrElse 的 lambda 收 Throwable，explain 要 Exception */
                    AiClient.TestResult(
                        ok = false,
                        message = if (e is Exception) client.explain(e) else (e.message ?: "未知错误"),
                    )
                }
            } else {
                client.test()
            }
            /*
             * 把结果记进配置。
             *
             * [AiConfig.lastTestOk] / [AiConfig.lastTestMessage] /
             * [AiConfig.lastTestAt] 三个属性早就定义好了（按供应商隔离，
             * 切走再切回不会串），但一直没人写 —— 于是设置页的
             * 「上次测试通过 / 未测试」永远显示初始值，刷新一下就丢。
             */
            cfg.lastTestOk = r.ok
            cfg.lastTestMessage = r.message
            cfg.lastTestAt = System.currentTimeMillis()
            JSONObject().apply {
                put("ok", r.ok)
                put("message", r.message)
                r.echo?.let { put("echo", it) }
                put("model", cfg.model)
            }.toString()
        }.getOrElse { err(it) }
    }

    /**
     * 检查更新：问 GitHub Releases 有没有比当前新的版本。
     *
     * ## 为什么查 Releases 而不是 commit
     *
     * 用户要的是「能装的包」——Releases 里挂着 APK 才算可用更新，
     * commit 只能说明代码变了。
     *
     * 仓库没发过 Release 时 API 返回 404，这不是错误，是「还没有发布版本」，
     * 要如实说出来，别让用户以为是网络挂了。
     */
    suspend fun checkUpdate(): String = withContext(Dispatchers.IO) {
        runCatching {
            val ctx = ctx()
            val current = runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
            }.getOrNull().orEmpty().ifBlank { "0" }

            val req = okhttp3.Request.Builder()
                .url("https://api.github.com/repos/Superco01-Ti/soplayer/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "SoPlayer/" + current)
                .build()

            okhttp3.OkHttpClient.Builder()
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .build()
                .newCall(req).execute().use { resp ->
                    if (resp.code == 404) {
                        return@use JSONObject().apply {
                            put("ok", true)
                            put("hasRelease", false)
                            put("current", current)
                            put("message", "还没有发布版本")
                        }
                    }
                    if (!resp.isSuccessful) {
                        return@use JSONObject().apply {
                            put("ok", false)
                            put("current", current)
                            put("error", "检查失败（HTTP " + resp.code + "）")
                        }
                    }
                    val body = resp.body?.string().orEmpty()
                    val json = JSONObject(body)
                    val tag = json.optString("tag_name").trim().trimStart('v', 'V')
                    val url = json.optString("html_url")
                    /*
                     * 找出 APK 附件。应用内更新要的就是这个直链，
                     * release 页面地址只能让用户自己点，体验差一截。
                     */
                    /*
                     * 更新说明：Release 的 body 是 Markdown，直接塞给页面
                     * 会显示一堆 ## 和 **。这里只做「去掉标记、保留句子」，
                     * 不做完整 Markdown 渲染 —— 简介要的是能读，不是排版。
                     *
                     * 截断在 600 字：太长的说明用户不读，还撑满弹层。
                     */
                    val notes = cleanNotes(json.optString("body"))
                    var apkUrl = ""
                    var apkName = ""
                    json.optJSONArray("assets")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val a = arr.optJSONObject(i) ?: continue
                            val nm = a.optString("name")
                            if (nm.endsWith(".apk", ignoreCase = true)) {
                                apkUrl = a.optString("browser_download_url")
                                apkName = nm
                                break
                            }
                        }
                    }
                    /* 版本比较只看数字段，够用且不会因为后缀差异误判 */
                    val newer = compareVersion(tag, current) > 0
                    android.util.Log.i(
                        "UpdateCheck",
                        "current=" + current + " latest=" + tag + " hasUpdate=" + newer,
                    )
                    JSONObject().apply {
                        put("ok", true)
                        put("hasRelease", true)
                        put("current", current)
                        put("latest", tag)
                        put("url", url)
                        put("apkUrl", apkUrl)
                        put("notes", notes)
                        put("apkName", apkName)
                        put("hasUpdate", newer)
                        put("message", if (newer) "发现新版本 " + tag else "已是最新")
                    }
                }
        }.getOrElse { e ->
            /*
             * 网络异常原样抛给页面会很难看：`UnknownHostException:
             * Unable to resolve host "api.github.com"` 一整行糊进「检查更新」
             * 那一行，能把布局撑烂，用户也读不懂。
             *
             * 翻成人话，并给可操作的下一步 —— 国内最常见的就是
             * 代理/DNS 没有兜住 api.github.com。
             */
            JSONObject().apply {
                put("ok", false)
                put("current", "")
                put("error", friendlyNetError(e))
            }.toString()
        }.toString()
    }

    /**
     * Markdown → 能直接显示的中文段落。
     *
     * 只做四件事：去标题井号、去粗体星号、去行首列表符号、压掉多余空行。
     * 代码块和链接不特殊处理 —— 更新说明本来就该写成普通句子，
     * 真出现 `[text](url)` 也会作为文本显示，不会误导。
     */
    private fun cleanNotes(md: String): String {
        if (md.isBlank()) return ""
        val lines = md.lines().map { raw ->
            raw.trim()
                .removePrefix("## ").removePrefix("### ").removePrefix("# ")
                .removePrefix("- ").removePrefix("* ")
                .replace("**", "")
                .replace("`", "")
        }
        return lines.joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
            .take(600)
    }

    /** 网络异常 → 用户能读懂的一句话（附带该查什么）。 */
    private fun friendlyNetError(e: Throwable): String {
        val name = e.javaClass.simpleName
        val msg = e.message.orEmpty()
        return when {
            name.contains("UnknownHost") || msg.contains("Unable to resolve host") ->
                "解析不到 api.github.com，检查网络或代理"
            name.contains("SocketTimeout") || msg.contains("timed out") ->
                "连接超时，网络可能不通"
            name.contains("SSL") || name.contains("Cert") ->
                "HTTPS 证书校验失败"
            else -> "检查失败：" + msg.take(40).ifBlank { name }
        }
    }

    /**
     * 下载新版本 APK（实例入口，转发到静态实现）。
     *
     * 落 `cacheDir/updates/`，与 FileProvider 的 `file_paths.xml` 白名单对应 ——
     * 只有这个目录下的文件能被交给系统安装器。
     *
     * 进度通过 [onProgress] 回调（已下载字节 / 总字节，总长未知时总数为 0）。
     */
    suspend fun downloadUpdate(
        url: String,
        onProgress: ((Long, Long) -> Unit)? = null,
        onStage: ((String) -> Unit)? = null,
    ): Result<String> = downloadUpdateStatic(ctx(), url, onProgress, onStage)

    /** 当前已安装包的签名摘要（SHA-256，十六进制）。 */
    private fun currentSignatureDigest(ctx: android.content.Context): String = runCatching {
        val pm = ctx.packageManager
        val info = pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
        val signers = info.signingInfo?.apkContentsSigners ?: return ""
        signers.joinToString(",") { sha256Hex(it.toByteArray()) }
    }.getOrDefault("")

    /** 指定 APK 文件的签名摘要。 */
    private fun archiveSignatureDigest(ctx: android.content.Context, path: String): String = runCatching {
        val pm = ctx.packageManager
        val flags = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        val info = pm.getPackageArchiveInfo(path, flags) ?: return ""
        val signers = info.signingInfo?.apkContentsSigners ?: return ""
        signers.joinToString(",") { sha256Hex(it.toByteArray()) }
    }.getOrDefault("")

    private fun sha256Hex(data: ByteArray): String = runCatching {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.digest(data).joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    /**
     * 拉起系统安装器。
     *
     * 走 FileProvider 的 content:// URI —— file:// 在 Android 7+ 会直接抛
     * FileUriExposedException。还要 `FLAG_GRANT_READ_URI_PERMISSION`，
     * 否则安装器读不到文件。
     *
     * 注意 `REQUEST_INSTALL_PACKAGES` 是**安装未知来源**的前提，
     * 用户第一次装会被系统拦一次、要求手动允许，这是平台行为，不绕。
     */
    fun installApk(path: String) {
        val ctx = ctx()
        val file = java.io.File(path)
        if (!file.isFile) throw IllegalStateException("安装包不存在")
        val uri = androidx.core.content.FileProvider.getUriForFile(
            ctx,
            ctx.packageName + ".fileprovider",
            file,
        )
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }

    /**
     * 下载 + 安装一条龙，进度推给页面。
     *
     * 分两步是为了让页面能看到进度条，而不是一点就等几十秒没反馈。
     */
    suspend fun updateTo(
        apkUrl: String,
        onProgress: ((Long, Long) -> Unit)? = null,
        onReady: ((String) -> Unit)? = null,
        onStage: ((String) -> Unit)? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val r = downloadUpdate(apkUrl, onProgress, onStage)
        r.mapCatching { path ->
            onReady?.invoke(path)
            withContext(Dispatchers.Main) { installApk(path) }
        }
    }

    /** 逐段比版本号（`1.2.3` vs `1.2.10`）。返回 >0 表示 a 更新。 */
    private fun compareVersion(a: String, b: String): Int {
        val pa = a.split('.', '-', '+')
        val pb = b.split('.', '-', '+')
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i)?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.toIntOrNull() ?: 0
            if (x != y) return x - y
        }
        return 0
    }

    // ============================================================ 自建源管理

    /**
     * 自建源列表 → JSON（网盘页源列表用）。
     *
     * 夸克本身不在这里 —— 它是内置的，永远在，由 [account] 描述。
     */
    fun externalSources(): String = runCatching {
        val store = ExternalSourceStore(ctx())
        JSONObject().apply {
            put("ok", true)
            put("items", JSONArray().also { arr ->
                store.all().forEach { a ->
                    arr.put(JSONObject().apply {
                        put("id", a.id)
                        put("kind", a.kind.name.lowercase())
                        put("displayName", a.displayName)
                        put("baseUrl", a.baseUrl)
                        put("enabled", a.enabled)
                    })
                }
            })
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 启用 / 停用一个自建源。
     *
     * 停用后源不出现在别的地方（媒体库也不该显示它的内容），
     * 但配置还在 —— 随时能再启用。
     */
    fun setSourceEnabled(id: String, enabled: Boolean): String = runCatching {
        val store = ExternalSourceStore(ctx())
        val acc = store.find(id) ?: throw IllegalArgumentException("找不到这个源")
        store.setEnabled(id, enabled)
        JSONObject().apply {
            put("ok", true)
            put("id", id)
            put("enabled", enabled)
            put("displayName", acc.displayName)
        }.toString()
    }.getOrElse { err(it) }

    /**
     * 移除一个自建源。
     *
     * 绑定表里的记录**保留** —— 源没了，历史绑定还在，
     * 用户把这个源加回来时历史内容还能认回来。
     * （真要清理是另一件事，不该在「移除源」时顺手做。）
     */
    fun removeSource(id: String): String = runCatching {
        val store = ExternalSourceStore(ctx())
        val acc = store.find(id) ?: throw IllegalArgumentException("找不到这个源")
        store.remove(id)
        JSONObject().apply {
            put("ok", true)
            put("id", id)
            put("displayName", acc.displayName)
        }.toString()
    }.getOrElse { err(it) }

    // ============================================================ 搜索历史

    /** 清空搜索历史。 */
    fun clearSearchHistory(): String = runCatching {
        SearchCache.clear(ctx())
        JSONObject().apply {
            put("ok", true)
        }.toString()
    }.getOrElse { err(it) }

    // ============================================================ 缩略图

    /**
     * 视频缩略图。
     *
     * ## 为什么返回 base64 而不是 URL
     *
     * 夸克的缩略图是两步跳转，CDN 地址里的 `auth_key` **约 3 小时过期**
     * （见 [ThumbStore] 的说明）。直接把 CDN 地址发给页面，
     * 过一会儿列表就全是裂图。
     *
     * 正确做法：字节下载下来存本地，页面拿到的永远是新鲜的。
     * 但 WebView 拿不到本地文件路径（assets 是只读的），所以这里
     * 走 base64 内联 —— 体积小（缩略图几十 KB），一次传输到位。
     *
     * @return `{"ok":true,"data":"<base64>"}`，没有缩略图时 ok=true 但 data 为空
     */
    suspend fun thumbnail(fid: String): String = withContext(Dispatchers.IO) {
        runCatching {
            val thumbs = ThumbStore.underFiles(ctx().filesDir)
            /* 缓存里有就直接用，不重复请求 */
            val cached = if (thumbs.has(fid)) thumbs.read(fid) else null
            val bytes = cached ?: run {
                val cookie = CookieStore(ctx()).cookie
                if (cookie.isBlank()) return@run null
                quark.fetchThumbnail(cookie, fid)?.also { thumbs.save(fid, it) }
            }
            JSONObject().apply {
                put("ok", true)
                put("fid", fid)
                put("data", bytes?.let {
                    android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
                }.orEmpty())
            }.toString()
        }.getOrElse { err(it) }
    }

    /**
     * 拉取服务端可用的模型列表。
     *
     * `/models` 是元数据接口，不消耗 token。
     *
     * ## 返回空列表意味着什么
     *
     * OpenAI 兼容协议里 `/models` 是**可选**的 —— 有些代理没实现，
     * 返回 404。这时后端返回空列表，**不能判定「配置有错」**，
     * 用户手填模型名就行。
     *
     * 所以前端要区分「拉失败」和「这家不支持」：
     * 前者给提示，后者静默提示手填。
     */
    suspend fun listAiModels(
        providerId: String = "",
        baseUrl: String = "",
        apiKey: String = "",
        model: String = "",
    ): String = withContext(Dispatchers.IO) {
        runCatching {
            /*
             * 用「已保存配置 + 表单草稿」构造：用户填完 Key 不点保存，
             * 直接点拉列表也要能拉到。草稿不落盘。
             */
            val cfg = AiConfig(ctx(), AiConfig.Draft(providerId, baseUrl, apiKey, model))
            /*
             * 这里**不能**用 cfg.isReady 当门槛。
             *
             * isReady 要求 model 也非空，而用户点「拉取列表」正是为了
             * 拿到模型名 —— 用 isReady 判断就成死锁：填了 Key 也永远
             * 提示「先填齐服务商、Key 和模型」，模型名却没处可填。
             *
             * /models 只需要端点 + Key。
             */
            if (cfg.baseUrl.isBlank()) {
                return@runCatching err("先填接口地址（Base URL）")
            }
            if (cfg.apiKey.isBlank()) {
                return@runCatching err("先填 API Key")
            }
            val client = AiClient(cfg)
            val models = client.listModels()
            JSONObject().apply {
                put("ok", true)
                put("models", JSONArray().also { arr -> models.forEach { arr.put(it) } })
                put("count", models.size)
                /*
                 * 空列表只有一种含义：**这家没实现 /models**。
                 * Key 错了会抛异常（见 AiClient.listModels），
                 * 不会走到这里。
                 */
                put("hint", if (models.isEmpty()) "这家没提供模型列表，手填模型名即可" else "")
            }.toString()
        }.getOrElse { err(it) }
    }

    private fun err(e: Throwable): String = err(e.message ?: "操作失败")

    /**
     * 失败响应（给定原因，不是异常）。
     *
     * ## 为什么同时给 `error` 和 `message`（真机 bug）
     *
     * 页面读的字段名不统一：有的读 `error`，有的读 `message`。
     * 早先这里只给 `error`，于是「测试连通性」这类读 `message` 的地方
     * 拿不到文案，兜底显示成「未知错误」—— 真实原因（没填齐 / Key 不对 /
     * 网络不通）全被吞掉，用户完全没法排查。
     *
     * 两个字段给同一句话，两种读法都能拿到。
     */
    private fun err(message: String): String = JSONObject().apply {
        put("ok", false)
        put("error", message)
        put("message", message)
    }.toString()
    companion object {
    /**
     * 下载核心（静态版）：页面协程与后台服务共用同一份逻辑。
     *
     * ## 为什么抽出来
     *
     * 后台下载服务没有 ViewModel，构造不出 WebSupport 实例。
     * 抽成静态函数后两边共用，镜像策略、签名校验只有一份，不会漂移。
     * 唯一差别：ctx 由调用方传入。
     */
    suspend fun downloadUpdateStatic(
        ctx: android.content.Context,
        url: String,
        onProgress: ((Long, Long) -> Unit)? = null,
        onStage: ((String) -> Unit)? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = java.io.File(ctx.cacheDir, "updates").apply { mkdirs() }
            /* 只留一个，避免旧包堆着占空间 */
            dir.listFiles()?.forEach { it.delete() }

            val pref = UpdatePrefs(ctx).source
            /* 镜像按实测速度排好序，全试一遍才回退官方 */
            val mirrors = UpdatePrefs.allMirrorsOf(url)

            /*
             * 选源策略：镜像优先（主备全试），官方兜底。
             *
             * ## 为什么不再测速挑快（2026-12-12 改）
             *
             * 早先 AUTO 是「并发探两个源，谁先给首包用谁」。听着聪明，
             * 实际把"已经配好镜像"这件事废掉了：国内偶尔官方首包也能先到
             * （连接建立快、后续几 KB/s），于是走了官方，进度条慢慢磨。
             *
             * Master 的原话：「明明我们已经配置了镜像源，就应该镜像源直接优先」。
             * 镜像存在的意义就是解决这个场景，不该让测速把它选掉。
             *
             * ## 为什么镜像是一个列表
             *
             * 公共镜像会随时失效（实测原来的 ghproxy.net 已经 SSL 失败）。
             * 押注单个等于赌运气 —— 一个连不上就整条链路退化到官方。
             * 这里把可用镜像按速度排好，逐个试，全挂才回退官方。
             *
             * 安全性不受影响：下载完必验签名，镜像换不了包。
             */
            val attempts = when (pref) {
                UpdatePrefs.Source.OFFICIAL -> listOf("官方" to url)
                UpdatePrefs.Source.MIRROR -> mirrors.mapIndexed { i, m ->
                    (if (i == 0) "镜像" else "镜像${i + 1}") to m
                }
                UpdatePrefs.Source.AUTO -> mirrors.mapIndexed { i, m ->
                    (if (i == 0) "镜像" else "镜像${i + 1}") to m
                } + ("官方" to url)
            }

            val out = java.io.File(dir, "update.apk")
            var lastError: Exception? = null
            var usedMirror = false

            for ((label, target) in attempts) {
                try {
                    /* label 可能是「镜像」「镜像2」「镜像3」…，用 startsWith 判 */
                    val viaMirror = label.startsWith("镜像")
                    onStage?.invoke(if (viaMirror) "经镜像下载…" else "下载中…")
                    var done = 0L
                    /*
                     * 超时按源区分。
                     *
                     * 镜像排第一顺位，它挂了的话用户要干等 —— 15 秒太久了。
                     * 公共镜像的失效往往是**连接阶段就挂**（SSL 握手失败、
                     * 域名没了），给 6 秒足够判断，判不了就回退官方。
                     *
                     * 官方反而要宽松：它慢但通常能连上，连接建立后还要
                     * 传 69MB，readTimeout 给足 60 秒。
                     */
                    val connectSec = if (viaMirror) 6L else 15L
                    val client = okhttp3.OkHttpClient.Builder()
                        .connectTimeout(connectSec, java.util.concurrent.TimeUnit.SECONDS)
                        .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                        .build()
                    client.newCall(
                        okhttp3.Request.Builder()
                            .url(target)
                            .header("User-Agent", "SoPlayer-updater")
                            .build(),
                    ).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("HTTP " + resp.code)
                        val body = resp.body ?: throw IllegalStateException("空响应")
                        val total = body.contentLength()
                        body.byteStream().use { input ->
                            out.outputStream().use { fos ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    fos.write(buf, 0, n)
                                    done += n
                                    onProgress?.invoke(done, if (total > 0) total else 0)
                                }
                            }
                        }
                    }
                    if (out.length() < 1024 * 1024) {
                        throw IllegalStateException("下载的包太小，可能不是 APK")
                    }
                    usedMirror = viaMirror
                    lastError = null
                    break
                } catch (e: Exception) {
                    lastError = e
                    out.delete()
                }
            }
            if (lastError != null) throw lastError!!

            /*
             * **签名校验**：镜像可以加速，但没有换包的权力。
             *
             * 拿下载到的 APK 读它的签名证书，与当前运行的这个包比对；
             * 不一致就删包报错。这挡得住「镜像返回了别人签的包」，
             * 也顺带挡住「镜像返回了一个 HTML 错误页」。
             */
            onStage?.invoke("校验安装包…")
            val expected = currentSignatureDigestStatic(ctx)
            val actual = archiveSignatureDigestStatic(ctx, out.absolutePath)
            if (expected.isEmpty() || actual.isEmpty() || expected != actual) {
                out.delete()
                throw IllegalStateException(
                    "安装包校验失败（签名不一致），已丢弃" + if (usedMirror) "。可能镜像返回了错误内容" else "",
                )
            }
            out.absolutePath
        }
    }

    /** 当前已安装包签名摘要（静态版，与实例版共用实现）。 */
    internal fun currentSignatureDigestStatic(ctx: android.content.Context): String = runCatching {
        val pm = ctx.packageManager
        val info = pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
        val signers = info.signingInfo?.apkContentsSigners ?: return ""
        signers.joinToString(",") { sha256HexStatic(it.toByteArray()) }
    }.getOrDefault("")

    /** 指定 APK 文件签名摘要（静态版）。 */
    internal fun archiveSignatureDigestStatic(ctx: android.content.Context, path: String): String = runCatching {
        val pm = ctx.packageManager
        val flags = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        val info = pm.getPackageArchiveInfo(path, flags) ?: return ""
        val signers = info.signingInfo?.apkContentsSigners ?: return ""
        signers.joinToString(",") { sha256HexStatic(it.toByteArray()) }
    }.getOrDefault("")

    private fun sha256HexStatic(data: ByteArray): String = runCatching {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.digest(data).joinToString("") { "%02x".format(it) }
    }.getOrDefault("")
    /** 拉起系统安装器（静态版：后台完成点通知时用）。 */
    fun installApkStatic(ctx: android.content.Context, path: String) {
        val file = java.io.File(path)
        if (!file.isFile) throw IllegalStateException("安装包不存在")
        val uri = androidx.core.content.FileProvider.getUriForFile(
            ctx,
            ctx.packageName + ".fileprovider",
            file,
        )
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }
    }
}