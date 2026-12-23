package dev.aigw.core.provider.marvis

import com.google.gson.JsonObject
import dev.aigw.core.failover.AccountCooldownTracker
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.ProviderAccount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Marvis 4100404 风控：账号冷却 + 换设备指纹（2026-12-22）。 */
class MarvisRiskCooldownTest {

    @Test
    fun `4100404 归类为 SOFT_RATE 并带 60 秒账号冷却`() {
        val p = MarvisProvider()
        val e = p.classify(200, """{"error":{"code":"4100404","message":"请求被风控拦截"}}""")
        assertEquals(ErrorKind.SOFT_RATE, e.kind)
        assertEquals(MarvisConstants.RISK_COOLDOWN_MS, e.accountCooldownMs)
        assertTrue(e.accountCooldownMs > 0)
    }

    @Test
    fun `其它错误不带账号冷却`() {
        val p = MarvisProvider()
        assertEquals(0L, p.classify(500, "oops").accountCooldownMs)
        assertEquals(0L, p.classify(401, "4100403 登录态过期").accountCooldownMs)
    }

    @Test
    fun `换设备指纹 epoch+1 且清掉 qimei36`() {
        val p = MarvisProvider()
        val acc = MarvisAccount(
            openid = "oid", accessToken = "a", refreshToken = "r", expiresAt = 1L,
            loginType = MarvisConstants.LoginType.QQ, guid = "guid-1", epoch = 0, qimei36 = "x".repeat(36),
        )
        val next = p.rotateDevice(acc.toJson())
        assertTrue(next != null)
        val parsed = MarvisAccount.parse(next!!)!!
        assertEquals(1, parsed.epoch)
        assertEquals("", parsed.qimei36, "换设备必须丢掉旧指纹，否则还是老设备")
        assertEquals("guid-1", parsed.guid, "guid 保留（登录态绑在它上面）")
    }

    @Test
    fun `performAction 换设备写回 secret`() {
        val p = MarvisProvider()
        val acc = MarvisAccount(
            openid = "oid", accessToken = "a", refreshToken = "r", expiresAt = 1L,
            loginType = MarvisConstants.LoginType.QQ, guid = "g", epoch = 2,
        )
        val res = p.performAction(
            ProviderAccount("marvis", "mv_1", "n", acc.toJson()),
            MarvisConstants.ACTION_ROTATE_DEVICE,
            JsonObject(),
        )
        assertTrue(res.ok)
        assertTrue(res.message.contains("第 3 台设备"))
    }

    @Test
    fun `账号冷却到期自动消失且不覆盖更长冷却`() {
        var now = 1_000L
        val t = AccountCooldownTracker({ now })
        t.markCooling("marvis", "u1", 60_000)
        assertTrue(t.isCooling("marvis", "u1"))
        assertEquals(60_000, t.remainingMs("marvis", "u1"))
        // 短冷却不覆盖剩余较长冷却
        t.markCooling("marvis", "u1", 5_000)
        assertEquals(60_000, t.remainingMs("marvis", "u1"))
        now += 60_001
        assertFalse(t.isCooling("marvis", "u1"))
        // 成功后清除
        t.markCooling("marvis", "u2", 60_000)
        t.clear("marvis", "u2")
        assertFalse(t.isCooling("marvis", "u2"))
    }
}
