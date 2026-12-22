package dev.aigw.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.TreeMap
import java.util.UUID
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 豆包工作图片上传（对照 `xunianooo/All-in` 的 `DoubaoWorkImage.java` / `DoubaoWorkImageSource.java`）。
 *
 * 上游不允许内联 image_url，必须走「四步上传」拿到 `image.uri` 再放进消息的
 * `attachment_block`（block_type 10052）：
 *  1. `POST /alice/resource/prepare_upload` → `upload_auth_token`（临时 AK/SK/STS）+ `upload_host` + `service_id`
 *  2. ImageX `ApplyImageUpload`（AWS S3 V4 签名，GET）→ `StoreUri` / `Auth` / `SessionKey` / `UploadHosts`
 *  3. `POST https://{uploadHost}/upload/v1/{StoreUri}`（Content-CRC32 + Auth 头上传字节）
 *  4. ImageX `CommitImageUpload` → `image.uri` / 宽高 / 格式
 *
 * 图片输入支持 `data:` URL（base64）或公网 http(s) URL（远程下载做了公网地址校验，防 SSRF）。
 */
internal object DoubaoWorkImage {

    const val IMAGEX_SERVICE = "a9rns2rl98"
    const val PREPARE_PATH = "/alice/resource/prepare_upload"
    private const val IMAGEX_VERSION = "2018-08-01"
    private const val REGION = "cn-north-1"
    private const val SERVICE = "imagex"
    const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
    private const val MAX_REDIRECTS = 3

    class Failure(msg: String) : Exception(msg)

    data class ImageInfo(val format: String, val mime: String, val width: Int, val height: Int)

    /** 按魔数识别图片格式与尺寸（png/jpeg/gif/webp）。 */
    fun sniff(b: ByteArray): ImageInfo? {
        if (b.size < 12) return null
        if ((b[0].toInt() and 0xff) == 0x89 && b[1].toInt() == 0x50 && b[2].toInt() == 0x4e && b[3].toInt() == 0x47) {
            val w = if (b.size >= 24) u32be(b, 16) else 0
            val h = if (b.size >= 24) u32be(b, 20) else 0
            return ImageInfo("png", "image/png", w, h)
        }
        if ((b[0].toInt() and 0xff) == 0xff && (b[1].toInt() and 0xff) == 0xd8) {
            var at = 2
            while (at + 9 < b.size) {
                if ((b[at].toInt() and 0xff) != 0xff) {
                    at++
                    continue
                }
                val marker = b[at + 1].toInt() and 0xff
                if (marker in 0xc0..0xc3 || marker in 0xc5..0xc7 || marker in 0xc9..0xcb || marker in 0xcd..0xcf) {
                    val h = u16be(b, at + 5)
                    val w = u16be(b, at + 7)
                    return ImageInfo("jpeg", "image/jpeg", w, h)
                }
                val segLen = u16be(b, at + 2)
                if (segLen < 2) break
                at += 2 + segLen
            }
            return ImageInfo("jpeg", "image/jpeg", 0, 0)
        }
        if (b[0].toInt() == 'R'.code && b[1].toInt() == 'I'.code && b[2].toInt() == 'F'.code && b[3].toInt() == 'F'.code &&
            b[8].toInt() == 'W'.code && b[9].toInt() == 'E'.code && b[10].toInt() == 'B'.code && b[11].toInt() == 'P'.code
        ) {
            return ImageInfo("webp", "image/webp", 0, 0)
        }
        if (b[0].toInt() == 'G'.code && b[1].toInt() == 'I'.code && b[2].toInt() == 'F'.code) {
            return ImageInfo("gif", "image/gif", u16le(b, 6), u16le(b, 8))
        }
        return null
    }

