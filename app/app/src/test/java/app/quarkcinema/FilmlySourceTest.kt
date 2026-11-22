package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 爆米花源解析测试。
 *
 * ## 测什么
 *
 * 数据库是 SQLite 二进制，我们从里面抠 JSON 块。这块逻辑最容易错：
 * 花括号嵌套、字符串里的花括号、多条 JSON 连在一起。
 *
 * 样本取自真机 dump（`filmly_json_dump.log`），不是编的。
 * 解析函数是 companion 里的纯函数，不需要 Android Context。
 */
class FilmlySourceTest {

    private fun extractOf(s: String) = FilmlySource.extractJsonObjectsImpl(s)
    private fun parseOf(bytes: ByteArray) = FilmlySource.parseAlbumsImpl(bytes)

    // ============================================================ JSON 提取

    @Test
    fun `单条 JSON 能提取`() {
        val json = """{"id":"1","title":"测试"}"""
        val got = extractOf("前缀 $json 后缀")
        assertEquals(1, got.size)
        assertEquals(json, got[0])
    }

    @Test
    fun `多条 JSON 分开提取`() {
        val a = """{"title":"A"}"""
        val b = """{"title":"B"}"""
        val got = extractOf("$a 垃圾 $b")
        assertEquals(2, got.size)
        assertEquals(a, got[0])
        assertEquals(b, got[1])
    }

    @Test
    fun `嵌套对象完整提取`() {
        val json = """{"a":{"b":{"c":1}},"d":2}"""
        val got = extractOf(json)
        assertEquals(1, got.size)
        assertEquals(json, got[0])
    }

    @Test
    fun `字符串里的花括号不干扰`() {
        val json = """{"title":"含 { 括号 } 的片名","n":1}"""
        val got = extractOf(json)
        assertEquals(1, got.size)
        assertEquals(json, got[0])
    }

    @Test
    fun `转义引号不干扰`() {
        val json = """{"title":"说\"你好\"","n":1}"""
        val got = extractOf(json)
        assertEquals(1, got.size)
    }

    @Test
    fun `无花括号返回空`() {
        assertTrue(extractOf("纯文本没有 JSON").isEmpty())
    }

    // ============================================================ 作品解析

    @Test
    fun `真实样本解析出莫比乌斯`() {
        /*
         * 取自真机 filmly_json_dump.log 的原始条目。
         */
        val realWork = """{"id":"4097403_2_215743","title":"莫比乌斯","type":2,""" +
            """"tmdb_id":"215743","vote":"6.2","release_year":"2013-09-05",""" +
            """"background_image":"https://img3.doubanio.com/p2103988349.webp"}"""
        val got = parseOf(("垃圾前缀" + realWork + "垃圾后缀").toByteArray())

        assertEquals(1, got.size)
        val w = got[0]
        assertEquals(215743, w.tmdbId)
        assertEquals("莫比乌斯", w.title)
        assertEquals(2, w.mediaType)
        assertEquals(6.2, w.vote, 0.001)
        assertEquals("2013-09-05", w.releaseYear)
        assertTrue(w.posterUrl!!.contains("doubanio"))
    }

    @Test
    fun `无海报时回落到 fallback`() {
        val w = """{"title":"某片","type":3,"tmdb_id":"999",
            "background_image":"","background_image_fallback":"https://fb/poster.jpg"}"""
        val got = parseOf(w.toByteArray())
        assertEquals(1, got.size)
        assertEquals("https://fb/poster.jpg", got[0].posterUrl)
    }

    @Test
    fun `同一 tmdbId 去重保留第一个`() {
        val a = """{"title":"第一","type":2,"tmdb_id":"100"}"""
        val b = """{"title":"第二","type":2,"tmdb_id":"100"}"""
        val got = parseOf((a + b).toByteArray())
        assertEquals("同一个 tmdbId 只留一条", 1, got.size)
        assertEquals("第一", got[0].title)
    }

    @Test
    fun `无效条目被跳过`() {
        val noId = """{"title":"无ID","type":2,"tmdb_id":""}"""
        val badType = """{"title":"类型错","type":9,"tmdb_id":"200"}"""
        val noTitle = """{"title":"","type":2,"tmdb_id":"300"}"""
        val good = """{"title":"正常","type":2,"tmdb_id":"400"}"""
        val got = parseOf((noId + badType + noTitle + good).toByteArray())
        assertEquals(1, got.size)
        assertEquals("正常", got[0].title)
    }

    @Test
    fun `非作品 JSON 被忽略`() {
        val other = """{"id":"123","name":"不是作品","count":5}"""
        assertTrue(parseOf(other.toByteArray()).isEmpty())
    }

    @Test
    fun `空数据库返回空`() {
        assertTrue(parseOf(ByteArray(0)).isEmpty())
    }
}
