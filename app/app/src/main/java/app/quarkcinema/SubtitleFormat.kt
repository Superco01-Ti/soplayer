package app.quarkcinema

/**
 * 字幕格式互转：ASS / SRT / VTT → 统一的 cue 列表。
 *
 * ## 为什么必须自己解析
 *
 * 播放时字幕是整份丢给 VLC 的（`addSlave`），解析、编码、时间轴、
 * ASS 特效全归它能管。但 **AI 优化要逐条改文本**，必须先把字幕
 * 拆成「时间轴 + 文本」的结构 —— VLC 没有这个接口。
 *
 * ## 输出为什么统一成 VTT
 *
 * 它是最简单的文本字幕格式：时间轴一行、正文若干行、块间空行。
 * 拼回去时**时间轴原样保留**，只替换文本 —— 这是「绝不动时间轴」
 * 的实现保障（AI 改错时间轴等于字幕全废）。
 */
object SubtitleFormat {

    /** 一条字幕：时间轴字符串 + 文本。时间轴改都不要改，原样拼回。 */
    data class Cue(
        val timing: String,
        val text: String,
        /** AI 判定为非人声的音效/SDH 行，整条删掉 */
        val removed: Boolean = false,
        /** 文本被模型改过 */
        val changed: Boolean = false,
    )

    /** 从文件名猜格式。 */
    fun kindOf(nameOrPath: String): Kind = when {
        nameOrPath.endsWith(".ass", true) || nameOrPath.endsWith(".ssa", true) -> Kind.ASS
        nameOrPath.endsWith(".srt", true) -> Kind.SRT
        nameOrPath.endsWith(".vtt", true) -> Kind.VTT
        else -> Kind.UNKNOWN
    }

    enum class Kind { ASS, SRT, VTT, UNKNOWN }

    /** 任意格式文本 → cue 列表（内部统一走 VTT 结构）。 */
    fun parse(raw: String, kind: Kind): List<Cue> = when (kind) {
        Kind.VTT -> splitVtt(raw)
        Kind.SRT -> splitVtt(srtToVtt(raw))
        Kind.ASS -> splitVtt(assToVtt(raw))
        Kind.UNKNOWN -> splitVtt(raw).ifEmpty { splitVtt(srtToVtt(raw)) }
    }

    /** cue 列表 → VTT 文本。 */
    fun joinVtt(cues: List<Cue>): String {
        val kept = cues.filter { !it.removed }
        if (kept.isEmpty()) return "WEBVTT\n"
        val blocks = kept.joinToString("\n\n") { "${it.timing}\n${it.text}" }
        return "WEBVTT\n\n$blocks\n"
    }

    // ------------------------------------------------------------ VTT 读写

    /**
     * VTT → cue。
     *
     * 跳过 WEBVTT 头与空行；时间轴行靠 `-->` 识别。
     * 正文保留多行（双语字幕常见两行）。
     */
    fun splitVtt(vtt: String): List<Cue> {
        val lines = vtt.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val cues = mutableListOf<Cue>()
        var i = 0
        /* 跳过头部（WEBVTT + 可选元信息），直到第一个空行 */
        while (i < lines.size && lines[i].trim().isNotEmpty()) {
            if (!lines[i].startsWith("WEBVTT")) break
            i++
        }
        while (i < lines.size) {
            val line = lines[i]
            if (!line.contains("-->")) { i++; continue }
            val timing = line.trim()
            i++
            val body = mutableListOf<String>()
            while (i < lines.size && lines[i].trim().isNotEmpty()) {
                body.add(lines[i])
                i++
            }
            cues.add(Cue(timing = timing, text = body.joinToString("\n")))
        }
        return cues
    }

    // ------------------------------------------------------------ SRT → VTT

    /** SRT → VTT：时间轴把 `,` 换成 `.`，去掉序号行，加 WEBVTT 头。 */
    fun srtToVtt(srt: String): String {
        val sb = StringBuilder("WEBVTT\n\n")
        val lines = srt.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            i++
            if (line.isEmpty() || line.toIntOrNull() != null) continue
            if (!line.contains("-->")) continue
            sb.append(line.replace(',', '.')).append('\n')
            /* 正文读到空行为止 */
            while (i < lines.size && lines[i].trim().isNotEmpty()) {
                sb.append(lines[i].trim()).append('\n')
                i++
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    // ------------------------------------------------------------ ASS → VTT

    /**
     * ASS/SSA → VTT。
     *
     * 只取 `[Events]` 里的 `Dialogue:` 行：
     *   `Dialogue: Layer,Start,End,Style,Name,MarginL,MarginR,MarginV,Effect,Text`
     * 前 9 个字段按逗号切，**第 10 个开始整体是文本**（文本里允许逗号）。
     *
     * ASS 特效标签（`{\an8}` `{\pos(..)}` 这类）整段去掉 —— 它们对
     * VTT 无意义，而且会让 AI 把标签当内容翻译。
     */
    fun assToVtt(ass: String): String {
        val sb = StringBuilder("WEBVTT\n\n")
        for (raw in ass.replace("\r\n", "\n").replace("\r", "\n").split("\n")) {
            val line = raw.trim()
            if (!line.startsWith("Dialogue:")) continue
            val fields = splitAssFields(line.removePrefix("Dialogue:").trim())
            if (fields.size < 10) continue
            val start = assTimeToVtt(fields[1]) ?: continue
            val end = assTimeToVtt(fields[2]) ?: continue
            val text = stripAssTags(fields.drop(9).joinToString(","))
            if (text.isBlank()) continue
            sb.append("$start --> $end\n")
            /* ASS 用 \N 换行 */
            sb.append(text.replace("\\N", "\n").trim()).append('\n').append('\n')
        }
        return sb.toString()
    }

    /** 按前 9 个逗号切；第 10 段整体留下（文本里可能有逗号）。 */
    private fun splitAssFields(s: String): List<String> {
        val out = mutableListOf<String>()
        var from = 0
        for (idx in s.indices) {
            if (s[idx] == ',' && out.size < 9) {
                out.add(s.substring(from, idx))
                from = idx + 1
            }
        }
        out.add(s.substring(from))
        return out
    }

    /** `0:00:01.00`（ASS）→ `00:00:01.000`（VTT）。 */
    private fun assTimeToVtt(raw: String): String? {
        val m = Regex("""(\d+):(\d{2}):(\d{2})[.:](\d{1,3})""").find(raw.trim()) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val mi = m.groupValues[2].toIntOrNull() ?: return null
        val se = m.groupValues[3].toIntOrNull() ?: return null
        /* ASS 是百分之一秒；补零到三位毫秒 */
        val frac = m.groupValues[4].padEnd(3, '0').take(3)
        return String.format("%02d:%02d:%02d.%s", h, mi, se, frac)
    }

    /** 去掉 `{\...}` 这类 ASS 覆盖标签。 */
    fun stripAssTags(text: String): String =
        text.replace(Regex("""\{[^}]*\}"""), "").trim()

    /** 字幕文件是否看起来是文本字幕（二进制字幕如 PGS 不能走 AI）。 */
    fun looksText(raw: String): Boolean {
        if (raw.isEmpty()) return false
        /* 前 2KB 里出现 NUL 就当二进制 */
        val head = raw.take(2048)
        return !head.any { it == '\u0000' }
    }
}
