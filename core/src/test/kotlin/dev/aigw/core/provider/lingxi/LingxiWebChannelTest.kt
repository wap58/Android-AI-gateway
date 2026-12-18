package dev.aigw.core.provider.lingxi

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 灵犀「网页版」分组（lingxi-web）：
 * 上游网页 aigc 平面选哪个模型都一样 → 对外只给一个固定模型 `free`。
 */
class LingxiWebChannelTest {

    private val provider = LingxiProvider()

    @Test
    fun `网页版分组只有一个固定模型 free`() {
        val view = provider.listChannelModels(null, LingxiProvider.CHANNEL_WEB)
        assertEquals(1, view.models.size, "网页版只应有一个模型")
        assertEquals("free", view.models[0].id)
        assertEquals("free", view.models[0].name)
        assertEquals("", view.error)
    }

    @Test
    fun `频道分组名是网页版（不再是0智点字样）`() {
        val groups = provider.channelGroups()
        assertEquals(1, groups.size)
        assertEquals("web", groups[0].first)
        assertEquals("网页版", groups[0].second)
        assertTrue(!groups[0].second.contains("智点"), "文案不应再出现「智点」")
    }
}
