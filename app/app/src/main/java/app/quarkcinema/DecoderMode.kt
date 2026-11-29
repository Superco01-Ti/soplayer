package app.quarkcinema

import android.content.Context

/**
 * 解码模式。
 *
 * ## 只留两档（Master 拍板砍掉「+」变体）
 *
 * 曾经考虑过四档（硬解/硬解+/软解/软解+），学 MX Player 的命名。
 * 但想清楚后两个都是伪需求：
 *
 * · **硬解+**（强制硬解不回退）—— 我们的「硬解」本来就用
 *   `:codec=mediacodec_ndk,all`，`all` 是软解兜底，已经实现了
 *   「硬解不行自动退回」。再给一个「不回退」的选项，唯一效果是
 *   让本来能播的片变成报错，没有用户价值。
 *
 * · **软解+**（多线程/跳滤波）—— 多线程是 VLC 默认行为（本来
 *   就按核数开），而跳过滤波是拿画质换帧率，与「差异化在高清
 *   原片」的产品定位直接冲突。
 *
 * 所以只留真正有区分度的两个。
 *
 * ## 硬件解码的机制（学自 LibVLC 官方 + 爆米花）
 *
 * 爆米花的 `VlcPlayerImpl` 调的是官方 `Media.setHWDecoderEnabled(hw, forceAll)`，
 * 反编译 `org.videolan.libvlc.Media` 得到真实逻辑：
 *
 * ```java
 * setHWDecoderEnabled(enableHw, forceHwAll):
 *   decoder = enableHw ? HWDecoderUtil.getDecoderFromDevice() : NONE
 *   if (decoder == UNKNOWN && forceHwAll) decoder = ALL
 *
 *   if (decoder == NONE || decoder == UNKNOWN) {
 *       addOption(":codec=all")                    // ← 官方这一支**并不干净**
 *   } else {
 *       addOption(":codec=mediacodec_ndk,all")     // 硬解优先，all 兜底
 *   }
 * ```
 *
 * **注意官方那支软解是 `:codec=all`，它不禁用 mediacodec**（`all` 是
 * 「按默认顺序试所有模块」，硬解仍排最前）。照着抄就得到「软解按钮
 * 点了没用」。我们改成 `:codec=avcodec` + `:avcodec-hw=none`，见下方
 * `DecoderOptions.forMode`。
 *
 * `getMediaCodecModule()`：Android 5+ 用 `mediacodec_ndk`，否则 `mediacodec_jni`。
 */
enum class DecoderMode(val label: String, val description: String) {

    /**
     * 硬件解码（GPU），硬件不支持时自动退回软件。
     *
     * VLC 选项 `:codec=mediacodec_ndk,all` —— 末尾的 `all`
     * 不是"全部硬解"，而是"硬解不了的交给软解"。
     * 所以这个档位本身就不会因为编码不支持而播不出来。
     */
    HARDWARE(
        "硬解",
        "优先用 GPU 解码，编码不被硬件支持时自动退回软解。省电、发热低，默认。",
    ),

    /**
     * 软件解码（CPU）。
     *
     * 兼容所有编码，但高码率 4K 会很吃力、发热明显。
     * 主要用途是排查「硬解导致的画面异常」——花屏、绿屏、
     * 卡顿但声音正常，切到软解能确认是不是硬解的锅。
     */
    SOFTWARE(
        "软解",
        "用 CPU 解码，兼容所有编码。遇到花屏/绿屏可切到这里排查是否是硬解问题。",
    );

    /** 这个档位是不是硬件解码。 */
    val isHardware: Boolean
        get() = this == HARDWARE
}

/**
 * 解码模式的读取 / 保存 / 自动选择。
 *
 * ## 自动选择是核心要求（Master 明确提过）
 *
 * 「如果当前设备支持硬解，则视频播放时自动选择硬解；
 *   ���不支持硬解，则自动选择软解播放，而不是因为默认是硬解所以报错」
 *
 * 所以 `resolve()` 是唯一入口：
 *   · 用户手动选过 → 用他的选择（但硬解档位在设备不支持时自动降级）
 *   · 用户没选过 → 按设备能力自动决定
 */
object DecoderPreference {

    private const val PREFS = "decoder_prefs"
    private const val KEY_MODE = "mode"

