package dev.aigw.core.provider.marvis

import dev.aigw.core.util.HttpSupport
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 设备指纹申请（qimei36）与 uskey 票据出票。
 *
 * 上游校验的 uskey 必须由 QIMEI SDK 按**本次请求的 bus_info** 现算，随机字节一律 403/4100404。
 * 所以这里两条路：先向 snowflake 申请该账号的 qimei36（纯 HTTP），再用随包携带的
 * `libqimei.so` 出票（Android 端通过反射调 `com.tencent.qimei.codez.jni.X.uk`）。
 */
fun interface MarvisTicketMinter {
    /** 阻塞式出票；失败抛异常。 */
    fun mint(qimei36: String, guid: String, busInfo: String): String
}

object MarvisBeaconTicket : MarvisTicketMinter {

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadError: String? = null

    @Synchronized
    private fun ensureLoaded() {
        if (loaded) return
        try {
            System.loadLibrary("qimei")
            loaded = true
            loadError = null
        } catch (e: Throwable) {
            loadError = "libqimei.so 加载失败：${e.message ?: e.javaClass.simpleName}"
            throw IllegalStateException(loadError)
        }
    }

    /** 给「上游自检」用的一句话状态。 */
    fun status(): String = loadError ?: if (loaded) "SDK 已加载" else "尚未加载"

    override fun mint(qimei36: String, guid: String, busInfo: String): String {
        require(qimei36.length == 36) { "qimei36 必须是 36 个 hex 字符" }
        require(busInfo.isNotEmpty()) { "bus_info 不能为空" }
        ensureLoaded()
        val ticket = try {
            val cls = Class.forName("com.tencent.qimei.codez.jni.X")
            val m = cls.getMethod(
                "uk",
                String::class.java, String::class.java, String::class.java,
                String::class.java, String::class.java,
            )
            m.invoke(
                null,
                MarvisConstants.QIMEI_APP_KEY, qimei36, guid, MarvisConstants.QIMEI_BUS_ID, busInfo,
            ) as? String ?: ""
        } catch (e: Throwable) {
            val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
            throw IllegalStateException("SDK 出票调用失败：${cause.message ?: cause.javaClass.simpleName}")
        }
        if (ticket.isEmpty()) throw IllegalStateException("SDK 出票返回空票据")
        // 票据是 base64 文本（Android 版实测约 332 字符）
        return ticket
    }
}

/** 按 openid 派生固定的本机管理 MAC：同一个账号永远是同一台虚拟设备。 */
internal fun macForOpenid(openid: String, epoch: Int = 0): String {
    val seed = if (epoch == 0) "marvis-local-mac:$openid" else "marvis-local-mac:v$epoch:$openid"
    val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
    val mac = digest.copyOfRange(0, 6)
    mac[0] = ((mac[0].toInt() and 0xfe) or 0x02).toByte()
    return mac.toHex()
}

/**
 * 向 snowflake 申请 qimei36（纯 HTTP）。
 *
 * 报文结构与社区参考实现（`qimei-default.json`）一致，不含任何账号凭据。
 */
object MarvisSnowflake {
    private val RANDOM = SecureRandom()
    internal const val ENDPOINT = "https://snowflake.qq.com/ola/v2"
    private const val HEADER_APP_VERSION = "1.60.3400.35"

    private val HEADER_VERSION_FIELDS: Map<Int, String> = mapOf(
        7 to "Windows 11 Enterprise,level 22631",
        10 to "00000000000000000000000000000000",
        11 to "Marvis.exe",
        12 to "net_0",
    )
    private val DEVICE_FIELDS: Map<Int, String> = mapOf(
        24 to "Intel(R) Core(TM) i7-9700 CPU @ 3.00GHz",
        25 to "BFEBFBFF000906ED",
        49 to "0",
        53 to "0",
        54 to "{\"C:\":\"0_1234abcd_0\"}",
        55 to "{\"0\":\"Synthetic SSD\"}",
        56 to "{0123456789abcdef0123456789a}",
        57 to "C:#{0123456789abcdef0123456789a}#0",
    )
    private val RSA_PUBLIC_KEY = "-----BEGIN PUBLIC KEY-----\n" +
        "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEApLEpcsiHA/PE4MKl7WS7\n" +
        "r11RijhytmEQH8jaY3nKhvq/KC29yEpJVAu+/asRp9mpoxCAiaTxJynVZMw5amwe\n" +
        "24ff0Eau/MLCcfG9jFq8fp0LJwXmKtJuwha2hVr6zhW1+Q1h8f3T9hu+QMZTRxqQ\n" +
        "nIY1mjqDY1/ARAK2hMzS+uoB+COosppWgFxOcQhzkjcM7Oa0RO+rSaatWsgBrKsp\n" +
        "VEXFMYfHS+awD8qGXZyyOVaiDNvXgLfPecJerKCOFdujwR3isgtEEe8yyRryUm1F\n" +
        "ZgdIi8e+t23Lp0XDDB6LCox7DWLKmRjQ5K/5R7+HmSwNLANkw6yTUuLtYcoMY2nO\n" +
        "UwIDAQAB\n" +
        "-----END PUBLIC KEY-----"
    private const val INNER_KEY_HEX = "FF802003F67F55BE8B535A97B01B459D"

    val QIMEI_PATTERN = Regex("^[0-9A-Fa-f]{24}3000[0-9A-Fa-f]{8}$")

    /**
     * 官方 Beacon SDK 算出的 qimei36：32 位 hex + 4 位 hex（deviceId 形态）。
     * 官方值不一定满足 snowflake 的 `...3000...` 段，校验时用宽松版。
     */
    val OFFICIAL_QIMEI_PATTERN = Regex("^[0-9A-Fa-f]{32,40}$")

