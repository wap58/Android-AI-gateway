package dev.aigw.app.update

import android.app.DownloadManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings

/**
 * 应用内更新：下载 APK 并直接拉起系统安装器，不再跳浏览器。
 *
 * ## 为什么用 DownloadManager
 *
 * 自己写输出流要处理断点续传、进度、通知栏、Wi-Fi 切换重试；
 * `DownloadManager` 是系统组件，这些全部代劳，而且**App 被杀也能继续下载**。
 *
 * ## 为什么不需要 FileProvider
 *
 * 下载落在公共 `Download/TYD` 目录，Android 10+ 的分区存储不允许应用用文件路径访问它。
 * 但 `DownloadManager.getUriForDownloadedFile(id)` 会直接给出系统托管的 `content://` URI，
 * 安装器可以正常读 —— 比自建 FileProvider 更省事，也不用暴露自己的缓存目录。
 *
 * ## 已知限制
 *
 * - 首次安装需要用户允许「安装未知应用」：这是系统强制，App 只能引导跳转
 * - 部分 ROM 会二次确认，属正常
 */
object ApkUpdater {

    /** 下载子目录：公共下载目录下的 TYD（天元鼎缩写）。 */
    private const val SUBDIR = "TYD"

    /**
     * **默认不再走镜像**：2026-12-29 起，默认直接用 GitHub 原始直链下载；
     * 下面的 3 条只是「自定义镜像地址」里的预填模板（可改可删），不再作为内置默认生效。
     *
     * 2026-12-21 实测（沙箱网络，512KB Range）：
     * ghproxy.kilvn.com 1.0s / gh.dpik.top 6.6s / gh-proxy.com 10.7s。
     * 用户在更新页填了自定义镜像时才会用它们；留空 = 直连。
     */
    private val MIRROR_TEMPLATE = listOf(
        "https://ghproxy.kilvn.com/",
        "https://gh.dpik.top/",
        "https://gh-proxy.com/",
    )

    /**
     * 生效的镜像列表：**只有用户自定义（更新页填写）才生效**；留空返回空表 = 直连 GitHub。
     *
     * 每次调用现读：用户在更新页改完立刻生效，不用重启。返回值都补上结尾 `/`。
     */
    fun mirrors(custom: List<String>): List<String> {
        return custom.map { it.trim() }.filter { it.isNotEmpty() }
            .map { if (it.endsWith("/")) it else "$it/" }
    }

    /** 编辑弹窗里预填的镜像模板（可改可删；保存后才生效）。 */
    fun mirrorTemplate(): List<String> = MIRROR_TEMPLATE

    /** 下载任务 id → 已注册的完成监听（用 id 区分，避免多任务串扰）。 */
    private var activeDownloadId = -1L

