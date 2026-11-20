package app.quarkcinema

/**
 * 从 HEVC 的 SPS 里读出色彩信息（primaries / transfer / matrix / 色深）。
 *
 * ## 为什么必须有它
 *
 * 网盘里的 HDR 片源（实测：`deaa7386...` 那个 3840×1600 的）
 * 容器里**不写** Matroska 的 `Colour` 元素，也不写 MP4 的 `colr`
 * box，但我们用 ffprobe 读同一份数据得到：
 *
 * ```
 * profile=Main 10
 * color_transfer=smpte2084     ← PQ
 * color_primaries=bt2020
 * color_space=bt2020nc
 * ```
 *
 * 也就是说：**元数据只在 SPS 的 VUI 里**。
 *
 * 只读容器 → 永远判成 SDR（VLC 自己也没读到，真机日志
 * `color-transfer=0`）；读 SPS → 才能认出 HDR10。
 *
 * ## 解析范围
 *
 * 只走到 `vui_parameters()` 里拿到 `colour_description` 就返回，
 * 后面的 timing / HRD 一概不碰 —— 越往后越容易错位。
 *
 * ## 已知不做
 *
 * `scaling_list_data()` 的结构太绕且极少出现，遇到直接返回 null，
 * 不做半懂不懂的跳过（错位比没有更糟）。
 */
object HevcSps {

    /** SPS VUI 里的色彩描述。 */
    data class ColorInfo(
        /** `colour_primaries`，如 9 = BT.2020。 */
        val primaries: Int,
        /** `transfer_characteristics`，如 16 = PQ、18 = HLG。 */
        val transfer: Int,
        /** `matrix_coeffs`，如 9 = BT.2020-NCL。 */
        val matrix: Int,
        val fullRange: Boolean,
        /** 亮度分量色深（8 / 10 / 12）。 */
        val bitDepth: Int,
    ) {
        val isHdr: Boolean
            get() = transfer == 16 || transfer == 18

        /** 映射到项目统一的 HDR 分类。 */
        fun toHdrType(): Mp4Probe.HdrType = when (transfer) {
            16 -> Mp4Probe.HdrType.HDR10
            18 -> Mp4Probe.HdrType.HLG
            else -> Mp4Probe.HdrType.SDR
        }
    }

    // --------------------------------------------------------------- 入口

    /**
     * 从 hvcC（HEVC 的 `AVCDecoderConfigurationRecord`）里取出 SPS 并解析。
     *
     * `hvcC` 是 MKV 的 `CodecPrivate`，也是 MP4 的 `hvcC` box 内容，
     * 两者结构一致，所以 MKV / MP4 都能共用。
     */
    fun fromHvcC(priv: ByteArray?): ColorInfo? {
        val sps = extractSps(priv) ?: return null
        return parse(sps)
    }

    /**
     * 取出 hvcC 里的第一个 SPS NAL。
     *
     * 结构（ISO 14496-15）：
     *
     * ```
     * 0         configurationVersion
     * 1..21     各种 profile / level / 色深（色深在 byte 17）
     * 22        numOfArrays
     * 23..      每个 array：
     *             array_completeness(1)|reserved(1)|NAL_unit_type(6)  1 字节
     *             numNalus                                              2 字节
     *             每个 NAL：nalUnitLength(2 字节) + nalUnitData
     * ```
     *
     * SPS 的 NAL 类型是 33。
     */
    fun extractSps(priv: ByteArray?): ByteArray? {
        if (priv == null || priv.size < 24) return null
        val nArrays = priv[22].toInt() and 0xFF
        var q = 23
        for (a in 0 until nArrays) {
            if (q + 3 > priv.size) return null
            val nalType = priv[q].toInt() and 0x3F
            q += 1
            val num = ((priv[q].toInt() and 0xFF) shl 8) or (priv[q + 1].toInt() and 0xFF)
            q += 2
            for (n in 0 until num) {
                if (q + 2 > priv.size) return null
                val len = ((priv[q].toInt() and 0xFF) shl 8) or (priv[q + 1].toInt() and 0xFF)
                q += 2
                if (q + len > priv.size) return null
                if (nalType == 33) return priv.copyOfRange(q, q + len)
                q += len
            }
        }
        return null
    }

