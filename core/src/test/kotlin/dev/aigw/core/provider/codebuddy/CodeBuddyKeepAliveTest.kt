package dev.aigw.core.provider.codebuddy

import dev.aigw.core.provider.ProviderAccount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * WorkBuddy 每日保活（对照 buddy2api KeepaliveAll）：
 * 无条件刷一次让 refresh_token 滚动续期，避免长期闲置后只能重登。
 */
class CodeBuddyKeepAliveTest {

    private val provider = CodeBuddyProvider()

    @Test
    fun `无 refreshToken 时不刷`() {
        val acc = ProviderAccount("codebuddy", "u1", "n", """{"accessToken":"a","refreshToken":""}""")
        assertNull(provider.keepAliveCredential(acc))
    }

    @Test
    fun `保活间隔是 20 小时`() {
        assertEquals(20L * 3600L, CodeBuddyProvider.KEEPALIVE_INTERVAL_SECONDS)
        assertTrue(CodeBuddyProvider.KEEPALIVE_INTERVAL_SECONDS < 24L * 3600L)
    }

    @Test
    fun `保活响应同样兼容 camel 与 snake`() {
        val data = provider.refreshEnvelopeData("""{"code":0,"data":{"access_token":"aaa","refresh_token":"rrr","expires_in":7200}}""")
        assertTrue(data != null)
        assertEquals("aaa", data!!.get("access_token").asString)
    }
}
