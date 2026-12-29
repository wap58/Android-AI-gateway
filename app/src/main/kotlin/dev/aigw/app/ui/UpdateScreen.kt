package dev.aigw.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.aigw.app.BuildChannel
import dev.aigw.app.ui.theme.LocalAppColors

/**
 * 软件更新页。
 *
 * 从「设置 → 关于软件」里的版本号点进来（更新越来越频繁，
 * 这些条目再挤在「设置」页底部会把关于段落切得很碎）。
 */
@Composable
fun UpdateScreen(state: AppUiState, viewModel: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    // 「项目地址」有两个仓库（本 fork / 上游原项目），让用户自己选
    var showRepoPicker by remember { mutableStateOf(false) }
    var showMirrorEditor by remember { mutableStateOf(false) }

    if (showRepoPicker) {
        AlertDialog(
            onDismissRequest = { showRepoPicker = false },
            title = { Text("打开哪个仓库？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    RepoOption(
                        title = "本项目（天元鼎）",
                        detail = "当前使用的版本、更新与 Issue 都在这里",
                        url = "github.com/wap58/Android-AI-gateway",
                    ) {
                        showRepoPicker = false
                        viewModel.openProjectRepo()
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    RepoOption(
                        title = "原项目（上游）",
                        detail = "天元鼎基于它二次开发，功能与实现思路的源头",
                        url = "github.com/xibai6668/Android-AI-gateway",
                    ) {
                        showRepoPicker = false
                        viewModel.openUpstreamRepo()
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRepoPicker = false }) { Text("取消") }
            },
        )
    }

    PageScaffold(
        title = "软件更新",
        subtitle = "版本、通道与下载",
        leading = { BackButton(onBack) },
    ) {
        SectionCard(enterIndex = 0) {
            SectionLabel("当前版本")
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = installedVersionLabel(context),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        // ★ 一眼分清 CI 包与正式版（2026-12-18 用户要求）：
                        //   由构建方注入的 build_channel 资源判定，不依赖版本号命名。
                        val isCi = BuildChannel.isCi(context)
                        Text(
                            text = if (isCi) "CI 测试版" else "正式版",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isCi) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .background(
                                    (if (isCi) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary)
                                        .copy(alpha = 0.14f),
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = "天元鼎 · 本地 OpenAI 兼容网关",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ActionRow(
                title = "检查更新",
                subtitle = if (state.updateChannel == UpdateChannel.Beta) {
                    "获取最新 CI 构建包（覆盖在 ci-latest 上）"
                } else {
                    "从 GitHub Releases 获取最新正式版"
                },
                meta = if (state.updateChecking) "检查中…" else "",
                enabled = !state.updateChecking,
            ) { viewModel.checkUpdate() }
            ActionRow(
                title = "项目地址",
                subtitle = "在浏览器打开源码仓库",
                meta = "GitHub",
            ) { showRepoPicker = true }
        }

        SectionCard(enterIndex = 1) {
            SectionLabel("更新通道")
            Text(
                text = "选择跟随哪条线。当前是${state.updateChannel.label}：${state.updateChannel.detail}。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ChannelPicker(
                current = state.updateChannel,
                onSelect = { viewModel.setUpdateChannel(it) },
            )
            Text(
                text = "说明：测试版直接取 CI 构建产物（每次代码改动都会重新打包），" +
                    "可能包含未验证的改动，出问题请切回公开版。切换通道后会立即重新检查一次。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(enterIndex = 2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("自动检查更新", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "打开应用时后台检测，每天最多一次（失败静默）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.autoCheckUpdate,
                    onCheckedChange = { viewModel.setAutoCheckUpdate(it) },
                )
            }
        }

        SectionCard(enterIndex = 3) {
            SectionLabel("下载镜像")
            val mirrors = state.updateCustomMirrors
            Text(
                text = if (mirrors.isEmpty()) {
                    "默认直连 GitHub 下载（不走镜像）。需要加速时在下面添加自定义镜像地址。"
                } else {
                    "当前使用自定义镜像（${mirrors.size} 个）：下载前会并发测速排序，直链兜底。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (mirrors.isNotEmpty()) {
                mirrors.forEach { m ->
                    Text(
                        text = m,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            ActionRow(
                title = "自定义镜像地址",
                subtitle = "默认直连 GitHub；填了镜像才走镜像（内置 3 个模板可改）",
                meta = if (mirrors.isEmpty()) "直连" else "${mirrors.size} 个",
            ) { showMirrorEditor = true }
        }
    }

    if (showMirrorEditor) {
        MirrorEditorDialog(
            current = state.updateCustomMirrors,
            onDismiss = { showMirrorEditor = false },
            onSave = { list ->
                viewModel.setUpdateCustomMirrors(list)
                showMirrorEditor = false
            },
            onReset = {
                viewModel.setUpdateCustomMirrors(emptyList())
                showMirrorEditor = false
            },
        )
    }
}

/**
 * 自定义下载镜像编辑弹窗：每行一个前缀（如 `https://ghproxy.kilvn.com/`）。
 * 镜像地址是「前缀」形式（下载时直接拼在 GitHub 原始直链前），不是完整替换地址。
 */
@Composable
private fun MirrorEditorDialog(
    current: List<String>,
    onDismiss: () -> Unit,
    onSave: (List<String>) -> Unit,
    onReset: () -> Unit,
) {
    // 自定义为空（= 默认直连）时，弹窗预填内置模板方便一键启用；不改直接「保存」等于走模板镜像
    var text by remember {
        mutableStateOf(
            if (current.isEmpty()) dev.aigw.app.update.ApkUpdater.mirrorTemplate().joinToString("\n")
            else current.joinToString("\n"),
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义下载镜像") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("镜像前缀（每行一个）") },
                    minLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "每行一个镜像前缀，示例：\nhttps://ghproxy.kilvn.com/\nhttps://gh.dpik.top/\nhttps://gh-proxy.com/\n" +
                        "留空保存 = 直连 GitHub（不走镜像）。地址必须是 https://github.com/ 开头直链的代理前缀（末尾带 /）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        text.split('\n').map { it.trim() }.filter { it.isNotEmpty() },
                    )
                },
            ) { onSave(text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }) }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onReset) { Text("清空（直连）") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

/** 选择器里的一项：标题 + 说明 + 仓库地址。 */
@Composable
private fun RepoOption(title: String, detail: String, url: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = LocalAppColors.current.goldStart,
        )
        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = url,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 通道单选：整行可点，右侧显示选中态（不用 RadioButton，避免和整体编辑式排版冲突）。 */
@Composable
private fun ChannelPicker(current: UpdateChannel, onSelect: (UpdateChannel) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        UpdateChannel.entries.forEach { channel ->
            val selected = channel == current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !selected) { onSelect(channel) }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = channel.label,
                        style = MaterialTheme.typography.titleSmall,
                        color = if (selected) LocalAppColors.current.goldStart else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = channel.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (selected) {
                    Text(
                        text = "当前",
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalAppColors.current.goldStart,
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun ActionRow(
    title: String,
    subtitle: String,
    meta: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (meta.isNotEmpty()) {
            Text(
                text = meta,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = "→",
            style = MaterialTheme.typography.bodyMedium,
            color = LocalAppColors.current.goldStart,
        )
    }
}

/** 原始 versionName（判断 CI 版 / 正式版用：CI 版带 `-ci.N` 后缀）。 */
private fun installedVersionName(context: android.content.Context): String = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
}.getOrDefault("")

/** 版本展示：versionName 去掉与 versionCode 重复的末段（0.1.1.42 → 0.1.1（build 42））。 */
@Composable
private fun installedVersionLabel(context: android.content.Context): String = runCatching {
    val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
    val name = pkg.versionName.orEmpty()
    @Suppress("DEPRECATION")
    val code = pkg.versionCode
    val parts = name.split('.')
    var display = if (parts.size > 3 && parts.last().toIntOrNull() == code) {
        parts.dropLast(1).joinToString(".")
    } else {
        name
    }
    // ★ 2026-12-19：CI 包也显示构建号（1.2.2-ci.33），否则只看「1.2.2」+ 徽标不知道是哪个 CI 包
    if (BuildChannel.isCi(context)) {
        val n = BuildChannel.ciNumber(context)
        if (n > 0 && !display.contains("-ci", ignoreCase = true)) display = "$display-ci.$n"
    }
    "$display（build $code）"
}.getOrDefault("未知")
