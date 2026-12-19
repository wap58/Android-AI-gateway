package dev.aigw.app.ui.providers

import java.util.concurrent.ConcurrentHashMap
import dev.aigw.app.ui.providers.agnes.AgnesUi
import dev.aigw.app.ui.providers.antigravity.AntigravityUi
import dev.aigw.app.ui.providers.codebuddy.CodeBuddyUi
import dev.aigw.app.ui.providers.custom.CustomUi
import dev.aigw.app.ui.providers.loomy.LoomyUi
import dev.aigw.app.ui.providers.doubaowork.DoubaoWorkUi
import dev.aigw.app.ui.providers.lingxi.LingxiUi
import dev.aigw.app.ui.providers.autoclaw.AutoClawUi
import dev.aigw.app.ui.providers.qoder.QoderUi
import dev.aigw.app.ui.providers.raccoon.RaccoonUi
import dev.aigw.app.ui.providers.marvis.MarvisUi
import dev.aigw.app.ui.providers.trae.TraeUi

/**
 * 供应商 UI 组件的登记处。
 *
 * 新增一个供应商 = 新增一个 `ProviderUi` 实现 + 在这里加一行。
 * 页面只按 `providerId` 取组件，不认识任何具体供应商。
 */
object ProviderUiRegistry {

    private val builtin: Map<String, ProviderUi> = listOf(
        TraeUi,
        AgnesUi,
        LoomyUi,
        CodeBuddyUi,
        AntigravityUi,
        RaccoonUi,
        LingxiUi,
        DoubaoWorkUi,
        MarvisUi,
        QoderUi,
        AutoClawUi("autoclaw"),
    ).associateBy { it.id }

    private val customCache = ConcurrentHashMap<String, ProviderUi>()

    fun of(providerId: String): ProviderUi? = when {
        builtin.containsKey(providerId) -> builtin[providerId]
        // 每个自定义供应商一个实例：组件需要知道自己绑定的 providerId，缓存实例避免重复创建导致 Compose 无法跳过重组
        providerId.startsWith(CUSTOM_PREFIX) -> customCache.computeIfAbsent(providerId) { CustomUi(it) }
        else -> null
    }

    fun require(providerId: String): ProviderUi =
        of(providerId) ?: error("没有为供应商 $providerId 注册 UI 组件")

    const val CUSTOM_PREFIX = "custom:"
}
