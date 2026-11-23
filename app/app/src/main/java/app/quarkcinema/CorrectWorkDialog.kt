package app.quarkcinema

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.launch

/**
 * 手动纠错。
 *
 * ## 两条纠错路径
 *
 * | 用户想干的事 | 操作 |
 * |---|---|
 * | 认错片名了 | 搜一个影视名选它 → 换 tmdb 归属 |
 * | 分类错了 | 点「电影/剧集/综艺/其他」→ 换分类 |
 *
 * 分类里「其他」是**降级**：剥掉所有 TMDB 信息，把它扔进
 * 「其他视频」，首页不再显示海报。反过来「其他视频」里的条目
 * 长按也能纠成影视 —— 那是 [CorrectOtherDialog]。
 */
@Composable
fun CorrectWorkDialog(
    work: MediaLibrary.Work,
    components: ScrapeComponents,
    colors: AppColors,
    /**
     * 列目录。降级到「其他」前必须复核目录内容 ——
     * 安装包目录里没有视频，不该进「其他视频」。
     */
    listDir: (suspend (String) -> List<DriveEntry>)? = null,
    onDismiss: () -> Unit,
    onCorrected: () -> Unit,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    var keyword by remember { mutableStateOf(work.title) }
    var results by remember { mutableStateOf<List<TmdbClient.Candidate>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun doSearch() {
        val client = components.tmdb
        if (client == null) {
            error = "TMDB 没配置"
            return
        }
        if (keyword.isBlank()) {
            error = "输入片名"
            return
        }
        scope.launch {
            searching = true
            error = null
            try {
                // 两种都搜：用户可能把电影错认成剧集
                val tv = client.searchBothLanguages(keyword, true, null)
                val movie = client.searchBothLanguages(keyword, false, null)
                results = (tv + movie).distinctBy { it.id }
                if (results.isEmpty()) error = "没搜到，换个关键词试试"
            } catch (e: Exception) {
                error = "搜索失败：${e.message}"
            } finally {
                searching = false
            }
        }
    }

    /** 改分类。 */
    fun setCategory(category: String?) {
        components.library.setManualCategory(work.tmdbId, category)
        onCorrected()
        onDismiss()
    }

    /**
     * 降级成「其他视频」。
     *
     * 删掉所有影视绑定，写进 other_media —— 首页不再显示，
     * 「其他视频」分页里出现。
     *
     * ## 必须先校验目录内容（真机踩坑）
     *
     * 用户把某个被 TMDB 错认的**安装包目录**（`PR 2026 安装包`）
     * 点「其他」降到「其他视频」，那个目录里其实只有 zip 和子目录，
     * 一个视频都没有 —— 降进去就成了「其他视频」里播不了的垃圾。
     *
     * 所以落盘前先 listDir 看一眼：没有视频就只删绑定、不写 other。
     * 那等于「这部作品我认不出来，也不该占着位置」，符合直觉。
     */
    fun moveToOther() {
        scope.launch {
            /*
             * 同样要 batch + IO —— 一个作品可能有几百条绑定
             * （伟大的秀 336 条），逐条 persist 会 ANR。
             *
             * 分两步：先在 suspend 环境里把「目录该不该收」算完
             * （listDir 是挂起函数，不能进 batch 这种普通 inline 块），
             * 再进 batch 做纯同步写。
             */
            val decisions = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                work.sources.map { src ->
                    val keep = if (src.isFile) {
                        VideoGuard.looksLikeVideoFile(src.dirName)
                    } else {
                        val entries = try {
                            listDir?.invoke(src.dirFid)
                        } catch (e: Exception) {
                            null
                        }
                        entries != null && VideoGuard.looksLikeVideoDir(entries)
                    }
                    src to keep
                }
            }

            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val now = System.currentTimeMillis()
                components.store.batch {
                    for ((src, keep) in decisions) {
                        if (src.isFile) components.store.removeFile(src.dirFid)
                        else components.store.removeSeries(src.dirFid)

                        if (keep) {
                            /*
                             * parentFid 留空：这里只知道作品级信息，
                             * 不知道网盘父目录。「其他视频」播放走
                             * fid 本身，不依赖 parentFid。
                             */
                            components.otherMedia.put(
                                OtherMediaStore.Item(
                                    fid = src.dirFid,
                                    name = src.dirName,
                                    parentFid = "",
                                    sourceId = src.provider,
                                    isDir = !src.isFile,
                                    addedAt = now,
                                )
                            )
                        }
                    }
                }
            }
            onCorrected()
            onDismiss()
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surface)
                .padding(20.dp),
        ) {
            Text(
                "手动纠错 · ${work.title}",
                color = colors.textMain,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "当前：TMDB ${work.meta.tmdbId} · ${work.sources.size} 个资源",
                color = colors.textDim,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(14.dp))

            // ------------------------------------------------ 改分类
            Text("改分类", color = colors.textDim, fontSize = 10.sp)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CategoryChip("电影", work.meta.manualCategory == "movie", colors) {
                    setCategory("movie")
                }
                CategoryChip("剧集", work.meta.manualCategory == "tv", colors) {
                    setCategory("tv")
                }
                CategoryChip("综艺", work.meta.manualCategory == "variety", colors) {
                    setCategory("variety")
                }
                CategoryChip("其他", false, colors) { moveToOther() }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                "「其他」会剥掉海报和简介，移到「其他视频」分页",
                color = colors.textDim.copy(alpha = 0.75f),
                fontSize = 9.sp,
                lineHeight = 12.sp,
            )

            Spacer(Modifier.height(16.dp))

            // ------------------------------------------------ 换片名
            Text("认错片了？搜一个正确的", color = colors.textDim, fontSize = 10.sp)
            Spacer(Modifier.height(6.dp))

            androidx.compose.foundation.text.BasicTextField(
                value = keyword,
                onValueChange = { keyword = it },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surfaceHigh)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                textStyle = androidx.compose.ui.text.TextStyle(
                    color = colors.textMain, fontSize = 14.sp,
                ),
            )
            Spacer(Modifier.height(8.dp))

            Button(onClick = { doSearch() }, enabled = !searching) {
                Text(if (searching) "搜索中…" else "搜索")
            }

            error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = colors.warning, fontSize = 11.sp)
            }

            Spacer(Modifier.height(8.dp))

            LazyColumn(modifier = Modifier.height(260.dp)) {
                items(results, key = { it.id }) { cand ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                scope.launch {
                                    /*
                                     * 逐条改绑定的 tmdbId。
                                     *
                                     * 目录级走 correctSeries，文件级走 correctFile ——
                                     * 两者是不同的表（真机：伟大的秀是几百条
                                     * files 绑定，只调 correctSeries 会全盘失败）。
                                     *
                                     * 改完不需要额外「合并」动作：buildCatalog
                                     * 按 tmdbId 分组，同 id 的资源自动并到一部作品下。
                                     *
                                     * ## 为什么包 batch + IO 线程（真机 ANR）
                                     *
                                     * 336 条绑定逐个调 correctFile 时，每个都会
                                     * persist() 一次 —— 336 次完整序列化 + 写盘，
                                     * 而且原本还在主线程，直接把 UI 锁死：
                                     * 「点一下卡住然后闪退」（数据其实写进去了）。
                                     *
                                     * batch 把它们攒成一次落盘；Dispatchers.IO
                                     * 让这次落盘不占主线程。
                                     */
                                    val ok = kotlinx.coroutines.withContext(
                                        kotlinx.coroutines.Dispatchers.IO
                                    ) {
                                        var n = 0
                                        components.store.batch {
                                            for (src in work.sources) {
                                                val done = if (src.isFile) {
                                                    components.store.correctFile(
                                                        fileFid = src.dirFid,
                                                        tmdbId = cand.id,
                                                        tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                                                        mediaType = cand.mediaType,
                                                    )
                                                } else {
                                                    components.store.correctSeries(
                                                        dirFid = src.dirFid,
                                                        tmdbId = cand.id,
                                                        tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                                                        mediaType = cand.mediaType,
                                                    )
                                                }
                                                if (done) n++
                                            }
                                        }
                                        n
                                    }
                                    if (ok > 0) {
                                        onCorrected()
                                        onDismiss()
                                    } else {
                                        /*
                                         * 一条都没改成功 —— 绑定表里找不到这些 fid。
                                         * 不能静默失败（用户以为点了没反应）。
                                         */
                                        error = "改绑定失败：${work.sources.size} 个资源在绑定表里都找不到"
                                    }
                                }
                            }
                            .padding(vertical = 10.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                cand.localizedName.ifEmpty { cand.originalName },
                                color = colors.textMain,
                                fontSize = 13.sp,
                            )
                            Text(
                                "${if (cand.isTv) "剧集" else "电影"} · ${cand.year ?: "?"} · ${cand.id}",
                                color = colors.textDim,
                                fontSize = 10.sp,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                "取消",
                color = colors.textDim,
                fontSize = 12.sp,
                modifier = Modifier.clickable { onDismiss() }.padding(8.dp),
            )
        }
    }
}

