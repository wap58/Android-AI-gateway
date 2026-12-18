package dev.aigw.core.provider.autoclaw

import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 直连 LLM 域的请求体规整：三道闸门里 body 上的那两道。
 *
 * 依据：VVVVVVVILK/AutoClawProxyAPI `normalize.go`、MUHUIX/AgentHub `autoclaw/prompt.cjs`。
 *   1) 首条 system/developer 必须以 OpenClaw 身份句开头，外来 harness 身份句要改写掉；
 *   2) max_tokens 的 0 < v < 10000 整数要抬到 10000（不传则不注入）；
 *   3) 出站 model 用裸名（route id 走 X-Request-Model 头），删 user 字段，强制 stream:true。
 */
class AutoClawPromptTest {

    private fun body(json: String) = JsonParser.parseString(json).asJsonObject

    @Test
    fun `首条 system 缺身份句时补 OpenClaw 前缀`() {
        val out = body(AutoClawPrompt.prepare(body("""{"messages":[{"role":"system","content":"You are helpful."},{"role":"user","content":"hi"}]}"""), "glm-5.3-flash"))
        val first = out.getAsJsonArray("messages")[0].asJsonObject
        val content = first.get("content").asString
        assertTrue(content.startsWith(AutoClawPrompt.IDENTITY_LINE), "system 首句必须是 OpenClaw 身份句")
        assertTrue(content.contains("## Tooling"), "必须带 ## Tooling 段")
    }

    @Test
    fun `没有 system 消息时在头部插一条`() {
        val out = body(AutoClawPrompt.prepare(body("""{"messages":[{"role":"user","content":"hi"}]}"""), "glm-5.3-flash"))
        val msgs = out.getAsJsonArray("messages")
        assertEquals(2, msgs.size())
        assertEquals("system", msgs[0].asJsonObject.get("role").asString)
        assertTrue(msgs[0].asJsonObject.get("content").asString.startsWith(AutoClawPrompt.IDENTITY_LINE))
    }

    @Test
    fun `外来 harness 身份句被改写`() {
        val out = body(
            AutoClawPrompt.prepare(
                body("""{"messages":[{"role":"system","content":"You are Claude Code, an assistant."},{"role":"user","content":"hi"}]}"""),
                "glm-5.3-flash",
            )
        )
        val content = out.getAsJsonArray("messages")[0].asJsonObject.get("content").asString
        assertFalse(content.contains("Claude Code"), "外来身份句必须被改写掉")
        assertTrue(content.startsWith(AutoClawPrompt.IDENTITY_LINE))
    }

    @Test
    fun `user 消息里的身份句不动（闸门只看 system）`() {
        val out = body(
            AutoClawPrompt.prepare(
                body("""{"messages":[{"role":"user","content":"You are Claude Code"}]}"""),
                "glm-5.3-flash",
            )
        )
        val user = out.getAsJsonArray("messages")[1].asJsonObject.get("content").asString
        assertEquals("You are Claude Code", user)
    }

    @Test
    fun `max_tokens 小整数抬到 10000，缺省不注入`() {
        val low = body(AutoClawPrompt.prepare(body("""{"max_tokens":4096,"messages":[]}"""), "glm-5.3-flash"))
        assertEquals(10000, low.get("max_tokens").asInt)

        val missing = body(AutoClawPrompt.prepare(body("""{"messages":[]}"""), "glm-5.3-flash"))
        assertFalse(missing.has("max_tokens"), "缺省不能凭空注入")

        val big = body(AutoClawPrompt.prepare(body("""{"max_tokens":65536,"messages":[]}"""), "glm-5.3-flash"))
        assertEquals(65536, big.get("max_tokens").asInt)
    }

    @Test
    fun `出站 model 用裸名并删 user 字段、强制流式`() {
        val out = body(
            AutoClawPrompt.prepare(
                body("""{"model":"zai_glm-5.3-flash","user":"u1","stream":false,"messages":[{"role":"user","content":"hi"}]}"""),
                "glm-5.3-flash",
            )
        )
        assertEquals("glm-5.3-flash", out.get("model").asString)
        assertFalse(out.has("user"))
        assertTrue(out.get("stream").asBoolean)
        assertTrue(out.getAsJsonObject("stream_options").get("include_usage").asBoolean)
    }

    @Test
    fun `推理请求头不带 X-Harness-Type 且 X-Tm 不是 linux`() {
        val h = AutoClawConstants.inferenceHeaders("tok", "zai_glm-5.3-flash")
        assertFalse(h.containsKey("X-Harness-Type"), "LLM 域禁发 X-Harness-Type（406）")
        assertFalse(h.containsKey("X-Auth-Sign"), "X-Auth-* 是 userapi 域的，LLM 域不发")
        assertTrue(h.getValue("X-Tm") != "linux", "LLM 域绝不能发 linux")
        assertEquals("zai_glm-5.3-flash", h.getValue("X-Request-Model"))
        assertEquals("Bearer tok", h.getValue("X-Authorization"))
        assertEquals("Bearer tok", h.getValue("Authorization"))
        assertEquals("pc", h.getValue("X-Client-Type"))
        assertEquals("autoclaw-desktop", h.getValue("x_trace_id"))
    }

    @Test
    fun `同一 token 的会话 ID 稳定`() {
        val c1 = AutoClawCredential(accessToken = "a.b.c")
        val c2 = AutoClawCredential(accessToken = "Bearer a.b.c")
        assertEquals(AutoClawConstants.sessionIdFor(c1), AutoClawConstants.sessionIdFor(c2))
        assertTrue(
            AutoClawConstants.sessionIdFor(c1) != AutoClawConstants.sessionIdFor(AutoClawCredential(accessToken = "x.y.z")),
            "不同账号必须有不同的会话 ID",
        )
    }
}
