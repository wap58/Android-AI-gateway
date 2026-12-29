package dev.aigw.core.provider.marvis

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Marvis 4100406「非法请求」三级兜底（2026-12-28 上游开始拦客户端身份开场白）。 */
class MarvisFirstLineGuardTest {

    private fun body(messages: String, extra: String = "") = JsonParser.parseString(
        """{"messages":$messages$extra}""",
    ).asJsonObject

    @Test
    fun `黑名单命中：You are a helpful assistant`() {
        assertTrue(MarvisFirstLineGuard.firstLineBlocked("You are a helpful assistant."))
        assertTrue(MarvisFirstLineGuard.firstLineBlocked("You are Claude Code, Anthropic's official CLI for Claude."))
        assertTrue(MarvisFirstLineGuard.firstLineBlocked("You are Marvis, Tencent's AI assistant."))
        // 不命中的
        assertTrue(!MarvisFirstLineGuard.firstLineBlocked("You are an assistant."))
        assertTrue(!MarvisFirstLineGuard.firstLineBlocked("你是一个通用 AI 助手。"))
        assertTrue(!MarvisFirstLineGuard.firstLineBlocked(""))
    }

    @Test
    fun `发送前清洗：命中黑名单的 system 首行被换成中性句，第二行起原样`() {
        val b = body("""[{"role":"system","content":"You are a helpful assistant.\nAlways answer in Chinese."},{"role":"user","content":"hi"}]""")
        val out = MarvisFirstLineGuard.sanitize(b)
        assertNotNull(out)
        val sys = out.getAsJsonArray("messages")[0].asJsonObject.get("content").asString
        assertEquals(MarvisFirstLineGuard.SANITIZE_TEXT + "\nAlways answer in Chinese.", sys)
    }

    @Test
    fun `没命中黑名单不动`() {
        val b = body("""[{"role":"system","content":"你是我的翻译助手。"},{"role":"user","content":"hi"}]""")
        assertNull(MarvisFirstLineGuard.sanitize(b))
    }

    @Test
    fun `403 兜底：换成另一句中性与清洗句不同`() {
        val b = body("""[{"role":"system","content":"You are a helpful assistant.\nR1"},{"role":"user","content":"hi"}]""")
        assertTrue(MarvisFirstLineGuard.RETRY_TEXT != MarvisFirstLineGuard.SANITIZE_TEXT)
        val out = MarvisFirstLineGuard.rewriteFirstLine(b, MarvisFirstLineGuard.RETRY_TEXT)
        assertNotNull(out)
        val sys = out.getAsJsonArray("messages")[0].asJsonObject.get("content").asString
        assertTrue(sys.startsWith(MarvisFirstLineGuard.RETRY_TEXT))
        assertTrue(sys.endsWith("\nR1"))
    }

    @Test
    fun `第三级：system 摘出来变成最前面独立 user 消息`() {
        val b = body("""[{"role":"system","content":"S1"},{"role":"user","content":"hi"}]""")
        val out = MarvisFirstLineGuard.systemToUser(b)
        assertNotNull(out)
        val msgs = out.getAsJsonArray("messages")
        assertEquals(2, msgs.size())
        assertEquals("user", msgs[0].asJsonObject.get("role").asString)
        assertEquals("S1", msgs[0].asJsonObject.get("content").asString)
        assertEquals("hi", msgs[1].asJsonObject.get("content").asString)
        // 原本没有 system 时返回 null
        assertNull(MarvisFirstLineGuard.systemToUser(body("""[{"role":"user","content":"hi"}]""")))
    }

    @Test
    fun `内容块数组形式的 system 也能改`() {
        val b = body("""[{"role":"system","content":[{"type":"text","text":"You are an AI assistant.\nRest"}]},{"role":"user","content":"hi"}]""")
        val out = MarvisFirstLineGuard.sanitize(b)
        assertNotNull(out)
        val blocks = out.getAsJsonArray("messages")[0].asJsonObject.getAsJsonArray("content")
        val t = blocks[0].asJsonObject.get("text").asString
        assertEquals(MarvisFirstLineGuard.SANITIZE_TEXT + "\nRest", t)
    }

    @Test
    fun `顶层 system(Anthropic) 与 instructions(Responses) 也能改`() {
        val b1 = JsonParser.parseString("""{"system":"You are Claude Code, Anthropic's official CLI for Claude.\nMore","messages":[{"role":"user","content":"hi"}]}""").asJsonObject
        val o1 = MarvisFirstLineGuard.rewriteFirstLine(b1, MarvisFirstLineGuard.RETRY_TEXT)
        assertNotNull(o1)
        assertTrue(o1.get("system").asString.startsWith(MarvisFirstLineGuard.RETRY_TEXT))

        val b2 = JsonParser.parseString("""{"instructions":"You are an AI assistant.\nMore","messages":[{"role":"user","content":"hi"}]}""").asJsonObject
        val o2 = MarvisFirstLineGuard.sanitize(b2)
        assertNotNull(o2)
        assertTrue(o2.get("instructions").asString.startsWith(MarvisFirstLineGuard.SANITIZE_TEXT))
    }
}
