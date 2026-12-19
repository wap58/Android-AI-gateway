package dev.aigw.core.provider.marvis

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * QIMEI（设备指纹）申请报文的编解码。
 *
 * 流程与社区参考实现（MiraiHub / magpie-marvis-2api，MIT）一致：
 * ```
 * header(13 字段) + device(设备字段)  → protobuf 风格编码
 *   → inner frame = 03 | BE32(version) | AES-128-CBC(PKCS7(header‖body))
 *   → 外层包：RSA(00 02 | PS(221) | 00 | key | iv) + AES-128-CBC(inner frame)
 *             + ChaCha20 混淆签名，序列化成 {"cpt","ext","ky","nn","pms","sn","tm"}
 *   → 响应：AES-128-CBC 解密后取 protobuf 字段 1 = qimei36
 * ```
 * 移植自 `mod1900/marvis-gateway` 的 `QimeiCodec.kt`（字节格式与参考实现逐字节对拍）。
 */
object QimeiCodec {

    private val INNER_IV = hex("B8221969C27A8019D533B139ADE71BCC")
    private const val SDK_VERSION = "5.1.4.2"
    private const val MAX_PROTOBUF_BYTES = 1 shl 20
    private const val RSA_BYTES = 256

    // ---------------------------------------------------------------- wire

    /** header：13 个字段，1 / 3 / 13 是整数，其余是 bytes。 */
    fun encodeHeader(fields: Map<Int, Any>): ByteArray {
        require(fields.size == 13) { "header 需要正好 13 个字段" }
        val out = ByteArrayOutputStream()
        for (number in 1..13) {
            val value = fields[number] ?: error("header 缺字段 $number")
            if (number == 1 || number == 3 || number == 13) {
                appendVarint(out, (number shl 3).toLong())
                appendVarint(out, (value as Int).toLong())
            } else {
                val bytes = value as ByteArray
                if (number == 5) {
                    require(String(bytes, Charsets.US_ASCII) == SDK_VERSION) { "header field 5 必须是 $SDK_VERSION" }
                }
                appendBytesField(out, number, bytes)
            }
        }
        val encoded = out.toByteArray()
        require(encoded.size <= MAX_PROTOBUF_BYTES) { "header 超出 protobuf 预算" }
        return encoded
    }

    /** device：49 / 53 是 uint32，其余是 bytes（空值跳过，遇到 NUL 截断）。 */
    fun encodeDevicePayload(fields: Map<Int, Any>): ByteArray {
        val out = ByteArrayOutputStream()
        for (number in fields.keys.sorted()) {
            require(number in 1..57 && number != 31 && number != 52) { "device 字段号非法：$number" }
            val value = fields[number] ?: continue
            if (number == 49 || number == 53) {
                appendVarint(out, (number shl 3).toLong())
                appendVarint(out, (value as Int).toLong())
            } else {
                val bytes = value as ByteArray
                if (bytes.isEmpty()) continue
                val cut = bytes.indexOfFirst { it.toInt() == 0 }
                appendBytesField(out, number, if (cut < 0) bytes else bytes.copyOfRange(0, cut))
            }
        }
        val encoded = out.toByteArray()
        require(encoded.size <= MAX_PROTOBUF_BYTES) { "device payload 超出 protobuf 预算" }
        return encoded
    }