    private fun u16be(b: ByteArray, off: Int) = ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)
    private fun u16le(b: ByteArray, off: Int) = (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)
    private fun u32be(b: ByteArray, off: Int) =
        ((b[off].toInt() and 0xff) shl 24) or ((b[off + 1].toInt() and 0xff) shl 16) or
            ((b[off + 2].toInt() and 0xff) shl 8) or (b[off + 3].toInt() and 0xff)

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun sha256Hex(data: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(data))

    private fun hmac(key: ByteArray, text: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(text.toByteArray(Charsets.UTF_8))
    }

    fun crc32Hex(data: ByteArray): String {
        val crc = CRC32()
        crc.update(data)
        return String.format(Locale.ROOT, "%08x", crc.value and 0xffffffffL)
    }

    private fun pctEncode(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    /**
     * AWS S3 V4 签名（ImageX 用）。返回需要附加到请求上的头（x-amz-date / x-amz-content-sha256 /
     * x-amz-security-token / Authorization）。
     */
    fun signS3V4(
        accessKeyId: String,
        secretAccessKey: String,
        sessionToken: String,
        method: String,
        host: String,
        path: String,
        query: Map<String, String>,
        body: ByteArray,
        nowMillis: Long,
    ): Map<String, String> {
        val fmt = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val amzDate = fmt.format(Date(nowMillis))
        val shortDate = amzDate.substring(0, 8)
        val payloadHash = sha256Hex(body)

        val baseHeaders = TreeMap<String, String>()
        baseHeaders["host"] = host
        baseHeaders["x-amz-date"] = amzDate
        if (sessionToken.isNotEmpty()) baseHeaders["x-amz-security-token"] = sessionToken

        val canonicalHeaders = StringBuilder()
        val signedHeaders = StringBuilder()
        for ((k, v) in baseHeaders) {
            canonicalHeaders.append(k).append(':').append(v).append('\n')
            if (signedHeaders.isNotEmpty()) signedHeaders.append(';')
            signedHeaders.append(k)
        }
        val sortedQuery = TreeMap<String, String>()
        sortedQuery.putAll(query)
        val canonicalQuery = sortedQuery.entries.joinToString("&") { pctEncode(it.key) + "=" + pctEncode(it.value) }
        val canonicalRequest = method.uppercase(Locale.ROOT) + "\n" + path + "\n" + canonicalQuery + "\n" +
            canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash
        val scope = "$shortDate/$REGION/$SERVICE/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n" +
            sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8))
        val kDate = hmac(("AWS4$secretAccessKey").toByteArray(Charsets.UTF_8), shortDate)
        val kRegion = hmac(kDate, REGION)
        val kService = hmac(kRegion, SERVICE)
        val kSigning = hmac(kService, "aws4_request")
        val signature = hex(hmac(kSigning, stringToSign))

        val headers = LinkedHashMap<String, String>()
        headers["x-amz-date"] = amzDate
        headers["x-amz-content-sha256"] = payloadHash
        if (sessionToken.isNotEmpty()) headers["x-amz-security-token"] = sessionToken
        headers["Authorization"] = "AWS4-HMAC-SHA256 Credential=$accessKeyId/$scope" +
            ", SignedHeaders=$signedHeaders, Signature=$signature"
        return headers
    }

    // ------------------------------------------------------------------ 读图

    /** 读 image_url（data: / http(s)）。 */
    fun readImageBytes(url: String): ByteArray {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) throw Failure("图片地址为空")
        if (trimmed.startsWith("data:")) {
            val comma = trimmed.indexOf(',')
            if (comma < 0) throw Failure("data URL 格式无效")
            val meta = trimmed.substring(5, comma)
            val payload = trimmed.substring(comma + 1)
            val decoded: ByteArray = try {
                if (meta.endsWith(";base64")) decodeBase64(payload)
                else java.net.URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
            } catch (e: Exception) {
                throw Failure("图片 Base64 解码失败")
            }
            if (decoded.size > MAX_IMAGE_BYTES) throw Failure("图片超过 20MB 限制")
            return decoded
        }
        if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            return download(trimmed)
        }
        throw Failure("仅支持 data: 或 http(s): 图片地址")
    }

    private fun decodeBase64(input: String): ByteArray {
        val out = ByteArrayOutputStream((input.length * 3) / 4)
        var buf = 0
        var bits = 0
        for (c in input) {
            if (c == ' ' || c == '\r' || c == '\n' || c == '\t') continue
            if (c == '=') break
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> throw IllegalArgumentException("invalid base64 char")
            }
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf shr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }

    /** 远程图片下载：只允许公网地址、限重定向、https 不降级到 http（防 SSRF）。 */
    private fun download(url: String): ByteArray {
        var current = validateUrl(url)
        for (redirect in 0..MAX_REDIRECTS) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Accept", "image/png, image/jpeg, image/webp, image/gif")
                setRequestProperty("Accept-Encoding", "identity")
            }
            try {
                val code = conn.responseCode
                if (code in 301..308) {
                    if (redirect == MAX_REDIRECTS) throw Failure("远程图片地址不符合安全要求，请提供公网图片地址或内嵌图片")
                    val location = conn.getHeaderField("Location") ?: throw Failure("远程图片地址不符合安全要求，请提供公网图片地址或内嵌图片")
                    val next = validateUrl(URL(current, location).toString())
                    if (current.protocol.equals("https", true) && !next.protocol.equals("https", true)) {
                        throw Failure("远程图片地址不符合安全要求，请提供公网图片地址或内嵌图片")
                    }
                    current = next
                    continue
                }
                if (code !in 200..299) throw Failure("下载图片失败（HTTP $code）")
                val len = conn.contentLengthLong
                if (len > MAX_IMAGE_BYTES) throw Failure("图片超过 20MB 限制")
                val bytes = conn.inputStream.use { readBounded(it, MAX_IMAGE_BYTES) }
                if (bytes.size > MAX_IMAGE_BYTES) throw Failure("图片超过 20MB 限制")
                return bytes
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        throw Failure("远程图片地址不符合安全要求，请提供公网图片地址或内嵌图片")
    }

    private fun validateUrl(text: String): URL {
        val u = try {
            URL(text)
        } catch (e: Exception) {
            throw Failure("远程图片地址不符合安全要求，请提供公网图片地址或内嵌图片")
        }
        val blocked = Failure("远程图片地址不符合安全要求，请提供公网图片地址或内嵌图片")
        if (!u.protocol.equals("http", true) && !u.protocol.equals("https", true)) throw blocked
        if (u.userInfo != null) throw blocked
        val port = if (u.port == -1) (if (u.protocol.equals("https", true)) 443 else 80) else u.port
        if (port != 80 && port != 443) throw blocked
        val host = u.host
        if (host.isNullOrEmpty()) throw blocked
        val addrs = try {
            InetAddress.getAllByName(host)
        } catch (e: Exception) {
            throw Failure("下载图片失败（无法解析域名）")
        }
        if (addrs.isEmpty() || addrs.any { !isPublicAddress(it) }) throw blocked
        return u
    }

    fun isPublicAddress(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress ||
            a.isSiteLocalAddress || a.isMulticastAddress
        ) return false
        val b = a.address
        val first = b[0].toInt() and 255
        val second = if (b.size > 1) b[1].toInt() and 255 else 0
        val third = if (b.size > 2) b[2].toInt() and 255 else 0
        if (b.size == 4) {
            return first != 0 && first < 224 &&
                !(first == 100 && second in 64..127) &&
                !(first == 192 && second == 0 && (third == 0 || third == 2)) &&
                !(first == 192 && second == 88 && third == 99) &&
                !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100))) &&
                !(first == 203 && second == 0 && third == 113)
        }
        // IPv6：排除 IPv4 映射/私有段与特殊段
        return (first and 0xe0) == 0x20 && !(first == 0x20 && second == 2) &&
            !(first == 0x20 && second == 1 && (third < 2 || (third == 0x0d && (b[3].toInt() and 255) == 0xb8))) &&
            !(first == 0x3f && (second and 0xf0) == 0xf0)
    }

    private fun readBounded(inp: java.io.InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = inp.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw Failure("图片超过 20MB 限制")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ 上传

    private fun trustedApiHost(host: String): String {
        val h = host.trim().lowercase(Locale.ROOT)
        if (h == "imagex.bytedanceapi.com" || h == "imagex.volcengineapi.com") return h
        throw Failure("豆包返回的图片上传主机不受信任")
    }

    private fun trustedTosHost(host: String): String {
        val h = host.trim().lowercase(Locale.ROOT)
        if (h.length <= 253 && Regex("tos-d-(x-)?(hl|lf|lq)\\.bytedancevod\\.com").matches(h)) return h
        throw Failure("豆包返回的图片上传主机不受信任")
    }

    private fun webQuery(cred: DoubaoWorkCredential, deviceId: String, webId: String): String {
        val device = deviceId.ifEmpty { cred.deviceId }
        val web = webId.ifEmpty { cred.webId }.ifEmpty { device }
        val p = LinkedHashMap<String, String>()
        p["aid"] = "497858"
        p["real_aid"] = "497858"
        p["device_platform"] = "web"
        p["doubao_device_platform"] = "web"
        p["version_code"] = "20800"
        p["language"] = "zh"
        p["samantha_web"] = "1"
        p["use-olympus-account"] = "1"
        p["pkg_type"] = "release_version"
        p["web_platform"] = "browser"
        if (web.isNotEmpty()) p["web_id"] = web
        if (device.isNotEmpty()) {
            p["device_id"] = device
            p["tea_uuid"] = device
            p["fp"] = "verify_$device"
        }
        p["tz_name"] = "Asia/Shanghai"
        return p.entries.joinToString("&") { (k, v) -> k + "=" + pctEncode(v) }
    }

    private fun webHeaders(cred: DoubaoWorkCredential): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Cookie"] = cred.cookie
        h["Accept"] = "application/json"
        h["Content-Type"] = "application/json"
        h["Agw-Js-Conv"] = "str"
        h["Origin"] = DoubaoWorkConstants.BASE
        h["Referer"] = DoubaoWorkConstants.BASE + "/"
        h["User-Agent"] = cred.userAgent.ifEmpty { DoubaoWorkConstants.USER_AGENT }
        h["Connection"] = "close"
        val csrf = cred.csrfToken
        if (csrf.isNotEmpty()) h["x-tt-passport-csrf-token"] = csrf
        return h
    }

    /** 调豆包 JSON 接口（web 参数），返回 `data` 对象；失败抛 [Failure]。 */
    private fun apiJson(
        cred: DoubaoWorkCredential,
        deviceId: String,
        webId: String,
        path: String,
        body: JsonObject,
    ): JsonObject {
        val url = DoubaoWorkConstants.BASE + path + "?" + webQuery(cred, deviceId, webId)
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 30_000
            doOutput = true
            for ((k, v) in webHeaders(cred)) setRequestProperty(k, v)
            setFixedLengthStreamingMode(bytes.size)
        }
        return try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.use { readBoundedText(it, 1024 * 1024) }.orEmpty()
            if (code !in 200..299) throw Failure("豆包图片上传接口失败（HTTP $code）")
            val parsed = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                ?: throw Failure("豆包图片上传接口返回非法 JSON")
            val bizCode = parsed.get("code")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            if (bizCode != 0L) throw Failure("豆包图片上传接口返回错误（code=$bizCode）")
            parsed.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: throw Failure("豆包图片上传接口缺少 data")
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun readBoundedText(inp: java.io.InputStream, max: Int): String = String(readBounded(inp, max), Charsets.UTF_8)

    private fun imagexCall(
        token: JsonObject,
        host: String,
        action: String,
        extraQuery: Map<String, String>,
        body: ByteArray,
        method: String,
    ): JsonObject {
        val query = LinkedHashMap<String, String>()
        query["Action"] = action
        query["Version"] = IMAGEX_VERSION
        query.putAll(extraQuery)
        val headers = signS3V4(
            accessKeyId = token.str("access_key"),
            secretAccessKey = token.str("secret_key"),
            sessionToken = token.str("session_token"),
            method = method,
            host = host,
            path = "/",
            query = query,
            body = body,
            nowMillis = System.currentTimeMillis(),
        )
        val qs = query.entries.joinToString("&") { pctEncode(it.key) + "=" + pctEncode(it.value) }
        val conn = (URL("https://$host/?$qs").openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            for ((k, v) in headers) setRequestProperty(k, v)
            setRequestProperty("Connection", "close")
            if (method != "GET") {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(body.size)
            }
        }
        try {
            if (method != "GET") conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val text = (if (code >= 400) conn.errorStream else conn.inputStream)
                ?.use { readBoundedText(it, 256 * 1024) }.orEmpty()
            val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            val err = json?.get("ResponseMetadata")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("Error")?.takeIf { it.isJsonObject }?.asJsonObject
            if (code !in 200..299 || err != null) {
                val c = err?.str("Code").orEmpty().ifEmpty { code.toString() }
                throw Failure("豆包图片" + (if (action == "ApplyImageUpload") "申请" else "提交") + "失败（$c）")
            }
            return json?.get("Result")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 上传一张图片（data: 或 http(s) URL），返回可直接放进 `attachment_block.attachments` 的对象。
     */
    fun upload(
        cred: DoubaoWorkCredential,
        deviceId: String,
        webId: String,
        uid: String,
        imageUrl: String,
    ): JsonObject {
        val bytes = readImageBytes(imageUrl)
        val info = sniff(bytes) ?: throw Failure("仅支持 png / jpeg / webp / gif 图片")
        if (bytes.size > MAX_IMAGE_BYTES) throw Failure("图片超过 20MB 限制")

        // ① prepare_upload
        val prepBody = JsonObject().apply {
            addProperty("tenant_id", "5")
            addProperty("scene_id", "5")
            addProperty("resource_type", 2)
        }
        val prep = apiJson(cred, deviceId, webId, PREPARE_PATH, prepBody)
        val token = prep.get("upload_auth_token")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw Failure("豆包未返回图片上传凭据")
        val host = trustedApiHost(prep.str("upload_host"))
        val serviceId = prep.str("service_id").ifEmpty { IMAGEX_SERVICE }
        if (token.str("access_key").isEmpty() || token.str("secret_key").isEmpty()) {
            throw Failure("豆包未返回图片上传凭据")
        }

        // ② ApplyImageUpload
        val applyQuery = LinkedHashMap<String, String>()
        applyQuery["ServiceId"] = serviceId
        applyQuery["NeedFallback"] = "true"
        applyQuery["FileSize"] = bytes.size.toString()
        applyQuery["FileExtension"] = "." + if (info.format == "jpeg") "jpg" else info.format
        val applied = imagexCall(token, host, "ApplyImageUpload", applyQuery, ByteArray(0), "GET")
        val address = applied.get("UploadAddress")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw Failure("豆包未返回图片上传地址")
        val store = address.get("StoreInfos")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
        val uploadHostRaw = address.get("UploadHosts")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.firstOrNull()?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val storeUri = store?.str("StoreUri").orEmpty()
        val storeAuth = store?.str("Auth").orEmpty()
        val sessionKey = address.str("SessionKey")
        if (storeUri.isEmpty() || storeAuth.isEmpty() || uploadHostRaw.isEmpty() || sessionKey.isEmpty()) {
            throw Failure("豆包未返回图片上传地址")
        }
        if (!Regex("[A-Za-z0-9_./~-]+").matches(storeUri) || storeUri.startsWith("/") ||
            storeUri.split("/").contains("..")
        ) throw Failure("豆包返回的图片对象路径不受信任")

        // ③ 直传 TOS
        val tasHost = trustedTosHost(uploadHostRaw)
        val putUrl = "https://$tasHost/upload/v1/$storeUri"
        val put = (URL(putUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("Content-CRC32", crc32Hex(bytes))
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty("Authorization", storeAuth)
            if (uid.isNotEmpty()) setRequestProperty("X-Storage-U", uid)
            setRequestProperty("Connection", "close")
            setFixedLengthStreamingMode(bytes.size)
        }
        try {
            put.outputStream.use { it.write(bytes) }
            val st = put.responseCode
            (if (st >= 400) put.errorStream else put.inputStream)?.use { readBoundedText(it, 16 * 1024) }
            if (st !in 200..299) throw Failure("图片上传至 TOS 失败（HTTP $st）")
        } finally {
            runCatching { put.disconnect() }
        }

        // ④ CommitImageUpload
        val commitBody = JsonObject().apply {
            addProperty("SessionKey", sessionKey)
            add("SuccessOids", JsonArray().apply { add(storeUri) })
        }.toString().toByteArray(Charsets.UTF_8)
        val commitQuery = LinkedHashMap<String, String>()
        commitQuery["ServiceId"] = serviceId
        val committed = imagexCall(token, host, "CommitImageUpload", commitQuery, commitBody, "POST")
        val results = committed.get("Results")?.takeIf { it.isJsonArray }?.asJsonArray
        val plugin = committed.get("PluginResult")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
        var imageUri = results?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject?.str("Uri").orEmpty()
        if (imageUri.isEmpty()) imageUri = plugin?.str("ImageUri").orEmpty()
        if (imageUri.isEmpty()) imageUri = storeUri

        val width = if (plugin?.has("ImageWidth") == true && plugin.get("ImageWidth")?.isJsonPrimitive == true) {
            plugin.get("ImageWidth").asInt
        } else info.width
        val height = if (plugin?.has("ImageHeight") == true && plugin.get("ImageHeight")?.isJsonPrimitive == true) {
            plugin.get("ImageHeight").asInt
        } else info.height
        val format = (plugin?.str("ImageFormat").orEmpty().ifEmpty { info.format }).lowercase(Locale.ROOT)

        val imageOri = JsonObject().apply {
            addProperty("url", "")
            addProperty("width", width)
            addProperty("height", height)
            addProperty("format", format)
            add("url_formats", JsonObject())
        }
        val image = JsonObject().apply {
            addProperty("name", "image.$format")
            addProperty("uri", imageUri)
            add("image_ori", imageOri)
        }
        return JsonObject().apply {
            addProperty("type", 1)
            addProperty("identifier", UUID.randomUUID().toString())
            add("image", image)
            addProperty("parse_state", 0)
            addProperty("review_state", 1)
            addProperty("upload_status", 1)
            addProperty("progress", 100)
            addProperty("src", "")
        }
    }
}

private fun JsonObject.str(key: String): String = runCatching {
    get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString.orEmpty()
}.getOrDefault("")
