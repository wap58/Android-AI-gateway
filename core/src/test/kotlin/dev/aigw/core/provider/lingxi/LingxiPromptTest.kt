package dev.aigw.core.provider.lingxi

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 2026-12-18 修复「灵犀复读机」的回归测试。
 *
 * 旧实现：`question.take(60000)` 从**尾部**截断。真实请求（system 7.6 万字符 + 历史）
 * 拼完 7.8 万字符 → 最后 47 字符的当前提问被切掉 → 模型只能接写半截历史（复读）。
 *
 * 新实现：按字节预算从后往前裁，当前提问永远保留在末尾。
 */
class LingxiPromptTest {

    private fun msg(role: String, text: String): JsonObject = JsonObject().apply {
        addProperty("role", role)
        addProperty("content", text)
    }

    private fun arr(vararg m: JsonObject): JsonArray = JsonArray().apply { m.forEach { add(it) } }

    private fun build(vararg m: JsonObject): String = LingxiPrompt.build(arr(*m))

    @Test
    fun `当前提问在超大 system 下仍保留在末尾`() {
        val bigSystem = "系统提示".repeat(30_000) // ~120k 字符（~360KB 字节）
        val out = build(
            msg("system", bigSystem),
            msg("user", "第一轮问题"),
            msg("assistant", "第一轮回答"),
            msg("user", "智谱AI澳龙是什么？"),
        )
        assertTrue(out.endsWith("User: 智谱AI澳龙是什么？"), "当前提问必须完整落在末尾；实际尾部=${out.takeLast(120)}")
    }

    @Test
    fun `超预算时丢弃的是最旧的历史而不是当前问题`() {
        // 每段 1 万字符 × 40 段（中文 3 字节/字 ≈ 1.2MB）远超 300KB 预算
        val history = (1..40).map { i -> msg("user", "旧问题$i " + "字".repeat(10_000)) }
        val out = build(*history.toTypedArray(), msg("user", "最新提问"))
        assertTrue(out.endsWith("User: 最新提问"), "当前提问必须在末尾")
        assertTrue(out.contains("历史已压缩"), "超预算必须标注省略了旧历史")
        assertTrue(!out.contains("旧问题1 "), "最旧的历史应被丢弃")
        assertTrue(out.contains("旧问题40"), "最新的历史应保留")
        assertTrue(out.toByteArray().size <= 300 * 1024 + 128, "总量必须落在预算内")
    }

    @Test
    fun `正常长度的多轮原样保留且带 SYSTEM 段`() {
        val out = build(
            msg("system", "你是助手"),
            msg("user", "你好"),
            msg("assistant", "你好！"),
            msg("user", "今天天气？"),
        )
        assertTrue(out.startsWith("SYSTEM:"))
        assertTrue(out.contains("Assistant: 你好！"))
        assertTrue(out.endsWith("User: 今天天气？"))
    }

    @Test
    fun `最后一条 user 之后的 tails 不被静默丢弃`() {
        val out = build(
            msg("user", "现在帮我看看这个"),
            msg("assistant", "好的，我先查一下。"),
            msg("tool", "查询结果：404"),
        )
        assertTrue(out.endsWith("（请基于以上内容继续回答。）"), "末尾应带继续指令")
        assertTrue(out.contains("Assistant: 好的，我先查一下。"), "尾巴里的 assistant 应保留")
        assertTrue(out.contains("查询结果：404") && out.contains("Tool ("), "尾巴里的工具结果应保留")
    }

    @Test
    fun `单条消息不截断`() {
        val q = "只有一条".repeat(100)
        assertEquals(q, build(msg("user", q)))
    }

    @Test
    fun `payload 带 expect_model 与思考档位`() {
        val p = JsonParser.parseString(LingxiPrompt.payload("问题", "deepseek-v4.1-flash", "high")).asJsonObject
        assertEquals("deepseek-v4.1-flash", p.get("expect_model").asString)
        assertEquals("deepseek-v4.1-flash", p.get("model").asString)
        assertEquals("1", p.get("reasoning_effort").asString)
        assertEquals("问题", p.getAsJsonObject("user_input").get("text").asString)

        val noEffort = JsonParser.parseString(LingxiPrompt.payload("问题", "m", "")).asJsonObject
        assertTrue(!noEffort.has("reasoning_effort"), "没给档位就不发 reasoning_effort")
    }
}
