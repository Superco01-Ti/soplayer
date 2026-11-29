package app.quarkcinema

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat

/**
 * 本机音视频扫描（MediaStore）。
 *
 * ## 权限分档
 *
 * Android 13（API 33）起「媒体权限」拆成按类型的 READ_MEDIA_VIDEO /
 * READ_MEDIA_AUDIO；更早统一是 READ_EXTERNAL_STORAGE。两套都要在
 * Manifest 里声明，运行时按版本选要申请的那组 —— 声明了旧权限但
 * 在 33+ 申请它会被系统直接忽略，表现为「点了没弹窗也没结果」。
 *
 * ## 只用 MediaStore，不做文件系统遍历
 *
 * MediaStore 已经是系统维护的索引：快、不用自己递归、且天然受权限约束。
 * 扫描 /sdcard 会漏掉 MediaStore 之外的路径、又慢又容易被 Scoped Storage 拦。
 */
object LocalMedia {

    /** 一条本机媒体。 */
    data class Item(
        val uri: String,
        val name: String,
        val durationMs: Long,
        val sizeBytes: Long,
        val mime: String,
        val isVideo: Boolean,
    )

    /** 当前系统版本需要申请的权限组。 */
    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    /** 是否已拿到读媒体权限（视频或音频任一即可开始列；两者都缺才算没授权）。 */
    fun hasPermission(context: Context): Boolean = requiredPermissions().any { p ->
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 列出本机音视频。
     *
     * ## 为什么必须过滤，而不是照 MediaStore 全量列
     *
     * 实测一台手机 MediaStore 有 27908 条「视频」，其中绝大多数是
     * TypeScript 声明文件（`*.d.mts` / `*.d.ts`）被系统按后缀 `.mts`/`.ts`
     * 误判成 `video/mp2t`——几百字节、**duration 为 NULL**。
     * 直接列出来用户看到的就是一片打不开的假条目。
     *
     * ## 判据只看「能不能播」，不按体积猜
     *
     * 唯一可靠的判据是 **duration**：MediaStore 只有在解析出媒体头之后
     * 才填得上时长，误判文件拿不到时长（NULL）。真媒体哪怕只有 3 KB
     * （AMR 录音、系统铃声）也是能播的，不该被体积下限误杀。
     *
     * 再叠两条状态过滤：正在写入（pending）、回收站里（trashed）的不算。
     *
     * 不设条数上限：过滤后就是用户真正拥有的媒体，全列出来才对。
     */
    fun list(
        context: Context,
        wantVideo: Boolean = true,
        wantAudio: Boolean = true,
    ): List<Item> {
        val out = mutableListOf<Item>()
        if (wantVideo) out += queryVideos(context)
        if (wantAudio) out += queryAudios(context)
        /* 保持查询给的「最近添加在前」，不在这里按别的字段重排 */
        return out
    }

    /**
     * 统一的过滤条件（视频/音频共用，列名一致）。
     *
     * `duration > 0` 是核心：它等价于「系统成功解析出了媒体时长」，
     * 也就是能播。注意不能用 `_size` 下限代替——会误杀小体积真音频。
     */
    private fun qualityWhere(): String {
        val extra = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) extra.add("is_pending = 0")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) extra.add("is_trashed = 0")
        val base = "duration IS NOT NULL AND duration > 0"
        return if (extra.isEmpty()) base else base + " AND " + extra.joinToString(" AND ")
    }

    private fun queryVideos(context: Context): List<Item> = runCatching {
        val cols = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.MIME_TYPE,
        )
        val items = mutableListOf<Item>()
        context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            cols,
            qualityWhere(),
            null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC",
        )?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val durIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val sizeIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val mimeIdx = c.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)
            while (c.moveToNext()) {
                val id = c.getLong(idIdx)
                val uri = ContentUris.withAppendedId(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id,
                )
                items.add(
                    Item(
                        uri = uri.toString(),
                        name = c.getString(nameIdx) ?: "视频 $id",
                        durationMs = c.getLong(durIdx),
                        sizeBytes = c.getLong(sizeIdx),
                        mime = c.getString(mimeIdx) ?: "video/*",
                        isVideo = true,
                    ),
                )
            }
        }
        items
    }.getOrDefault(emptyList())

    private fun queryAudios(context: Context): List<Item> = runCatching {
        val cols = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.MIME_TYPE,
        )
        val items = mutableListOf<Item>()
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            cols,
            /* 过滤掉铃声/通知音这类系统音频，用户找的是自己的音乐 */
            "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND " + qualityWhere(),
            null,
            "${MediaStore.Audio.Media.DATE_ADDED} DESC",
        )?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val nameIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val durIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val sizeIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val mimeIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
            while (c.moveToNext()) {
                val id = c.getLong(idIdx)
                val uri = ContentUris.withAppendedId(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id,
                )
                items.add(
                    Item(
                        uri = uri.toString(),
                        name = c.getString(nameIdx) ?: "音频 $id",
                        durationMs = c.getLong(durIdx),
                        sizeBytes = c.getLong(sizeIdx),
                        mime = c.getString(mimeIdx) ?: "audio/*",
                        isVideo = false,
                    ),
                )
            }
        }
        items
    }.getOrDefault(emptyList())
}
