package dev.aigw.core.provider.doubaowork

/**
 * 豆包工作（Doubao Work / www.doubao.com 电脑版）—— 上游常量与内置模型表。
 *
 * 协议来源与对照实现：
 * - `niyouqianma/doubaowork2api`（Python，v1.0.0）`transport.py` / `protocol.py` / `catalog.py`
 * - `ProvidersPlugin/Agent2Providers` 的 `wasm/doubaowork`（Rust）
 *
 * ## 上游要点
 * 1. 对话：`POST https://www.doubao.com/chat/completion?<一长串 query>`，SSE（事件名
 *    `STREAM_MSG_NOTIFY` / `CHUNK_DELTA` / `FULL_MSG_NOTIFY` / `SSE_REPLY_END`）。
 * 2. 模型目录：`POST /alice/slot/action_bar_v3/brief_list`（要 `bot_id`，先 `/alice/user/launch` 拿）。
 * 3. 额度：`POST /alice/commerce/sale/subscription/quota/summary/`。
 * 4. 登录态：`sessionid` / `sessionid_ss` Cookie；`passport_csrf_token` 作 `x-tt-passport-csrf-token` 头。
 * 5. 设备标识：`device_id` / `web_id` / `fp=verify_<device_id>` / `tea_uuid=web_id`。
 */
internal object DoubaoWorkConstants {

    const val ID = "doubaowork"
    const val BASE = "https://www.doubao.com"

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/147.0.0.0 Safari/537.36 SamanthaDoubaoWork/2.36.11"

    /** 客户端版本（`pc_version` / `doubao_pc_version`）与 runtime 版本。 */
    const val PC_VERSION = "2.36.11"
    const val RUNTIME_VERSION = "3.45.3"
    const val APP_ID = "1044603"
    const val VERSION_CODE = "20800"

    // ------------------------------------------------------------------ 路径
    const val PATH_CHAT = "/chat/completion"
    const val PATH_LAUNCH = "/alice/user/launch"
    const val PATH_MODELS = "/alice/slot/action_bar_v3/brief_list"
    const val PATH_QUOTA = "/alice/commerce/sale/subscription/quota/summary/"
    const val PATH_OVERVIEW = "/alice/commerce/sale/subscription/overview/"
    const val PATH_CAMPAIGN_DETAIL = "/alice/ug/campaign/v3/detail/"
    const val PATH_CAMPAIGN_LIST = "/alice/ug/campaign/list/"
    const val PATH_CHECKIN = "/alice/ug/campaign/landing/checkin"
    const val PATH_CLAIM = "/alice/ug/campaign/item/reward/claim/"

    /** 默认 bot id（官方电脑版写死值；账号自己的 `assistant_bot_id` 优先）。 */
    const val DEFAULT_BOT_ID = "7338286299411103781"

    /** 默认模型（内置表第一项）。 */
    const val DEFAULT_MODEL = "person-deepseek-v4-1-flash-261017"

    /** 推理档位 → 上游 `reasoning_effort` 数字（3..7）。 */
    fun reasoningEffortOf(level: String): Int = when (level.trim().lowercase()) {
        "low" -> 3
        "medium" -> 4
        "high" -> 5
        "xhigh" -> 6
        "max" -> 7
        else -> 0
    }

    fun reasoningLevelOf(effort: Int): String = when (effort) {
        3 -> "low"
        4 -> "medium"
        5 -> "high"
        6 -> "xhigh"
        7 -> "max"
        else -> ""
    }

    /**
     * 内置模型表（对照 `doubaowork2api` 的 `MODEL_CATALOG`）。
     *
     * 上游官方目录会随账号变化；拉不到时用这份兜底（与灵犀不同：灵犀不兜底，
     * 但豆包的内置表是官方电脑版菜单实测的稳定值，且模型名本身就是上游键，
     * 兜底不会「选了下不去」）。
     */
    data class Spec(
        val id: String,
        val name: String,
        val upstreamKey: String,
        val price: String = "",
        val description: String = "",
        val contextWindow: Long = 0L,
        val reasoningLevels: List<String> = emptyList(),
        val defaultEffort: String = "",
        val memoryProfile: String = "",
        val imageInput: Boolean = false,
    )