    /** 用户显式选择过的模式；null 表示没选过，走自动。 */
    fun saved(context: Context): DecoderMode? {
        return try {
            val name = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_MODE, null) ?: return null
            DecoderMode.entries.firstOrNull { it.name == name }
        } catch (e: Exception) {
            null
        }
    }

    fun save(context: Context, mode: DecoderMode) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_MODE, mode.name).apply()
        }
    }

    fun clear(context: Context) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_MODE).apply()
        }
    }

    /**
     * 决定这次实际用哪个模式。
     *
     * @param caps 设备能力
     * @param codec 片源的 sample entry（`avc1`/`hvc1`/null）
     * @return 实际生效的模式，以及（可能发生的）降级说明
     */
    fun resolve(
        context: Context,
        caps: DisplayCapabilities.Result,
        codec: String?,
    ): Resolution {
        val hwOk = codec == null || DisplayCapabilities.canHardwareDecode(caps, codec)
        val userChoice = saved(context)

        // ① 用户选过
        if (userChoice != null) {
            if (userChoice.isHardware && !hwOk) {
                /*
                 * 用户选了硬解，但这台设备解不了这个编码。
                 *
                 * 不报错、不硬上 —— 直接降到软解并说明原因。
                 * 这就是 Master 要的「而不是因为默认是硬解所以报错」。
                 */
                return Resolution(
                    mode = DecoderMode.SOFTWARE,
                    autoSwitched = true,
                    reason = "这台设备没有 ${codec ?: "该编码"} 的硬件解码器，已自动改用软解",
                )
            }
            return Resolution(userChoice, autoSwitched = false, reason = null)
        }

        // ② 没选过 → 自动
        return if (hwOk) {
            Resolution(
                mode = DecoderMode.HARDWARE,
                autoSwitched = false,
                reason = null,
            )
        } else {
            Resolution(
                mode = DecoderMode.SOFTWARE,
                autoSwitched = true,
                reason = "设备不支持 ${codec ?: "该编码"} 硬解，已自动使用软解",
            )
        }
    }

    /** 解析结果。 */
    data class Resolution(
        val mode: DecoderMode,
        /** 是否因为设备限制被自动改过。 */
        val autoSwitched: Boolean,
        /** 给用户看的原因（可选）。 */
        val reason: String?,
    )
}

/**
 * 把解码模式翻译成 VLC 的 Media 选项。
 *
 * 返回的是 `addOption` 的参数列表，由 `VlcMediaFactory` 逐条加上。
 */
object DecoderOptions {

    /**
     * 生成选项。
     *
     * @param mode 目标模式
     * @param mediaCodecModule `mediacodec_ndk`（Android 5+）或 `mediacodec_jni`
     */
    fun forMode(mode: DecoderMode, mediaCodecModule: String = "mediacodec_ndk"): List<String> {
        return when (mode) {
            /*
             * 硬解：硬优先 + all 兜底。
             *
             * 这是官方 setHWDecoderEnabled(true, false) 生成的形态：
             *   :codec=mediacodec_ndk,all
             *
             * `all` 不是"全部用硬解"，而是"剩下的交给软解"——
             * 所以硬解失败时 VLC 自己会退回去，不会黑屏。
             *
             * 这一行就是「硬解不行自动回退」的全部实现，
             * 不需要额外的降级逻辑或错误重试。
             */
            DecoderMode.HARDWARE -> listOf(":codec=$mediaCodecModule,all")

            /*
             * 软解：纯 CPU。
             *
             * ## 早先写 `:codec=all` 是错的（Master 报「软解按钮不起作用」）
             *
             * VLC 的 `--codec` 是**模块优先级列表**，`all` 的语义是
             * 「按默认顺序尝试所有模块」—— mediacodec 仍排在前面，
             * 所以照样走硬解，切档位等于没切。
             *
             * 正确做法是两条一起给：
             * · `:codec=avcodec`  —— 只用 libavcodec 模块，屏蔽 mediacodec
             * · `:avcodec-hw=none` —— 再关掉 ffmpeg 自己的硬解后端
             * 单给后者在部分版本会被 codec 列表绕过，双保险最稳。
             */
            DecoderMode.SOFTWARE -> listOf(":codec=avcodec", ":avcodec-hw=none")
        }
    }
}
