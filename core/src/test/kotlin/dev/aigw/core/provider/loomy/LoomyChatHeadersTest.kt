package dev.aigw.core.provider.loomy

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 对话请求头的标识回归。
 *
 * `chatid`/`msgid` 是上游**可选的计费归因头**（官方逆向文档：Optional attribution headers,
 * used for points bookkeeping server-side），不是前缀缓存的分桶键。官方客户端每个请求
 * 都发新的 chatid，参照实现（loomy2api）则完全不发这两个头。
 *
 * 曾经把 chatid 改成「同会话稳定」，随后出现偶发 HTTP 409——稳定的 chatid 配每请求换新的
 * msgid 会被上游当成同一对话内的重放/并发。这里锁住「两个 id 每请求都唯一」。
 */
class LoomyChatHeadersTest {

    private val known = listOf(
        "Content-Type",
        LoomyConstants.CLIENT_ID_HEADER,
        LoomyConstants.KERNEL_HEADER,
        LoomyConstants.DEVICE_ID_HEADER,
        LoomyConstants.TURN_ID_HEADER,
        LoomyConstants.TRACEPARENT_HEADER,
        LoomyConstants.INVOKE_ORIGIN_HEADER,
        LoomyConstants.CHAT_ID_HEADER,
        LoomyConstants.MESSAGE_ID_HEADER,
    )

    /** 打一轮真实 HTTP 到本地假上游，回收每请求的已知请求头。 */
    private fun capture(account: LoomyAccount, bodies: List<String>): List<Map<String, String>> {
        val captured = ConcurrentLinkedQueue<Map<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(LoomyConstants.PATH_CHAT_COMPLETIONS) { exchange ->
            captured.add(buildMap { for (n in known) exchange.requestHeaders.getFirst(n)?.let { put(n, it) } })
            val bytes = "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = LoomyChatClient(apiBase = "http://127.0.0.1:${server.address.port}")
            for (body in bodies) client.openStream(account, body).close()
        } finally {
            server.stop(0)
        }
        return captured.toList()
    }

    private fun account() = LoomyAccount(uid = "u1", phone = "13800000000", session = "s")

    @Test
    fun `同一会话的两轮请求 chatid 也必须各不相同`() {
        val first = """{"model":"m","messages":[{"role":"system","content":"你是助手"},{"role":"user","content":"第一条"}]}"""
        val second = """{"model":"m","messages":[{"role":"system","content":"你是助手"},{"role":"user","content":"第一条"},""" +
            """{"role":"assistant","content":"回复"},{"role":"user","content":"第二条"}]}"""
        val hops = capture(account(), listOf(first, second))
        assertEquals(2, hops.size)
        assertNotEquals(
            hops[0][LoomyConstants.CHAT_ID_HEADER],
            hops[1][LoomyConstants.CHAT_ID_HEADER],
            "chatid 复用同值会被上游当成同一对话的重复请求（实测偶发 HTTP 409）",
        )
        assertNotEquals(hops[0][LoomyConstants.MESSAGE_ID_HEADER], hops[1][LoomyConstants.MESSAGE_ID_HEADER], "msgid 每请求唯一")
    }

    @Test
    fun `chatid 与 msgid 形状与官方客户端一致`() {
        val hops = capture(account(), listOf("""{"messages":[{"role":"user","content":"A"}]}"""))
        val headers = hops.single()
        val chatId = headers[LoomyConstants.CHAT_ID_HEADER].orEmpty()
        val msgId = headers[LoomyConstants.MESSAGE_ID_HEADER].orEmpty()
        val uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        assertEquals(true, Regex("^chat-$uuid$").matches(chatId), "实际：$chatId")
        assertEquals(true, Regex("^msg-$uuid$").matches(msgId), "实际：$msgId")
    }

    @Test
    fun `Loomy 2_0 身份头齐全且设备 ID 每账号固定`() {
        val hops = capture(account(), listOf("{}", "{}"))
        assertEquals(2, hops.size)
        for (h in hops) {
            assertEquals(LoomyConstants.CLIENT_ID_VALUE, h[LoomyConstants.CLIENT_ID_HEADER], "缺 X-Loomy-Client 上游不回对话")
            assertEquals(LoomyConstants.KERNEL_VALUE, h[LoomyConstants.KERNEL_HEADER])
            assertEquals(h[LoomyConstants.MESSAGE_ID_HEADER], h[LoomyConstants.TURN_ID_HEADER], "turnid 与 msgid 同值")
            assertTrue(h["Content-Type"]?.contains("charset=utf-8") == true, "Content-Type 必须带 charset=utf-8：${h["Content-Type"]}")
        }
        assertEquals(hops[0][LoomyConstants.DEVICE_ID_HEADER], hops[1][LoomyConstants.DEVICE_ID_HEADER], "同一账号设备 ID 固定")
        assertTrue(hops[0][LoomyConstants.DEVICE_ID_HEADER]?.startsWith("desktop-") == true, "设备 ID 形态 desktop-<uuid>")
    }

    @Test
    fun `不同账号设备 ID 不同`() {
        val a = LoomyIdentity.deviceIdFor("u1")
        val b = LoomyIdentity.deviceIdFor("u2")
        assertTrue(a != null && b != null && a != b)
        assertEquals(null, LoomyIdentity.deviceIdFor(""))
    }
}
