package dev.aigw.core.provider.doubao

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.store.KeyValueStore

/**
 * 豆包签到账号的本地存储。
 *
 * 豆包不是 provider（不能反代对话，见 [DoubaoCheckin] 的说明），所以它没有
 * `ProviderAccount`，也就没有账号池。这里单独存一份轻量记录：
 *
 *  - `uid`：豆包的 web_id / 用户标识（用于去重与展示）
 *  - `nickname`：展示名
 *  - `cookie`：登录态（含 sessionid）
 *  - `points`：最近一次读到的积分
 *  - `lastGrantedAt` / `lastMessage`：最近一次签到结果
 *
 * 为什么要单独存：任务中心的批量签到是按 provider 集合驱动的，
 * 豆包不在那套体系里；把它硬塞进账号池会让它出现在模型路由里。
 */
class DoubaoAccountStore(private val store: KeyValueStore) {

    /** 一条豆包签到账号。 */
    data class Entry(
        val uid: String,
        val nickname: String,
        val cookie: String,
        val points: Long = 0L,
        val lastGrantedAt: Long = 0L,
        val lastMessage: String = "",
    )

    @Synchronized
    fun all(): List<Entry> {
        val raw = store.read(KEY) ?: return emptyList()
        return runCatching {
            JsonParser.parseString(raw).asJsonArray.mapNotNull { el ->
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val uid = o.str("uid")
                val cookie = o.str("cookie")
                if (uid.isEmpty() || cookie.isEmpty()) return@mapNotNull null
                Entry(
                    uid = uid,
                    nickname = o.str("nickname"),
                    cookie = cookie,
                    points = o.longOrNull("points") ?: 0L,
                    lastGrantedAt = o.longOrNull("lastGrantedAt") ?: 0L,
                    lastMessage = o.str("lastMessage"),
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun upsert(entry: Entry) {
        val list = all().toMutableList()
        val idx = list.indexOfFirst { it.uid == entry.uid }
        if (idx >= 0) list[idx] = entry else list.add(entry)
        save(list)
    }

    @Synchronized
    fun updateResult(uid: String, points: Long, message: String, grantedAt: Long) {
        val list = all().toMutableList()
        val idx = list.indexOfFirst { it.uid == uid }
        if (idx < 0) return
        list[idx] = list[idx].copy(
            points = if (points > 0) points else list[idx].points,
            lastMessage = message,
            lastGrantedAt = grantedAt,
        )
        save(list)
    }

    @Synchronized
    fun remove(uid: String) {
        save(all().filterNot { it.uid == uid })
    }

    private fun save(list: List<Entry>) {
        val arr = JsonArray()
        list.forEach { e ->
            arr.add(JsonObject().apply {
                addProperty("uid", e.uid)
                addProperty("nickname", e.nickname)
                addProperty("cookie", e.cookie)
                addProperty("points", e.points)
                addProperty("lastGrantedAt", e.lastGrantedAt)
                addProperty("lastMessage", e.lastMessage)
            })
        }
        store.write(KEY, arr.toString())
    }

    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

    private fun JsonObject.longOrNull(key: String): Long? =
        get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() }

    companion object {
        /** 独立键，与 provider 账号池完全隔离。 */
        const val KEY = "doubao/checkin/accounts"
    }
}
