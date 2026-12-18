package dev.aigw.core.provider.autoclaw

import dev.aigw.core.provider.ProviderCapability
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 2026-12 新版签到 / 活动协议的常量与判定。
 *
 * 依据 GitHub 最新参考实现（ProvidersPlugin/Agent2Providers wasm/autoclaw/src/checkin_card.rs
 * + promotion.rs、magpie-community/plugins packages/autoclaw/index.mjs、techysy/CreditDaddy
 * src/autoclawClient.js，2026-12-18 实测旧 task-list/task-complete 两 host 全部 404）。
 */
class AutoClawCheckinTest {

    @Test
    fun `新端点常量与 2-x 指纹头取值正确`() {
        assertEquals("/asset-operation/api/v1/checkin/card", AutoClawConstants.PATH_CHECKIN_CARD)
        assertEquals("/asset-operation/api/v1/checkin/claim", AutoClawConstants.PATH_CHECKIN_CLAIM)
        assertEquals("2.6.0", AutoClawConstants.CARD_VERSION)
        assertEquals("2.2.0", AutoClawConstants.ACTIVE_VERSION)
        assertTrue(AutoClawConstants.PATH_LEDGERS_STD.contains("flow_direction=income"))
        assertTrue(AutoClawConstants.PATH_IDENTITY_TASKS.contains("identity-tasks"))
    }

    @Test
    fun `签到卡片拒绝码齐全`() {
        assertEquals(650301L, AutoClawConstants.CODE_CHECKIN_NOT_ELIGIBLE)
        assertEquals(650302L, AutoClawConstants.CODE_CHECKIN_PROCESSING)
        assertEquals(650303L, AutoClawConstants.CODE_CHECKIN_IDENTITY_UNAVAILABLE)
        assertEquals(650304L, AutoClawConstants.CODE_CHECKIN_ALREADY_CLAIMED)
    }

    @Test
    fun `provider 仍声明 CHECKIN 能力`() {
        val p = AutoClawProvider()
        assertTrue(ProviderCapability.CHECKIN in p.capabilities)
    }
}
