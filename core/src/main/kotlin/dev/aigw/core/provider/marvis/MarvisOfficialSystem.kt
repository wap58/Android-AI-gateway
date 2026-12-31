package dev.aigw.core.provider.marvis

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.aigw.core.util.str

/**
 * 官方 Marvis（Windows 客户端）system prompt 的前 3529 字（2026-12-29 抓包，取自
 * try2223/magpie-marvis-2api `src/marvis/official-system.mjs` 的 OFFICIAL_SYSTEM_FALLBACK）。
 *
 * 上游自 2026-12-28 起对「非空且非官方模板开头」的 system 返回 403 4100406。
 * 实测（12-31）：这段**逐字原样**放在 system 开头才过（改一个字就 403）。
 *
 * ⚠ 该模板自带 Marvis 身份与拒绝话术，会覆盖调用方人格 —— 仅作 403 兜底，**默认关**
 *   （选项 `officialSystem`）。
 */
internal object MarvisOfficialSystem {

    private const val RESOURCE = "/marvis_official_system.txt"

    @Volatile
    private var cached: String? = null

    fun text(): String {
        cached?.let { return it }
        val loaded = runCatching {
            MarvisOfficialSystem::class.java.getResourceAsStream(RESOURCE)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?.takeIf { it.isNotBlank() }
        }.getOrNull().orEmpty()
        cached = loaded
        return loaded
    }

    /**
     * 把请求体改成「system = 官方模板 + 原 system 内容」。
     *
     * - messages 里已有 system/developer → 改它们的内容；
     * - 没有 → 在最前面插一条 system（官方模板 + 原 system 内容）；
     * - 顶层 instructions / system（Responses / Anthropic 形状）也一并改成官方模板前缀。
     * 模板读不到时返回 null（调用方按失败继续）。
     */
    fun apply(root: JsonObject): JsonObject? {
        val official = text()
        if (official.isEmpty()) return null
        val out = JsonObject()
        root.entrySet().forEach { (k, v) -> out.add(k, v) }

        val messages = root.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray
        var replaced = false
        if (messages != null) {
            val newMsgs = JsonArray()
            for (el in messages) {
                val m = el.takeIf { it.isJsonObject }?.asJsonObject
                val role = m?.str("role")
                if (m != null && (role == "system" || role == "developer")) {
                    val old = MarvisFirstLineGuard.textOfContent(m.get("content")).trim()
                    val merged = if (old.isEmpty()) official else official + "\n\n" + old
                    m.addProperty("content", merged)
                    replaced = true
                }
                newMsgs.add(el)
            }
            if (!replaced) {
                val sys = JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", official)
                }
                val withSys = JsonArray().apply { add(sys); addAll(newMsgs) }
                out.add("messages", withSys)
            } else {
                out.add("messages", newMsgs)
            }
        } else {
            val sys = JsonObject().apply {
                addProperty("role", "system")
                addProperty("content", official)
            }
            out.add("messages", JsonArray().apply { add(sys) })
        }
        for (key in listOf("instructions", "system")) {
            val el = out.get(key) ?: continue
            if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                val old = el.asString
                out.addProperty(key, if (old.isBlank()) official else official + "\n\n" + old)
            }
        }
        return out
    }
}
