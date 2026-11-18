package app.quarkcinema

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 字幕编码归一化：把任意编码的字幕转成 UTF-8 落地文件。
 *
 * ## 为什么必须做这件事
 *
 * Media3 按 **UTF-8** 解析字幕。而中文 SRT 大量是 GBK/GB18030 编码的
 * （尤其是国内压制组的作品），直接喂给 Media3 就是满屏乱码。
 *
 * 乱码比没有字幕更糟 —— 用户宁可看原声也不想看「锟斤拷」。
 *
 * ## 为什么落地成文件，而不是在 DataSource 层拦截
 *
 * 在 DataSource 层做字节替换看起来更"优雅"，但编码转换不是等长替换：
 * 一个 GBK 汉字 2 字节，转 UTF-8 变 3 字节。如果 Media3 的读取窗口
 * 正好切在多字节字符中间，就会解出半个字符。
 *
 * 落地成文件没有这个问题：整个文件一次转完，字节边界天然正确。
 * 代价是一次磁盘写入（字幕通常几十 KB，可以忽略）。
 *
 * ## 检测策略
 *
 * 1. **有 BOM** → 按 BOM 判定，最可靠
 * 2. **无 BOM** → 先按 UTF-8 **严格**解码（遇非法字节即报错），
 *    失败则按 GB18030
 *
 * 为什么用严格模式：`String(bytes, UTF_8)` 这个宽松构造函数会把非法字节
 * 替换成 U+FFFD（�）而不报错，永远"成功"，没法用来判断编码。
 */
object SubtitleTranscoder {

    /** 缓存目录名。放 cacheDir 下，系统空间不足时可自动清理。 */
    private const val CACHE_DIR = "subtitles"

    /**
     * 把字幕转成 UTF-8 并写到缓存，返回本地文件。
     *
     * @param raw 原始字节
     * @param key 用于生成文件名的稳定标识（一般用 fid）
     * @return 转好的文件；已经是 UTF-8 也照样落一份，调用方不用分支
     */
    fun toUtf8File(cacheDir: File, raw: ByteArray, key: String): File {
        val dir = File(cacheDir, CACHE_DIR)
        if (!dir.exists()) dir.mkdirs()

        val charset = detectCharset(raw)

        val bytes = when {
            /*
             * 纯 UTF-8 无 BOM：原样保留，省一次解码再编码。
             */
            charset == Charsets.UTF_8 && !hasUtf8Bom(raw) -> raw

            /*
             * UTF-8 带 BOM：**必须剥掉 BOM**。
             *
             * 实测：夸克上一个英文字幕就是 `ef bb bf` 开头。
             * 保留 BOM 的话，SRT 的第一行会变成 `\uFEFF1` 而不是 `1`，
             * Media3 的 SRT 解析器认不出这个序号，
             * 结果是**第一条字幕直接丢失**。
             *
             * 少一条字幕看起来是小问题，但那是开头的第一句台词，
             * 用户第一眼看到的就是漏字幕。
             */
            charset == Charsets.UTF_8 -> raw.copyOfRange(3, raw.size)

            else -> decodeToUtf8(raw, charset)
        }

        val file = File(dir, "$key.srt")
        file.writeBytes(bytes)
        return file
    }

    /** 是不是带 UTF-8 BOM。 */
    private fun hasUtf8Bom(raw: ByteArray): Boolean =
        raw.size >= 3 &&
            raw[0] == 0xEF.toByte() &&
            raw[1] == 0xBB.toByte() &&
            raw[2] == 0xBF.toByte()

    /**
     * 判断字节流的字符编码。
     *
     * 返回 UTF-8 / GB18030 / UTF-16LE / UTF-16BE 之一。
     */
    fun detectCharset(raw: ByteArray): Charset {
        // 1) BOM 优先
        if (raw.size >= 3 &&
            raw[0] == 0xEF.toByte() &&
            raw[1] == 0xBB.toByte() &&
            raw[2] == 0xBF.toByte()
        ) {
            return Charsets.UTF_8
        }
        if (raw.size >= 2) {
            if (raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) return Charsets.UTF_16LE
            if (raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) return Charsets.UTF_16BE
        }

        // 2) 无 BOM：严格试 UTF-8
        return if (isValidUtf8(raw)) Charsets.UTF_8 else GB18030
    }

    /**
     * 严格校验是不是合法 UTF-8。
     *
     * 用 CharsetDecoder 的 REPORT 模式 —— 遇到非法字节抛异常，
     * 而不是替换成 �。这是区分「真 UTF-8」和「GBK 被当 UTF-8 读」的关键。
     */
    private fun isValidUtf8(raw: ByteArray): Boolean {
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
            true
        } catch (e: CharacterCodingException) {
            false
        }
    }

    /**
     * 用指定编码解码，再编码成 UTF-8。
     *
     * 解码用 REPLACE 模式而不是 REPORT：GB18030 也可能遇到个别坏字节，
     * 这时宁可有一个乱码字符，也不要整个字幕文件失败 —— 看剧时
     * 一个字错和完全没字幕，差距很大。
     */
    private fun decodeToUtf8(raw: ByteArray, charset: Charset): ByteArray {
        val text = try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(raw))
                .toString()
        } catch (e: Exception) {
            // 连宽松解码都失败，退回平台默认字符串构造
            String(raw, charset)
        }
        return text.toByteArray(Charsets.UTF_8)
    }

    /**
     * GB18030 而不是 GBK。
     *
     * GB18030 是 GBK 的超集，能正确解 GBK 内容，还能覆盖 GBK 缺的
     * 生僻字。反过来（用 GBK 解 GB18030）会丢字，所以取宽的那个。
     */
    private val GB18030: Charset = Charset.forName("GB18030")
}
