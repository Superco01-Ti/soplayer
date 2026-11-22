package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WebDAV PROPFIND 解析测试。
 *
 * 用真实的 multistatus XML 样本（群晖/Nextcloud 格式），
 * 验证路径换算、目录识别、自身节点跳过。
 */
class WebDavSourceTest {

    private fun source() = WebDavSource(
        ExternalSourceStore.Account.webdav("webdav:1", "测试", "https://nas.local/dav", "u", "p")
    )

    private val multistatus = """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:">
  <D:response>
    <D:href>/dav/电影/</D:href>
    <D:propstat><D:prop>
      <D:resourcetype><D:collection/></D:resourcetype>
      <D:getcontentlength>0</D:getcontentlength>
    </D:prop></D:propstat>
  </D:response>
  <D:response>
    <D:href>/dav/电影/逃跑计划/</D:href>
    <D:propstat><D:prop>
      <D:resourcetype><D:collection/></D:resourcetype>
      <D:getcontentlength>0</D:getcontentlength>
    </D:prop></D:propstat>
  </D:response>
  <D:response>
    <D:href>/dav/%E9%80%83%E8%B7%91%E8%AE%A1%E5%88%92/%E7%89%87%E5%90%8D.mkv</D:href>
    <D:propstat><D:prop>
      <D:resourcetype/>
      <D:getcontentlength>123456789</D:getcontentlength>
    </D:prop></D:propstat>
  </D:response>
</D:multistatus>"""

    @Test
    fun `解析出文件条目且跳过目录自身`() {
        val s = source()
        val entries = s.parsePropfind(multistatus, "电影")
        // 第一个是目录自身（电影/），要跳过；剩下目录 + 文件
        assertEquals(2, entries.size)
        assertTrue(entries.any { it.isDir && it.name == "逃跑计划" })
        assertTrue(entries.any { !it.isDir && it.size == 123456789L })
    }

    @Test
    fun `href 的 base 前缀被剥掉`() {
        val s = source()
        assertEquals("电影/逃跑计划/片名.mkv", s.relativeOf("/dav/电影/逃跑计划/片名.mkv"))
    }

    @Test
    fun `完整 URL 的 href 也能取相对路径`() {
        val s = source()
        assertEquals("电影/逃跑计划", s.relativeOf("https://nas.local/dav/电影/逃跑计划"))
    }

    @Test
    fun `XML 实体被解码`() {
        assertEquals("A&B<C>", WebDavSource.decodeXml("A&amp;B&lt;C&gt;"))
    }

    @Test
    fun `正则提取 response 块`() {
        val blocks = WebDavSource.regexFindAll(multistatus, "<(?:[\\w-]+:)?response[\\s>][\\s\\S]*?</(?:[\\w-]+:)?response>")
        assertEquals(3, blocks.size)
    }

    @Test
    fun `空 XML 返回空列表`() {
        assertTrue(source().parsePropfind("", "").isEmpty())
    }
}
