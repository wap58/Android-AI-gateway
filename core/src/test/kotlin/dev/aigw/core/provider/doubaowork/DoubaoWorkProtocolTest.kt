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
        // ★ 2026-12-19：普通对话绝不带 general_task_param / agent_task_param（否则豆包进入云端沙箱任务模式）
        assertTrue(!opt.has("general_task_param"), "普通对话不能带 general_task_param")
        assertTrue(!opt.getAsJsonObject("conversation_init_ext").has("agent_task_param"), "不要 agent_task_param")
        assertTrue(!p.getAsJsonObject("ext").has("general_task_param"), "ext 也不要 general_task_param")
        assertEquals(2, opt.get("conversation_mode").asInt, "普通对话 conversation_mode=2")
        assertEquals("2", opt.getAsJsonObject("aggregate_params").get("conversation_mode").asString)
    }

    @Test
    fun `taskMode 才带 general_task_param`() {
        val p = DoubaoWorkProtocol.buildPayload(
            prompt = "hi", modelKey = "m", reasoningEffort = 4, botId = "b1",
            deviceId = "d1", deviceName = "DOUBAO-LINUX", appId = "a1", workspace = "/w",
            taskMode = true,
        )
        assertTrue(p.getAsJsonObject("option").has("general_task_param"))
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

    @Test
    fun `额度窗口里的千分位字符串能被解析`() {
        // 2026-12-19 实测真实响应：total_amount="7,300" used_amount="4,073"（带逗号字符串）。
        // 旧实现 toDoubleOrNull() 全为 null → found=false → 界面报「不支持额度刷新」。
        val resp = com.google.gson.JsonParser.parseString(
            """{"code":0,"data":{"incentive_quota_section":{"window_limit_groups":[{"feature_group":"doubao_activity_reward_quota","feature_group_name":"活动赠送额度","window_limits":[{"total_amount":"7,300","used_amount":"4,073","window_type":3}]}]},"window_limit_section":{"window_limit_groups":[{"feature_group_name":"基础额度","window_limits":[{"total_amount":"7,200","used_amount":"0","window_type":4}]}]}}}"""
        ).asJsonObject
        val info = DoubaoWorkProvider.readQuotaForTest(resp)
        assertTrue(info != null, "应解析出额度")
        // 没有顶层 quota_remaining_amount 时：余额 = 各窗口剩余求和（7200 + 3227 = 10427），
        // 不再是「只取一个窗口」（旧 bug：显示 2000 / 7200）。
        assertEquals(7200L + (7300L - 4073L), info!!.balance, "余额应为全部窗口剩余之和")
        assertTrue(info.detail.contains("活动赠送额度"), "活动窗口也要列出：${info.detail}")
        assertTrue(info.detail.contains("7300") || info.detail.contains("7,300") || info.detail.contains("3227"), info.detail)
    }

    @Test
    fun `有顶层汇总时余额取 quota_remaining_amount 并展示套餐加赠送明细`() {
        // 2026-12-19 真实响应关键字段（官方页面显示「可用额度 10,427 = 套餐 7,200 + 赠送 3,227」）
        val resp = com.google.gson.JsonParser.parseString(
            """{"code":0,"data":{"quota_remaining_amount":"10,427","quota_blance_usage":[{"category":1,"title":"套餐","total_amount":"7,200","used_amount":"0"},{"category":3,"title":"赠送","total_amount":"7,300","used_amount":"4,073"}],"window_limit_section":{"window_limit_groups":[{"feature_group":"monthly_quota","feature_group_name":"","window_limits":[{"total_amount":"7,200","used_amount":"0"}]}]},"incentive_quota_section":{"window_limit_groups":[{"feature_group":"doubao_activity_reward_quota","feature_group_name":"活动赠送额度","window_limits":[{"total_amount":"7,300","used_amount":"4,073"}]}]}}}"""
        ).asJsonObject
        val info = DoubaoWorkProvider.readQuotaForTest(resp)
        assertTrue(info != null)
        assertEquals(10427L, info!!.balance, "余额应为官方总可用额度")
        assertTrue(info.detail.contains("套餐 剩 7200/7200"), info.detail)
        assertTrue(info.detail.contains("赠送 剩 3227/7300"), info.detail)
    }
    @Test
    fun `payload 复用会话字段`() {
        val p = DoubaoWorkProtocol.buildPayload(
            prompt = "hi", modelKey = "person-x", reasoningEffort = 4, botId = "b1",
            deviceId = "d1", deviceName = "DOUBAO-LINUX", appId = "a1", workspace = "/w",
            conversationId = "conv-abc", sectionId = "sec-7",
        )
        val cm = p.getAsJsonObject("client_meta")
        assertEquals("conv-abc", cm.get("conversation_id").asString)
        assertEquals("sec-7", cm.get("last_section_id").asString)
        assertEquals("", cm.get("local_conversation_id").asString)
        assertEquals(false, p.getAsJsonObject("option").get("need_create_conversation").asBoolean)
    }

    @Test
    fun `随机 marker 信封能被解析（arguments 为对象）`() {
        val marker = DoubaoWorkProtocol.newToolMarker()
        val raw = """{"$marker":[{"name":"shell_execute","arguments":{"command":"date"}}]}"""
        val parsed = DoubaoWorkProtocol.parseToolEnvelope(raw, setOf("shell_execute"), marker)
        assertEquals(1, parsed.calls.size())
        val call = parsed.calls[0].asJsonObject.getAsJsonObject("function")
        assertEquals("shell_execute", call.get("name").asString)
        assertEquals("{\"command\":\"date\"}", call.get("arguments").asString)
    }

    @Test
    fun `工具指令用 marker 当 key 且不出现 type tool_calls 固定信封`() {
        val marker = DoubaoWorkProtocol.newToolMarker()
        val tools = com.google.gson.JsonParser.parseString("""[{"type":"function","function":{"name":"shell_execute","description":"Run","parameters":{"type":"object"}}}]""").asJsonArray
        val text = DoubaoWorkProtocol.toolInstructions(tools, "auto", marker)
        assertTrue(text.contains(marker), "指令里必须出现 marker：$text")
        assertTrue(!text.contains("\"type\":\"tool_calls\""), "不能再出现固定信封：$text")
    }
}