    val BUILTIN_MODELS: List<Spec> = listOf(
        Spec(
            id = DEFAULT_MODEL, name = "DeepSeek V4.1 Flash", upstreamKey = DEFAULT_MODEL,
            price = "0.01x", description = "默认模型，豆包工作对话入口。",
            contextWindow = 300_000, reasoningLevels = listOf("low", "medium", "high", "xhigh", "max"),
            defaultEffort = "max", memoryProfile = "300k_230", imageInput = true,
        ),
        Spec(
            id = "seed-lite-7b", name = "豆包 2.1 Lite", upstreamKey = "seed-lite-7b",
            price = "0.01x", description = "轻量快速模型。", contextWindow = 256_000,
            reasoningLevels = listOf("low", "medium", "high"), defaultEffort = "high",
            memoryProfile = "256k", imageInput = true,
        ),
        Spec(
            id = "person-kimi-k3-1-pro-261111", name = "Kimi K3.1 Pro", upstreamKey = "person-kimi-k3-1-pro-261111",
            price = "0.95x", description = "长上下文推理。", contextWindow = 300_000,
            reasoningLevels = listOf("low", "medium", "high", "xhigh", "max"), defaultEffort = "max",
            memoryProfile = "300k_230", imageInput = true,
        ),
        Spec(
            id = "person-kimi-k3-1-pro-highspeed-261111", name = "Kimi K3.1 Pro 高速",
            upstreamKey = "person-kimi-k3-1-pro-highspeed-261111",
            price = "1.44x", description = "高吞吐版本。", contextWindow = 300_000,
            reasoningLevels = listOf("low", "medium", "high", "xhigh", "max"), defaultEffort = "max",
            memoryProfile = "300k_230", imageInput = true,
        ),
        Spec(
            id = "person-kimi-k3-261111", name = "Kimi K3", upstreamKey = "person-kimi-k3-261111",
            price = "1.48x", description = "Kimi K3 标准版。", contextWindow = 300_000,
            reasoningLevels = listOf("low", "medium", "high", "xhigh", "max"), defaultEffort = "max",
            memoryProfile = "300k_230", imageInput = true,
        ),
        Spec(
            id = "person-glm-5-3-261111", name = "GLM 5.3", upstreamKey = "person-glm-5-3-261111",
            price = "0.80x", description = "通用文本模型。", contextWindow = 300_000,
            reasoningLevels = listOf("low", "high", "max"), defaultEffort = "max",
            memoryProfile = "300k_230", imageInput = true,
        ),
        Spec(
            id = "person-glm-5-3-flash-261111", name = "GLM 5.3 Flash", upstreamKey = "person-glm-5-3-flash-261111",
            price = "0.08x", description = "低倍率快速模型。", contextWindow = 300_000,
            reasoningLevels = listOf("low", "high", "max"), defaultEffort = "max",
            memoryProfile = "300k_230", imageInput = true,
        ),
        Spec(
            id = "person-deepseek-v4-pro-ga-260813", name = "DeepSeek V4 Pro",
            upstreamKey = "person-deepseek-v4-pro-ga-260813",
            price = "0.46x", description = "DeepSeek V4 Pro 工作模式。", contextWindow = 300_000,
            reasoningLevels = listOf("low", "medium", "high", "xhigh", "max"), defaultEffort = "max",
            memoryProfile = "300k_230", imageInput = true,
        ),
    )

    /** 常用别名 → 规范 id（对照 `catalog.py` 的 `_ALIASES`）。 */
    val ALIASES: Map<String, String> = mapOf(
        "deepseek-v4.1-flash" to DEFAULT_MODEL,
        "deepseek-v4-1-flash" to DEFAULT_MODEL,
        "deepseek-v4.1-flash-261017" to DEFAULT_MODEL,
        "kimi-k3.1-pro" to "person-kimi-k3-1-pro-261111",
        "kimi-k3.1-pro-highspeed" to "person-kimi-k3-1-pro-highspeed-261111",
        "kimi-k3" to "person-kimi-k3-261111",
        "glm-5.3" to "person-glm-5-3-261111",
        "glm-5.3-flash" to "person-glm-5-3-flash-261111",
        "deepseek-v4-pro" to "person-deepseek-v4-pro-ga-260813",
    )

    fun normalizeModel(raw: String): String {
        val v = raw.trim().lowercase()
        return ALIASES[v] ?: v
    }
}
