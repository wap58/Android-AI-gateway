package dev.aigw.core.gateway

import dev.aigw.core.InMemoryKeyValueStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 暴露前安全闸 + 开关互斥（2026-12-20 用户定）：
 * - 仅本机（exposeLan=false 且未开穿透）无需 API Key；
 * - 「监听局域网」与「无 Key 调用」天生互斥：开局域网 → 联动关无 Key；开无 Key → 联动关局域网；
 * - 开局域网/公网穿透前必须已设置 API Key，否则拒绝（保持仅本机）；
 * - 局域网地址只在 exposeLan 开启时才给出。
 */
class ExposureGuardTest {

    private fun engine(): GatewayEngine = GatewayEngine(InMemoryKeyValueStore(), registerBuiltins = false)

    @Test
    fun `仅本机无需 Key`() {
        val e = engine()
        assertNull(e.exposureGuardReason())
    }

    @Test
    fun `开监听局域网且没设 Key 被拒`() {
        val e = engine()
        val applied = e.updateSettings(e.settings().copy(exposeLan = true, allowNoKey = false, apiKey = ""))
        assertEquals(false, applied.exposeLan)
        assertEquals(false, e.settings().exposeLan)
        assertTrue(e.exposureGuardReason(exposeLan = true)!!.contains("API Key"))
    }

    @Test
    fun `开监听局域网时联动关闭无 Key 调用`() {
        val e = engine()
        e.updateSettings(e.settings().copy(apiKey = "secret", allowNoKey = true))
        val applied = e.updateSettings(e.settings().copy(exposeLan = true))
        assertEquals(true, applied.exposeLan)
        assertEquals(false, applied.allowNoKey)
    }

    @Test
    fun `打开无 Key 调用时联动关闭局域网监听`() {
        val e = engine()
        e.updateSettings(e.settings().copy(apiKey = "secret", allowNoKey = false, exposeLan = true))
        assertEquals(true, e.settings().exposeLan)
        val applied = e.updateSettings(e.settings().copy(allowNoKey = true))
        assertEquals(false, applied.exposeLan)
        assertEquals(true, applied.allowNoKey)
        assertEquals(true, e.exposureGuardReason().let { it == null })
        assertTrue(e.exposureGuardReason(exposeLan = true)!!.contains("无 Key 调用"))
    }

    @Test
    fun `关闭无 Key 且设 Key 后可监听局域网`() {
        val e = engine()
        e.updateSettings(e.settings().copy(exposeLan = true, allowNoKey = false, apiKey = "secret"))
        assertEquals(true, e.settings().exposeLan)
        assertNull(e.exposureGuardReason())
    }

    @Test
    fun `局域网地址只在开启监听局域网时返回`() {
        val e = GatewayEngine(
            InMemoryKeyValueStore(),
            registerBuiltins = false,
            lanAddressProvider = { listOf("192.168.3.30") },
        )
        assertEquals(emptyList(), e.lanUrls())
        e.updateSettings(e.settings().copy(apiKey = "k", exposeLan = true, allowNoKey = false))
        assertEquals(listOf("http://192.168.3.30:${e.settings().port}/v1"), e.lanUrls())
    }

    @Test
    fun `无 Key 状态下开穿透被拒`() {
        val e = engine()
        // 默认 allowNoKey=true、apiKey 空
        e.updateI996Settings(e.i996Settings().copy(enabled = true, token = "t"))
        assertEquals(false, e.i996Settings().enabled)
    }

    @Test
    fun `设 Key 并关无 Key 后开穿透成功`() {
        val e = engine()
        e.updateSettings(e.settings().copy(apiKey = "secret", allowNoKey = false))
        e.updateI996Settings(e.i996Settings().copy(enabled = true, token = "t"))
        assertEquals(true, e.i996Settings().enabled)
        assertNull(e.exposureGuardReason(i996Enabled = true))
    }

    @Test
    fun `打开无 Key 调用会断开正在开的公网穿透`() {
        val e = engine()
        e.updateSettings(e.settings().copy(apiKey = "secret", allowNoKey = false))
        e.updateI996Settings(e.i996Settings().copy(enabled = true, token = "t"))
        assertEquals(true, e.i996Settings().enabled)
        e.updateSettings(e.settings().copy(allowNoKey = true))
        assertEquals(false, e.i996Settings().enabled)
    }

    @Test
    fun `清空 Key 会断开正在开的公网穿透`() {
        val e = engine()
        e.updateSettings(e.settings().copy(apiKey = "secret", allowNoKey = false))
        e.updateI996Settings(e.i996Settings().copy(enabled = true, token = "t"))
        e.updateSettings(e.settings().copy(apiKey = ""))
        assertEquals(false, e.i996Settings().enabled)
    }
}