    // --------------------------------------------------------------- 解析

    /** 解析一个完整的 SPS NAL（含 2 字节 NAL header）。 */
    fun parse(sps: ByteArray): ColorInfo? {
        if (sps.size < 6) return null
        return try {
            val br = BitReader(unescape(sps.copyOfRange(2, sps.size)))
            readSps(br)
        } catch (e: Exception) {
            null
        }
    }

    private fun readSps(br: BitReader): ColorInfo? {
        // --- profile_tier_level ---
        br.skip(4)                       // sps_video_parameter_set_id
        val maxSub = br.u(3)             // sps_max_sub_layers_minus1
        br.skip(1)                       // sps_temporal_id_nesting_flag
        br.skip(2 + 1 + 5)               // profile_space / tier / profile_idc
        br.skip(32)                      // general_profile_compatibility_flag
        br.skip(4)                       // progressive / interlaced / non_packed / frame_only
        br.skip(44)                      // 约束标志
        br.skip(8)                       // general_level_idc
        if (maxSub > 0) {
            val profPresent = BooleanArray(maxSub) { br.u(1) == 1 }
            val lvlPresent = BooleanArray(maxSub) { br.u(1) == 1 }
            // reserved: 2 bit × (8 - (maxSub+1))，maxSub+1 是实际层数
            val reservedCount = 8 - (maxSub + 1)
            if (reservedCount > 0) br.skip(2 * reservedCount)
            for (i in 0 until maxSub) {
                if (profPresent[i]) br.skip(88)
                if (lvlPresent[i]) br.skip(8)
            }
        }

        // --- SPS 主体 ---
        br.ue()                          // sps_seq_parameter_set_id
        val chromaFormat = br.ue()
        if (chromaFormat == 3) br.skip(1) // separate_colour_plane_flag
        br.ue()                          // pic_width_in_luma_samples
        br.ue()                          // pic_height_in_luma_samples
        if (br.u(1) == 1) {              // conformance_window_flag
            br.ue(); br.ue(); br.ue(); br.ue()
        }
        val bitDepth = br.ue() + 8       // bit_depth_luma_minus8
        br.ue()                          // bit_depth_chroma_minus8
        val log2MaxPocLsb = br.ue() + 4  // log2_max_pic_order_cnt_lsb_minus4

        val orderingPresent = br.u(1)
        val startLayer = if (orderingPresent == 1) 0 else maxSub
        for (i in startLayer..maxSub) {
            br.ue(); br.ue(); br.ue()    // max_dec_pic_buffering / reorder / latency
        }

        br.ue()                          // log2_min_luma_coding_block_size_minus3
        br.ue()                          // log2_diff_max_min_luma_coding_block_size
        br.ue()                          // log2_min_luma_transform_block_size_minus2
        br.ue()                          // log2_diff_max_min_luma_transform_block_size
        br.ue()                          // max_transform_hierarchy_depth_inter
        br.ue()                          // max_transform_hierarchy_depth_intra

        if (br.u(1) == 1) {              // scaling_list_enabled_flag
            if (br.u(1) == 1) return null // scaling_list_data 太绕，不做半懂
        }
        br.skip(1)                       // amp_enabled_flag
        br.skip(1)                       // sample_adaptive_offset_enabled_flag
        if (br.u(1) == 1) {              // pcm_enabled_flag
            br.skip(4 + 4)               // pcm 位深两处
            br.ue(); br.ue()             // pcm 块大小
            br.skip(1)                   // pcm_loop_filter_disabled_flag
        }

        val numStRps = br.ue()
        if (numStRps > 64) return null   // 异常值，放弃
        val numDeltaPocs = IntArray(numStRps)
        for (i in 0 until numStRps) {
            numDeltaPocs[i] = readStRefPicSet(br, i, numDeltaPocs)
        }

        if (br.u(1) == 1) {              // long_term_ref_pics_present_flag
            val n = br.ue()
            if (n > 32) return null
            for (i in 0 until n) {
                br.skip(log2MaxPocLsb)
                br.skip(1)               // used_by_curr_pic_lt_sps_flag
            }
        }
        br.skip(1)                       // sps_temporal_mvp_enabled_flag
        br.skip(1)                       // strong_intra_smoothing_enabled_flag

        if (br.u(1) == 0) return null    // vui_parameters_present_flag = 0

        // --- VUI，只读到 colour_description ---
        if (br.u(1) == 1) {              // aspect_ratio_info_present_flag
            if (br.u(8) == 255) br.skip(16 + 16) // sar_width / sar_height
        }
        if (br.u(1) == 1) br.skip(1)     // overscan_info_present_flag + appropriate

        var primaries = 2                // 未标注按 BT.709（HEVC 默认）
        var transfer = 2
        var matrix = 2
        var fullRange = false
        if (br.u(1) == 1) {              // video_signal_type_present_flag
            br.skip(3)                   // video_format
            fullRange = br.u(1) == 1     // video_full_range_flag
            if (br.u(1) == 1) {          // colour_description_present_flag
                primaries = br.u(8)
                transfer = br.u(8)
                matrix = br.u(8)
            }
        }
        return ColorInfo(primaries, transfer, matrix, fullRange, bitDepth)
    }

