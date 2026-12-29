package dev.aigw.core.failover

import dev.aigw.core.store.FileKeyValueStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 账号级风控暂停（Marvis 4100404）：退避 10/20/40/80/120 分钟、落盘、成功清零、各账号互不连坐。 */
class RiskPauseTrackerTest {
    private fun newStore() = FileKeyValueStore(Files.createTempDirectory("rp").toFile())
    private val key = "marvis/Q177865119"

    @Test
    fun `首次命中暂停 10 分钟，之后按 20 40 80 120 退避`() {
        var now = 1_000_000L
        val t = RiskPauseTracker(newStore()) { now }
        assertEquals(10 * 60_000L, t.recordHit(key))
        assertEquals(10 * 60_000L, t.remainingMs(key))
        assertTrue(t.isPaused(key))
        now += 11 * 60_000L
        assertFalse(t.isPaused(key))
        assertEquals(20 * 60_000L, t.recordHit(key))
        now += 21 * 60_000L
        assertEquals(40 * 60_000L, t.recordHit(key))
        now += 41 * 60_000L
        assertEquals(80 * 60_000L, t.recordHit(key))
        now += 81 * 60_000L
        assertEquals(120 * 60_000L, t.recordHit(key))
        now += 121 * 60_000L
        assertEquals(120 * 60_000L, t.recordHit(key), "封顶 120 分钟")
    }

    @Test
    fun `成功清零轮次与暂停`() {
        var now = 1_000_000L
        val t = RiskPauseTracker(newStore()) { now }
        t.recordHit(key)
        t.recordHit(key)
        t.clear(key)
        assertFalse(t.isPaused(key))
        assertEquals(0, t.currentRound(key))
        assertEquals(10 * 60_000L, t.recordHit(key), "清零后回到第一档")
    }

    @Test
    fun `重启后仍保留暂停与轮次（落盘）`() {
        val store = newStore()
        var now = 1_000_000L
        val t1 = RiskPauseTracker(store) { now }
        t1.recordHit(key)
        t1.recordHit(key) // round 2
        val t2 = RiskPauseTracker(store) { now }
        assertTrue(t2.isPaused(key), "重启后仍在暂停")
        assertEquals(20 * 60_000L, t2.remainingMs(key))
    }

    @Test
    fun `暂停期内再次命中不叠加超长`() {
        var now = 1_000_000L
        val t = RiskPauseTracker(newStore()) { now }
        t.recordHit(key)
        val again = t.recordHit(key)
        assertEquals(20 * 60_000L, again, "并发下再次命中：取当前档而不是叠加")
    }

    @Test
    fun `一个账号被暂停不连坐另一个账号（一码一号关键约束）`() {
        var now = 1_000_000L
        val t = RiskPauseTracker(newStore()) { now }
        t.recordHit("marvis/AAA")
        assertTrue(t.isPaused("marvis/AAA"))
        assertFalse(t.isPaused("marvis/BBB"), "别的账号不受影响")
        val snap = t.snapshot()
        assertEquals(setOf("marvis/AAA"), snap.keys)
        assertEquals(10 * 60_000L, snap["marvis/AAA"])
    }

    @Test
    fun `recordExact 按精确时长暂停且不爬阶梯`() {
        var now = 1_000_000L
        val t = RiskPauseTracker(newStore()) { now }
        assertEquals(60_000L, t.recordExact("raccoon/u1", 60_000L))
        assertEquals(60_000L, t.remainingMs("raccoon/u1"))
        // 同一账号再来一次精确 60s：仍是 60s 不是 20 分钟
        assertEquals(60_000L, t.recordExact("raccoon/u1", 60_000L))
        // 4 小时
        assertEquals(4 * 3600_000L, t.recordExact("raccoon/u2", 4 * 3600_000L))
    }
}
