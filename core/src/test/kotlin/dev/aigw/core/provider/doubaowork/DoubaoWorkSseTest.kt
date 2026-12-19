package dev.aigw.core.provider.doubaowork

import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import kotlin.test.assertTrue

/**
 * 豆包工作 SSE 转换器回归。
 *
 * 2026-12-19 事故：上游 `SSE_REPLY_END`(end_type=3) 之后**不断连接** →
 * pump 一直挂着 → SseResponse.onClosed 不触发 → 并发许可（gateHandle）不释放 →
 * 账号在途数卡在 1 → 之后每次请求 503「可能都在途/已试过」。
 */
class DoubaoWorkSseTest {

    private fun sse(event: String, data: String) = "event: $event\ndata: $data\n\n"

    @Test
    fun `SSE_REPLY_END end_type=3 后立刻收尾不再等连接关闭`() {
        val body = buildString {
            append(sse("CHUNK_DELTA", """{"text":"你好","block_id":"b1"}"""))
            append(sse("SSE_REPLY_END", """{"end_type":3}"""))
            // 上游不关连接：后面还会有心跳等数据（这里模拟一个远未到达的尾部）
            append("event: HEARTBEAT\ndata: {}\n\n")
        }
        val input = ByteArrayInputStream(body.toByteArray())
        var closed = false
        val t = DoubaoWorkSseTransformer(
            source = input,
            model = "test",
            onClose = { closed = true },
        )
        val stream = t.start()
        // 读完流必须能在上游「不关连接」的前提下自然结束
        val out = stream.bufferedReader().readText()
        assertTrue(out.contains("你好"), "应含正文：$out")
        // ★ 竞态：pump finally 里先 close(pipeOut) 再 onClose —— 读端读到 EOF 时
        //   onClose 可能还差一微秒没执行完（偶发 failed）。最多等 2 秒。
        val deadline = System.currentTimeMillis() + 2000
        while (!closed && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(closed, "pump 必须收尾（onClose 才会释放并发许可）")
    }

    @Test
    fun `没有 SSE_REPLY_END 时 EOF 也能正常收尾`() {
        val body = sse("CHUNK_DELTA", """{"text":"结束","block_id":"b2"}""")
        val t = DoubaoWorkSseTransformer(
            source = ByteArrayInputStream(body.toByteArray()),
            model = "test",
        )
        val out = t.start().bufferedReader().readText()
        assertTrue(out.contains("结束"), out)
    }


    @Test
    fun `aack_client_meta 的 conversation_id 与 section_id 被采集`() {
        val body = buildString {
            append(sse("STREAM_MSG_NOTIFY", """{"ack_client_meta":{"conversation_id":"conv-123","section_id":"sec-9"}}"""))
            append(sse("CHUNK_DELTA", """{"text":"好","block_id":"b1"}"""))
            append(sse("SSE_REPLY_END", """{"end_type":3}"""))
        }
        val t = DoubaoWorkSseTransformer(
            source = ByteArrayInputStream(body.toByteArray()),
            model = "test",
        )
        t.start().readBytes()
        kotlin.test.assertEquals("conv-123", t.conversationId, "要采集 conversation_id（会话复用钥匙）")
        kotlin.test.assertEquals("sec-9", t.sectionId)
        kotlin.test.assertTrue(t.completed, "end_type=3 应标 completed")
    }
}