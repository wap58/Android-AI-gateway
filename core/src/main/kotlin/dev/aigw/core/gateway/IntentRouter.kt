package dev.aigw.core.gateway

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 意图路由（按意图自动选模型）。
 *
 * 客户端只写 `auto`（[AUTO_MODEL_ID]）：网关先拿一个便宜的「分类器模型」把这轮的意图
 * 归到 [intents] 里的某一类，再把模型名改写成该类映射的目标模型，走既有 Route / 选号 / Failover。
 *
 * 设计取舍：
 * 1. **分类只是改写模型名**：不新增调度分支，故障转移、模型冷却、并发闸门、日志全都复用现成的。
 * 2. **失败就兜底**：分类器超时/报错/输出不认识 → 直接用 [fallbackModel]（空则原样走 auto）。
 *    分类是为了省钱/提速，绝不能因为分类器挂了把请求弄失败。
 * 3. **分类器不能是自带提示词桥/会话约束的供应商**：那是配置问题，由 UI 提示，不在代码里硬拦。
 * 4. 只认本轮**最后一条 user 文本**（与「图片只看最后一条 user」同一口径）：历史里的意图不该污染本轮。
 */
data class IntentRouterSettings(
    /** 总开关。关闭时 `auto` 不做分类（按普通模型名处理）。 */
    val enabled: Boolean = false,
    /** 分类器模型（`provider/model` 形式，如 `trae/deepseek-v4.1-flash`）。空则无法分类，走兜底。 */
    val classifierModel: String = "",
    /** 意图 → 目标模型（`provider/model` 或裸模型名）。键是意图名，值是目标模型。 */
    val intents: Map<String, String> = emptyMap(),
    /** 分类失败/没命中时的兜底模型；空表示退回 `auto` 原名（由 resolveRoute 的默认逻辑接住）。 */
    val fallbackModel: String = "",
) {
    val isActive: Boolean get() = enabled && intents.isNotEmpty()

    /** 给分类器的意图清单（去空、稳定顺序）。 */
    fun intentNames(): List<String> = intents.keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("enabled", enabled)
        addProperty("classifierModel", classifierModel)
        add("intents", JsonObject().apply { intents.forEach { (k, v) -> addProperty(k, v) } })
        addProperty("fallbackModel", fallbackModel)
    }

    companion object {
        const val STORE_KEY = "settings/intent_router.json"

        /** 客户端触发意图路由的虚拟模型名（`/v1/models` 也会列出它）。 */
        const val AUTO_MODEL_ID = "auto"

        fun fromJson(raw: String?): IntentRouterSettings {
            if (raw.isNullOrBlank()) return IntentRouterSettings()
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
                ?: return IntentRouterSettings()
            val intents = LinkedHashMap<String, String>()
            obj.get("intents")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (k, v) ->
                val key = k.trim()
                val value = runCatching { if (v.isJsonPrimitive) v.asString else "" }.getOrDefault("").trim()
                if (key.isNotEmpty() && value.isNotEmpty()) intents[key] = value
            }
            return IntentRouterSettings(
                enabled = obj.get("enabled")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                classifierModel = obj.get("classifierModel")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().trim(),
                intents = intents,
                fallbackModel = obj.get("fallbackModel")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty().trim(),
            )
        }
    }
}

/**
 * 意图路由的纯逻辑（不碰网络）：拼分类 prompt、解析分类结果、抽最后一条 user 文本。
 *
 * 抽出来是为了能单测——分类的准确率好坏全靠这些规则（归一化、别名、兜底）。
 */
object IntentRouting {

    /** 分类器提示词：只让它输出一个词（意图名），不解释。 */
    fun classifierPrompt(intentNames: List<String>, userText: String): String = buildString {
        append("你是意图分类器。把下面这条用户消息归到最合适的一类，只输出类别名，不要解释、不要加标点。\n")
        append("可选类别：").append(intentNames.joinToString(" / ")).append('\n')
        append("用户消息：\n")
        append(userText.take(2000))
    }

    /**
     * 从分类器输出里认出意图名。
     *
     * 输出常带 `class: coding`、`coding.`、反引号、大小写混写等噪声——都当成候选去匹配。
     * 匹配不上返回 null（调用方走兜底）。
     */
    fun parseIntent(output: String, intentNames: List<String>): String? {
        val text = output.trim().lowercase()
        if (text.isEmpty()) return null
        val cleaned = text.trim('`', '"', '\'', '.', '。', '*', ' ', '\n', '\r', '\t')
        if (cleaned in intentNames.map { it.lowercase() }) {
            return intentNames.first { it.equals(cleaned, ignoreCase = true) }
        }
        // 输出里夹了别的词：按「整词出现」认，长的优先（`code_review` 优先于 `code`）
        val byLength = intentNames.sortedByDescending { it.length }
        for (name in byLength) {
            val escaped = Regex.escape(name.lowercase())
            if (Regex("(^|[^a-z0-9_$])$escaped([^a-z0-9_$]|$)").containsMatchIn(text)) return name
        }
        return null
    }

    /** 取最后一条 user 消息的纯文本（字符串 content 或多模态 parts 的 text 段）。 */
    fun lastUserText(openAiBody: String): String {
        val obj = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull() ?: return ""
        val messages = obj.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray ?: return ""
        var found = ""
        for (element in messages) {
            val msg = runCatching { element.asJsonObject }.getOrNull() ?: continue
            val role = msg.get("role")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            if (role != "user") continue
            val content = msg.get("content") ?: continue
            found = when {
                content.isJsonPrimitive -> content.asString
                content.isJsonArray -> {
                    val sb = StringBuilder()
                    for (part in content.asJsonArray) {
                        val p = runCatching { part.asJsonObject }.getOrNull() ?: continue
                        if (p.get("type")?.takeIf { it.isJsonPrimitive }?.asString != "text") continue
                        p.get("text")?.takeIf { it.isJsonPrimitive }?.asString?.let { sb.append(it).append(' ') }
                    }
                    sb.toString().trim()
                }
                else -> ""
            }
        }
        return found
    }

    /**
     * 分类器上游响应（OpenAI `chat.completion` 或带 usage 的聚合 JSON）里取 content 文本。
     * 取不到返回空串——调用方据此走兜底。
     */
    fun chatContent(aggregatedBody: String): String {
        val obj = runCatching { JsonParser.parseString(aggregatedBody).asJsonObject }.getOrNull() ?: return ""
        val choices = obj.get("choices")?.takeIf { it.isJsonArray }?.asJsonArray ?: return ""
        val first = choices.firstOrNull()?.let { runCatching { it.asJsonObject }.getOrNull() } ?: return ""
        val message = first.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
        message?.get("content")?.takeIf { it.isJsonPrimitive }?.let { return it.asString }
        return first.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    }
}
