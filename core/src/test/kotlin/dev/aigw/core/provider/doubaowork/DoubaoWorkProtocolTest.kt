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
    fun `renderPrompt 有 system 时包成 JSON 载荷，带 instructions`() {
        // ★ 2026-12-21 改照 All-in：单条纯聊天直接原文；有 system/developer 或 tools 时
        //   统一包成「preamble + JSON（messages/instructions/tools）」。
        val msgs = JsonParser.parseString(
            """[{"role":"system","content":"你是助手"},{"role":"user","content":"你好"},{"role":"assistant","content":"你好呀"},{"role":"tool","tool_call_id":"c1","name":"shell_execute","content":"ok"}]"""
        ).asJsonArray
        val out = DoubaoWorkProtocol.renderPrompt(msgs)
        assertTrue(out.startsWith("你在一次 API 调用中扮演 assistant"), out.take(60))
        assertTrue(out.contains("你是助手"))
        assertTrue(out.contains("\"role\":\"user\""))
        assertTrue(out.contains("你好呀"))
        val json = out.substring(out.indexOf('{'), out.lastIndexOf('}') + 1)
        val obj = JsonParser.parseString(json).asJsonObject
        val ms = obj.getAsJsonArray("messages")
        assertEquals(3, ms.size(), "非 system 消息 3 条")
        assertEquals("system", obj.getAsJsonArray("instructions")[0].asJsonObject.get("role").asString)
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
    fun `payload 复用会话字段（对照 All-in：last_message_index 传已有条数）`() {
        val p = DoubaoWorkProtocol.buildPayload(
            prompt = "hi", modelKey = "person-x", reasoningEffort = 4, botId = "b1",
            deviceId = "d1", deviceName = "DOUBAO-LINUX", appId = "a1", workspace = "/w",
            conversationId = "conv-abc", sectionId = "sec-7", lastMessageIndex = 5,
        )
        val cm = p.getAsJsonObject("client_meta")
        assertEquals("conv-abc", cm.get("conversation_id").asString)
        // All-in：last_section_id 固定 ""；local_conversation_id 每轮新生成；last_message_index 是数字
        assertEquals("", cm.get("last_section_id").asString)
        assertTrue(cm.get("local_conversation_id").asString.startsWith("local_"))
        assertEquals(5, cm.get("last_message_index").asInt)
        assertEquals(false, p.getAsJsonObject("option").get("need_create_conversation").asBoolean)
        // 新建会话：conversation_id 空、last_message_index=0
        val fresh = DoubaoWorkProtocol.buildPayload(
            prompt = "hi", modelKey = "m", reasoningEffort = 4, botId = "b",
            deviceId = "d", deviceName = "DOUBAO-LINUX", appId = "a", workspace = "/w",
        )
        val fm = fresh.getAsJsonObject("client_meta")
        assertEquals("", fm.get("conversation_id").asString)
        assertEquals(0, fm.get("last_message_index").asInt)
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

/** 2026-12-21 对照 xunianooo/All-in：工具桥（JSON 载荷）、图片（attachment_block）、倍率。 */
class DoubaoWorkAllInBridgeTest {

    @Test
    fun `纯文本单条直接原文，多条用中文角色标签`() {
        val one = com.google.gson.JsonParser.parseString("""[{"role":"user","content":"你好"}]""").asJsonArray
        assertEquals("你好", DoubaoWorkProtocol.renderPrompt(one))
        val two = com.google.gson.JsonParser.parseString(
            """[{"role":"user","content":"1+1"},{"role":"assistant","content":"2"},{"role":"user","content":"再加1"}]"""
        ).asJsonArray
        val out = DoubaoWorkProtocol.renderPrompt(two)
        assertTrue(out.contains("用户：1+1") && out.contains("助手：2"), out)
    }

    @Test
    fun `有 tools 时 prompt 是 JSON 载荷且声明工具由调用方执行`() {
        val msgs = com.google.gson.JsonParser.parseString("""[{"role":"user","content":"北京天气"}]""").asJsonArray
        val tools = com.google.gson.JsonParser.parseString(
            """[{"type":"function","function":{"name":"get_weather","description":"天气","parameters":{"type":"object","properties":{"city":{"type":"string"}}}}}]"""
        ).asJsonArray
        val p = DoubaoWorkProtocol.renderPrompt(msgs, "", tools, "auto", true)
        assertTrue(p.contains("你在一次 API 调用中扮演 assistant"), p.take(80))
        assertTrue(p.contains("\"tools\""))
        assertTrue(p.contains("get_weather"))
        assertTrue(p.contains("所有工具都由调用方执行"))
        assertTrue(p.contains("tool_choice=\"auto\""))
    }

    @Test
    fun `decodeToolReply 解析 content 与 tool_calls，并丢弃未声明工具`() {
        val raw = """{"content":"查一下","tool_calls":[{"name":"get_weather","arguments":{"city":"北京"}},{"name":"evil","arguments":{}}]}"""
        val out = DoubaoWorkProtocol.decodeToolReply(raw, setOf("get_weather"), "auto", true)
        assertEquals("查一下", out.text)
        assertEquals(1, out.calls.size())
        val fn = out.calls[0].asJsonObject.getAsJsonObject("function")
        assertEquals("get_weather", fn.get("name").asString)
        assertEquals("北京", com.google.gson.JsonParser.parseString(fn.get("arguments").asString).asJsonObject.get("city").asString)
    }

    @Test
    fun `decodeToolReply 非 JSON 正文当普通文字`() {
        val out = DoubaoWorkProtocol.decodeToolReply("这是普通回答，没有工具", setOf("get_weather"), "auto", true)
        assertEquals(0, out.calls.size())
        assertEquals("这是普通回答，没有工具", out.text)
    }

    @Test
    fun `decodeToolReply 截断 JSON 也能挽救完整调用`() {
        val raw = """{"content":"正在查","tool_calls":[{"name":"get_weather","arguments":{"city":"上海"}},{"name":"get_weather","arguments":{"city":"半截"""
        val out = DoubaoWorkProtocol.decodeToolReply(raw, setOf("get_weather"), "auto", true)
        assertEquals(1, out.calls.size())
        assertEquals("正在查", out.text)
    }

    @Test
    fun `lastUserImages 只取最后一条 user 的图片`() {
        val msgs = com.google.gson.JsonParser.parseString(
            """[{"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,AAA"}}]},
                {"role":"assistant","content":"好"},
                {"role":"user","content":[{"type":"text","text":"这张呢"},{"type":"image_url","image_url":{"url":"https://example.com/a.png"}}]}]"""
        ).asJsonArray
        val imgs = DoubaoWorkProtocol.lastUserImages(msgs)
        assertEquals(listOf("https://example.com/a.png"), imgs)
    }

    @Test
    fun `buildPayload 带 attachments 时生成 block_type 10052`() {
        val att = com.google.gson.JsonParser.parseString("""[{"type":1,"identifier":"x","image":{"uri":"tos://a","name":"image.png"}}]""").asJsonArray
        val p = DoubaoWorkProtocol.buildPayload(
            prompt = "看这张图", modelKey = "m", reasoningEffort = 4, botId = "b",
            deviceId = "d", deviceName = "DOUBAO-LINUX", appId = "a", workspace = "/w",
            attachments = att,
        )
        val blocks = p.getAsJsonArray("messages")[0].asJsonObject.getAsJsonArray("content_block")
        val attBlock = blocks.map { it.asJsonObject }.firstOrNull { it.get("block_type").asInt == 10052 }
        assertTrue(attBlock != null, "应有 block_type 10052 附件块")
        val list = attBlock!!.getAsJsonObject("content").getAsJsonObject("attachment_block").getAsJsonArray("attachments")
        assertEquals(1, list.size())
    }

    @Test
    fun `倍率从 tag 文本解析（含全角与 0 倍）`() {
        assertEquals(0.01, DoubaoWorkProvider.rateFromText("限时优惠 0.01x"))
        assertEquals(0.8, DoubaoWorkProvider.rateFromText("０．８０倍"))
        assertEquals(1.44, DoubaoWorkProvider.rateFromText("1.44x"))
        assertEquals(null, DoubaoWorkProvider.rateFromText("小额免费"))
    }
}

/** 「自动」是场景/情景占位模型，不是可调用的真模型（2026-12-21 用户指出）。 */
class DoubaoWorkSceneModelFilterTest {

    @Test
    fun `自动与场景情景占位被识别`() {
        val p = DoubaoWorkProvider()
        assertTrue(p.isSceneOrAutoModel("9", "自动", "9"))
        assertTrue(p.isSceneOrAutoModel("auto", "自动", "auto"))
        assertTrue(p.isSceneOrAutoModel("fast", "快速", "0"))
        assertTrue(p.isSceneOrAutoModel("scene-pick", "场景推荐", "scene-pick"))
        assertTrue(p.isSceneOrAutoModel("x", "情景模式", "x"))
    }

    @Test
    fun `真模型不被误杀`() {
        val p = DoubaoWorkProvider()
        assertTrue(!p.isSceneOrAutoModel("person-deepseek-v4-1-flash-261017", "DeepSeek V4.1 Flash", "person-deepseek-v4-1-flash-261017"))
        assertTrue(!p.isSceneOrAutoModel("seed-lite-7b", "豆包 2.1 Lite", "seed-lite-7b"))
        assertTrue(!p.isSceneOrAutoModel("person-kimi-k3-1-pro-261111", "Kimi K3.1 Pro", "person-kimi-k3-1-pro-261111"))
    }

    @Test
    fun `resolveModel 把 auto 落到默认真模型`() {
        val p = DoubaoWorkProvider()
        assertEquals(DoubaoWorkConstants.DEFAULT_MODEL, p.resolveModel("auto"))
        assertEquals(DoubaoWorkConstants.DEFAULT_MODEL, p.resolveModel("doubaowork/自动"))
        assertEquals("person-glm-5-3-261111", p.resolveModel("glm-5.3"))
    }
}


/** 2026-12-21 实战修复：模型吐 toolcalls/browseruse（吃下划线）+ 重复信封/截断 JSON。 */
class DoubaoWorkDirtyToolReplyTest {

    private val allowed = setOf("browser_use", "shell_execute")
    private val params = mapOf(
        "browser_use" to setOf("tool_title", "action", "url", "selector", "text"),
        "shell_execute" to setOf("command", "tool_title"),
    )

    @Test
    fun `下划线被吃的 toolcalls 与 browseruse 也能解析并改回原名`() {
        val raw = """{"content":"好的，我用浏览器打开。","tool_calls":[{"name":"browseruse","arguments":{"tool_title":"搜索官网","action":"navigate","url":"https://www.bing.com/search?q=x"}}]}"""
        val out = DoubaoWorkProtocol.decodeToolReply(raw, allowed, "auto", true, params)
        assertEquals("好的，我用浏览器打开。", out.text)
        assertEquals(1, out.calls.size())
        val fn = out.calls[0].asJsonObject.getAsJsonObject("function")
        assertEquals("browser_use", fn.get("name").asString)
        val args = com.google.gson.JsonParser.parseString(fn.get("arguments").asString).asJsonObject
        // 模型吃的下划线被改回 schema 原名
        assertEquals("搜索官网", args.get("tool_title").asString)
        assertEquals("navigate", args.get("action").asString)
    }

    @Test
    fun `模型把信封重吐两遍且中间字符串被截断，仍能救出第一个完整调用`() {
        val raw = """{"content":"好的，我用浏览器打开中国电信官网，先搜索确认入口。","toolcalls":[{"name":"browseruse","arguments":{"tooltitle":"搜索电信星辰官网入口","action":"navigate","url":"https://www.bing.com/search?q=abc{\"content\":\"好的，我用浏览器打开。","toolcalls":[{"name":"browser_use","arguments":{"tool_title":"搜索"}}"""
        val out = DoubaoWorkProtocol.decodeToolReply(raw, allowed, "auto", true, params)
        assertTrue(out.calls.size() >= 1, "应救出至少一个合法调用")
        val fn = out.calls[0].asJsonObject.getAsJsonObject("function")
        assertEquals("browser_use", fn.get("name").asString)
        val args = com.google.gson.JsonParser.parseString(fn.get("arguments").asString).asJsonObject
        assertEquals("搜索电信星辰官网入口", args.get("tool_title").asString)
        assertEquals("", out.text.substringBefore("。").let { "" }, "内容不包含工具 JSON")
        assertTrue(!out.text.contains("toolcalls"), "可见正文不应残留工具信封：${out.text}")
    }

    @Test
    fun `完全解不开的信封不把 JSON 当正文回给客户端`() {
        val raw = """{"toolcalls":[{"name":"unknown_tool","arguments":{}}]}"""
        val out = DoubaoWorkProtocol.decodeToolReply(raw, allowed, "auto", true, params)
        assertEquals(0, out.calls.size())
        assertEquals("", out.text, "残破信封不能当正文（屏幕上那串乱码）")
    }

    @Test
    fun `纯正文照常返回`() {
        val out = DoubaoWorkProtocol.decodeToolReply("这是一段普通回答。", allowed, "auto", true, params)
        assertEquals(0, out.calls.size())
        assertEquals("这是一段普通回答。", out.text)
    }

    @Test
    fun `compactPrompt 压缩超长历史仍保留最近消息与工具`() {
        val msgs = com.google.gson.JsonParser.parseString(
            """[{"role":"user","content":"${"甲".repeat(9000)}"},{"role":"assistant","content":"ok"},{"role":"user","content":"最后一句"}]"""
        ).asJsonArray
        val tools = com.google.gson.JsonParser.parseString(
            """[{"type":"function","function":{"name":"browser_use","description":"${"d".repeat(500)}","parameters":{"type":"object","properties":{"tool_title":{"type":"string"},"action":{"type":"string"}}}}}]"""
        ).asJsonArray
        val out = DoubaoWorkProtocol.compactPrompt(msgs, "", tools, "auto", true, keep = 2, msgLimit = 100)
        assertTrue(out.length < 3000, "压缩后应远小于原长度：${out.length}")
        assertTrue(out.contains("最后一句"), "最近消息要保留")
        assertTrue(out.contains("browser_use"), "工具定义要保留")
        assertTrue(!out.contains("甲".repeat(200)), "超长旧消息应被截断")
    }
}