    /**
     * 申请一次；返回 36 个 hex 字符的 qimei36。失败抛异常。
     *
     * [randomMac] = true 时**随机生成一台新设备**（每请求换一枚新指纹的备用方案）：
     * 2026-12-24 实测「一码一号」——同一枚 qimei 给多个账号用立马被封；
     * 而每请求现申请的新码连打可过（try2223/magpie-marvis-2api 的对照结论）。
     */
    fun obtain(
        openid: String,
        epoch: Int = 0,
        nowMs: Long = System.currentTimeMillis(),
        nano: Long = System.nanoTime(),
        randomMac: Boolean = false,
    ): String {
        val mac = if (randomMac) randomMacString() else macForOpenid(openid, epoch)
        val guid = MessageDigest.getInstance("MD5")
            .digest("qimei-experimental-mac-v1:$mac".toByteArray(Charsets.US_ASCII)).toHex().uppercase()
        // 时钟精度必须到 100ns 量级：只用毫秒的话签名里的 fraction_us 恒为整千，
        // 上游会当成异常设备，只回一个占位响应。
        val nowNs = nowMs * 1_000_000L + Math.floorMod(nano, 1_000_000L)
        val timestampMs = nowNs / 1_000_000L
        val ticks100ns = nowNs / 100L

        val header = buildHeader(guid, timestampMs)
        val device = buildDevice(mac, guid)
        val key = randomBytes(16)
        val iv = randomBytes(16)
        val nonce = randomBytes(8)
        val padding = randomNonZero(221)

        val inner = QimeiCodec.encodeInnerFrame(
            header = QimeiCodec.encodeHeader(header),
            body = QimeiCodec.encodeDevicePayload(device),
            version = 1,
            key = hex(INNER_KEY_HEX),
        )
        val body = QimeiCodec.encodePacket(
            inner,
            QimeiCodec.PacketOptions(
                appKey = MarvisConstants.QIMEI_APP_KEY,
                rsaPublicKeyPem = RSA_PUBLIC_KEY,
                key = key,
                iv = iv,
                nonce = nonce,
                timestampMs = timestampMs,
                ticks100ns = ticks100ns,
                signingVersion = 0,
                seed8 = ByteArray(8),
                tail4 = ByteArray(4),
                signingEnabled = true,
                rsaPadding = padding,
            ),
        )

        val headers = mapOf(
            "Content-Type" to "application/json; charset=utf-8",
            "User-Agent" to "Mozilla/5.0 (Windows NT 6.1; Win64; x64; rv:89.0) Gecko/20100101 Firefox/89.0",
            "Connection" to "close",
            "Accept-Encoding" to "identity",
        )
        val conn = HttpSupport.open(
            url = ENDPOINT,
            method = "POST",
            headers = headers,
            body = String(body, Charsets.ISO_8859_1),
            connectTimeoutMs = 8_000,
            readTimeoutMs = 8_000,
        )
        val status = conn.responseCode
        val (text, fullyRead) = HttpSupport.readLimitedTracked(
            try { conn.inputStream } catch (_: Exception) { conn.errorStream }
        )
        HttpSupport.release(conn, fullyRead)
        if (status !in 200..299) throw IllegalStateException("QIMEI 上游 HTTP $status：${text.take(160)}")
        return QimeiCodec.decodeResponse(text, key, iv)
    }

    private fun buildHeader(guid: String, timestampMs: Long): Map<Int, Any> {
        val header = LinkedHashMap<Int, Any>()
        for (number in 1..13) header[number] = ByteArray(0)
        for ((number, value) in HEADER_VERSION_FIELDS) {
            header[number] = value.toByteArray(Charsets.UTF_8)
        }
        header[1] = 1
        header[2] = "$timestampMs${randomBytes(8).toHex()}".toByteArray(Charsets.US_ASCII)
        header[3] = 3
        header[4] = MarvisConstants.QIMEI_APP_KEY.toByteArray(Charsets.US_ASCII)
        header[5] = "5.1.4.2".toByteArray(Charsets.US_ASCII)
        header[6] = HEADER_APP_VERSION.toByteArray(Charsets.US_ASCII)
        header[8] = guid.toByteArray(Charsets.US_ASCII)
        header[9] = ByteArray(0)
        header[13] = 1
        return header
    }

    private fun buildDevice(mac: String, guid: String): Map<Int, Any> {
        val device = LinkedHashMap<Int, Any>()
        for ((number, value) in DEVICE_FIELDS) {
            device[number] = if (number == 49 || number == 53) value.toInt() else value.toByteArray(Charsets.UTF_8)
        }
        device[20] = mac.toByteArray(Charsets.US_ASCII)
        device[32] = guid.toByteArray(Charsets.US_ASCII)
        device[42] = "Synthetic Ethernet Adapter,6,$mac;".toByteArray(Charsets.US_ASCII)
        return device
    }

    private fun randomMacString(): String {
        val mac = ByteArray(6).also { RANDOM.nextBytes(it) }
        // 单播 + 本地管理位（首字节 bit0=0、bit1=1）：全零/多播 MAC 会被上游回占位响应
        mac[0] = ((mac[0].toInt() and 0xfc) or 0x02).toByte()
        return mac.toHex()
    }

    private fun randomBytes(size: Int): ByteArray = ByteArray(size).also { RANDOM.nextBytes(it) }

    private fun randomNonZero(size: Int): ByteArray {
        val out = ByteArray(size)
        for (index in 0 until size) {
            var byte = 0
            while (byte == 0) byte = RANDOM.nextInt(256)
            out[index] = byte.toByte()
        }
        return out
    }
}
