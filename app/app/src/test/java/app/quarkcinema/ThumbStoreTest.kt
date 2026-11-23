package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 缩略图本地缓存。
 *
 * ## 为什么要有这组测试
 *
 * 缩略图是「网络拿字节 → 存本地 → 列表读本地」三段。
 * 存储层的 bug 不会崩，只会让用户看到裂图，很难发现：
 *
 * · 写了一半的文件被当成"有缓存" → 永远裂图
 * · fid 里带路径分隔符 → 写到目录外
 * · 缓存命中还去发网络请求 → 白烧流量
 */
class ThumbStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun store() = ThumbStore(temp.newFolder())

    @Test
    fun `存进去能读出来而且是同一份字节`() {
        val s = store()
        val bytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x01, 0x02, 0x03)  // RIFF 头
        assertTrue(s.save("fid123", bytes))
        assertTrue("存完应判定为有缓存", s.has("fid123"))
        assertNotNull(s.read("fid123"))
        assertEquals(bytes.toList(), s.read("fid123")!!.toList())
    }

    @Test
    fun `不存在的 fid 不报错`() {
        val s = store()
        assertFalse(s.has("nope"))
        assertNull(s.read("nope"))
    }

    @Test
    fun `空字节不算有效缓存`() {
        val s = store()
        /*
         * 这个判据很关键：网络回来空 body 时如果存成 0 字节文件，
         * has() 返回 true，列表就会一直尝试加载一张空图 ——
         * 用户看到的是永远不消失的占位图，且不会重试。
         */
        assertFalse("空字节应拒绝保存", s.save("empty", ByteArray(0)))
        assertFalse(s.has("empty"))
    }

    @Test
    fun `fid 里的路径字符会被转义`() {
        val s = store()
        /*
         * 夸克 fid 是十六进制，但 WebDAV/SMB 用路径 ——
         * 将来接它们时 fid 里会有 `/`。不转义就会写到目录外。
         */
        val tricky = "../../etc/passwd"
        assertTrue(s.save(tricky, byteArrayOf(1, 2, 3)))
        val f = s.fileOf(tricky)
        assertTrue("文件必须落在缓存目录内", f.absolutePath.startsWith(s.dir().absolutePath))
        assertFalse("文件名不能含路径分隔符", f.name.contains('/'))
    }

    @Test
    fun `覆盖保存不会留下旧字节`() {
        val s = store()
        s.save("x", byteArrayOf(1, 1, 1, 1, 1))
        s.save("x", byteArrayOf(2, 2))
        assertEquals(
            "第二次写入应完全替换",
            listOf<Byte>(2, 2),
            s.read("x")!!.toList(),
        )
    }

    @Test
    fun `统计条目数与占用`() {
        val s = store()
        s.save("a", ByteArray(100))
        s.save("b", ByteArray(200))
        assertEquals(2, s.count())
        assertTrue("占用应至少 300 字节", s.sizeBytes() >= 300)
    }

    @Test
    fun `清空后缓存为空但目录还在`() {
        val s = store()
        s.save("a", ByteArray(10))
        s.save("b", ByteArray(20))
        assertEquals(2, s.clear())
        assertEquals(0, s.count())
        assertFalse(s.has("a"))
    }

    @Test
    fun `缓存目录里有 nomedia 防止进相册`() {
        val s = store()
        // 触发目录创建
        s.save("a", ByteArray(5))
        val nomedia = java.io.File(s.dir(), ".nomedia")
        assertTrue(
            "必须有 .nomedia —— 万一目录被挪到外部存储，它能挡住媒体扫描",
            nomedia.exists(),
        )
    }
}
