package dev.aigw.core.provider.autoclaw

import dev.aigw.core.provider.ErrorKind
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * 上游限流会以 HTTP 400 + 业务码 4011 回来（文案 "requests have exceeded the rate limit"）。
 * 若归到 CLIENT，网关会 ABORT_IMMEDIATELY：不重试、不换号、不切供应商，
 * 用户只能看到一句报错 —— 要把限流判成 SOFT_RATE。
 */
class AutoClawClassifyTest {

    private val provider = AutoClawProvider()

    @Test
    fun `HTTP 400 带业务码 4011 判为限流而不是客户端错误`() {
        val body = """{"code":4011,"message":"We're sorry, your requests have exceeded the rate limit. Please wait and try again later."}"""
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(400, body).kind)
    }

    @Test
    fun `业务码缺失时按限流文案兜底`() {
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(400, """{"msg":"requests have exceeded the rate limit"}""").kind)
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(400, """{"msg":"请求过于频繁"}""").kind)
    }

    @Test
    fun `普通 400 仍是客户端错误`() {
        assertEquals(ErrorKind.CLIENT, provider.classify(400, """{"code":4001,"message":"invalid param"}""").kind)
        // 原有分类不受影响
        assertEquals(ErrorKind.SESSION_DEAD, provider.classify(401, "").kind)
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(429, "").kind)
        assertEquals(ErrorKind.SERVER, provider.classify(500, "").kind)
    }
}
