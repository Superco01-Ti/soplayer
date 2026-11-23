package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Test

/** 验证集号消歧的地基：能否从真实文件名解析出集号。 */
class EpisodeNumberParseTest {

    @Test
    fun `S01E177 能解析出集号177`() {
        val p = NameParser.parseFile("S01E177.2160p.WEB-DL.H264.AAC.mp4")
        assertEquals("应解析出第177集", 177, p.episode)
        assertEquals("季号应为1", 1, p.season)
    }

    @Test
    fun `纯数字文件名也能解析出集号`() {
        val p = NameParser.parseFile("177.mkv")
        assertEquals(177, p.bareNumber)
    }
}
