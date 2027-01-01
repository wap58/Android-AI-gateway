package dev.aigw.core.gateway

import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.provider.ProviderAccount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 会话粘性（2027-01-01）：同一个 (供应商, 模型) 连续请求应当一直落在同一个账号上，
 * 只有该账号被排除 / 冷却 / 停用 / 在途满时才会换号。
 *
 * 背景：选号原本按 priority → credits 挑，Marvis 三个号余额只差几千，
 * 每次额度刷新排名就翻转，于是一个对话来回换 3 个号。
 */
class StickyAccountSelectionTest {

    private fun engineWith3Accounts(): GatewayEngine {
        val engine = GatewayEngine(InMemoryKeyValueStore(), registerBuiltins = false)
        engine.pool.upsert(ProviderAccount("marvis", "u-a", "A", "{}"))
        engine.pool.upsert(ProviderAccount("marvis", "u-b", "B", "{}"))
        engine.pool.upsert(ProviderAccount("marvis", "u-c", "C", "{}"))
        return engine
    }

    @Test
    fun `没有粘性时按常规选号`() {
        val engine = engineWith3Accounts()
        assertNotNull(engine.pickAccount("marvis", emptySet(), null))
        assertNull(engine.stickyAccountOf("marvis", "m1"))
    }

    @Test
    fun `记住成功后 同模型继续用同一个号`() {
        val engine = engineWith3Accounts()
        engine.noteAccountSuccess("marvis", "m1", "u-a")
        repeat(5) {
            val picked = engine.pickAccount(
                "marvis", emptySet(), null,
                preferUid = engine.stickyAccountOf("marvis", "m1"),
            )
            assertEquals("u-a", picked?.uid)
        }
    }

    @Test
    fun `粘性号被排除时换下一个`() {
        val engine = engineWith3Accounts()
        engine.noteAccountSuccess("marvis", "m1", "u-a")
        val picked = engine.pickAccount("marvis", setOf("u-a"), null, preferUid = "u-a")
        assertNotNull(picked)
        assertNotEquals("u-a", picked!!.uid)
    }

    @Test
    fun `粘性号停用时换下一个`() {
        val engine = engineWith3Accounts()
        engine.noteAccountSuccess("marvis", "m1", "u-a")
        engine.pool.setEnabled("marvis", "u-a", false, "手动停用")
        val picked = engine.pickAccount("marvis", emptySet(), null, preferUid = "u-a")
        assertNotNull(picked)
        assertNotEquals("u-a", picked!!.uid)
    }

    @Test
    fun `粘性按 供应商 模型 分别记`() {
        val engine = engineWith3Accounts()
        engine.noteAccountSuccess("marvis", "m1", "u-a")
        engine.noteAccountSuccess("marvis", "m2", "u-b")
        assertEquals("u-a", engine.stickyAccountOf("marvis", "m1"))
        assertEquals("u-b", engine.stickyAccountOf("marvis", "m2"))
        engine.clearStickyAccount("marvis", "m1")
        assertNull(engine.stickyAccountOf("marvis", "m1"))
        assertEquals("u-b", engine.stickyAccountOf("marvis", "m2"))
    }

    @Test
    fun `清空整个供应商的粘性`() {
        val engine = engineWith3Accounts()
        engine.noteAccountSuccess("marvis", "m1", "u-a")
        engine.noteAccountSuccess("marvis", "m2", "u-b")
        engine.clearStickyAccount("marvis")
        assertNull(engine.stickyAccountOf("marvis", "m1"))
        assertNull(engine.stickyAccountOf("marvis", "m2"))
    }
}
