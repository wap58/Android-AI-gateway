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
}
