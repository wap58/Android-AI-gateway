package dev.aigw.core.provider.doubaowork

import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 豆包工作协议层单测（对照 niyouqianma/doubaowork2api）。
 */
class DoubaoWorkProtocolTest {

    @Test
    fun `凭证解析裸 cookie 与 JSON`() {
        val a = DoubaoWorkCredential.parse("sessionid=abc123; sessionid_ss=xyz; device_id=123456")
        assertNotNull(a)
        assertEquals("abc123", a!!.cookieValue("sessionid"))
        assertEquals("123456", a.deviceId)
        assertTrue(a.accountId.startsWith("db_"))

        val b = DoubaoWorkCredential.parse("""{"cookie":"sessionid=zzz","deviceId":"999","webId":"888","name":"我的豆包"}""")
        assertNotNull(b)
        assertEquals("999", b!!.deviceId)
        assertEquals("888", b.webId)
        assertEquals("我的豆包", b.nickname)

        assertEquals(null, DoubaoWorkCredential.parse("uid=1; foo=bar"), "没有 sessionid 应该拒")
    }

    @Test
    fun `SSE CHUNK_DELTA 增量直出`() {
        val p = DoubaoWorkProtocol.TextParser()
        val ev = JsonParser.parseString("""{"_event":"CHUNK_DELTA","text":"你","block_id":"b1"}""").asJsonObject
        val ev2 = JsonParser.parseString("""{"_event":"CHUNK_DELTA","text":"好","block_id":"b1"}""").asJsonObject
        assertEquals(listOf("content" to "你"), p.feed(ev))
        assertEquals(listOf("content" to "好"), p.feed(ev2))
    }

    @Test
    fun `SSE 快照帧对账成增量（patch_op append）`() {
        val p = DoubaoWorkProtocol.TextParser()
        fun snap(text: String) = JsonParser.parseString(
            """{"_event":"STREAM_MSG_NOTIFY","message_id":"m1","content":{"content_block":[{"block_type":10000,"block_id":"b1","content":{"text_block":{"text":"$text"}}}]}}"""
        ).asJsonObject
        assertEquals(listOf("content" to "你好"), p.feed(snap("你好")))
        assertEquals(listOf("content" to "世界"), p.feed(snap("你好世界")))
        assertEquals(emptyList(), p.feed(snap("你好世界")), "重复快照不重复输出")
    }

    @Test
    fun `reasoning 块（block_type 10040 容器）归到 reasoning`() {
        val p = DoubaoWorkProtocol.TextParser()
        val ev = JsonParser.parseString(
            """{"_event":"STREAM_MSG_NOTIFY","message_id":"m2","content":{"content_block":[
                {"block_type":10040,"block_id":"r1"},
                {"block_type":10000,"block_id":"b2","parent_id":"r1","content":{"text_block":{"text":"思考中"}}}]}}"""
        ).asJsonObject
        val out = p.feed(ev)
        assertEquals(listOf("reasoning" to "思考中"), out)
    }

    @Test
    fun `工具信封解析出 tool_calls`() {
        val raw = """{"type":"tool_calls","tool_calls":[{"name":"shell_execute","arguments":"{\"command\":\"ls\"}"}],"content":null}"""
        val parsed = DoubaoWorkProtocol.parseToolEnvelope(raw, setOf("shell_execute"))
        assertEquals(1, parsed.calls.size())
        val fn = parsed.calls[0].asJsonObject.getAsJsonObject("function")
        assertEquals("shell_execute", fn.get("name").asString)
        assertEquals("{\"command\":\"ls\"}", fn.get("arguments").asString)
    }

    @Test
    fun `未知工具名的信封不解析（按正文）`() {
        val raw = """{"type":"tool_calls","tool_calls":[{"name":"hack","arguments":"{}"}],"content":null}"""
        val parsed = DoubaoWorkProtocol.parseToolEnvelope(raw, setOf("shell_execute"))
        assertEquals(0, parsed.calls.size())
        assertEquals(raw, parsed.text)
    }

    @Test
    fun `renderPrompt 包含 system 与角色行，工具协议在前`() {
        val msgs = JsonParser.parseString(
            """[{"role":"system","content":"你是助手"},{"role":"user","content":"你好"},{"role":"assistant","content":"你好呀"},{"role":"tool","tool_call_id":"c1","name":"shell_execute","content":"ok"}]"""
        ).asJsonArray
        val out = DoubaoWorkProtocol.renderPrompt(msgs, "TOOL CALLING PROTOCOL\n ...")
        assertTrue(out.startsWith("System instructions:\nTOOL CALLING PROTOCOL"))
        assertTrue(out.contains("你是助手"))
        assertTrue(out.contains("User: 你好"))
        assertTrue(out.contains("Assistant: 你好呀"))
        assertTrue(out.contains("\"type\":\"tool_result\""))
    }

    @Test
    fun `buildPayload 关键字段`() {
        val p = DoubaoWorkProtocol.buildPayload(
            prompt = "hello", modelKey = "person-deepseek-v4-1-flash-261017", reasoningEffort = 4,
            botId = "7338286299411103781", deviceId = "123", deviceName = "DOUBAO-LINUX",
            appId = "1044603", workspace = "/tmp/x", memoryProfile = "300k_230", contextWindow = 300000,
        )
        assertEquals("hello", p.getAsJsonArray("messages")[0].asJsonObject
            .getAsJsonArray("content_block")[0].asJsonObject
            .getAsJsonObject("content").getAsJsonObject("text_block").get("text").asString)
        assertEquals("7338286299411103781", p.getAsJsonObject("client_meta").get("bot_id").asString)
        val opt = p.getAsJsonObject("option")
        assertEquals("person-deepseek-v4-1-flash-261017", opt.getAsJsonObject("model_config").get("model_item_key").asString)
        assertEquals("4", opt.getAsJsonObject("model_config").get("reasoning_effort").asString)
        assertEquals("300k_230", opt.getAsJsonObject("model_config").getAsJsonObject("model_extra_params").get("memory_profile").asString)
    }

    @Test
    fun `query 必带 device_id 与 aid`() {
        val c = DoubaoWorkCredential.parse("sessionid=x")!!
        val q = DoubaoWorkProtocol.query(c, "123456", "123456")
        assertTrue(q.contains("aid=1044603"))
        assertTrue(q.contains("device_id=123456"))
        assertTrue(q.contains("web_id=123456"))
        assertTrue(q.contains("fp=verify_123456"))
    }
}
