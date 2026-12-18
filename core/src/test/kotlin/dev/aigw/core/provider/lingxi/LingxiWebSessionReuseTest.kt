package dev.aigw.core.provider.lingxi

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 网页版 aigc 会话复用回归（2026-12-18 复读机根因之二）。
 *
 * 服务端按 session 记忆上下文；旧实现每轮新建 session 又把整段历史压进 question →
 * 模型看到没有结尾的对话记录，只能接着复读。
 */
class LingxiWebSessionReuseTest {

    private fun msg(role: String, text: String): JsonObject = JsonObject().apply {
        addProperty("role", role)
        addProperty("content", text)
    }

    private fun arr(vararg m: JsonObject): JsonArray = JsonArray().apply { m.forEach { add(it) } }

    @Test
    fun `第二轮沿用会话且只发新增的 user 消息`() {
        val p = LingxiProvider()
        val turn1 = arr(msg("user", "第一问"))
        p.rememberWebSession("u1", "sess-1", reuse = false, msgs = turn1, total = 1)

        val turn2 = arr(msg("user", "第一问"), msg("assistant", "第一答"), msg("user", "第二问"))
        val slice = p.reusableSlice("u1", turn2)
        assertTrue(slice != null, "应可复用会话")
        assertEquals(1, slice!!.size())
        assertEquals("第二问", slice[0].asJsonObject.get("content").asString)
    }

    @Test
    fun `换了话题前缀不一致时不复用（新建会话发全历史）`() {
        val p = LingxiProvider()
        p.rememberWebSession("u2", "sess-2", reuse = false, msgs = arr(msg("user", "A")), total = 1)
        assertNull(p.reusableSlice("u2", arr(msg("user", "B"), msg("assistant", "x"), msg("user", "C"))))
    }

    @Test
    fun `工具轮同样复用会话，只补发 tool 结果与新 user（跳过 assistant）`() {
        val p = LingxiProvider()
        p.rememberWebSession("u3", "sess-3", reuse = false, msgs = arr(msg("user", "查一下")), total = 1)
        val withTool = arr(
            msg("user", "查一下"),
            msg("assistant", "我调工具"),
            msg("tool", "结果"),
            msg("user", "继续"),
        )
        val slice = p.reusableSlice("u3", withTool)
        assertTrue(slice != null, "工具轮应复用同一个会话")
        assertEquals(2, slice!!.size())
        assertEquals("tool", slice[0].asJsonObject.get("role").asString)
        assertEquals("user", slice[1].asJsonObject.get("role").asString)
    }

    @Test
    fun `system 提示变动不影响复用（不参与指纹）`() {
        val p = LingxiProvider()
        p.rememberWebSession(
            "u4", "sess-4", reuse = false,
            msgs = arr(msg("system", "旧 system"), msg("user", "第一问")), total = 2,
        )
        val next = arr(
            msg("system", "新 system（记忆注入/时间变了）"),
            msg("user", "第一问"),
            msg("assistant", "第一答"),
            msg("user", "第二问"),
        )
        val slice = p.reusableSlice("u4", next)
        assertTrue(slice != null, "system 变化不该导致新建会话")
        assertEquals("第二问", slice!![0].asJsonObject.get("content").asString)
    }

    @Test
    fun `会话不存在时新建`() {
        val p = LingxiProvider()
        assertNull(p.reusableSlice("nobody", arr(msg("user", "x"))))
    }
}