    /**
     * 读一个 `st_ref_pic_set`，返回它贡献的 `NumDeltaPocs`。
     *
     * 这里必须读干净：只要少读一位，后面的 VUI 就全错位。
     */
    private fun readStRefPicSet(br: BitReader, idx: Int, prev: IntArray): Int {
        if (idx != 0 && br.u(1) == 1) {
            // 参考前一个 set
            br.ue()                       // delta_idx_minus1
            br.skip(1)                    // delta_rps_sign
            br.ue()                       // abs_delta_rps_minus1
            val refCount = prev[idx - 1]
            var count = 0
            for (j in 0..refCount) {
                val used = br.u(1) == 1
                if (!used) br.skip(1)     // use_delta_flag
                if (used) count++
            }
            return count
        }
        val neg = br.ue()
        val pos = br.ue()
        if (neg > 32 || pos > 32) return 0
        for (i in 0 until neg) {
            br.ue()                       // delta_poc_s0_minus1
            br.skip(1)                    // used_by_curr_pic_s0_flag
        }
        for (i in 0 until pos) {
            br.ue()                       // delta_poc_s1_minus1
            br.skip(1)                    // used_by_curr_pic_s1_flag
        }
        return neg + pos
    }

    /**
     * 去掉 RBSP 里的防竞争字节（`00 00 03` → `00 00`）。
     *
     * 不做这一步，所有后续位都会偏 —— 这是最容易漏的一步。
     */
    private fun unescape(b: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(b.size)
        var i = 0
        while (i < b.size) {
            if (i + 2 < b.size && b[i] == 0.toByte() &&
                b[i + 1] == 0.toByte() && b[i + 2] == 3.toByte()
            ) {
                out.write(0); out.write(0)
                i += 3
            } else {
                out.write(b[i].toInt())
                i += 1
            }
        }
        return out.toByteArray()
    }

    /** 逐位读取器（大端）。 */
    private class BitReader(private val data: ByteArray) {
        var pos = 0
            private set

        fun u(n: Int): Int {
            var v = 0
            for (i in 0 until n) {
                val byteIndex = pos shr 3
                if (byteIndex >= data.size) throw IndexOutOfBoundsException()
                val bit = (data[byteIndex].toInt() shr (7 - (pos and 7))) and 1
                v = (v shl 1) or bit
                pos++
            }
            return v
        }

        fun skip(n: Int) {
            pos += n
            if ((pos shr 3) > data.size) throw IndexOutOfBoundsException()
        }

        /** 无符号指数哥伦布。 */
        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) {
                zeros++
                if (zeros > 31) throw IllegalStateException("ue too long")
            }
            if (zeros == 0) return 0
            return ((1 shl zeros) - 1) + u(zeros)
        }
    }
}
