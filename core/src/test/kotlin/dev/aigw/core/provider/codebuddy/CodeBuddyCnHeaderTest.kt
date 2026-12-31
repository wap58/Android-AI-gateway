package dev.aigw.core.provider.codebuddy

import com.google.gson.JsonParser
import dev.aigw.core.protocol.stableConversationId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 国内版（CN）出站请求形态 —— 对齐本机工作版 buddy2api 模块（实测可用）。
 */
class CodeBuddyCnHeaderTest {

    @Test
    fun `CN cache key 按账号隔离、同会话稳定`() {
        val body = """{"model":"m","messages":[{"role":"user","content":"hi"}]}"""
        val a1 = JsonParser.parseString(injectCodeBuddyCacheKey(body, "uid-aaa-111")).asJsonObject
        val a2 = JsonParser.parseString(injectCodeBuddyCacheKey(body, "uid-aaa-111")).asJsonObject
        val b1 = JsonParser.parseString(injectCodeBuddyCacheKey(body, "uid-bbb-222")).asJsonObject
        val k1 = a1.get("prompt_cache_key").asString
        assertEquals(k1, a2.get("prompt_cache_key").asString)
        assertTrue(k1.startsWith("b2a-uid-aaa-"))
        assertTrue(k1 != b1.get("prompt_cache_key").asString, "不同账号必须不同键")
    }

    @Test
    fun `已有 prompt_cache_key 时原样保留`() {
        val body = """{"model":"m","prompt_cache_key":"client-key"}"""
        assertEquals(body, injectCodeBuddyCacheKey(body, "u1"))
    }

    @Test
    fun `CN 会话 ID 由 prompt_cache_key 派生且稳定`() {
        val withKey = """{"prompt_cache_key":"b2a-abcdefgh-0123456789abcdef"}"""
        val id1 = cnConversationId(withKey)
        val id2 = cnConversationId(withKey)
        assertEquals(id1, id2)
        assertTrue(id1.length == 36 && id1.count { it == '-' } == 4)
    }

    @Test
    fun `CN 无线索时退回 stableConversationId`() {
        val body = """{"messages":[{"role":"user","content":"hello"}]}"""
        assertEquals(stableConversationId(body), cnConversationId(body))
    }

    /**
     * 用反射直接取 CN 的 chatHeaders，钉住整套头（对齐工作版 buddy2api 模块 v2.6.6）。
     * 任何一个头被改回图灵盾那套（5.13.2 桌面版）都会在这里挂。
     */
    @Test
    fun `CN chat 头集合对齐工作版模块`() {
        // 显式钉住 workbuddy 身份（默认已改成 vscode，见 CodeBuddyIdentityTest）
        val provider = CodeBuddyProvider(
            region = { CodeBuddyProvider.REGION_CN },
            identityProvider = { CodeBuddyProvider.IDENTITY_WORKBUDDY },
        )
        val credCls = Class.forName("dev.aigw.core.provider.codebuddy.CodeBuddyProvider\$Credential")
        val ctor = credCls.declaredConstructors.first().apply { isAccessible = true }
        val cred = ctor.newInstance(
            "tok", "rt", 0L, "www.codebuddy.cn", "uid-12345678", "", "nick",
        )
        val m = CodeBuddyProvider::class.java.getDeclaredMethod(
            "chatHeaders", credCls, String::class.java,
        ).apply { isAccessible = true }
        val body = """{"model":"m","messages":[{"role":"user","content":"hi"}]}"""
        @Suppress("UNCHECKED_CAST")
        val h = m.invoke(provider, cred, body) as Map<String, String>

        assertEquals("WorkBuddy/5.5.6 WorkBuddy/5.5.6 CLI/2.137.1", h["User-Agent"])
        assertEquals("https://www.codebuddy.cn", h["Origin"])
        assertEquals("www.codebuddy.cn", h["X-Domain"])
        assertEquals("WorkBuddy", h["X-IDE-Type"])
        assertEquals("WorkBuddy", h["X-IDE-Name"])
        assertEquals("5.5.6", h["X-IDE-Version"])
        assertEquals("1", h["x-codebuddy-request"])
        assertEquals("craft", h["X-Agent-Intent"])
        assertEquals("x64", h["x-stainless-arch"])
        assertEquals("js", h["x-stainless-lang"])
        assertEquals("Linux", h["x-stainless-os"])
        assertEquals("5.10.1", h["x-stainless-package-version"])
        assertEquals("node", h["x-stainless-runtime"])
        assertEquals("v22.13.1", h["x-stainless-runtime-version"])
        assertEquals(h["X-Request-ID"], h["X-B3-TraceId"])
        assertEquals("1", h["X-B3-Sampled"])
        assertTrue(h.getValue("b3").startsWith(h.getValue("X-Request-ID") + "-"))
        // 图灵盾那套（5.13.2 / X-Device-Token / X-Client-*）不应该再出现
        assertTrue(h["X-Device-Token"] == null)
        assertTrue(h["X-Client-Version"] == null)
        assertTrue(h["X-Client-Platform"] == null)
        assertEquals(36, h.getValue("X-Conversation-ID").length)
    }
}
