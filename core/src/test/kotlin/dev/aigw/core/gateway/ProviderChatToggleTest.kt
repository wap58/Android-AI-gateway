package dev.aigw.core.gateway

import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.UpstreamError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 供应商「对话开关」（`Provider.chatEnabled()`）对模型列表与路由的影响。
 *
 * 2026-12-19：豆包工作的对话反代不稳定，用户要求给它单独一个「对话反代」开关（默认关）：
 * 关了之后模型列表不出现豆包模型、也不能对话；签到与额度查询照常。
 */
class ProviderChatToggleTest {

    private class ToggleProvider(
        override val id: String,
        var chatOn: Boolean,
        private val models: List<ProviderModel> = listOf(ProviderModel("m1", "m1")),
    ) : Provider {
        override val displayName = id
        override val authKind = AuthKind.NONE
        override fun chatEnabled(): Boolean = chatOn
        override fun resolveModel(requested: String) = requested
        override fun classify(status: Int, body: String) = UpstreamError(ErrorKind.SERVER, body)
        override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall = FailedChatCall(500, "{}")
        override fun listModels(account: ProviderAccount?) = ProviderModelCatalogView(models, false, "")
    }

    private fun engineWith(vararg providers: Provider): GatewayEngine {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        for (provider in providers) engine.registry.register(provider)
        return engine
    }

    private fun addAccount(engine: GatewayEngine, providerId: String) {
        engine.pool.upsert(ProviderAccount(providerId, "u1", "u1", secret = "{}"))
    }

    @Test
    fun `对话开关关闭时模型列表不出现该供应商`() {
        val p = ToggleProvider("dbx", chatOn = false)
        val engine = engineWith(p)
        addAccount(engine, "dbx")
        val ids = engine.models().map { it.fullId }
        assertTrue(ids.none { it.startsWith("dbx/") }, "关闭对话的供应商不应出模型：$ids")
    }

    @Test
    fun `对话开关打开时模型列表恢复`() {
        val p = ToggleProvider("dbx", chatOn = true)
        val engine = engineWith(p)
        addAccount(engine, "dbx")
        val ids = engine.models().map { it.fullId }
        assertTrue(ids.any { it == "dbx/m1" }, "打开后应出现：$ids")
    }

    @Test
    fun `对话开关关闭时带前缀的模型名不走路由`() {
        val p = ToggleProvider("dbx", chatOn = false)
        val engine = engineWith(p)
        addAccount(engine, "dbx")
        assertNull(engine.resolveRoute("dbx/m1"), "关闭对话不应解析出路由")
    }

    @Test
    fun `对话开关打开后路由恢复`() {
        val p = ToggleProvider("dbx", chatOn = true)
        val engine = engineWith(p)
        addAccount(engine, "dbx")
        val r = engine.resolveRoute("dbx/m1")
        assertEquals("dbx", r?.providerId)
        assertEquals("m1", r?.model)
    }

    @Test
    fun `对话开关关闭不影响其它供应商`() {
        val off = ToggleProvider("dbx", chatOn = false)
        val on = ToggleProvider("other", chatOn = true)
        val engine = engineWith(off, on)
        addAccount(engine, "dbx")
        addAccount(engine, "other")
        val ids = engine.models().map { it.fullId }
        assertTrue(ids.any { it.startsWith("other/") }, "其它供应商不受影响：$ids")
        assertTrue(ids.none { it.startsWith("dbx/") })
    }

    @Test
    fun `对话开关关闭时无前缀的可推导模型名不被改送别家`() {
        // 形如 doubaowork 模型名（person-…）被推导到关闭对话的供应商时，不回退去别家
        val off = ToggleProvider("doubaowork", chatOn = false)
        val other = ToggleProvider("codebuddy", chatOn = true)
        val engine = engineWith(off, other)
        addAccount(engine, "doubaowork")
        addAccount(engine, "codebuddy")
        assertNull(engine.resolveRoute("person-deepseek-v4-1-flash-261017"))
    }
}
