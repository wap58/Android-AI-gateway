package dev.aigw.app.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.aigw.core.tunnel.I996Tunnel

/** 内网穿透（i996.me）：填 Token → 开关 → 显示公网地址。 */
@Composable
fun TunnelScreen(state: AppUiState, viewModel: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val settings = state.i996
    val status = state.i996Status

    var token by remember(settings.token) { mutableStateOf(settings.token) }
    var portText by remember(settings.localPort) { mutableStateOf(if (settings.localPort > 0) settings.localPort.toString() else "") }

    // 页面内状态轮询：后台状态回调已写入 state，这里仅兜底（例如断开重连后刷新）
    LaunchedEffect(Unit) {
        while (true) {
            viewModel.refreshI996Status()
            kotlinx.coroutines.delay(1_500)
        }
    }

    PageScaffold(
        title = "内网穿透",
        subtitle = "i996.me · 远程访问你的网关",
        leading = { BackButton(onBack) },
    ) {
        SectionCard(enterIndex = 0) {
            SectionLabel("安全要求")
            val noKey = state.settings.allowNoKey
            val emptyKey = state.settings.apiKey.isBlank()
            val ok = !noKey && !emptyKey
            Text(
                text = if (ok) {
                    "已满足：无 Key 调用已关闭，且已设置 API Key。公网访问必须携带该 Key。"
                } else {
                    buildString {
                        append("未满足，开启前请去「接入设置」：")
                        if (noKey) append("① 关闭「无 Key 调用」 ")
                        if (emptyKey) append("② 设置 API Key")
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.error,
            )
        }

        SectionCard(enterIndex = 1) {
            SectionLabel("连接")
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TunnelDot(status.phase)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = when (status.phase) {
                            I996Tunnel.Phase.CONNECTED -> "已连接"
                            I996Tunnel.Phase.CONNECTING -> "连接中"
                            I996Tunnel.Phase.FAILED -> "连接失败"
                            I996Tunnel.Phase.STOPPED -> "未连接"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (status.message.isNotEmpty()) {
                        Text(
                            text = status.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Switch(
                    checked = settings.enabled,
                    onCheckedChange = { checked ->
                        val t = token.trim()
                        if (checked && t.isEmpty()) {
                            viewModel.notice("请先填写 Token")
                        } else if (checked && state.settings.allowNoKey) {
                            viewModel.notice("开公网穿透前，先在「接入设置」关闭「无 Key 调用」")
                        } else if (checked && state.settings.apiKey.isBlank()) {
                            viewModel.notice("开公网穿透前，先在「接入设置」设置 API Key")
                        } else {
                            val parsedPort = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: 0
                            if (settings.token != t || settings.localPort != parsedPort) {
                                viewModel.updateI996Settings(
                                    settings.copy(enabled = checked, token = t, localPort = parsedPort),
                                )
                            } else {
                                viewModel.setI996Enabled(checked)
                            }
                        }
                    },
                )
            }
            if (status.connected && status.publicUrl.isNotEmpty()) {
                Text(
                    text = "公网地址（已复制到剪贴板）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AddressTile(status.publicUrl) {
                    clipboard.setText(AnnotatedString(status.publicUrl))
                    Toast.makeText(context, "已复制公网地址", Toast.LENGTH_SHORT).show()
                }
                if (status.remotePort > 0) {
                    Text(
                        text = "服务端分配端口 ${status.remotePort}（公网入口走 443 域名，不需要这个端口）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        SectionCard(enterIndex = 2) {
            SectionLabel("Token")
            OutlinedTextField(
                value = token,
                onValueChange = { token = it.trim() },
                label = { Text("i996 Token") },
                placeholder = { Text("公众号「敲代码斯基」获取") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                label = { Text("本地端口（留空 = 网关端口 ${state.port}）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlineActionButton("保存并应用") {
                val parsedPort = portText.toIntOrNull()
                if (portText.isNotEmpty() && (parsedPort == null || parsedPort !in 1..65535)) {
                    viewModel.notice("端口需要在 1~65535 之间")
                } else {
                    val updated = settings.copy(token = token.trim(), localPort = parsedPort ?: 0)
                    viewModel.updateI996Settings(updated)
                    viewModel.notice(
                        if (updated.enabled && updated.token.isNotEmpty()) "已保存，正在按新配置连接" else "已保存",
                    )
                }
            }
            Text(
                text = "免费号走 SSH 反向隧道（i996.me:8222，用户名即 Token）；" +
                    "公网地址形如 https://<账号>.i996.me，转发到本机的网关端口。" +
                    "需要断线自动重连，开关保持开启即可。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

    }
}

@Composable
private fun TunnelDot(phase: I996Tunnel.Phase) {
    val color = when (phase) {
        I996Tunnel.Phase.CONNECTED -> MaterialTheme.colorScheme.tertiary
        I996Tunnel.Phase.CONNECTING -> MaterialTheme.colorScheme.primary
        I996Tunnel.Phase.FAILED -> MaterialTheme.colorScheme.error
        I996Tunnel.Phase.STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }
    Box(
        Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(color),
    )
}
