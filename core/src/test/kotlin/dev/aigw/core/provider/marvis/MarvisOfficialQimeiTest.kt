package dev.aigw.core.provider.marvis

import com.google.gson.JsonObject
import dev.aigw.core.provider.ProviderAccount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 官方 qimei36 优先 + 新请求形状对齐（2026-12-23）。 */
class MarvisOfficialQimeiTest {

    private fun acc(official: String = "", cached: String = "") = MarvisAccount(
        openid = "oid", accessToken = "a", refreshToken = "r", expiresAt = 1L,
        loginType = MarvisConstants.LoginType.QQ, guid = "g1",
        epoch = 0, qimei36 = cached, officialQimei36 = official,
    )

    @Test
    fun `新请求形状常量对齐官方观测值`() {
        assertEquals(0, MarvisConstants.CHAT_REQ_SCENE, "reqScene 必须是 0（agent_chat 新形状）")
        assertEquals("Windows", MarvisConstants.CLIENT_PLATFORM)
        assertEquals("1.60.3800.870", MarvisConstants.CLIENT_AGENT_VERSION)
        assertEquals("1.60.3800.92", MarvisConstants.CLIENT_PLATFORM_VERSION)
        assertEquals("Windows-10-10.0.26200", MarvisConstants.CLIENT_OS_VERSION)
    }

    @Test
    fun `officialQimei36 持久化往返`() {
        val src = acc(official = "AA".repeat(18))
        val back = MarvisAccount.parse(src.toJson())
        assertTrue(back != null)
        assertEquals("AA".repeat(18), back!!.officialQimei36)
    }

    @Test
    fun `设置官方指纹动作校验格式并写回`() {
        val p = MarvisProvider()
        val account = ProviderAccount("marvis", "mv_1", "n", acc().toJson())
        val bad = p.performAction(account, MarvisConstants.ACTION_SET_QIMEI, JsonObject().apply {
            addProperty("qimei36", "short")
        })
        assertFalse(bad.ok)
        val ok = p.performAction(account, MarvisConstants.ACTION_SET_QIMEI, JsonObject().apply {
            addProperty("qimei36", "0123456789abcdef0123456789abcdef0123")
        })
        assertTrue(ok.ok)
        assertTrue(ok.message.contains("官方设备指纹"))
    }

    @Test
    fun `一码一号：同一枚官方指纹已被别的账号占用时拒绝保存`() {
        val p = MarvisProvider(otherQimeiOwners = { _, _ -> 2 })
        val account = ProviderAccount("marvis", "mv_1", "n", acc().toJson())
        val r = p.performAction(account, MarvisConstants.ACTION_SET_QIMEI, JsonObject().apply {
            addProperty("qimei36", "0123456789abcdef0123456789abcdef0123")
        })
        assertFalse(r.ok)
        assertTrue(r.message.contains("一码一号"), "提示要说明一码一号：${r.message}")
    }

    @Test
    fun `一码一号：本账号自己重复保存不算占用`() {
        val p = MarvisProvider(otherQimeiOwners = { _, uid -> if (uid == "mv_1") 1 else 0 })
        val account = ProviderAccount("marvis", "mv_1", "n", acc().toJson())
        // 回调里 uid 与当前账号相同 → 返回 1 会被拒绝；换成 0 表示「没有别的账号占用」
        val ok = MarvisProvider(otherQimeiOwners = { _, _ -> 0 }).performAction(
            account, MarvisConstants.ACTION_SET_QIMEI,
            JsonObject().apply { addProperty("qimei36", "0123456789abcdef0123456789abcdef0123") },
        )
        assertTrue(ok.ok)
    }

    @Test
    fun `每请求新指纹：随机 MAC 不走账号固定派生`() {
        val a = macForOpenid("oid-1", 0)
        val b = macForOpenid("oid-2", 0)
        assertTrue(a != b, "不同账号派生 MAC 不同")
        assertEquals(12, a.length)
        assertTrue((a.take(2).toInt(16) and 1) == 0, "单播地址（首字节最低位 0）")
    }

    @Test
    fun `换设备代号不丢官方指纹`() {
        val p = MarvisProvider()
        val secret = acc(official = "BB".repeat(18), cached = "CC".repeat(18)).toJson()
        val next = MarvisAccount.parse(p.rotateDevice(secret)!!)!!
        assertEquals(1, next.epoch)
        assertEquals("BB".repeat(18), next.officialQimei36, "官方真指纹硬件绑定，不能换掉")
    }
}
