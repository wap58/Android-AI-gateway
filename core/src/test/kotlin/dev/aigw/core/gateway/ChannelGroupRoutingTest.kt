package dev.aigw.core.gateway

import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChannelGroupSupport
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.UpstreamError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 同 provider 多分组（ChannelGroupSupport）：灵犀的「网页版」= lingxi-web 前缀，
 * 与账号池共用。
 */
class ChannelGroupRoutingTest {

    private inner class GroupedStub(override val id: String) : Provider, ChannelGroupSupport {
        override val displayName = "WPS 灵犀"
        override val authKind = AuthKind.NONE
        override fun listModels(account: ProviderAccount?) =
            ProviderModelCatalogView(listOf(ProviderModel("deepseek-v4.1-flash", "DeepSeek")), false, "")
        override fun resolveModel(requested: String) = requested
        override fun classify(status: Int, body: String) = UpstreamError(ErrorKind.CLIENT, body)
        override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall = throw UnsupportedOperationException()
        override fun channelGroups() = listOf("web" to "网页版")
        override fun listChannelModels(account: ProviderAccount?, channel: String) = listModels(account)
        override fun openChatInChannel(account: ProviderAccount, openAiBody: String, channel: String): ChatCall =
            throw UnsupportedOperationException()
    }

    @Test
    fun `频道分组在前缀里解析出 channel 且归到同一 provider`() {
        val engine = GatewayEngine(InMemoryKeyValueStore(), registerBuiltins = false)
        engine.registry.register(GroupedStub("lingxi"))
        engine.pool.upsert(ProviderAccount("lingxi", "u1", "号", "{}"))

        val route = engine.resolveRoute("lingxi-web/deepseek-v4.1-flash")
        assertNotNull(route)
        assertEquals("lingxi", route.providerId)
        assertEquals("deepseek-v4.1-flash", route.model)
        assertEquals("web", route.channel)

        val plain = engine.resolveRoute("lingxi/deepseek-v4.1-flash")
        assertNotNull(plain)
        assertEquals(null, plain.channel)
    }

    @Test
    fun `目录里出现 lingxi-web 分组条目`() {
        val engine = GatewayEngine(InMemoryKeyValueStore(), registerBuiltins = false)
        engine.registry.register(GroupedStub("lingxi"))
        engine.pool.upsert(ProviderAccount("lingxi", "u1", "号", "{}"))

        val models = engine.models().filter { it.providerId == "lingxi" }
        val prefixes = models.map { it.routePrefix }.distinct()
        assertTrue(prefixes.contains("lingxi"), "默认分组：$prefixes")
        assertTrue(prefixes.contains("lingxi-web"), "网页版分组：$prefixes")
        val web = models.first { it.routePrefix == "lingxi-web" }
        assertEquals("web", web.channel)
        assertTrue(web.providerName.contains("网页版"), "组标题应带网页版：${web.providerName}")
    }
}
