package dev.aigw.core.provider.marvis

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Marvis 提前续期窗口：微信 access_token 仅约 2 小时，QQ 30 天（2026-12-21 掉线修复）。 */
class MarvisKeepAliveTest {

    @Test
    fun `微信提前续期窗口 30 分钟，QQ 3 天`() {
        val p = MarvisProvider()
        assertEquals(90 * 60 * 1000L, p.keepAliveWindowMs(MarvisConstants.LoginType.WECHAT))
        assertEquals(3 * 24 * 60 * 60 * 1000L, p.keepAliveWindowMs(MarvisConstants.LoginType.QQ))
        assertTrue(
            p.keepAliveWindowMs(MarvisConstants.LoginType.WECHAT) <
                MarvisAuth.expiresAtOfJson(null, MarvisConstants.LoginType.WECHAT, 0L),
            "微信窗口必须小于它的 2 小时有效期",
        )
        // 窗口必须大于引擎保鲜 tick（60 分钟），否则会「这次不算临期、下次已过期」而漏刷
        assertTrue(
            p.keepAliveWindowMs(MarvisConstants.LoginType.WECHAT) > 60 * 60 * 1000L,
            "窗口必须大于引擎保鲜 tick（60 分钟），否则过期前漏刷一次就直接掉线",
        )
    }

    @Test
    fun `微信 fallback TTL 只有 2 小时（这就是一天一掉的根因）`() {
        val now = 1_000_000L
        val expires = MarvisAuth.expiresAtOfJson(null, MarvisConstants.LoginType.WECHAT, now)
        assertEquals(now + 2 * 60 * 60 * 1000L, expires)
        val qq = MarvisAuth.expiresAtOfJson(null, MarvisConstants.LoginType.QQ, now)
        assertEquals(now + 30L * 24 * 60 * 60 * 1000L, qq)
    }
}
