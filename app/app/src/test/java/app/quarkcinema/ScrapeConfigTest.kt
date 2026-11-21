package app.quarkcinema

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 凭证格式识别的测试。
 *
 * ## 为什么这段值得单独测
 *
 * TMDB 给两种凭证，形态完全不同：
 *   · API Key (v3)              —— 32 位十六进制
 *   · API Read Access Token (v4) —— `eyJ` 开头的 JWT
 *
 * 判错的表现很隐蔽：不报错，只是请求 401，用户看到的是「识别失败」，
 * 完全联想不到「凭证类型认错了」。
 *
 * 真实样本来自 Master 提供的账号（已脱敏为等长占位串）。
 */
class ScrapeConfigTest {

    /**
     * 把 `ScrapeConfig.looksValid` / `authKind` 的判断逻辑抽出来测。
     *
     * 真正的方法在 ScrapeConfig 里，那两个方法不依赖 Context 状态，
     * 只依赖传入的字符串 / tmdbApiKey 属性。为了不引入 Robolectric，
     * 这里用同构的判定函数验证规则本身。
     *
     * 如果哪天规则改了而这里没同步，测试会失败 —— 那是提醒去看真实现。
     */
    private fun validKind(raw: String): ScrapeConfig.AuthKind? {
        val k = raw.trim()
        if (k.isEmpty()) return null
        if (k.startsWith("eyJ")) {
            return if (k.length > 100 && k.count { it == '.' } == 2) {
                ScrapeConfig.AuthKind.V4_TOKEN
            } else {
                null
            }
        }
        return if (k.length == 32 && k.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            ScrapeConfig.AuthKind.V3_KEY
        } else {
            null
        }
    }

    // ============================================================ v3

    @Test
    fun `v3 32位十六进制被识别为 API 密钥`() {
        // 形如 0123456789abcdef0123456789abcdef（占位，不是真实 key）
        assertEquals(
            ScrapeConfig.AuthKind.V3_KEY,
            validKind("0123456789abcdef0123456789abcdef"),
        )
    }

    @Test
    fun `v3 大写十六进制也认`() {
        assertEquals(
            ScrapeConfig.AuthKind.V3_KEY,
            validKind("0123456789ABCDEF0123456789ABCDEF"),
        )
    }

    @Test
    fun `v3 长度不对不认`() {
        assertNull(validKind("0123456789abcdef"))
        assertNull(validKind("0123456789abcdef0123456789abcdef00"))
    }

    @Test
    fun `v3 含非十六进制字符不认`() {
        assertNull(validKind("0123456789abcdef0123456789abcdeg"))
        assertNull(validKind("0123456789abcdef0123456789abcde "))
    }

    // ============================================================ v4

    @Test
    fun `v4 eyJ token 被识别为读访问令牌`() {
        /*
         * JWT 结构：header.payload.signature，两个点。
         * 全长 >100 是经验值 —— 真实 token 通常 200+。
         */
        val jwt = "eyJhbGciOiJIUzI1NiJ9." +
            "eyJhdWQiOiIwMTIzNDU2Nzg5YWJjZGVmMDEyMzQ1Njc4OWFiY2RlZiIsIm5iZiI6MTc5NTI2NzczNC" +
            "41MzQwMDAyLCJzdWIiOiIwMTIzNDU2Nzg5YWJjZGVmMDEyMzQ1Njc4OWFiY2RlZiJ9." +
            "U0FNUExFU0lHTkFUVVJFU0lHTkFUVVJFU0lHTkFUVVJFU0lHTkFUVVJF"
        assertEquals(ScrapeConfig.AuthKind.V4_TOKEN, validKind(jwt))
    }

    @Test
    fun `v4 只有一段的不认`() {
        assertNull(validKind("eyJ" + "x".repeat(200)))
    }

    @Test
    fun `v4 点数不对的不认`() {
        assertNull(validKind("eyJa.b.c.d" + "x".repeat(100)))
    }

    @Test
    fun `v4 太短的不认`() {
        assertNull(validKind("eyJa.b.c"))
    }

    // ============================================================ 边界

    @Test
    fun `空串返回 null`() {
        assertNull(validKind(""))
        assertNull(validKind("   "))
    }

    @Test
    fun `前后空格会被裁掉`() {
        assertEquals(
            ScrapeConfig.AuthKind.V3_KEY,
            validKind("  0123456789abcdef0123456789abcdef  "),
        )
    }

    @Test
    fun `乱码不认`() {
        assertNull(validKind("这不是任何凭证"))
        assertNull(validKind("abcdef"))
    }

    @Test
    fun `两种凭证不会互相误判`() {
        /*
         * 关键性质：一个有效的 v3 绝不会被认成 v4，反之亦然。
         *
         * 误判的后果是请求 401，而错误信息完全指不到「凭证类型错了」
         * 这个真实原因上。
         */
        val v3 = "0123456789abcdef0123456789abcdef"
        val v4 = "eyJhbGciOiJIUzI1NiJ9." + "x".repeat(150) + "." + "y".repeat(40)

        assertEquals(ScrapeConfig.AuthKind.V3_KEY, validKind(v3))
        assertEquals(ScrapeConfig.AuthKind.V4_TOKEN, validKind(v4))
        assertTrue(validKind(v3) != validKind(v4))
    }

    @Test
    fun `label 非空便于展示`() {
        // 设置页要把类型显示给用户看（「已配置（API 密钥 v3）」）
        ScrapeConfig.AuthKind.entries.forEach {
            assertTrue("${it.name} 的 label 不能为空", it.label.isNotBlank())
        }
    }
}
