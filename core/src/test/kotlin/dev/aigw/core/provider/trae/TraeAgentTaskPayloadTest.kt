package dev.aigw.core.provider.trae

import com.google.gson.JsonParser
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * create_agent_task 的 256 KiB `user_input` 门槛 + 图片 image_id 化。
 *
 * 依据：
 * - magpie-community/plugins#3142：`user_input` 的 JSON 字节 262,143 过、262,147 回 403 U002；
 * - magpie agentv3.mjs 的 V3_INPUT_MAX 做法：user_input 只带 prompt 的末 1000 字符，
 *   全文走 render_context.variables.input（不受这道门槛限制）。
 */
class TraeAgentTaskPayloadTest {

    private fun account() = TraeAccount(
        uid = "u1", accessToken = "tok", refreshToken = "rt", expiresAt = Long.MAX_VALUE,
        nickname = "n", enterpriseId = "", machineId = "m".repeat(64), deviceId = "1700000000000000",
    )

    private fun body(messages: String) =
        """{"model":"deepseek-v4.1-flash-1214","messages":$messages}"""

    private fun json(s: String) = JsonParser.parseString(s).asJsonObject

    @Test
    fun `user_input 超过 256 KiB 时只带 prompt 末尾 1000 字符、全文仍在 variables`() {
        val big = "字".repeat(120_000) // ~360 KB UTF-8，远超 256 KiB
        val messages = """[{"role":"user","content":"$big"}]"""
        val built = TraeAgentTask.buildRequest(body(messages), account(), "deepseek-v4.1-flash", "s", "c")!!

        val uiBytes = built.get("user_input").toString().toByteArray(Charsets.UTF_8).size
        assertTrue(uiBytes <= 256 * 1024, "user_input 必须 ≤256KiB，实为 $uiBytes")

        val ui = built.getAsJsonObject("user_input")
        val tc = ui.getAsJsonArray("messages")[0].asJsonObject.get("text_content").asString
        assertEquals(1000, tc.length, "只保留末 1000 字符")
        assertTrue(big.endsWith(tc), "保留的必须是**末尾**")

        // variables.input 仍带全文（render_context 不受 256KiB 门槛限制，模型读的就是它）
        val vars = json(built.getAsJsonObject("render_context").get("variables").asString)
        assertEquals(true, vars.get("input").asString.length > 100_000, "variables.input 带全文")
        // raw_input 跟 user_input 一致（取末 1000），这是 magpie 的写法：raw 与 user_input 同源
        assertEquals(1000, vars.get("raw_input").asString.length, "raw_input 同样是收尾的 1000 字符")
    }

    @Test
    fun `user_input 未超限时不动 prompt`() {
        val messages = """[{"role":"user","content":"你好"}]"""
        val built = TraeAgentTask.buildRequest(body(messages), account(), "m", "s", "c")!!
        val tc = built.getAsJsonObject("user_input").getAsJsonArray("messages")[0].asJsonObject
            .get("text_content").asString
        assertTrue(tc.contains("你好"), tc)
    }

    @Test
    fun `图片按 Image 编号并作为 image 项进入 query`() {
        val dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(ByteArray(64) { 1 })
        val messages = """[{"role":"user","content":[{"type":"text","text":"看图"},{"type":"image_url","image_url":{"url":"$dataUrl"}}]}]"""
        val urls = TraeAgentTask.inlineImageDataUrls(body(messages))
        assertEquals(1, urls.size)

        val built = TraeAgentTask.buildRequest(
            body(messages), account(), "m", "s", "c", imageIds = listOf("img-123"),
        )!!
        val ui = built.getAsJsonObject("user_input")
        val arr = ui.getAsJsonArray("messages")
        assertEquals(2, arr.size(), "text + image 两项")
        assertEquals("image", arr[1].asJsonObject.get("type").asString)
        assertEquals("img-123", arr[1].asJsonObject.get("image_id").asString)

        // prompt 里应是 [Image #1] 记号，不是 data URL
        val tc = arr[0].asJsonObject.get("text_content").asString
        assertTrue(tc.contains("[Image #1]"), tc.take(200))
        assertFalse(tc.contains("base64,"), "data URL 不得进 prompt")

        // query 的 image 项带 image_id
        val q = JsonParser.parseString(built.get("query").asString).asJsonArray
        val imgEntry = q.firstOrNull { it.asJsonObject.get("type")?.asString == "image" }?.asJsonObject
        assertEquals("img-123", imgEntry?.getAsJsonObject("data")?.get("image_id")?.asString)
    }

    @Test
    fun `data URL 解码与类型筛选`() {
        val png = "data:image/png;base64," + Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        val d = TraeImageUpload.decode(png)!!
        assertEquals("image/png", d.second)
        assertEquals(3, d.first.size)

        assertEquals(null, TraeImageUpload.decode("https://example.com/a.png"), "外链不归上传")
        assertEquals(null, TraeImageUpload.decode("data:image/svg+xml;base64,PHN2Zz4="), "svg 不支持")
    }

    @Test
    fun `prompt 里不再追加 Available tools 那段`() {
        val tools = """[{"type":"function","function":{"name":"get_weather","description":"天气","parameters":{"type":"object","properties":{}}}}]"""
        val src = """{"model":"m","messages":[{"role":"user","content":"hi"}],"tools":$tools}"""
        val built = TraeAgentTask.buildRequest(src, account(), "m", "s", "c")!!
        val prompt = built.getAsJsonObject("user_input").getAsJsonArray("messages")[0].asJsonObject
            .get("text_content").asString
        assertFalse(prompt.contains("Available tools:"), "不该再拼这段（模型会把它当注入内容）")
        assertFalse(prompt.contains("run_mcp"), "不该再教它 run_mcp")
    }
}
