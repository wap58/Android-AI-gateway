package dev.aigw.app

import android.content.Context

/**
 * 构建通道标记（CI 测试版 / 正式版）。
 *
 * ★ 2026-12-18 用户要求：**不改版本号命名规则**（versionName 仍是 `1.2.2`），
 *   由构建方注入一个资源字符串 `build_channel`：
 *   - CI workflow：`gradle :app:assembleRelease -PtydBuildChannel=ci` → `build_channel="ci"`
 *   - 正式发布 / 本地构建：默认 `formal`
 *
 * App 读这个资源来显示「CI 测试版 / 正式版」徽标，并在更新比较时把本机当作预发布，
 * 这样从 CI 包切回公开版也能检测到正式版更新（否则同号 1.2.2 判成已是最新）。
 */
object BuildChannel {

    const val CI = "ci"
    const val FORMAL = "formal"

    /** 读构建注入的通道标记；读不到（老包没有这个资源）时按 `formal` 处理。 */
    fun channelOf(context: Context): String = runCatching {
        context.getString(R.string.build_channel).trim().lowercase()
    }.getOrDefault(FORMAL)

    fun isCi(context: Context): Boolean = channelOf(context) == CI

    /** 界面徽标文案。 */
    fun badge(context: Context): String = if (isCi(context)) "CI 测试版" else "正式版"

    /**
     * 构建时注入的 CI 构建号（`.ci-build-number`）；读不到 / 正式版返回 0。
     *
     * ★ 用于「是否真有新版本」比较：远端 CI 版本号形如 `1.2.2-ci.33`，
     *   本地也必须带上同一串号才能判出「同号不算更新」。
     */
    fun ciNumber(context: Context): Int = runCatching {
        context.getString(R.string.build_ci_number).trim().toIntOrNull() ?: 0
    }.getOrDefault(0)

    /** 带构建号的完整本地版本串（`1.2.2-ci.33`），展示/比较用。 */
    fun fullVersion(context: Context, versionName: String): String {
        if (!isCi(context)) return versionName
        val n = ciNumber(context)
        return if (n > 0) "$versionName-ci.$n" else "$versionName-ci"
    }
}
