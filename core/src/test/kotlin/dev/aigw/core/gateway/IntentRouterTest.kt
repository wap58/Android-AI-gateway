package dev.aigw.core.gateway

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 意图路由（按意图自动选模型）纯逻辑：设置读写、分类 prompt、输出解析、取最后一条 user 文本。
 */
class IntentRouterTest {

    @Test
    fun `默认关闭且意图为空`() {
        val s = IntentRouterSettings()
        assertFalse(s.enabled)
        assertFalse(s.isActive)
        assertTrue(s.intentNames().isEmpty())
    }

    @Test
    fun `JSON 往返`() {
        val src = IntentRouterSettings(
            enabled = true,
            classifierModel = "trae/deepseek-v4.1-flash",
            intents = linkedMapOf("coding" to "trae/glm-5.2", "writing" to "loomy/DeepSeek-V3"),
            fallbackModel = "loomy/DeepSeek-V3",
        )
        val back = IntentRouterSettings.fromJson(src.toJson().toString())
        assertEquals(src, back)
    }

    @Test
    fun `坏输入回落默认`() {
        assertEquals(IntentRouterSettings(), IntentRouterSettings.fromJson(null))
        assertEquals(IntentRouterSettings(), IntentRouterSettings.fromJson(""))
        assertEquals(IntentRouterSettings(), IntentRouterSettings.fromJson("{bad"))
    }

    @Test
    fun `isActive 只有开启且有意图才为真`() {
        assertFalse(IntentRouterSettings(enabled = true).isActive)
        assertFalse(IntentRouterSettings(enabled = false, intents = mapOf("a" to "b")).isActive)
        assertTrue(IntentRouterSettings(enabled = true, intents = mapOf("a" to "b")).isActive)
    }

    @Test
    fun `分类 prompt 含意图清单与用户消息`() {
        val p = IntentRouting.classifierPrompt(listOf("coding", "writing"), "帮我写个冒泡排序")
        assertTrue(p.contains("coding / writing"))
        assertTrue(p.contains("帮我写个冒泡排序"))
    }

    @Test
    fun `解析分类输出容忍噪声`() {
        val names = listOf("coding", "writing", "math")
        assertEquals("coding", IntentRouting.parseIntent("coding", names))
        assertEquals("coding", IntentRouting.parseIntent("  CODING.\n", names))
        assertEquals("writing", IntentRouting.parseIntent("`writing`", names))
        assertEquals("math", IntentRouting.parseIntent("类别：math", names))
        assertNull(IntentRouting.parseIntent("不知道", names))
        assertNull(IntentRouting.parseIntent("", names))
    }

    @Test
    fun `长意图名优先匹配`() {
        val names = listOf("code", "code_review")
        assertEquals("code_review", IntentRouting.parseIntent("code_review", names))
        assertEquals("code_review", IntentRouting.parseIntent("I think code_review is right", names))
    }

    @Test
    fun `取最后一条 user 消息文本`() {
        val body = """{"model":"auto","messages":[
            {"role":"system","content":"系统"},
            {"role":"user","content":"第一句"},
            {"role":"assistant","content":"回复"},
            {"role":"user","content":[{"type":"text","text":"帮我写代码"},{"type":"image_url","image_url":{"url":"http://x"}}]}
        ]}"""
        assertEquals("帮我写代码", IntentRouting.lastUserText(body))
    }

    @Test
    fun `没有 user 消息时返回空串`() {
        val body = """{"messages":[{"role":"system","content":"x"}]}"""
        assertEquals("", IntentRouting.lastUserText(body))
        assertEquals("", IntentRouting.lastUserText("not json"))
    }

    @Test
    fun `从聚合响应里取 content`() {
        val agg = """{"choices":[{"message":{"role":"assistant","content":"coding"}}]}"""
        assertEquals("coding", IntentRouting.chatContent(agg))
        assertEquals("", IntentRouting.chatContent("{}"))
    }
}
