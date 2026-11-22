package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Test

/** SMB URL 拼接测试。列目录需要真实 SMB 服务，这里只测纯逻辑。 */
class SmbSourceTest {

    private fun source(base: String, user: String = "admin", pass: String = "p@ss") = SmbSource(
        ExternalSourceStore.Account.smb("smb:1", "NAS", base, user, pass)
    )

    @Test
    fun `smb URL 含 host port share 和路径`() {
        val s = source("smb://192.168.1.100/媒体")
        assertEquals(
            "smb://admin:p%40ss@192.168.1.100:445/媒体/电影/片.mkv",
            s.smbUrl("电影/片.mkv"),
        )
    }

    @Test
    fun `自定义端口被保留`() {
        val s = source("smb://nas.local:1445/share")
        assertEquals("smb://admin:p%40ss@nas.local:1445/share/片.mkv", s.smbUrl("片.mkv"))
    }

    @Test
    fun `无用户名时不带 auth 段`() {
        val s = source("smb://nas.local/share", user = "")
        assertEquals("smb://nas.local:445/share/片.mkv", s.smbUrl("片.mkv"))
    }

    @Test
    fun `特殊字符被 encode`() {
        assertEquals("a%20b%2Fc", SmbSource.encode("a b/c"))
        assertEquals("user%40domain.com", SmbSource.encode("user@domain.com"))
    }
}