    /**
     * 开始下载 APK。
     *
     * @param context 上下文
     * @param url APK 直链（GitHub Release asset 的 browser_download_url）
     * @param version 用于文件名，便于用户辨认
     * @return 下载任务 id；失败返回 -1
     */
    fun download(context: Context, url: String, version: String, attempt: Int = 0): Long {
        // 换镜像重下时文件名必须变：同名目标文件已存在（上一次失败留下的半截文件）
        // 会让 DownloadManager 直接报 ERROR_FILE_ALREADY_EXISTS，
        // 于是每个镜像都失败，用户看到「所有下载地址都失败了」。
        val fileName = if (attempt == 0) {
            "tianyuanding-$version.apk"
        } else {
            "tianyuanding-$version-$attempt.apk"
        }
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("天元鼎 $version")
            .setDescription("正在下载更新…")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            // 落到公共下载目录的 TYD 子目录：用户用文件管理器就能找到安装包。
            // Android 10+ 有分区存储，应用不能直接写 /sdcard，但 DownloadManager 是系统组件，
            // setDestinationInExternalPublicDir 是官方允许的写法（无需额外权限）。
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "$SUBDIR/$fileName")
            .setMimeType("application/vnd.android.package-archive")
            .apply {
                // 允许在计费网络下也下载：用户已经在等更新，不该因为没连 Wi-Fi 就卡住
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
            }

        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: return -1L
        val id = runCatching { dm.enqueue(request) }.getOrNull() ?: return -1L
        activeDownloadId = id
        return id
    }

    /**
     * 按顺序尝试的下载地址列表：**用户配置了自定义镜像时**镜像在前、GitHub 直链兜底；
     * 没配置（默认）→ 只有 GitHub 直链。
     *
     * 之所以把直链放最后：国内网络下它可能较慢，但镜像全挂时它仍是唯一能用的。
     */
    fun downloadCandidates(original: String, customMirrors: List<String> = emptyList()): List<String> {
        if (!original.startsWith("https://github.com/")) return listOf(original)
        return mirrors(customMirrors).map { it + original } + original
    }

    /**
     * 并发测速后按「可用优先、速度快优先」重排下载地址。
     *
     * 为什么要测速：自定义镜像的顺序不代表速度，镜像的可用性和速度会随时间、网络、地区变化
     * （公益镜像尤其如此）。原来永远先试 gh-proxy.com，它今天慢或挂了用户就得白等一轮超时。
     *
     * 探测用 HTTP Range 只取文件头部 512KB，既避开整包流量又能真实反映带宽；
     * 4 条线路并行探，最慢也就 timeoutMs（8 秒）。
     *
     * @return 排好序的候选列表；探测全部失败时回退到原来的固定顺序（不能因为测速失败就不给地址）
     */
    fun rankedCandidates(original: String, customMirrors: List<String> = emptyList()): List<String> {
        val mirrors = mirrors(customMirrors)
        val candidates = downloadCandidates(original, customMirrors)
        if (candidates.size <= 1) return candidates
        val scored = candidates.map { url ->
            val score = runCatching { probeSpeed(url, mirrors) }.getOrDefault(0L)
            url to score
        }
        // 探测成功的（score > 0）按速度降序；失败的全部保留在后，顺序不变（仍可作后备）
        val ok = scored.filter { it.second > 0 }.sortedByDescending { it.second }
        val failed = scored.filter { it.second <= 0 }
        if (ok.isEmpty()) return candidates
        return (ok + failed).map { it.first }
    }

    /**
     * 探测单条线路的下载带宽（字节/秒）；失败返回 0。
     *
     * 镜像本身就是国内入口，绕开用户代理；直连则尊重系统代理设置。
     */
    private fun probeSpeed(
        url: String,
        mirrors: List<String> = emptyList(),
        probeBytes: Int = 512 * 1024,
        timeoutMs: Int = 8_000,
    ): Long {
        var conn: java.net.HttpURLConnection? = null
        try {
            val isMirror = mirrors.any { url.startsWith(it) }
            val opened = if (isMirror) {
                java.net.URL(url).openConnection(java.net.Proxy.NO_PROXY)
            } else {
                java.net.URL(url).openConnection()
            }
            conn = (opened as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("Range", "bytes=0-${probeBytes - 1}")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", "ai-gateway-android")
            }
            if (conn.responseCode !in 200..299) return 0L
            val startedAt = System.currentTimeMillis()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            conn.inputStream.use { input ->
                while (total < probeBytes) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    // 够一段时间就停：小文件会提前 EOF，用实际字节算带宽
                    if (System.currentTimeMillis() - startedAt >= 1_200) break
                }
            }
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1)
            // 低于 16KB 说明基本没传起来（多为镜像限流/空响应），按不可用处理
            if (total < 16 * 1024) return 0L
            return total * 1_000 / elapsed
        } catch (_: Exception) {
            return 0L
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 下载目录（公共 Download/TYD），供界面提示用户去哪里找安装包。 */
    fun downloadDirLabel(): String = "下载/$SUBDIR"

    /**
     * 取已下载完成的 APK 的 content URI。
     *
     * Android 10+ 无法通过文件路径访问公共目录，只能让 DownloadManager
     * 给出它自己的 content:// URI —— 安装器可以直接读这个 URI。
     */
    fun downloadedUri(context: Context): Uri? {
        if (activeDownloadId < 0) return null
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return null
        return runCatching { dm.getUriForDownloadedFile(activeDownloadId) }.getOrNull()
    }

    /** 查询下载状态：完成 / 失败 / 进行中。 */
    fun downloadState(context: Context): DownloadState {
        if (activeDownloadId < 0) return DownloadState.Idle
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: return DownloadState.Failed("系统下载服务不可用")
        val cursor = runCatching {
            dm.query(DownloadManager.Query().setFilterById(activeDownloadId))
        }.getOrNull() ?: return DownloadState.Failed("无法查询下载状态")
        cursor.use {
            if (!it.moveToFirst()) return DownloadState.Failed("下载任务不存在")
            val statusIdx = it.getColumnIndex(DownloadManager.COLUMN_STATUS)
            val reasonIdx = it.getColumnIndex(DownloadManager.COLUMN_REASON)
            val status = if (statusIdx >= 0) it.getInt(statusIdx) else -1
            val reason = if (reasonIdx >= 0) it.getInt(reasonIdx) else 0
            return when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> DownloadState.Done
                DownloadManager.STATUS_FAILED -> DownloadState.Failed(describeFailure(reason))
                DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PENDING -> DownloadState.Running
                DownloadManager.STATUS_PAUSED -> DownloadState.Running
                else -> DownloadState.Running
            }
        }
    }

    /** 把 DownloadManager 的失败原因翻成人话。 */
    private fun describeFailure(reason: Int): String = when (reason) {
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "存储空间不足"
        DownloadManager.ERROR_FILE_ERROR -> "文件写入失败"
        DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_UNHANDLED_HTTP_CODE ->
            "网络数据错误（可能是下载链接失效）"
        DownloadManager.ERROR_CANNOT_RESUME -> "无法续传，请重试"
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "重定向次数过多"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "存储设备不可用"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "同名文件已存在"
        DownloadManager.ERROR_UNKNOWN -> "未知错误（请检查网络后重试）"
        else -> "下载失败（reason=$reason）"
    }

    /** 下载状态。 */
    sealed interface DownloadState {
        data object Idle : DownloadState
        data object Running : DownloadState
        data object Done : DownloadState
        data class Failed(val message: String) : DownloadState
    }

    /**
     * 清理下载目录里「过期的天元鼎安装包」。
     *
     * 每次在线更新都会在 `Download/TYD` 留一个 `tianyuanding-*.apk`，累积几十个很占空间。
     * 规则：
     *  - **保留**：本次安装用的那个（`keep`）与 DownloadManager 里状态不是成功的（还在下/下载中）；
     *  - DownloadManager 里有记录的旧条目 → `remove(id)` 让系统把文件删掉；
     *  - 没有 DownloadManager 记录、但文件还在（手动下载 / 记录被清）的 `tianyuanding-*.apk`
     *    → 用 MediaStore 按路径删（Android 10+ 应用管不到公共目录的原生 File 删，只能走 MediaStore）。
     *
     * 只删 `Download/TYD` 下文件名以 `tianyuanding-` 开头、以 `.apk` 结尾的；其它文件一概不动。
     * 整个过程包在 runCatching 里：清理失败绝不能影响更新本身。
     *
     * @param keepUri 本次要安装的那个 APK 的 URI（不删它）
     * @return 删掉的文件数（估算，仅用于日志/提示）
     */
    fun cleanupOldDownloads(context: Context, keepUri: Uri?): Int {
        var removed = 0
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        val active = activeDownloadId
        // ★ 必须用「文件名」比，不能比 URI（2026-12-31 用户报的 bug）。
        //   keepUri 是 content:// 形式（getUriForDownloadedFile 给的，形如 content://downloads/all_downloads/149），
        //   而 COLUMN_LOCAL_URI 是 file:// 形式、MediaStore 的 DATA 是 /storage/... 路径——
        //   三种形式永远不相等 → 刚下载完那个包被当成「旧包」删掉 → 系统安装器报「解析程序包时出现问题」。
        val keepName = keepApkName(dm, active, keepUri)
        // 1) DownloadManager 记录：成功的旧条目 remove（系统会把文件一起删）
        if (dm != null) {
            val query = DownloadManager.Query()
            runCatching {
                dm.query(query)?.use { c ->
                    val idIdx = c.getColumnIndex(DownloadManager.COLUMN_ID)
                    val uriIdx = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                    val statusIdx = c.getColumnIndex(DownloadManager.COLUMN_STATUS)
                    while (c.moveToNext()) {
                        val id = if (idIdx >= 0) c.getLong(idIdx) else -1L
                        val local = if (uriIdx >= 0) c.getString(uriIdx).orEmpty() else ""
                        val status = if (statusIdx >= 0) c.getInt(statusIdx) else -1
                        if (id == active) continue
                        if (status != DownloadManager.STATUS_SUCCESSFUL) continue
                        val path = Uri.parse(local).path.orEmpty()
                        if (!isTyDUpdateApk(path)) continue
                        if (keepName.isNotEmpty() && baseNameOf(path) == keepName) continue
                        if (runCatching { dm.remove(id) }.getOrDefault(0) > 0) removed++
                    }
                }
            }
        }
        // 2) 目录里已无 DM 记录的遗留文件（记录被清、手动放进去的）→ MediaStore 删
        runCatching {
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Downloads.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Files.getContentUri("external")
            }
            val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME)
            // 只查同名模式的条目：整库扫一遍太慢（Downloads 里可能有成百上千条）
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("tianyuanding-%.apk")
            context.contentResolver.query(collection, projection, selection, args, null)?.use { c ->
                val idIdx = c.getColumnIndex(MediaStore.MediaColumns._ID)
                val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val id = if (idIdx >= 0) c.getLong(idIdx) else -1L
                    val data = if (dataIdx >= 0) c.getString(dataIdx).orEmpty() else ""
                    val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else ""
                    if (id < 0) continue
                    if (!isTyDUpdateApk(data.ifEmpty { name })) continue
                    if (keepName.isNotEmpty() && (name == keepName || baseNameOf(data) == keepName)) continue
                    val uri = ContentUris.withAppendedId(collection, id)
                    if (runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)) removed++
                }
            }
        }
        return removed
    }

    /** 路径/URI 的末段文件名。 */
    private fun baseNameOf(path: String): String = path.replace('\\', '/').substringAfterLast('/')

    /**
     * 本次要保留的那个 APK 的**文件名**（不含目录）。
     *
     * 从 DownloadManager 的 active 记录取（COLUMN_LOCAL_URI 的末段）；
     * 取不到就退回 [keepUri] 末段（若它以 .apk 结尾，说明给的是文件名）。
     * 都拿不到返回空串（那就不做「按名保留」，仍受 `id == active` 保护）。
     */
    private fun keepApkName(dm: DownloadManager?, activeId: Long, keepUri: Uri?): String {
        if (dm != null && activeId >= 0) {
            val fromDm = runCatching {
                dm.query(DownloadManager.Query().setFilterById(activeId))?.use { c ->
                    if (!c.moveToFirst()) return@use ""
                    val idx = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                    if (idx < 0) return@use ""
                    baseNameOf(Uri.parse(c.getString(idx).orEmpty()).path.orEmpty())
                }.orEmpty()
            }.getOrDefault("")
            if (fromDm.isNotEmpty()) return fromDm
        }
        val fromUri = keepUri?.lastPathSegment.orEmpty()
        return if (fromUri.endsWith(".apk", ignoreCase = true)) fromUri else ""
    }

    /** 是不是 `Download/TYD` 下的天元鼎更新包（只看路径/文件名，不碰别的文件）。 */
    private fun isTyDUpdateApk(pathOrName: String): Boolean {
        val p = pathOrName.replace('\\', '/')
        val name = p.substringAfterLast('/')
        if (!name.startsWith("tianyuanding-") || !name.endsWith(".apk", ignoreCase = true)) return false
        // 目录要求：只要路径带 /Download/TYD/ 或就只有文件名
        return p.contains("/Download/TYD/", ignoreCase = true) || p.equals(name)
    }

    /**
     * 拉起系统安装器。
     *
     * @return null 表示成功；非 null 是失败原因（给界面提示）
     */
    fun install(context: Context, apk: Uri): String? {
        val uri = apk
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            null
        }.getOrElse { "无法打开安装器：${it.message}" }
    }

    /** 是否已允许安装未知来源应用（Android 8+ 按应用授权）。 */
    fun canInstall(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    /** 跳转到「安装未知应用」授权页。 */
    fun openInstallPermission(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

}
