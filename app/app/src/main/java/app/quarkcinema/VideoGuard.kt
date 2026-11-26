package app.quarkcinema

/**
 * 「什么内容才配进『其他视频』」的唯一判据。
 *
 * ## 为什么必须收在一处（真机踩坑）
 *
 * 这条规则一度散在三个地方：扫描时一处、手动纠错一处、
 * 旧数据没有校验。结果是同一个问题反复出现：
 *
 * ```
 * other_media.json 里躺着：
 *   PR 2026 安装包（使用手机转存再下载…）      ← 安装包目录
 *   AI 2025 安装包（使用手机转存再下载…）      ← 安装包目录
 *   安卓版本安装包.zip                        ← 压缩包
 *   苹果ios包.zip                            ← 压缩包
 * ```
 *
 * 用户打开「其他视频」想找自己的录屏，看到的却是一堆安装包 ——
 * 这个页面立刻失去意义。
 *
 * 现在所有写入口（扫描收集、手动降级、旧数据清理）都必须过这里。
 * 判据改了只改这一个文件。
 *
 * ## 判据
 *
 * | 对象 | 收 | 不收 |
 * |---|---|---|
 * | 单个文件 | 视频扩展名 | 压缩包、apk、文档、图片… |
 * | 目录 | 本层有视频，且本层没有安装包类文件 | 本层只有压缩包/目录 |
 *
 * 关键：**只看本层，不看子目录**。安装包目录的子目录里常带
 * 「安装教程.mp4」—— 递归看就会把整个安装包目录误判成视频目录。
 */
object VideoGuard {

    /**
     * 算作「视频」的扩展名。
     *
     * 和 `DriveEntry.isVideo` 的口径必须一致 —— 两边分裂会出现
     * 「网盘页显示是视频、其他视频里没有」这种错位。
     */
    private val VIDEO_EXT = setOf(
        "mp4", "mkv", "avi", "ts", "mov", "m2ts",
        "rmvb", "flv", "wmv", "webm", "m4v", "mpg", "mpeg", "3gp",
    )

    /**
     * 文件名里任意位置出现视频扩展名。
     *
     * ## 为什么不能只看最后一个 `.` 之后（真机漏收）
     *
     * 网盘里有一大类文件名是「视频本体 + 来源标注」：
     *
     * ```
     * 100_MiU_Bubble_Gum_1080p.mp4 | Bunkr
     * 117_MiU_Bad_azz_sexy_dance_4K.mp4 | Bunkr
     * {{node.likes}}.m3u8.mp4
     * ```
     *
     * 这些来自分享/收藏目录，`.mp4` 后面还跟着别的东西。
     * 只看最后一节会得到 `mp4 | bunkr` —— 不在扩展名表里，
     * 于是**真实视频被判成非视频**，一个都收不进来
     * （实测：云收藏 172 个文件里 60 个被这样漏掉）。
     *
     * 判据放宽成「任意位置出现视频扩展名」：宁可多收，
     * 也不能让「其他视频」漏掉真实视频 —— 那是这个页面存在的意义。
     */
    private val VIDEO_EXT_ANY = Regex(
        """\.(?:${VIDEO_EXT.joinToString("|")})(?![a-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 一眼就知道「这不是视频目录」的文件类型。
     *
     * 本层出现这些 → 这个目录是软件/资料包，不是用户拍的视频。
     * 只看压缩包和可执行文件：`.txt`/`.jpg` 这种附属文件不否决
     * （一个视频旁边放个说明文件是正常的）。
     */
    private val NON_VIDEO_BLOCKERS = setOf(
        "zip", "rar", "7z", "zipx", "tar", "gz", "xz", "bz2",
        "apk", "exe", "msi", "dmg", "iso",
    )

    /** 文件名是不是视频。 */
    fun isVideoName(name: String): Boolean = VIDEO_EXT_ANY.containsMatchIn(name)

    /** 这批条目里有几个视频文件。 */
    fun videoCount(entries: List<DriveEntry>): Int =
        entries.count { !it.isDir && isVideoName(it.name) }

    /** 本层有没有「否决性」文件（压缩包/安装包）。 */
    fun hasBlocker(entries: List<DriveEntry>): Boolean =
        entries.any { e ->
            !e.isDir && e.name.substringAfterLast('.', "").lowercase() in NON_VIDEO_BLOCKERS
        }

    /**
     * 一个目录值不值得作为「其他视频」条目收录。
     *
     * ## 为什么不能「有压缩包就否决」（真机误伤）
     *
     * 第一版用了 `hasBlocker` 一票否决，结果把 `来自：云收藏`
     * 也砍了 —— 那里面有 **112 个视频 + 60 个压缩包**。
     * 用户的真实场景就是混装：云收藏夹里既有录屏也有资料包。
     *
     * 正确的判据是**视频占多数**：
     *
     * | 目录 | 视频 | 压缩包 | 判 |
     * |---|---|---|---|
     * | `来自：云收藏` | 112 | 60 | ✅ 收（视频为主） |
     * | `PR 2026 安装包` | 0 | 1 | ❌ 不收（没视频） |
     * | `XX 安装包` | 1 | 20 | ❌ 不收（教程视频不构成主体） |
     *
     * @param entries **本层**内容（不是递归展开后的）
     */
    fun looksLikeVideoDir(entries: List<DriveEntry>): Boolean {
        val videos = videoCount(entries)
        if (videos == 0) return false
        /*
         * 视频数量占「视频 + 安装包」的一半以上才算。
         *
         * 用比例而不是绝对数：一个 3 个视频 + 1 个压缩包的小目录
         * 该收（75%），一个 2 个视频 + 30 个压缩包的软件目录不该收（6%）。
         */
        val blockers = entries.count { e ->
            !e.isDir && e.name.substringAfterLast('.', "").lowercase() in NON_VIDEO_BLOCKERS
        }
        if (blockers == 0) return true
        return videos * 2 >= (videos + blockers)
    }

    /**
     * 单个文件值不值得收。
     */
    fun looksLikeVideoFile(name: String): Boolean = isVideoName(name)

}
