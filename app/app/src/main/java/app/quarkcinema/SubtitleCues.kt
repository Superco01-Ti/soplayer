package app.quarkcinema

import java.io.File

/**
 * 一条字幕。
 *
 * 时间单位统一用毫秒 —— 和播放器的 `positionMs` 同一个坐标系，
 * 比较时不用换单位，少一处出错机会。
 */
data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

/**
 * 字幕解析。
 *
 * ## 为什么自己做，不用 VLC 的 `addSlave`
 *
 * VLC 把字幕和视频画在**同一块 Surface** 上（真机验证：
 * `VLCVideoLayout` 里只有 1 个子视图）。后果是：
 *
 *   · 手势放大视频 → 字幕跟着放大
 *   · 平移画面 → 字幕跟着位移
 *
 * 而我们要求「放大画面但字幕位置不变」，这个诉求在 VLC
 * 的渲染管线里无解 —— 除非换掉它的整条字幕渲染路径。
 *
 * 所以改成：字幕由 Compose 画在视频层**之上**，
 * 视频层怎么缩放平移都碰不到它。
 *
 * ## 支持的格式
 *
 * SRT 和 ASS 都认。ASS 本来会被 `SubtitleTranscoder` 转成 SRT，
 * 但用户网盘里也可能直接放 SRT，两个入口都要接。
 */
object SubtitleCues {

    /**
     * 读一个字幕文件并解析。
     *
     * 任何异常都返回空表 —— 字幕是增强功能，不能因为它崩了播放。
     */
    fun load(path: String): List<SubtitleCue> {
        return try {
            val f = File(path.removePrefix("file://"))
            if (!f.exists() || !f.canRead()) {
                android.util.Log.w("SubtitleCues", "字幕文件不可读: $path")
                return emptyList()
            }
            val text = f.readText(Charsets.UTF_8)
            parse(text)
        } catch (e: Exception) {
            android.util.Log.w("SubtitleCues", "解析字幕失败: ${e.message}")
            emptyList()
        }
    }

    /** 按内容判断格式并解析。 */
    fun parse(raw: String): List<SubtitleCue> {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        return when {
            text.contains("[Events]") || text.contains("Dialogue:") -> parseAss(text)
            text.contains("-->") -> parseSrt(text)
            else -> emptyList()
        }.sortedBy { it.startMs }
    }

