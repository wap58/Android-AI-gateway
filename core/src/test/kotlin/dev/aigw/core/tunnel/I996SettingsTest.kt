package dev.aigw.core.tunnel

import dev.aigw.core.InMemoryKeyValueStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** i996 配置读写与默认值。 */
class I996SettingsTest {

    @Test
    fun `默认值：关闭、无 token、端口跟随网关`() {
        val s = I996Settings()
        assertFalse(s.enabled)
        assertEquals("", s.token)
        assertEquals(0, s.localPort)
    }

    @Test
    fun `JSON 往返`() {
        val src = I996Settings(enabled = true, token = "abc123", localPort = 8877)
        val back = I996Settings.fromJson(src.toJson().toString())
        assertEquals(src, back)
    }

    @Test
    fun `空串与坏 JSON 回落默认`() {
        assertEquals(I996Settings(), I996Settings.fromJson(null))
        assertEquals(I996Settings(), I996Settings.fromJson(""))
        assertEquals(I996Settings(), I996Settings.fromJson("{bad"))
        assertEquals(I996Settings(), I996Settings.fromJson("[]"))
    }

    @Test
    fun `端口越界被夹回合法区间`() {
        assertEquals(0, I996Settings.fromJson("""{"localPort":-5}""").localPort)
        assertEquals(65535, I996Settings.fromJson("""{"localPort":99999}""").localPort)
    }

    @Test
    fun `store 读写`() {
        val store = InMemoryKeyValueStore()
        assertFalse(I996Settings.load(store).enabled)
        I996Settings(enabled = true, token = "t", localPort = 1234).let {
            store.write(I996Settings.STORE_KEY, it.toJson().toString())
        }
        val loaded = I996Settings.load(store)
        assertTrue(loaded.enabled)
        assertEquals("t", loaded.token)
        assertEquals(1234, loaded.localPort)
    }

    @Test
    fun `Status 判定连接态`() {
        assertFalse(I996Tunnel.Status(I996Tunnel.Phase.STOPPED).active)
        assertTrue(I996Tunnel.Status(I996Tunnel.Phase.CONNECTING).active)
        assertTrue(I996Tunnel.Status(I996Tunnel.Phase.CONNECTED).connected)
        assertFalse(I996Tunnel.Status(I996Tunnel.Phase.FAILED).active)
    }
}
