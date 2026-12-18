package dev.aigw.core.provider.lingxi

import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 灵犀工具调用适配的回归测试。
 *
 * 背景：桌面端不发 tools + SSE 丢弃 tool_calls → 模型把 GLM 的 DSML 工具语法
 * 当正文吐出来（用户看到「乱码」）。
 */
class LingxiToolBridgeTest {

    @Test
    fun `上游 tool_calls 帧映射成 OpenAI delta 且 arguments 串化`() {
        val up = JsonParser.parseString(
            """[{"index":0,"id":"call_1","type":"function","function":{"name":"shell_execute","arguments":{"command":"ls"}}}]"""
        )
        val out = LingxiToolBridge.extractToolCallDeltas(up)
        assertEquals(1, out.size())
        val c = out[0].asJsonObject
        assertEquals("call_1", c.get("id").asString)
        assertEquals("shell_execute", c.getAsJsonObject("function").get("name").asString)
        assertEquals("{\"command\":\"ls\"}", c.getAsJsonObject("function").get("arguments").asString)
    }

    @Test
    fun `filterTools 丢掉非函数与无名字工具并清理 schema`() {
        val tools = JsonParser.parseString(
            """[
              {"type":"function","function":{"name":"shell_execute","description":"run","parameters":{"type":"object","properties":{"cmd":{"type":"string","anyOf":[{"type":"string"}]}},"required":["cmd"]}}},
              {"type":"function","function":{"name":""}},
              {"type":"other","name":"x"}
            ]"""
        ).asJsonArray
        val kept = LingxiToolBridge.filterTools(tools)
        assertEquals(1, kept.size())
        val fn = kept[0].asJsonObject.getAsJsonObject("function")
        assertEquals("shell_execute", fn.get("name").asString)
        assertTrue(!fn.getAsJsonObject("parameters").toString().contains("anyOf"), "组合关键字要清掉")
    }

    @Test
    fun `normalizeMessages 把对象 arguments 串化并把图片换成文字`() {
        val msgs = JsonParser.parseString(
            """[{"role":"assistant","content":"","tool_calls":[{"id":"1","type":"function","function":{"name":"f","arguments":{"a":1}}}]},
                {"role":"user","content":[{"type":"image_url","image_url":{"url":"x"}}]}]"""
        ).asJsonArray
        val out = LingxiToolBridge.normalizeMessages(msgs)
        val args = out[0].asJsonObject.getAsJsonArray("tool_calls")[0].asJsonObject
            .getAsJsonObject("function").get("arguments")
        assertTrue(args.isJsonPrimitive)
        assertEquals("{\"a\":1}", args.asString)
        // content 数组必须被拍平成字符串（上游对数组形态 content 回 400 参数错误）
        val content = out[1].asJsonObject.get("content")
        assertTrue(content.isJsonPrimitive, "content 应拍平为字符串")
        assertTrue(content.asString.contains("不支持图片"), "图片占位文字要在：${content.asString}")
    }

    @Test
    fun `网页版提示词桥把信封解析成 tool_calls 并保留正文`() {
        val content = "我来查一下。\n<|FunctionCallBegin|>[{\"name\":\"shell_execute\",\"parameters\":{\"command\":\"ls\"}}]<|FunctionCallEnd|>"
        val parsed = LingxiToolBridge.parseToolBlocks(content, setOf("shell_execute"))
        assertTrue(parsed.text.contains("我来查一下"))
        assertEquals(1, parsed.calls.size)
        assertEquals("shell_execute", parsed.calls[0].getAsJsonObject("function").get("name").asString)
        assertEquals("{\"command\":\"ls\"}", parsed.calls[0].getAsJsonObject("function").get("arguments").asString)
    }

    @Test
    fun `未知工具名不当工具调用（当正文透传）`() {
        val content = "<|FunctionCallBegin|>[{\"name\":\"hack\",\"parameters\":{}}]<|FunctionCallEnd|>"
        val parsed = LingxiToolBridge.parseToolBlocks(content, setOf("shell_execute"))
        assertTrue(parsed.calls.isEmpty())
        assertTrue(parsed.text.contains("hack"))
    }

    @Test
    fun `未闭合信封按正文原样保留不丢字`() {
        val content = "abc<|FunctionCallBegin|>[{\"name\":\"shell_execute\""
        val parsed = LingxiToolBridge.parseToolBlocks(content, setOf("shell_execute"))
        assertTrue(parsed.calls.isEmpty())
        assertTrue(parsed.text.contains("abc"))
        assertTrue(parsed.text.contains("FunctionCallBegin"))
    }

    @Test
    fun `appendToolProtocol 写入工具名与信封语法`() {
        val tools = JsonParser.parseString(
            """[{"type":"function","function":{"name":"shell_execute","description":"d","parameters":{"type":"object","properties":{}}}}]"""
        ).asJsonArray
        val q = LingxiToolBridge.appendToolProtocol("问题", tools)
        assertTrue(q.contains("shell_execute"))
        assertTrue(q.contains(LingxiToolBridge.TOOL_CALL_BEGIN))
        assertTrue(q.startsWith("问题"))
    }
}