    /**
     * 二分查找当前时刻该显示的字幕。
     *
     * 1174 条 cue 逐条扫也能跑，但每帧都扫是浪费 ——
     * 二分是 O(log n)，手机上几乎无感。
     */
    fun cueAt(cues: List<SubtitleCue>, positionMs: Long): SubtitleCue? {
        if (cues.isEmpty()) return null
        var lo = 0
        var hi = cues.size - 1
        var found: SubtitleCue? = null

        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val c = cues[mid]
            when {
                positionMs < c.startMs -> hi = mid - 1
                positionMs > c.endMs -> lo = mid + 1
                else -> {
                    found = c
                    break
                }
            }
        }
        return found
    }

    // ---------------------------------------------------------------- SRT

    private fun parseSrt(text: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        /*
         * SRT 的结构是「序号 + 时间行 + 文本行…」，块与块之间空行。
         * 按空行切块最省事，再逐块解析。
         */
        val blocks = text.split(Regex("\n\\s*\n"))
        for (block in blocks) {
            val lines = block.trim().lines()
            if (lines.size < 2) continue

            val timeLine = lines.firstOrNull { it.contains("-->") } ?: continue
            val parts = timeLine.split("-->")
            if (parts.size != 2) continue

            val start = parseTime(parts[0].trim()) ?: continue
            // 结束时间后面可能跟着坐标信息（`00:00:04,000 X1:0 X2:100`），只取第一段
            val end = parseTime(parts[1].trim().split(" ").firstOrNull() ?: "") ?: continue

            val textIdx = lines.indexOf(timeLine) + 1
            val content = lines.drop(textIdx)
                .joinToString("\n")
                .trim()
            if (content.isEmpty()) continue

            out.add(SubtitleCue(start, end, cleanMarkup(content)))
        }
        return out
    }

    /**
     * 解析 `00:00:01,000` / `00:00:01.000` / `1:02:03,456`。
     *
     * 小时位可能省略，所以从右往左数三段。
     */
    private fun parseTime(s: String): Long? {
        val norm = s.replace(',', '.').trim()
        if (norm.isEmpty()) return null
        val segs = norm.split(':')
        if (segs.size !in 2..3) return null
        return try {
            val (h, m, secPart) = when (segs.size) {
                3 -> Triple(segs[0].toLong(), segs[1].toLong(), segs[2])
                2 -> Triple(0L, segs[0].toLong(), segs[1])
                else -> return null
            }
            val sec = secPart.substringBefore('.').toLongOrNull() ?: return null
            val msPart = secPart.substringAfter('.', "")
            /*
             * 毫秒位可能是 1~3 位。
             * `,5` = 500ms，`,50` = 500ms，`,500` = 500ms —— 补齐到三位。
             */
            val ms = if (msPart.isEmpty()) {
                0L
            } else {
                msPart.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
            }
            h * 3600_000L + m * 60_000L + sec * 1000L + ms
        } catch (e: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------- ASS

    private fun parseAss(text: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()

        /*
         * `Format:` 行决定 `Dialogue:` 里各字段的顺序。
         * 不能写死下标 —— 不同压制组的字段顺序会变。
         */
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9

        for (line in text.lines()) {
            val t = line.trim()
            if (t.startsWith("Format:", ignoreCase = true)) {
                val fields = t.substringAfter(':').split(',').map { it.trim().lowercase() }
                fields.indexOf("start").takeIf { it >= 0 }?.let { startIdx = it }
                fields.indexOf("end").takeIf { it >= 0 }?.let { endIdx = it }
                fields.indexOf("text").takeIf { it >= 0 }?.let { textIdx = it }
            }
        }

        for (line in text.lines()) {
            val t = line.trim()
            if (!t.startsWith("Dialogue:", ignoreCase = true)) continue

            val body = t.substringAfter(':').trim()
            /*
             * 只切前 textIdx 个逗号，剩下的全归文本 ——
             * 字幕正文里本身可能有逗号。
             */
            val parts = body.split(',', limit = textIdx + 1)
            if (parts.size <= maxOf(startIdx, endIdx)) continue

            val start = parseTime(parts[startIdx].trim()) ?: continue
            val end = parseTime(parts[endIdx].trim()) ?: continue
            val content = parts.getOrNull(textIdx)?.trim().orEmpty()
            if (content.isEmpty()) continue

            out.add(SubtitleCue(start, end, cleanMarkup(content)))
        }
        return out
    }

    // ---------------------------------------------------------------- 标记清理

    /**
     * 去掉样式标记，只留纯文本。
     *
     * ASS 的 `{\pos(320,50)}`、`{\an8}` 之类是给 VLC 的定位指令，
     * 我们自己排版时它们只会变成乱码。
     */
    private fun cleanMarkup(s: String): String {
        return s
            // ASS 的 {} 指令块（可能有多层嵌套）
            .replace(Regex("\\{[^}]*\\}"), "")
            // 转义的换行
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", " ")
            // SRT 常见的字体标签
            .replace(Regex("</?(i|b|u|font|span)[^>]*>", RegexOption.IGNORE_CASE), "")
            .trim()
    }
}

/**
 * 字幕显示偏好（字号、时间偏移）。
 *
 * ## 为什么要持久化
 *
 * 字幕大小是**因人而异**的：老花眼要特大，年轻人可能觉得默认就够。
 * 每次进播放页都重置成默认值，等于用户每次都要重调一遍 ——
 * 这比没有调节功能更烦。
 *
 * 存在 SharedPreferences 里，全局生效（不区分片子）：
 * 用户调一次，以后所有片子都是他要的大小。
 */
object SubtitlePrefs {

    private const val PREFS = "subtitle_prefs"
    private const val KEY_SCALE_STEP = "scale_step"
    private const val KEY_DELAY = "delay_ms"
    private const val KEY_POS = "vertical_pos"
    private const val KEY_EMBEDDED = "embedded_track"

    /**
     * 上次选中的内嵌字幕轨 id。
     *
     * ## 为什么要记忆
     *
     * 一部剧的内嵌轨通常有 5~6 条（English / SDH / 繁中 / 简中…）。
     * 用户选了「简中」，下一集又要再选一遍 —— 追剧时这是每集都要
     * 重复的烦躁动作。
     *
     * 记忆规则：**按轨道名匹配，不按 id**。
     * 因为 id 是容器内的序号，同一部剧各集的轨道顺序可能不同
     * （有的集多一条评论音轨，id 就整体错位）。
     * 名字（`Simplified` / `Chinese (Traditional)`）才是稳定的。
     *
     * -1 表示没选过或明确关闭。
     */
    fun embeddedTrackName(context: android.content.Context): String? {
        return try {
            prefs(context).getString(KEY_EMBEDDED, null)
        } catch (e: Exception) {
            null
        }
    }

    fun saveEmbeddedTrackName(context: android.content.Context, name: String?) {
        runCatching {
            prefs(context).edit().putString(KEY_EMBEDDED, name).apply()
        }
    }

    /** 字号档位下限（-4 = 最小）。 */
    const val MIN_STEP = -4

    /** 字号档位上限（+4 = 最大）。 */
    const val MAX_STEP = 4

    /**
     * 默认档位 = 0（基准）。
     *
     * ## 为什么改成档位制（Master 反馈）
     *
     * 早先直接存「倍数」，默认 1.25。但 VLC 的 `sub-text-scale=1.0`
     * 在 4K 视频上显示出来**非常小** —— 因为它是相对视频高度的比例，
     * 4K 下同样的 1.0 只占很小一块。
     *
     * 改成档位后：
     *   · 0 = 基准（内部按视频高度自动算一个合适的绝对值）
     *   · 负数缩小、正数放大
     *   · 面板显示的就是这个整数，用户看到 0 就知道「默认」
     *
     * 外挂和内嵌用同一个档位，但各自映射到不同的实际值
     * （外挂是 Compose 的 sp，内嵌是 VLC 的 scale）。
     */
    const val DEFAULT_STEP = 0

    /** 基准字号（sp），外挂字幕用。 */
    const val BASE_SP = 16f

    /**
     * 内嵌字幕的基准倍数。
     *
     * ## 为什么是 2.0（真机实测）
     *
     * VLC 的 `sub-text-scale=1.0` 在 4K 视频上小得看不清 ——
     * 它按视频高度算比例，4K 下 1.0 的绝对字号太小。
     *
     * 2.0 在 1080p 和 4K 上都接近「正常电视字幕」的大小，
     * 用户可以从这个基准上下调整。
     */
    const val BASE_EMBEDDED_SCALE = 24f

    /** 每档的调整幅度（±12.5%）。 */
    const val STEP_RATIO = 0.25f

    /**
     * 档位 → VLC 的 `--freetype-rel-fontsize` 数值。
     *
     * ## 反直觉：rel-fontsize 越**小**，字幕越**大**（真机实测）
     *
     * 一开始按常理写成「档位↑ → 数值↑」，结果用户点 A+ 反而变小，
     * 连着两轮都是反的。真机验证后确认语义是反的：
     *
     * ```
     * rel-fontsize = 5   → 字幕很大
     * rel-fontsize = 24  → 基准
     * rel-fontsize = 48  → 字幕很小
     * ```
     *
     * 这个值实际是「**字幕占屏高的百分比的倒数关系**」——
     * VLC 用它算「一行能放多少个字」，数值小意味着字少字大。
     *
     * 所以这里用**减法**：档位越大，rel 越小，字幕越大。
     *
     * | 档位 | rel | 效果 |
     * |---|---|---|
     * | -4 | 48 | 最小 |
     * | 0 | 24 | 基准（默认） |
     * | +4 | 0 → 夹到 5 | 最大 |
     */
    fun embeddedScaleOf(step: Int): Float =
        (BASE_EMBEDDED_SCALE - step * (BASE_EMBEDDED_SCALE * STEP_RATIO))
            .coerceIn(5f, 80f)

    /** 档位 → 外挂字幕的 sp。 */
    fun embeddedSpOf(step: Int): Float =
        BASE_SP * (1f + step * STEP_RATIO)

    /**
     * 字幕垂直位置：0 = 最贴底，1 = 抬到画面中部。
     *
     * 默认 0 —— Master 明确要求「尽可能靠近最下侧，只留必要缝隙」。
     */
    const val MIN_POS = 0f
    const val MAX_POS = 1f
    const val DEFAULT_POS = 0f

    private fun prefs(context: android.content.Context) =
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)

    /**
     * 字号档位（-4 ~ +4，0 = 基准）。
     *
     * 存整数而不是倍数：用户看到的就是「0」这个默认档，
     * 而不是「1.25 倍」这种要换算的概念。
     */
    fun scaleStep(context: android.content.Context): Int {
        return try {
            prefs(context).getInt(KEY_SCALE_STEP, DEFAULT_STEP)
                .coerceIn(MIN_STEP, MAX_STEP)
        } catch (e: Exception) {
            DEFAULT_STEP
        }
    }

    fun saveScaleStep(context: android.content.Context, step: Int) {
        runCatching {
            prefs(context).edit()
                .putInt(KEY_SCALE_STEP, step.coerceIn(MIN_STEP, MAX_STEP))
                .apply()
        }
    }

    /** 字幕垂直位置（0 贴底 ~ 1 中部）。 */
    fun position(context: android.content.Context): Float {
        return try {
            prefs(context).getFloat(KEY_POS, DEFAULT_POS).coerceIn(MIN_POS, MAX_POS)
        } catch (e: Exception) {
            DEFAULT_POS
        }
    }

    fun savePosition(context: android.content.Context, value: Float) {
        runCatching {
            prefs(context).edit()
                .putFloat(KEY_POS, value.coerceIn(MIN_POS, MAX_POS))
                .apply()
        }
    }

    fun delay(context: android.content.Context): Long {
        return try {
            prefs(context).getLong(KEY_DELAY, 0L)
        } catch (e: Exception) {
            0L
        }
    }

    fun saveDelay(context: android.content.Context, value: Long) {
        runCatching {
            prefs(context).edit().putLong(KEY_DELAY, value).apply()
        }
    }
}



