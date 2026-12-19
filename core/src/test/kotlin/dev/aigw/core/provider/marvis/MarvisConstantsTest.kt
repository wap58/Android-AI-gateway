package dev.aigw.core.provider.marvis

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MarvisConstantsTest {

    @Test
    fun `默认模型与槽位映射正确`() {
        assertEquals("deepseek-v4-pro-external", MarvisConstants.canonical("deepseek-v4-1-flash-261017-antidowngrade"))
        assertEquals("deepseek-v4.1-flash-external", MarvisConstants.canonical("marvis/deepseek-v4.1-flash-1017"))
        assertEquals("hy4", MarvisConstants.canonical("hy4"))
    }

    @Test
    fun `未知模型原样去前缀透传`() {
        assertEquals("unknown-model", MarvisConstants.canonical("marvis/unknown-model"))
        assertEquals(MarvisConstants.DEFAULT_SLOT, MarvisConstants.canonical(""))
    }

    @Test
    fun `旧槽位映射到默认模型`() {
        val m = MarvisConstants.find("main-auto")
        assertNotNull(m)
        assertEquals(MarvisConstants.defaultModel.id, m.id)
        assertNull(MarvisConstants.find("definitely-not-a-model"))
    }

    @Test
    fun `busInfo 包含七个字段且顺序固定`() {
        val id = MarvisConstants.RequestIdentity.fresh("hy4")
        val info = id.busInfo("openid-1")
        val parts = info.split("&")
        assertEquals(7, parts.size)
        assertEquals("marvisAgentTag=main", parts[0])
        assertEquals("model=hy4", parts[4])
        assertEquals("originOpenID=openid-1", parts[6])
        assertTrue(info.contains("marvisConversationID=${id.conversationId}"))
    }

    @Test
    fun `每次生成的票据身份不重复`() {
        val a = MarvisConstants.RequestIdentity.fresh("hy4")
        val b = MarvisConstants.RequestIdentity.fresh("hy4")
        assertTrue(a.nonce != b.nonce)
        assertTrue(a.responseId != b.responseId)
    }

    @Test
    fun `登录类型归一化`() {
        assertEquals(MarvisConstants.LoginType.WECHAT, MarvisConstants.LoginType.from("wechat"))
        assertEquals(MarvisConstants.LoginType.WECHAT, MarvisConstants.LoginType.from("2"))
        assertEquals(MarvisConstants.LoginType.QQ, MarvisConstants.LoginType.from("qq"))
        assertEquals(MarvisConstants.LoginType.QQ, MarvisConstants.LoginType.from(null))
    }
}
