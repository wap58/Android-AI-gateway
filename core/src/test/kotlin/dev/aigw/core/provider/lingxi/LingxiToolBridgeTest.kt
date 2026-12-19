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

    @Test
    fun `漂移结束标签 parameter+functionCall 也能解析出行内工具调用`() {
        // 2026-12-18 实测：GLM 在网页版提示词桥里把结束标签写成 </parameter></functionCall>
        val content = "<|FunctionCallBegin|>[{\"name\":\"memory_write\",\"parameters\":{\"tool_title\":\"x\"}}]</parameter></functionCall>"
        val parsed = LingxiToolBridge.parseToolBlocks(content, setOf("memory_write"))
        assertEquals(1, parsed.calls.size, "应解析出 1 个工具调用（实际 text=${parsed.text.take(80)}）")
        assertEquals("memory_write", parsed.calls[0].getAsJsonObject("function").get("name").asString)
        assertTrue(parsed.text.isBlank(), "解析成功时不该把信封漏进正文")
    }

    @Test
    fun `payload 尾部残留 XML 关闭标签时仍能解析`() {
        val content = "<|FunctionCallBegin|>[{\"name\":\"memory_write\",\"parameters\":{}}]</parameter><|FunctionCallEnd|>"
        val parsed = LingxiToolBridge.parseToolBlocks(content, setOf("memory_write"))
        assertEquals(1, parsed.calls.size)
    }

    @Test
    fun `图片请求不再直接 400，而是把图片降级成文字说明`() {
        // 2026-12-19 用户实测：灵犀 DeepSeek V4.1 Flash 带图 → HTTP 400。
        // 现在不再在入口拒绝，桌面端 normalizeMessages 把图片 part 换成文字说明继续对话。
        val msgs = com.google.gson.JsonParser.parseString("""[{"role":"user","content":[{"type":"text","text":"看图"},{"type":"image_url","image_url":{"url":"data:image/png;base64,AA"}}]}]""").asJsonArray
        val normalized = LingxiToolBridge.normalizeMessages(msgs)
        val content = normalized[0].asJsonObject.get("content").asString
        assertTrue(content.contains("看图"), "正文保留：$content")
        assertTrue(content.contains("图片"), "图片被换成文字说明：$content")
    }

    @Test
    fun `网页版拼 prompt 时图片 part 也变成文字说明（不再被静默丢弃）`() {
        val body = """{"model":"lingxi-web/free","messages":[{"role":"user","content":[{"type":"text","text":"这图里是什么"},{"type":"image_url","image_url":{"url":"data:image/png;base64,AA"}}]}]}"""
        val prompt = LingxiPrompt.build(com.google.gson.JsonParser.parseString(body).asJsonObject.getAsJsonArray("messages"))
        assertTrue(prompt.contains("这图里是什么"), "正文保留：$prompt")
        assertTrue(prompt.contains("图片"), "图片要有占位说明：$prompt")
    }

    @Test
    fun `纯文字拼 prompt 正常`() {
        val body = """{"model":"lingxi-web/free","messages":[{"role":"user","content":"你好"}]}"""
        val prompt = LingxiPrompt.build(com.google.gson.JsonParser.parseString(body).asJsonObject.getAsJsonArray("messages"))
        assertTrue(prompt.contains("你好"), "纯文字照常：$prompt")
    }

    @Test
    fun `历史消息里有图片占位时，后续纯文字轮照常`() {
        val body = """{"model":"lingxi-web/free","messages":[
            {"role":"user","content":[{"type":"text","text":"看图"},{"type":"text","text":"[attached image: /x.webp]"}]},
            {"role":"assistant","content":"看不到图"},
            {"role":"user","content":"那你再说句话"}]}"""
        val prompt = LingxiPrompt.build(com.google.gson.JsonParser.parseString(body).asJsonObject.getAsJsonArray("messages"))
        assertTrue(prompt.contains("那你再说句话"), "末轮提问必须在：$prompt")
    }

    @Test
    fun `工具名被模型拼错（browseruse 少下划线）仍能对齐到允许名单`() {
        // 2026-12-19 实测：模型输出 "name":"browseruse"（缺下划线），严格比对失败 →
        // 整个信封被当正文透传（用户看到 <|FunctionCallBegin|>... 的「乱码」）。
        val raw = """<|FunctionCallBegin|>[{"name":"browseruse","parameters":{"action":"execute_js"}}]<|FunctionCallEnd|>"""
        val parsed = LingxiToolBridge.parseToolBlocks(raw, setOf("browser_use", "shell_execute"))
        assertEquals(1, parsed.calls.size, "归一化后必须能解析出来")
        assertEquals(
            "browser_use",
            parsed.calls[0].getAsJsonObject("function").get("name").asString,
            "要映射回允许名单里的真实名字",
        )
        assertEquals("", parsed.text.trim(), "信封不应进正文")
    }

    @Test
    fun `真正未知的工具名仍丢弃不当正文`() {
        val raw = """<|FunctionCallBegin|>[{"name":"hack_tool","parameters":{}}]<|FunctionCallEnd|>"""
        val parsed = LingxiToolBridge.parseToolBlocks(raw, setOf("shell_execute"))
        assertEquals(0, parsed.calls.size)
        // parseToolBlocks 层：解析失败会留下原文；SSE 层（LingxiSseBridgeTest）负责丢弃
        assertTrue(parsed.text.contains("hack_tool"))
    }
}
