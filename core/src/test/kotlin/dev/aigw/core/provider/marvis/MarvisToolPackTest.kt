package dev.aigw.core.provider.marvis

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Marvis 工具全量打包 / 拆包（对齐 try2223/magpie-marvis-2api 0.5.14 + 0.5.15）。
 *
 * 上游 2026-12-31 起 tools≥3 → 403 4100406；2027-01-01 起部分账号「tools 非空即 403」，
 * 唯一放行「只有一个名为 invoke_mcp_tool 的工具」。
 */
class MarvisToolPackTest {

    private fun tools(n: Int) = JsonParser.parseString(
        """[${(0 until n).joinToString(",") { i ->
            """{"type":"function","function":{"name":"tool$i","description":"d$i","parameters":{"type":"object","properties":{"a":{"type":"string"}}}}}"""
        }}]""",
    ).asJsonArray

    @Test
    fun `多工具全量打包进唯一 invoke_mcp_tool`() {
        val p = MarvisToolPack.packTools(tools(3))
        assertTrue(p.packed)
        assertEquals(1, p.tools.size())
        val fn = p.tools[0].asJsonObject.getAsJsonObject("function")
        assertEquals("invoke_mcp_tool", fn.get("name").asString)
        assertEquals(listOf("tool0", "tool1", "tool2"), p.packedNames)
        val desc = fn.get("description").asString
        assertTrue(desc.contains("### tool0"))
        assertTrue(desc.contains("### tool2"))
        val props = fn.getAsJsonObject("parameters").getAsJsonObject("properties")
        assertEquals(listOf("tool0", "tool1", "tool2"), props.getAsJsonObject("tool_name").getAsJsonArray("enum").map { it.asString })
    }

    @Test
    fun `单个工具也要打包（受限账号 tools 非空即 403）`() {
        val p = MarvisToolPack.packTools(tools(1))
        assertTrue(p.packed, "PACK_THRESHOLD=1，单个也打包")
        assertEquals(1, p.tools.size())
        assertEquals("invoke_mcp_tool", p.tools[0].asJsonObject.getAsJsonObject("function").get("name").asString)
    }

    @Test
    fun `已是单个 invoke_mcp_tool 时不再包一层`() {
        val already = JsonParser.parseString(
            """[{"type":"function","function":{"name":"invoke_mcp_tool","description":"x","parameters":{"type":"object","properties":{}}}}]""",
        ).asJsonArray
        val p = MarvisToolPack.packTools(already)
        assertFalse(p.packed)
    }

    @Test
    fun `历史 tool_calls 与 tool_choice 同步改写成别名`() {
        val root = JsonParser.parseString(
            """{"messages":[
                 {"role":"assistant","tool_calls":[{"id":"c1","type":"function","function":{"name":"tool0","arguments":"{\"a\":\"x\"}"}}]},
                 {"role":"tool","tool_call_id":"c1","content":"ok"}
               ],"tool_choice":{"type":"function","function":{"name":"tool1"}}}""",
        ).asJsonObject
        assertTrue(MarvisToolPack.repackHistory(root, listOf("tool0", "tool1")))
        val tc = root.getAsJsonArray("messages")[0].asJsonObject.getAsJsonArray("tool_calls")[0].asJsonObject
            .getAsJsonObject("function")
        assertEquals("invoke_mcp_tool", tc.get("name").asString)
        val args = JsonParser.parseString(tc.get("arguments").asString).asJsonObject
        assertEquals("tool0", args.get("tool_name").asString)
        assertEquals("x", args.getAsJsonObject("arguments").get("a").asString)
        assertEquals("invoke_mcp_tool",
            root.getAsJsonObject("tool_choice").getAsJsonObject("function").get("name").asString)
    }

    @Test
    fun `别名调用拆回原工具名与原参数`() {
        val u = MarvisToolPack.unpack("invoke_mcp_tool", """{"tool_name":"read","arguments":{"path":"/a"}}""")
        assertNotNull(u)
        assertEquals("read", u.first)
        assertEquals("""{"path":"/a"}""", u.second)
        assertNull(MarvisToolPack.unpack("read", """{"path":"/a"}"""), "非别名调用不动")
    }

    @Test
    fun `非流式响应里的 tool_calls 拆包`() {
        val body = JsonParser.parseString(
            """{"choices":[{"message":{"role":"assistant","tool_calls":[
               {"id":"c1","type":"function","function":{"name":"invoke_mcp_tool","arguments":"{\"tool_name\":\"read\",\"arguments\":{\"p\":1}}"}}
            ]}}]}""",
        ).asJsonObject
        assertTrue(MarvisToolPack.unpackJson(body))
        val fn = body.getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("message")
            .getAsJsonArray("tool_calls")[0].asJsonObject.getAsJsonObject("function")
        assertEquals("read", fn.get("name").asString)
        assertEquals("""{"p":1}""", fn.get("arguments").asString)
    }

    @Test
    fun `流式拆包：攒 tool_calls 到 finish_reason 再发并还原名字`() {
        val u = MarvisToolUnpacker()
        val lines = listOf(
            """data: {"id":"x1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"invoke_mcp_tool","arguments":"{\"tool_name\":\"read\","}}]}}]}""",
            """data: {"id":"x1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"arguments\":{\"p\":1}}"}}]}}]}""",
            """data: {"id":"x1","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
        )
        val out = ArrayList<String>()
        for (l in lines) out.addAll(u.handle(l))
        out.addAll(u.finish())
        val joined = out.joinToString("")
        assertTrue(joined.contains("\"name\":\"read\""), joined)
        assertTrue(joined.contains("{\\\"p\\\":1}") || joined.contains("""{\"p\":1}"""), joined)
        assertFalse(joined.contains("invoke_mcp_tool"), "别名不该出现在下发里：$joined")
        assertTrue(joined.contains("[DONE]"))
    }
}
