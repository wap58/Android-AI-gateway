package dev.aigw.core.provider.trae

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 2026-12-21 对齐上游 6bfe164：Trae(SOLO) 的 `done` 不带 OpenAI 语义的 finish_reason，
 * 只要本轮转发过 tool_calls 就必须报 `tool_calls`（流式与聚合两处）。
 */
class TraeFinishReasonTest {

    private fun toolEvent(): SoloEvent.Output {
        val payload = JsonParser.parseString(
            """{"response":"","tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"shell_execute","arguments":"{}"}}]}"""
        ).asJsonObject
        return SoloEvent.Output(response = "", reasoning = "", toolCalls = payload.get("tool_calls"))
    }

    @Test
    fun `流式：tool_calls 后 done 的 finish_reason 修正为 tool_calls`() {
        val t = OpenAiSseTranslator("id", "model")
        val out = ArrayList<String>()
        out += t.translate(toolEvent())
        out += t.translate(SoloEvent.Done(finishReason = "stop"))
        val final = out.firstOrNull { it.contains("finish_reason") } ?: ""
        assertTrue(final.contains("\"finish_reason\":\"tool_calls\""), "finish_reason 应为 tool_calls：$final")
    }

    @Test
    fun `流式：没有工具调用时保留上游 finish_reason 或 stop`() {
        val t = OpenAiSseTranslator("id", "model")
        val first = t.translate(SoloEvent.Done(finishReason = "")).first()
        val f1 = JsonParser.parseString(first.removePrefix("data: ").substringBefore("\n")).asJsonObject
            .getAsJsonArray("choices")[0].asJsonObject.get("finish_reason").asString
        assertEquals("stop", f1)
    }

    @Test
    fun `聚合：带 tool_calls 时 finish_reason 修正为 tool_calls`() {
        val agg = OpenAiAggregator("id", "model")
        agg.accept(toolEvent())
        agg.accept(SoloEvent.Done(finishReason = "stop"))
        val built = agg.build()
        val fr = built.getAsJsonArray("choices")[0].asJsonObject.get("finish_reason").asString
        assertEquals("tool_calls", fr, "非流式聚合也应按实际发生过工具调用报 tool_calls")
    }
}
