package app.quarkcinema

import android.util.Log
import java.io.File

/**
 * 缩略图本地缓存。
 *
 * ## 为什么不直接把 CDN URL 存进数据库（真机验证后改的方向）
 *
 * 夸克的缩略图是两步：
 *
 * ```
 * GET /file/video/thumbnail?fid=xxx   （带 __puus）
 *   → 302 Location: https://thumb-c-zb.drive.quark.cn/...?auth_key=1795442354-...
 *   → 那个地址什么都不带也能 200 拉到 WebP 字节
 * ```
 *
 * CDN 地址里的 `auth_key` 有有效期（实测约 3 小时）。如果把它当
 * 图片地址存在 `OtherMediaStore` 里，三小时后列表就全是裂图。
 *
 * 正确做法是**把字节下载下来存本地**，列表永远读本地文件：
 * 快、不耗流量、不受 auth_key 过期影响。
 *
 * ## 不进系统相册
 *
 * 所有文件都落在 `filesDir/thumbs/`，那是 App 私有目录：
 * · MediaStore 不扫描 `/data/data/` —— 相册里不会出现
 * · 不用申请 READ/WRITE_EXTERNAL_STORAGE
 * · 卸载 App 自动清掉
 *
 * 另外还写一个 `.nomedia`：万一将来有人把目录挪到外部存储，
 * 这个文件能挡住扫描。成本一个空文件，买个保险。
 *
 * ## 文件名
 *
 * `<fid>.webp`。夸克的 fid 是 32 位十六进制，可直接当文件名，
 * 不会有路径穿越或非法字符问题。
 */
class ThumbStore(private val dir: File) {

    /** 缓存目录。 */
    fun dir(): File = dir

    /**
     * 某个 fid 的缩略图文件。
     *
     * 不需要单独维护「有哪些缩略图」的索引 —— 文件系统本身就是索引，
     * `exists()` 就是查表。多一份 JSON 只会多一处不一致的可能。
     */
    fun fileOf(fid: String): File = File(dir, safeName(fid))

    /** 已经有缓存了吗。 */
    fun has(fid: String): Boolean = fileOf(fid).let { it.exists() && it.length() > 0 }

    /** 读字节（没有则 null）。 */
    fun read(fid: String): ByteArray? = try {
        val f = fileOf(fid)
        if (f.exists() && f.length() > 0) f.readBytes() else null
    } catch (e: Exception) {
        Log.w("Thumb", "读缩略图失败 $fid：${e.message}")
        null
    }

    /**
     * 存一张缩略图。
     *
     * @return 落盘成功？失败时**删掉半截文件**，避免留下 0 字节的
     *         "缓存"让 [has] 误判。
     */
    fun save(fid: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return try {
            ensureDir()
            val f = fileOf(fid)
            /*
             * 先写临时文件再 rename：
             * 直接写目标文件时，如果进程被杀会留下半张图，
             * 而 exists() 查不出来 —— 用户会看到永远加载不出来的裂图。
             */
            val tmp = File(dir, safeName(fid) + ".tmp")
            tmp.writeBytes(bytes)
            if (f.exists()) f.delete()
            val ok = tmp.renameTo(f)
            if (!ok) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
            true
        } catch (e: Exception) {
            Log.w("Thumb", "存缩略图失败 $fid：${e.message}")
            runCatching { fileOf(fid).delete() }
            false
        }
    }

    /** 删掉某张。 */
    fun remove(fid: String): Boolean = runCatching { fileOf(fid).delete() }.getOrDefault(false)

    /** 缓存占用（字节）。 */
    fun sizeBytes(): Long = try {
        dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
    } catch (e: Exception) {
        0L
    }

    fun count(): Int = try {
        /*
         * 排除 .nomedia 和半截的 .tmp。
         *
         * 它们不是缓存条目 —— 算进去会让「有几张图」显示成多一张，
         * 清空后再查还会剩 1，看着像没清干净。
         */
        dir.listFiles()?.count {
            it.isFile && it.name != NOMEDIA && !it.name.endsWith(".tmp")
        } ?: 0
    } catch (e: Exception) {
        0
    }

    /**
     * 清空缓存。
     *
     * 手动清理用（设置页）。日常不自动清 —— 缩略图很小
     * （单张约 2.4 KB），几百张也就 1 MB 量级，不值得做 LRU。
     */
    fun clear(): Int {
        var n = 0
        try {
            dir.listFiles()?.forEach {
                if (it.isFile && it.name != NOMEDIA) {
                    if (it.delete()) n++
                }
            }
        } catch (e: Exception) {
            Log.w("Thumb", "清缩略图失败：${e.message}")
        }
        return n
    }

    private fun ensureDir() {
        if (!dir.exists()) dir.mkdirs()
        // 防媒体扫描（见类注释）
        val nomedia = File(dir, NOMEDIA)
        if (!nomedia.exists()) {
            runCatching { nomedia.writeText("") }
        }
    }

    /**
     * fid → 安全文件名。
     *
     * 夸克 fid 是十六进制，本身安全；但这里仍然过滤一遍 ——
     * 将来接别的源（WebDAV/SMB 用路径），路径里会有 `/` 和 `:`，
     * 直接当文件名会写出目录外或创建失败。
     */
    private fun safeName(fid: String): String {
        val sb = StringBuilder(fid.length + 8)
        for (c in fid) {
            sb.append(
                if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_'
            )
        }
        // 太长的话截断，避免超过文件系统 255 字节限制
        return sb.toString().take(120) + ".webp"
    }

    companion object {
        private const val NOMEDIA = ".nomedia"

        /** 建到 App 私有目录下（不进相册）。 */
        fun underFiles(filesDir: File): ThumbStore =
            ThumbStore(File(filesDir, "thumbs"))
    }
}