    /** `03 || BE32(version) || AES128-CBC(PKCS7(protobuf{1:header, 2:body}))` */
    fun encodeInnerFrame(header: ByteArray, body: ByteArray, version: Int, key: ByteArray): ByteArray {
        require(key.size == 16) { "inner key 需要 16 字节" }
        val outer = ByteArrayOutputStream()
        appendBytesField(outer, 1, header)
        appendBytesField(outer, 2, body)
        val plain = outer.toByteArray()
        require(plain.size <= MAX_PROTOBUF_BYTES) { "inner frame 超出预算" }
        val padded = pkcs7(plain)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(INNER_IV))
        val encrypted = cipher.doFinal(padded)
        return byteArrayOf(0x03) + be32(version) + encrypted
    }

    // -------------------------------------------------------------- packet

    data class PacketOptions(
        val appKey: String,
        val rsaPublicKeyPem: String,
        val key: ByteArray,
        val iv: ByteArray,
        val nonce: ByteArray,
        val timestampMs: Long,
        val ticks100ns: Long,
        val signingVersion: Int = 0,
        val seed8: ByteArray = ByteArray(8),
        val tail4: ByteArray = ByteArray(4),
        val signingEnabled: Boolean = true,
        val rsaPadding: ByteArray,
    )

    /** 外层 JSON 包（字节序序列化，值里的 `"` `/` `\` 会被转义）。 */
    fun encodePacket(innerFrame: ByteArray, options: PacketOptions): ByteArray {
        require(options.key.size == 16 && options.iv.size == 16) { "key/iv 需要 16 字节" }
        require(options.nonce.size == 8) { "nonce 需要 8 字节" }
        require(options.rsaPadding.size == 221 && options.rsaPadding.none { it.toInt() == 0 }) {
            "rsaPadding 必须是 221 个非零字节"
        }

        val (modulus, exponent) = rsaPublicKey(options.rsaPublicKeyPem)
        val encodedKey = byteArrayOf(0x00, 0x02) + options.rsaPadding + byteArrayOf(0x00) + options.key + options.iv
        val encrypted = BigInteger(1, encodedKey).modPow(exponent, modulus)
        val keyBase64 = Base64.getEncoder().encodeToString(fixedLength(encrypted, RSA_BYTES))

        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(options.key, "AES"), IvParameterSpec(options.iv))
        val paramsBase64 = Base64.getEncoder().encodeToString(cipher.doFinal(pkcs7(innerFrame)))

        val timestamp = options.timestampMs.toString().toByteArray(Charsets.US_ASCII)
        val nonceHex = options.nonce.toHex().toByteArray(Charsets.US_ASCII)
        val material = byteArrayOf('1'.code.toByte()) +
            keyBase64.toByteArray(Charsets.US_ASCII) +
            paramsBase64.toByteArray(Charsets.US_ASCII) +
            timestamp +
            nonceHex
        val signature = computeSignature(
            material = material,
            ticks100ns = options.ticks100ns,
            version = options.signingVersion,
            seed8 = options.seed8,
            tail4 = options.tail4,
            enabled = options.signingEnabled,
        ).toByteArray(Charsets.US_ASCII)

        val extension = serializeMap(mapOf("app_key" to options.appKey.toByteArray(Charsets.US_ASCII)))
        return serializeMap(
            linkedMapOf(
                "cpt" to byteArrayOf('1'.code.toByte()),
                "ext" to extension,
                "ky" to keyBase64.toByteArray(Charsets.US_ASCII),
                "nn" to nonceHex,
                "pms" to paramsBase64.toByteArray(Charsets.US_ASCII),
                "sn" to signature,
                "tm" to timestamp,
            ),
        )
    }

    // ------------------------------------------------------------ response

    /** 解密并解析响应，返回 qimei36（36 个 hex 字符）。 */
    fun decodeResponse(body: String, key: ByteArray, iv: ByteArray): String {
        require(key.size == 16 && iv.size == 16) { "key/iv 需要 16 字节" }
        val envelope = JsonParser.parseString(body).asJsonObject
        val code = envelope.get("code")?.takeIf { it.isJsonPrimitive }?.asString
        if (code != "0") throw IllegalStateException("QIMEI 响应未成功：code=$code")
        val data = envelope.get("data")?.takeIf { it.isJsonPrimitive }?.asString
            ?: throw IllegalStateException("QIMEI 响应缺少 data")
        val ciphertext = Base64.getDecoder().decode(data)
        if (ciphertext.isEmpty() || ciphertext.size % 16 != 0) {
            throw IllegalStateException("QIMEI 密文不是完整的 AES 块")
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plaintext = runCatching { cipher.doFinal(ciphertext) }
            .getOrElse { throw IllegalStateException("QIMEI 响应解密失败") }
        val fields = parseFields(plaintext)
        val primary = fields[1] ?: throw IllegalStateException("QIMEI 响应缺少主字段")
        val qimei36 = String(primary, Charsets.US_ASCII)
        if (!PRIMARY.matches(qimei36)) throw IllegalStateException("QIMEI 主字段格式非法")
        return qimei36
    }

    private val PRIMARY = Regex("^[0-9A-Fa-f]{24}3000[0-9A-Fa-f]{8}$")

    /** 只认字段 1..4（wire type 2，各出现一次）。 */
    private fun parseFields(plaintext: ByteArray): Map<Int, ByteArray> {
        val fields = LinkedHashMap<Int, ByteArray>()
        var offset = 0
        while (offset < plaintext.size) {
            val (tag, afterTag) = readVarint(plaintext, offset)
            offset = afterTag
            val number = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            if (number == 0) throw IllegalStateException("protobuf 字段号非法")
            val known = number in 1..4
            if (known && (wireType != 2 || fields.containsKey(number))) {
                throw IllegalStateException("已知字段必须是唯一的 byte string")
            }
            val length: Int
            when (wireType) {
                0 -> {
                    val (_, next) = readVarint(plaintext, offset)
                    offset = next
                    continue
                }
                1 -> length = 8
                2 -> {
                    val (raw, next) = readVarint(plaintext, offset)
                    offset = next
                    length = raw.toInt()
                }
                5 -> length = 4
                else -> throw IllegalStateException("不支持的 wire type：$wireType")
            }
            if (length > plaintext.size - offset) throw IllegalStateException("protobuf 字段截断")
            if (known) fields[number] = plaintext.copyOfRange(offset, offset + length)
            offset += length
        }
        return fields
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int> {
        var value = 0L
        var offset = start
        for (index in 0 until 10) {
            if (offset >= data.size) throw IllegalStateException("varint 截断")
            val byte = data[offset].toInt() and 0xFF
            offset += 1
            value = value or ((byte and 0x7F).toLong() shl (index * 7))
            if (byte < 0x80) {
                if (index > 0 && byte == 0) throw IllegalStateException("varint 非规范")
                return value to offset
            }
        }
        throw IllegalStateException("varint 超过 64 位")
    }

    // ------------------------------------------------------------ signature

    private val SIGMA = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)
    private val DEFAULT_PREFIX = hex("B435B4069B69AD11ED309651F7DBFA2D")
    private val CHACHA_NONCE = ByteArray(8) + hex("a3a244ef7fe5a465")
    private val SIGN_HEADER = hex("4c438510")
    private val MASK_SUFFIX = hex("78563412")

    /** 68 字符（34 字节）小写 hex 签名。 */
    fun computeSignature(
        material: ByteArray,
        ticks100ns: Long,
        version: Int,
        seed8: ByteArray,
        tail4: ByteArray,
        enabled: Boolean,
    ): String {
        if (material.isEmpty() || !enabled) return ""
        val first = md5(material)
        val fractionUs = ((ticks100ns % 10_000_000L) / 10L).toInt()
        val chachaKey = ByteArray(32).also { writeUInt32LE(it, 0, fractionUs) }
        val transformed = chacha20(chachaKey, CHACHA_NONCE, first)
        val dynamicKey = byteArrayOf(0x28, transformed[5], 0x47, 0x2b, first[4], 0x2c, 0x4c, 0x4b)
        val prefix = if (version != 0) seed8 else DEFAULT_PREFIX
        val second = md5(prefix + dynamicKey)
        val mask = first.copyOfRange(0, 4) +
            byteArrayOf((fractionUs ushr 24).toByte(), 0, 0, 0) +
            transformed.copyOfRange(1, 5) +
            MASK_SUFFIX
        val obfuscated = ByteArray(16) { index ->
            (second[index].toInt() xor dynamicKey[index and 7].toInt() xor mask[index].toInt()).toByte()
        }
        val head = SIGN_HEADER + first.copyOfRange(4, 5) + transformed.copyOfRange(5, 6) +
            be32(fractionUs) + obfuscated
        val suffix = be32(version) + tail4
        return (head + suffix).toHex()
    }

    /** 原始 ChaCha20：32 字节 key、16 字节 nonce（前 8 字节是计数器）。 */
    private fun chacha20(key: ByteArray, nonce16: ByteArray, data: ByteArray): ByteArray {
        require(key.size == 32) { "chacha20 key 需要 32 字节" }
        require(nonce16.size == 16) { "chacha20 nonce 需要 16 字节" }
        var counterLo = readUInt32LE(nonce16, 0)
        var counterHi = readUInt32LE(nonce16, 4)
        val nonceLo = readUInt32LE(nonce16, 8)
        val nonceHi = readUInt32LE(nonce16, 12)
        val out = ByteArray(data.size)
        var offset = 0
        while (offset < data.size) {
            val block = chachaBlock(key, counterLo, counterHi, nonceLo, nonceHi)
            val take = minOf(64, data.size - offset)
            for (index in 0 until take) {
                out[offset + index] = (data[offset + index].toInt() xor block[index].toInt()).toByte()
            }
            offset += take
            counterLo += 1
            if (counterLo == 0) counterHi += 1
        }
        return out
    }

    private fun chachaBlock(key: ByteArray, counterLo: Int, counterHi: Int, nonceLo: Int, nonceHi: Int): ByteArray {
        val state = IntArray(16)
        state[0] = SIGMA[0]
        state[1] = SIGMA[1]
        state[2] = SIGMA[2]
        state[3] = SIGMA[3]
        for (index in 0 until 8) state[4 + index] = readUInt32LE(key, index * 4)
        state[12] = counterLo
        state[13] = counterHi
        state[14] = nonceLo
        state[15] = nonceHi

        val x = state.copyOf()
        repeat(10) {
            quarterRound(x, 0, 4, 8, 12)
            quarterRound(x, 1, 5, 9, 13)
            quarterRound(x, 2, 6, 10, 14)
            quarterRound(x, 3, 7, 11, 15)
            quarterRound(x, 0, 5, 10, 15)
            quarterRound(x, 1, 6, 11, 12)
            quarterRound(x, 2, 7, 8, 13)
            quarterRound(x, 3, 4, 9, 14)
        }

        val out = ByteArray(64)
        for (index in 0 until 16) writeUInt32LE(out, index * 4, x[index] + state[index])
        return out
    }

    private fun quarterRound(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]
        x[d] = Integer.rotateLeft(x[d] xor x[a], 16)
        x[c] += x[d]
        x[b] = Integer.rotateLeft(x[b] xor x[c], 12)
        x[a] += x[b]
        x[d] = Integer.rotateLeft(x[d] xor x[a], 8)
        x[c] += x[d]
        x[b] = Integer.rotateLeft(x[b] xor x[c], 7)
    }

    // ---------------------------------------------------------------- util

    /** `{"k":"v",...}`：键按字节序，值里的 `\` `"` `/` 转义。 */
    fun serializeMap(map: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write('{'.code)
        map.keys.sorted().forEachIndexed { index, key ->
            if (index > 0) out.write(','.code)
            out.write('"'.code)
            out.write(key.toByteArray(Charsets.US_ASCII))
            out.write('"'.code)
            out.write(':'.code)
            out.write('"'.code)
            out.write(escapeValue(map.getValue(key)))
            out.write('"'.code)
        }
        out.write('}'.code)
        return out.toByteArray()
    }

    private fun escapeValue(value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(value.size)
        for (byte in value) {
            when (byte.toInt() and 0xFF) {
                0x5c -> { out.write(0x5c); out.write(0x5c) }
                0x22 -> { out.write(0x5c); out.write(0x22) }
                0x2f -> { out.write(0x5c); out.write(0x2f) }
                else -> out.write(byte.toInt())
            }
        }
        return out.toByteArray()
    }

    private fun appendVarint(out: ByteArrayOutputStream, value: Long) {
        var current = value
        while (current >= 0x80L) {
            out.write(((current and 0x7FL) or 0x80L).toInt())
            current = current ushr 7
        }
        out.write(current.toInt())
    }

    private fun appendBytesField(out: ByteArrayOutputStream, number: Int, value: ByteArray) {
        appendVarint(out, ((number shl 3) or 2).toLong())
        appendVarint(out, value.size.toLong())
        out.write(value)
    }

    private fun pkcs7(data: ByteArray): ByteArray {
        val pad = 16 - (data.size % 16)
        return data + ByteArray(pad) { pad.toByte() }
    }

    private fun rsaPublicKey(pem: String): Pair<BigInteger, BigInteger> {
        val base64 = pem.replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\n", "")
            .trim()
        val spec = X509EncodedKeySpec(Base64.getDecoder().decode(base64))
        val key = KeyFactory.getInstance("RSA").generatePublic(spec) as RSAPublicKey
        return key.modulus to key.publicExponent
    }

    private fun fixedLength(value: BigInteger, size: Int): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(size)
        if (raw.size > size) {
            raw.copyInto(out, 0, raw.size - size, raw.size)
        } else {
            raw.copyInto(out, size - raw.size)
        }
        return out
    }

    private fun md5(bytes: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(bytes)

    private fun be32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )

    private fun readUInt32LE(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xFF) or
            ((source[offset + 1].toInt() and 0xFF) shl 8) or
            ((source[offset + 2].toInt() and 0xFF) shl 16) or
            ((source[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeUInt32LE(target: ByteArray, offset: Int, value: Int) {
        target[offset] = value.toByte()
        target[offset + 1] = (value ushr 8).toByte()
        target[offset + 2] = (value ushr 16).toByte()
        target[offset + 3] = (value ushr 24).toByte()
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** 十六进制字符串 → 字节数组（长度必须是偶数）。 */
internal fun hex(value: String): ByteArray {
    require(value.length % 2 == 0) { "hex 长度必须是偶数" }
    return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