/** 分类小按钮。 */
@Composable
private fun CategoryChip(
    label: String,
    selected: Boolean,
    colors: AppColors,
    onClick: () -> Unit,
) {
    Text(
        label,
        color = if (selected) colors.bg else colors.textMain,
        fontSize = 11.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(if (selected) colors.accent else colors.surfaceHigh)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}

/**
 * 「其他视频」条目的纠错。
 *
 * ## 和 [CorrectWorkDialog] 的区别
 *
 * 那边是「已认出的影视改错」，这边是「没认出的视频试着认出来」。
 *
 * 用户长按一个「其他」条目，最常干的就两件事：
 * 1. 它其实是某部片 → 搜出来选它，升格成影视（拉海报、进首页）
 * 2. 它确实不是影视 → 什么都不用做
 *
 * 所以这里没有「改分类」，只有搜索 + 选中。
 */
@Composable
fun CorrectOtherDialog(
    item: OtherMediaStore.Item,
    components: ScrapeComponents,
    colors: AppColors,
    onDismiss: () -> Unit,
    onCorrected: () -> Unit,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var keyword by remember { mutableStateOf(item.name.substringBeforeLast('.')) }
    var results by remember { mutableStateOf<List<TmdbClient.Candidate>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun doSearch() {
        val client = components.tmdb
        if (client == null) {
            error = "TMDB 没配置"
            return
        }
        if (keyword.isBlank()) {
            error = "输入片名"
            return
        }
        scope.launch {
            searching = true
            error = null
            try {
                val tv = client.searchBothLanguages(keyword, true, null)
                val movie = client.searchBothLanguages(keyword, false, null)
                results = (tv + movie).distinctBy { it.id }
                if (results.isEmpty()) error = "没搜到，换个关键词试试"
            } catch (e: Exception) {
                error = "搜索失败：${e.message}"
            } finally {
                searching = false
            }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surface)
                .padding(20.dp),
        ) {
            Text(
                "这是哪部作品？",
                color = colors.textMain,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                item.name,
                color = colors.textDim,
                fontSize = 11.sp,
                maxLines = 2,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "选中后会拉取海报和简介，移到影视库",
                color = colors.textDim.copy(alpha = 0.75f),
                fontSize = 9.sp,
            )
            Spacer(Modifier.height(14.dp))

            androidx.compose.foundation.text.BasicTextField(
                value = keyword,
                onValueChange = { keyword = it },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.surfaceHigh)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                textStyle = androidx.compose.ui.text.TextStyle(
                    color = colors.textMain, fontSize = 14.sp,
                ),
            )
            Spacer(Modifier.height(8.dp))

            Button(onClick = { doSearch() }, enabled = !searching) {
                Text(if (searching) "搜索中…" else "搜索")
            }

            error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = colors.warning, fontSize = 11.sp)
            }

            Spacer(Modifier.height(8.dp))

            LazyColumn(modifier = Modifier.height(300.dp)) {
                items(results, key = { it.id }) { cand ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                /*
                                 * 升格成影视：
                                 * 1. 从 other_media 删掉
                                 * 2. 写一条 series/files 绑定
                                 * 3. 手动标记，避免下次刮削又被判成"没认出"
                                 */
                                components.otherMedia.remove(item.fid)
                                if (item.isDir) {
                                    components.store.saveSeries(
                                        ScrapeStore.SeriesBinding(
                                            dirFid = item.fid,
                                            dirName = item.name,
                                            mediaType = cand.mediaType,
                                            tmdbId = cand.id,
                                            tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                                            season = null,
                                            confidence = 1f,
                                            manual = true,
                                            updatedAt = System.currentTimeMillis(),
                                            sourceId = item.sourceId,
                                            episodes = emptyList(),
                                        )
                                    )
                                } else {
                                    /*
                                     * 单个文件升格：**必须解析文件名拿集号**。
                                     *
                                     * ## 之前写死 episode=1（真机 bug）
                                     *
                                     * 「悬案」从「其他」拉回来时，17 个文件
                                     * （`01.mkv`…`17临时.mp4`、
                                     * `S01E01.mp4`/`S01E02.mp4`）全部被写成
                                     * `S01E01` —— 文件名里明明有集号。
                                     *
                                     * 后果：详情页 17 个文件挤成「第 1 集的 17 个
                                     * 版本」，选集形同虚设，用户以为识别坏了。
                                     *
                                     * ## 解析顺序
                                     *
                                     * `hasEpisodeMark` 的（S01E02、第5集）最可靠，
                                     * 其次纯数字（`07.mkv` → 第 7 集），
                                     * 都拿不到才退回 1（总得给个值，至少能播）。
                                     */
                                    val parsed = NameParser.parseFile(item.name)
                                    val ep = parsed.episode
                                        ?: parsed.bareNumber?.takeIf { it in 1..10000 }
                                        ?: 1
                                    val sn = parsed.season ?: 1
                                    components.store.saveFile(
                                        ScrapeStore.FileBinding(
                                            fileFid = item.fid,
                                            fileName = item.name,
                                            mediaType = cand.mediaType,
                                            tmdbId = cand.id,
                                            tmdbName = cand.localizedName.ifEmpty { cand.originalName },
                                            season = sn,
                                            episode = ep,
                                            confidence = 1f,
                                            manual = true,
                                            updatedAt = System.currentTimeMillis(),
                                            sourceId = item.sourceId,
                                        )
                                    )
                                }
                                onCorrected()
                                onDismiss()
                            }
                            .padding(vertical = 10.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                cand.localizedName.ifEmpty { cand.originalName },
                                color = colors.textMain,
                                fontSize = 13.sp,
                            )
                            Text(
                                "${if (cand.isTv) "剧集" else "电影"} · ${cand.year ?: "?"} · ${cand.id}",
                                color = colors.textDim,
                                fontSize = 10.sp,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                "取消",
                color = colors.textDim,
                fontSize = 12.sp,
                modifier = Modifier.clickable { onDismiss() }.padding(8.dp),
            )
        }
    }
}
