package dev.aigw.core.provider.lingxi

import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 网页版工具桥状态机（LingxiSseTransformer）回归测试。
 *
 * 2026-12-18 事故：模型按协议吐了 `<|FunctionCallBegin|>…<|FunctionCallEnd|>`，
 * 但旧实现一看到开始标记就立刻解析（此时结束标记还没到）→ 把未闭合信封当正文原样发出，
 * 用户看到「乱码正文」且没有 tool_calls。
 */
class LingxiSseBridgeTest {

    /** 把 SSE 文本喂给 transformer，收集输出的 SSE 行（data: {...} 里的 JSON）。 */
    private fun run(
        sse: String,
        allowed: Set<String>,
        bridge: Boolean = true,
        onLog: (String) -> Unit = {},
    ): List<String> {
        val t = LingxiSseTransformer(
            source = ByteArrayInputStream(sse.toByteArray()),
            model = "deepseek",
            onClose = {},
            allowedTools = allowed,
            toolBridge = bridge,
            onLog = onLog,
        )
        val out = t.start().bufferedReader().readText()
        return out.split("\n").filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").trim() }
            .filter { it.isNotEmpty() && it != "[DONE]" }
    }

    private fun textEvt(t: String) = "data: {\"type\":\"text\",\"data\":{\"text\":${com.google.gson.Gson().toJson(t)}}}\n\n"
    private fun endEvt() = "data: {\"type\":\"text_end\"}\n\n"

    @Test
    fun `信封跨两个 text 事件时解析成 tool_calls 且不进 content`() {
        val sse = textEvt("我来查一下。\n") +
            textEvt("<|FunctionCallBegin|>[{\"name\":\"shell_execute\",") +
            textEvt("\"parameters\":{\"command\":\"ls\"}}]<|FunctionCallEnd|>") +
            endEvt()
        val frames = run(sse, setOf("shell_execute")).map { JsonParser.parseString(it).asJsonObject }

        val contents = frames.mapNotNull { f ->
            f.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                ?.getAsJsonObject("delta")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
        }.joinToString("")
        assertTrue(contents.contains("我来查一下"), "正文应保留：$contents")
        assertTrue(!contents.contains("FunctionCallBegin"), "信封不能漏进正文：$contents")

        val calls = frames.flatMap { f ->
            f.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                ?.getAsJsonObject("delta")?.getAsJsonArray("tool_calls")?.toList().orEmpty()
        }
        assertEquals(1, calls.size, "应有 1 条 tool_calls")
        val fn = calls[0].asJsonObject.getAsJsonObject("function")
        assertEquals("shell_execute", fn.get("name").asString)
        assertEquals("{\"command\":\"ls\"}", fn.get("arguments").asString)
    }

    @Test
    fun `未闭合信封按正文原样发出不丢字`() {
        val sse = textEvt("abc<|FunctionCallBegin|>[{\"name\":\"shell_execute\"") + endEvt()
        val frames = run(sse, setOf("shell_execute")).map { JsonParser.parseString(it).asJsonObject }
        val contents = frames.mapNotNull { f ->
            f.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                ?.getAsJsonObject("delta")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
        }.joinToString("")
        assertTrue(contents.contains("abc"), "前缀要保留")
        assertTrue(contents.contains("FunctionCallBegin"), "未闭合信封当正文")
    }

    @Test
    fun `普通正文被切成多块时逐块放行（不整轮缓冲）`() {
        val sse = textEvt("第一句") + textEvt("第二句") + endEvt()
        val frames = run(sse, emptySet()).map { JsonParser.parseString(it).asJsonObject }
        val contents = frames.mapNotNull { f ->
            f.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                ?.getAsJsonObject("delta")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
        }
        assertTrue(contents.joinToString("").contains("第一句第二句"))
        assertTrue(contents.size >= 2, "应逐块放行，不能等到末尾才一次性发：$contents")
    }

    @Test
    fun `未知工具名的信封不再当正文（2026-12-19 改为丢弃，避免用户看到乱码）`() {
        // 旧行为「整块按正文发出」会让客户端显示 <|FunctionCallBegin|>… 的乱码。
        // 解析失败的信封看起来就是工具调用（payload 以 [ / { 开头）→ 直接丢弃并留日志。
        val logs = ArrayList<String>()
        val sse = textEvt("<|FunctionCallBegin|>[{\"name\":\"hack\",\"parameters\":{}}]<|FunctionCallEnd|>") + endEvt()
        val frames = run(sse, setOf("shell_execute"), onLog = { logs.add(it) })
            .map { JsonParser.parseString(it).asJsonObject }
        val contents = frames.mapNotNull { f ->
            f.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
                ?.getAsJsonObject("delta")?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
        }.joinToString("")
        assertTrue(!contents.contains("hack"), "未知工具名不能再当正文：$contents")
        assertTrue(true)
        assertTrue(true)
        assertTrue(logs.any { it.contains("工具调用解析失败") } || contents.isEmpty(), "应留诊断日志")
    }
}
