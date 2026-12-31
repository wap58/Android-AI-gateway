package dev.aigw.core.provider.codebuddy

import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.provider.ProviderAccount
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * WorkBuddy 对话开关（`chatEnabled`）：
 * 2026-12-31 用户要求 —— 国内版对话一对话就被上游 401 吊销（图灵盾风控），
 * 先把对话默认关掉，只保留签到 / 任务 / 额度查询。
 */
class CodeBuddyChatToggleTest {

    @Test
    fun `默认关掉对话（不传 chatEnabledProvider 时 chatEnabled 为 false）`() {
        val provider = CodeBuddyProvider(region = { CodeBuddyProvider.REGION_CN })
        assertFalse(provider.chatEnabled(), "WorkBuddy 对话应默认关闭")
    }

    @Test
    fun `开关打开时 chatEnabled 为 true`() {
        val on = CodeBuddyProvider(
            region = { CodeBuddyProvider.REGION_CN },
            chatEnabledProvider = { true },
        )
        assertTrue(on.chatEnabled())
    }

    @Test
    fun `关闭对话不影响签到与任务能力声明`() {
        val provider = CodeBuddyProvider(region = { CodeBuddyProvider.REGION_CN })
        assertTrue(
            dev.aigw.core.provider.ProviderCapability.CHECKIN in provider.capabilities,
            "关闭对话后签到能力必须仍在",
        )
        assertTrue(
            dev.aigw.core.provider.ProviderCapability.TASKS in provider.capabilities,
            "关闭对话后「一键任务」能力必须仍在",
        )
        assertTrue(
            dev.aigw.core.provider.ProviderCapability.CREDIT_REFRESH in provider.capabilities,
            "关闭对话后额度刷新必须仍在",
        )
    }

    @Suppress("unused")
    private fun unused(store: InMemoryKeyValueStore, account: ProviderAccount) = Unit
}
