package app.quarkcinema

import android.content.Context
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import android.view.WindowManager

/**
 * 设备显示 / 解码能力探测。
 *
 * ## 学自网易爆米花（`com.filmlytv.libplayer.m`）
 *
 * 反编译里两个方法正好对应我们要的两件事：
 *
 * ```java
 * // m.a() —— 枚举所有 MediaCodec 的能力
 * new MediaCodecList(1).getCodecInfos()
 *   + info.isSoftwareOnly()      // 这个解码器是不是纯软件
 *   + info.getCapabilitiesForType(...).profileLevels
 *
 * // m.b() —— 屏幕支持哪些 HDR
 * Display.getHdrCapabilities().getSupportedHdrTypes()
 *   → [1]=DOLBY  [2]=HDR10  [3]=HLG  [4]=HDR10+
 * ```
 *
 * 这两件事决定了产品行为：
 *   · 设备不支持 HDR → 不要在画质抽屉里吹「杜比视界」
 *   · 设备没有硬解器 → 硬解选项要置灰，直接走软解
 */
object DisplayCapabilities {

    /** 屏幕支持的动态范围类型。 */
    data class Result(
        val hdrTypes: Set<Mp4Probe.HdrType>,
        /** 是否有可用的硬件视频解码器。 */
        val hasHardwareDecoder: Boolean,
        /** 硬件解码器支持的 MIME 列表（`video/avc` 等）。 */
        val hardwareMimes: Set<String>,
        /** 设备名，用于展示和排障。 */
        val deviceModel: String,
    )

    /**
     * 探测一次。
     *
     * 结果在进程内缓存 —— `MediaCodecList` 的枚举在低端机上要几十毫秒，
     * 每次进播放页都跑一遍是浪费。
     */
    fun detect(context: Context): Result {
        cached?.let { return it }

        val result = Result(
            hdrTypes = queryHdrTypes(context),
            hasHardwareDecoder = false,
            hardwareMimes = emptySet(),
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
        ).let { base ->
            val (hasHw, mimes) = queryHardwareDecoders()
            base.copy(hasHardwareDecoder = hasHw, hardwareMimes = mimes)
        }

        cached = result
        android.util.Log.i(
            "DisplayCaps",
            "设备=${result.deviceModel} " +
                "HDR=${result.hdrTypes.joinToString { it.label }} " +
                "硬解=${result.hasHardwareDecoder} " +
                "MIME=${result.hardwareMimes.joinToString()}",
        )
        return result
    }

    @Volatile
    private var cached: Result? = null

    // ------------------------------------------------------------ HDR

    /**
     * 屏幕支持的 HDR 类型。
     *
     * 反编译原文（`m.b`）：
     *
     * ```java
     * int[] iArr = display.getHdrCapabilities().getSupportedHdrTypes();
     * if (contains(iArr, 3)) sb.append("HLG,");
     * if (contains(iArr, 2)) sb.append("HDR10,");
     * if (contains(iArr, 4)) sb.append("HDR10+,");
     * if (contains(iArr, 1)) sb.append("DOLBY,");
     * ```
     *
     * 注意这套常量是 `Display.HdrCapabilities.HDR_TYPE_*`，不是 MP4 里的
     * transfer_characteristics —— 两者含义不同，别混。
     */
    private fun queryHdrTypes(context: Context): Set<Mp4Probe.HdrType> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return emptySet()

        val types = runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.defaultDisplay?.hdrCapabilities?.supportedHdrTypes
        }.getOrNull() ?: return emptySet()

        val out = mutableSetOf<Mp4Probe.HdrType>()
        types.forEach { t ->
            when (t) {
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION ->
                    out.add(Mp4Probe.HdrType.DOLBY_VISION)
                Display.HdrCapabilities.HDR_TYPE_HDR10 ->
                    out.add(Mp4Probe.HdrType.HDR10)
                Display.HdrCapabilities.HDR_TYPE_HLG ->
                    out.add(Mp4Probe.HdrType.HLG)
                // HDR10+ 的常量在 API 29 才稳定
                4 -> out.add(Mp4Probe.HdrType.HDR10_PLUS)
            }
        }
        return out
    }

    // ------------------------------------------------------------ 硬解

    /**
     * 查有没有可用的硬件视频解码器。
     *
     * ## 判据
     *
     * Android 的 `MediaCodecInfo` 有两个信号：
     *   · `isHardwareAccelerated()`（API 29+）—— 最准
     *   · `isSoftwareOnly()` —— 明确是软解
     *
     * 两个都没有时（老系统），退化成「名字不以 c2.android / OMX.google
     * 开头」的启发式判断 —— 这是 AOSP 里公认的软件解码器前缀。
     *
     * ## 为什么要看 MIME
     *
     * 设备可能支持 H.264 硬解但不支持 HEVC。只判断「有没有硬解器」
     * 会误报，得按片源的实际编码来查。
     */
    private fun queryHardwareDecoders(): Pair<Boolean, Set<String>> {
        return try {
            val infos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            val mimes = mutableSetOf<String>()

            for (info in infos) {
                if (info.isEncoder) continue

                val isHw = when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                        info.isHardwareAccelerated
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                        !info.isSoftwareOnly
                    else -> isHardwareByName(info.name)
                }
                if (!isHw) continue

                info.supportedTypes
                    .filter { it.startsWith("video/") }
                    .forEach { mimes.add(it) }
            }

            (mimes.isNotEmpty()) to mimes
        } catch (e: Exception) {
            android.util.Log.w("DisplayCaps", "枚举解码器失败: ${e.message}")
            false to emptySet()
        }
    }

    /** 老系统的兜底判断：AOSP 的软件解码器命名约定。 */
    private fun isHardwareByName(name: String): Boolean {
        val n = name.lowercase()
        return !n.startsWith("c2.android.") &&
            !n.startsWith("omx.google.") &&
            !n.contains(".sw.") &&
            !n.endsWith(".sw")
    }

    /**
     * 这个片源的编码在这台设备上能不能硬解。
     *
     * @param codecFourcc MP4 的 sample entry（`avc1` / `hvc1` / `av01` …）
     */
    fun canHardwareDecode(caps: Result, codecFourcc: String): Boolean {
        if (!caps.hasHardwareDecoder) return false
        val mime = mimeOf(codecFourcc) ?: return false
        return caps.hardwareMimes.contains(mime)
    }

    /** MP4 fourcc → Android MIME。 */
    private fun mimeOf(fourcc: String): String? = when (fourcc.lowercase()) {
        "avc1", "avc3" -> "video/avc"
        "hvc1", "hev1" -> "video/hevc"
        "av01" -> "video/av01"
        "vp09" -> "video/x-vnd.on2.vp9"
        "dvh1", "dvhe" -> "video/dolby-vision"
        else -> null
    }
}
