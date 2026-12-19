package dev.aigw.core.failover

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ConcurrencyGateTest {

    @Test
    fun `maxGlobal 为 0 时释放不得让全局计数变负`() {
        val gate = ConcurrencyGate { ConcurrencyConfig(maxPerAccount = 1, maxGlobal = 0) }
        val h = gate.tryAcquire("p/u1")!!
        assertEquals(0, gate.inFlightGlobal(), "global 未启用时不应计数")
        assertEquals(1, gate.inFlightOf("p/u1"))
        h.release()
        assertEquals(0, gate.inFlightGlobal(), "释放后也不能变负")
        assertEquals(0, gate.inFlightOf("p/u1"))
    }
}
