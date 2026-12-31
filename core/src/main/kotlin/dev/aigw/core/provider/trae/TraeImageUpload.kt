/*
 * Trae `create_agent_task` 的图片上传（三步）。
 *
 * 协议结论参考（仅行为结论，代码为重写）：
 *  - magpie-community/plugins 的 agentv3.mjs（uploadImage，MIT）；
 *  - 同一 issue #3118 里的说明：图片必须是上传后的 image_id，不是 image_url。
 */
package dev.aigw.core.provider.trae

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str
import java.net.HttpURLConnection
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32

/** 图片上传结果：成功给 image_id，失败给一句可读的原因。 */
class ImageUploadResult(val id: String, val error: String = "")

object TraeImageUpload {

    private const val CACHE_TTL_MS = 60 * 60 * 1000L
    private const val CACHE_MAX = 300

    /** 已上传的 (uid|sha256) → (image_id, at)。同一张图在工具续轮里反复出现，只传一次。 */
    private class Entry(val id: String, val at: Long)
    private val cache = object : LinkedHashMap<String, Entry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > CACHE_MAX
    }

    private val DATA_URL = Regex("^data:([^;,]+)(?:;[^;,]*)*;base64,", RegexOption.IGNORE_CASE)

    /** 取 OpenAI content 里内联图片的 data URL（按出现顺序）。非内联（http 链接）的跳过。 */
    fun dataUrlOf(part: JsonObject): String? {
        val raw = part.get("image_url")
        val url = when {
            raw != null && raw.isJsonPrimitive -> raw.asString
            raw != null && raw.isJsonObject -> raw.asJsonObject.str("url")
            part.has("url") -> part.str("url")
            part.str("type") == "image" && part.has("data") -> part.str("data")
            else -> ""
        }
        return url.takeIf { it.startsWith("data:", ignoreCase = true) }
    }

    /** data URL → (bytes, mime)。只支持 png/jpeg/webp/gif。 */
    fun decode(url: String): Pair<ByteArray, String>? {
        val m = DATA_URL.find(url) ?: return null
        val mime = m.groupValues[1].trim().lowercase().replace("image/jpg", "image/jpeg")
        if (mime !in setOf("image/png", "image/jpeg", "image/webp", "image/gif")) return null
        val b64 = url.substring(m.range.last + 1)
        val data = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return null
        return if (data.isEmpty()) null else data to mime
    }

    private fun extOf(mime: String): String = when (mime) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "png"
    }

    /**
     * 上传一张图，返回 image_id。
     *
     * 三步：`get_resource_upload_url` → PUT 到它给的 host（用会话给的 auth，不是账号 token）
     * → `commit_resource_upload_result`（可能回一个 override_resource_id，优先用它）。
     */
    fun upload(
        account: TraeAccount,
        region: TraeRegion,
        data: ByteArray,
        mime: String,
        connectTimeoutMs: Int = TraeHttp.CONNECT_TIMEOUT_MS,
    ): ImageUploadResult {
        val host = region.billingHost
        if (host.isEmpty()) return ImageUploadResult("", "该区域没有图片上传 host（${region.label}）")
        val cacheKey = account.uid + "|" + sha256(data)
        val cached = synchronized(cache) { cache[cacheKey] }
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.at < CACHE_TTL_MS) return ImageUploadResult(cached.id)

        // 网络异常一律折算成 (0, 原因)：不许冒泡到 openChat 的 catch ——
        // 那边会把它记成 NETWORK 并给供应商熔断计一次失败，而图片上传失败只是本次请求的事。
        val ask = { path: String, body: String ->
            val r = runCatching {
                val conn = TraeHttp.post("$host$path", body, connectTimeoutMs, TraeHttp.READ_TIMEOUT_MS) { c ->
                    TraeHeaders.agentTaskJson(c, account, TraeAgentTask.CLIENT_VERSION)
                }
                val status = conn.responseCode
                val text = runCatching { TraeHttp.readBody(conn) }.getOrDefault("")
                conn.disconnect()
                status to text
            }
            r.getOrElse { 0 to (it.message ?: "图片上传请求异常") }
        }

        val (s1, t1) = ask(
            TraeConstants.EP_UPLOAD_URL,
            """{"targets":["${UUID.randomUUID()}.${extOf(mime)}"],"biz_type":"image"}""",
        )
        if (s1 !in 200..299) return ImageUploadResult("", "get_resource_upload_url HTTP $s1：${t1.take(200)}")
        val to = runCatching { JsonParser.parseString(t1) }.getOrNull()
            .let { if (it != null && it.isJsonObject) it.asJsonObject else JsonObject() }
        val merged = mergeEnvelope(to)
        val store = firstObject(merged, "store_infos")
        val storeUri = store?.str("store_uri").orEmpty()
        val auth = store?.str("auth").orEmpty()
        val uploadHost = firstStringOfArray(merged.get("upload_hosts"))
        if (storeUri.isEmpty() || uploadHost.isEmpty()) {
            return ImageUploadResult("", "get_resource_upload_url 没给上传地点：${t1.take(200)}")
        }
        val putUrl = (if (uploadHost.startsWith("http")) uploadHost else "https://$uploadHost") + "/" + storeUri.trimStart('/')
        val crc = CRC32().apply { update(data) }.value
        val put = runCatching {
            TraeHttp.putBytes(putUrl, data, connectTimeoutMs, TraeHttp.READ_TIMEOUT_MS) { c ->
                c.setRequestProperty("Authorization", auth)
                c.setRequestProperty("Content-Type", mime)
                c.setRequestProperty("Content-CRC32", java.lang.String.format("%08x", crc))
            }
        }.getOrNull() ?: return ImageUploadResult("", "图片 PUT 失败")
        val ps = runCatching { put.responseCode }.getOrDefault(0)
        val pt = runCatching { TraeHttp.readBody(put) }.getOrDefault("")
        runCatching { put.disconnect() }
        if (ps !in 200..299) return ImageUploadResult("", "图片上传 HTTP $ps：${pt.take(200)}")

        // 第三步：告知已上传（失败不致命——id 还能从第一步的响应里找）
        val doneBody = """{"oids":["$storeUri"],"success_oids":["$storeUri"],"session_key":${jsStr(merged.str("session_key"))},"biz_type":"image"}"""
        val (s3, t3) = ask(TraeConstants.EP_UPLOAD_DONE, doneBody)
        @Suppress("UNUSED_VARIABLE")
        val ignored = s3
        val done = runCatching {
            JsonParser.parseString(t3).let { if (it.isJsonObject) it.asJsonObject else null }
        }.getOrNull()
        val id = renamed(done) ?: renamed(to) ?: storeUri
        if (id.isNotEmpty()) synchronized(cache) { cache[cacheKey] = Entry(id, now) }
        return ImageUploadResult(id)
    }

    /** 把 `{Result:{...}}` / `{data:{...}}` / 顶层 三种包络合并成一层（后出现的覆盖先出现的）。 */
    private fun mergeEnvelope(obj: JsonObject): JsonObject {
        val out = JsonObject()
        for (key in listOf("data", "Result", "result")) {
            val sub = obj.objOrNull(key) ?: continue
            for ((k, v) in sub.entrySet()) out.add(k, v)
        }
        for ((k, v) in obj.entrySet()) if (k !in setOf("data", "Result", "result")) out.add(k, v)
        return out
    }

    private fun firstObject(obj: JsonObject, key: String): JsonObject? {
        val arr = obj.get(key)
        if (arr != null && arr.isJsonArray) {
            for (e in arr.asJsonArray) if (e.isJsonObject) return e.asJsonObject
        }
        return obj.objOrNull(key)
    }

    private fun firstStringOfArray(el: JsonElement?): String {
        if (el == null || el.isJsonNull) return ""
        if (el.isJsonPrimitive) return el.asString
        if (el.isJsonArray) {
            for (e in el.asJsonArray) {
                val s = firstStringOfArray(e)
                if (s.isNotEmpty()) return s
            }
        }
        return ""
    }

    /** 响应里任意深度的 `override_resource_id`。 */
    private fun renamed(v: JsonObject?): String? {
        v ?: return null
        val direct = v.str("override_resource_id")
        if (direct.isNotEmpty()) return direct
        for ((_, x) in v.entrySet()) {
            when {
                x.isJsonObject -> renamed(x.asJsonObject)?.let { return it }
                x.isJsonArray -> for (e in x.asJsonArray) if (e.isJsonObject) renamed(e.asJsonObject)?.let { return it }
            }
        }
        return null
    }

    private fun sha256(data: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }

    private fun jsStr(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
