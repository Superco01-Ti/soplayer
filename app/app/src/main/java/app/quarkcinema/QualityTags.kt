package app.quarkcinema

/**
 * 从文件名/目录名里抽画质标签。
 *
 * ## 为什么只解析名字，不去探测文件
 *
 * 探测一个文件的真实画质要读容器头（MkvProbe/Mp4Probe），
 * 每集一次网络往返。而详情页要一次列出几十集 —— 逐个探测
 * 会让页面卡几秒以上。
 *
 * 发布组命名虽然五花八门，但画质标签是**强约定**：
 * `2160p` `4K` `HDR` `DV` `60fps` 这些词几乎总是照实写。
 * 所以解析名字足够可靠，且零成本。
 *
 * 播放时 VLC 仍会自己识别真实分辨率，两者不冲突：
 * 这里只用于「让用户区分多个版本」。
 *
 * ## 展示口径（学爆米花）
 *
 * 用短标签横向排列：`4K` `HDR` `杜比` `60帧`。
 * 用户扫一眼就知道选哪个，不需要读完整文件名。
 */
data class QualityTags(
    /** 4K / 2K / 1080P / 720P，未知为 null。 */
    val resolution: String? = null,
    /** HDR10 / HDR10+ / HLG / 杜比视界。 */
    val hdr: String? = null,
    /** 帧率（整数，如 60）。 */
    val fps: Int? = null,
    /** 编码（H.265 / H.264 / AV1），辅助区分。 */
    val codec: String? = null,
    /** 位深（8/10/12）。 */
    val bitDepth: Int? = null,
) {
    /**
     * 排序权重：越大越好。
     *
     * 用于「同一集多个版本时默认选最好的」。
     * 维度顺序：HDR > 分辨率 > 帧率 > 位深。
     */
    val rank: Int
        get() {
            var r = 0
            r += when (hdr) {
                "杜比视界" -> 4000
                "HDR10+" -> 3000
                "HDR10" -> 2500
                "HLG" -> 2000
                null -> 0
                else -> 1500
            }
            r += when (resolution) {
                "4K" -> 800
                "2K" -> 600
                "1080P" -> 400
                "720P" -> 200
                else -> 0
            }
            r += ((fps ?: 0) / 10).coerceAtMost(12) * 10   // 60fps → 60
            r += (bitDepth ?: 8) - 8                       // 10bit → 2
            return r
        }

    /** 横向展示用的短标签，按重要性排序。 */
    fun labels(): List<String> = buildList {
        hdr?.let { add(it) }
        resolution?.let { add(it) }
        bitDepth?.takeIf { it >= 10 }?.let { add("${it}bit") }
        fps?.takeIf { it >= 50 }?.let { add("${it}帧") }
        codec?.let { add(it) }
    }

    /** 一行摘要，例如 `杜比视界 · 4K · 10bit · 60帧`。 */
    val summary: String
        get() = labels().joinToString(" · ").ifEmpty { "未知画质" }

    companion object {
        private val RES_4K = Regex("""(?:^|[\s._\-\[(])(?:2160p|4k|uhd)(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)
        private val RES_2K = Regex("""(?:^|[\s._\-\[(])(?:1440p|2k)(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)
        private val RES_1080 = Regex("""(?:^|[\s._\-\[(])1080p(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)
        private val RES_720 = Regex("""(?:^|[\s._\-\[(])720p(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)

        private val DV = Regex("""(?:^|[\s._\-\[(])(?:dolby[.\s]?vision|dv|dovi)(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)
        private val HDR10P = Regex("""hdr10\+""", RegexOption.IGNORE_CASE)
        private val HDR10 = Regex("""(?:^|[\s._\-\[(])(?:hdr10|hdr)(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)
        private val HLG = Regex("""(?:^|[\s._\-\[(])hlg(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)

        /*
         * 帧率的边界要松：真实命名常把 fps 紧贴在别的词后面
         * （`4K EDR60fps 10bit`），不能要求前面必须是空格/点。
         * 但也不能太松 —— `264` `265` 这种编码数字不是帧率，
         * 靠后面的 `fps/帧` 单位兜住即可。
         */
        private val FPS = Regex("""(\d{2,3})\s?(?:fps|帧)""", RegexOption.IGNORE_CASE)
        // 位深同理：`10bit` 常紧跟在分辨率/帧率后面，不要求前缀分隔符
        private val BIT = Regex("""(\d{2})\s?bit""", RegexOption.IGNORE_CASE)
        private val H265 = Regex("""(?:^|[\s._\-\[(])(?:h\.?265|hevc|x265)(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)
        private val H264 = Regex("""(?:^|[\s._\-\[(])(?:h\.?264|avc|x264)(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)
        private val AV1 = Regex("""(?:^|[\s._\-\[(])av1(?:$|[\s._\-\])])""", RegexOption.IGNORE_CASE)

        /**
         * 解析一个文件名。
         *
         * @param fileName 文件名
         * @param dirName 所属目录名（画质常写在目录上，如 `4K EDR60fps`）
         */
        fun of(fileName: String, dirName: String? = null): QualityTags {
            // 目录名和文件名都可能带标签，拼起来一起找
            val hay = if (dirName.isNullOrBlank()) fileName else "$dirName $fileName"

            val res = when {
                RES_4K.containsMatchIn(hay) -> "4K"
                RES_2K.containsMatchIn(hay) -> "2K"
                RES_1080.containsMatchIn(hay) -> "1080P"
                RES_720.containsMatchIn(hay) -> "720P"
                else -> null
            }

            /*
             * HDR 判定顺序：杜比 > HDR10+ > HDR10 > HLG。
             *
             * `DDP5.1.Atmos.DV.H.265` 里同时有 DV 和别的词，
             * 必须让杜比优先 —— 它是更强的标识。
             */
            val hdr = when {
                DV.containsMatchIn(hay) -> "杜比视界"
                HDR10P.containsMatchIn(hay) -> "HDR10+"
                HDR10.containsMatchIn(hay) -> "HDR10"
                HLG.containsMatchIn(hay) -> "HLG"
                else -> null
            }

            val fps = FPS.find(hay)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.takeIf { it in 23..240 }

            val bit = BIT.find(hay)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.takeIf { it in 8..16 }

            val codec = when {
                H265.containsMatchIn(hay) -> "H.265"
                H264.containsMatchIn(hay) -> "H.264"
                AV1.containsMatchIn(hay) -> "AV1"
                else -> null
            }

            return QualityTags(res, hdr, fps, codec, bit)
        }
    }
}
