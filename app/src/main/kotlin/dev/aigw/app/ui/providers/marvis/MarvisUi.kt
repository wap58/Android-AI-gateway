package dev.aigw.app.ui.providers.marvis

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.Switch
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import dev.aigw.app.ui.SectionCard
import dev.aigw.app.ui.SectionLabel
import dev.aigw.app.ui.providers.ProviderUi
import dev.aigw.app.ui.providers.ProviderUiActions
import dev.aigw.core.gateway.ProviderSettings
import dev.aigw.core.pool.AccountStatus
import com.google.gson.JsonObject
import dev.aigw.core.provider.marvis.MarvisConstants

/**
 * 腾讯 Marvis（马维斯）供应商界面。
 *
 * 登录：
 * - 应用内 WebView（onInAppLogin）：微信扫码通常可用；QQ 授权页在 WebView 里会被
 *   腾讯判「环境异常，禁止登录」——所以另给「复制授权链接 / 浏览器打开」
 * - 系统浏览器打开授权链接 → 登录完成 → 复制地址栏的 marvis_oauth?...&code=… → 粘贴导入
 */
object MarvisUi : ProviderUi {

    override val id: String = MarvisConstants.ID

    private const val OPTION_LOGIN_TYPE = "loginType"
    private const val LOGIN_QQ = "qq"
    private const val LOGIN_WECHAT = "wechat"

    override fun description(): String =
        "腾讯 Marvis 马维斯（QQ/微信登录）：DeepSeek V4.1 Flash / HY-Vision，每天 1000 万计费 token"

    /** 设置里的 option 键：每请求新 qimei36（备选方案；"1" 开，默认 0）。 */
    private const val OPTION_FRESH_QIMEI = "freshQimei"
    private const val OPTION_TOOLS_PACK = "toolsPack"
    private const val OPTION_SYSTEM_TO_USER = "systemToUser"

    @Composable
    override fun SettingsSection(settings: ProviderSettings, onUpdate: (ProviderSettings) -> Unit) {
        val freshOn = settings.options[OPTION_FRESH_QIMEI] == "1"
        SectionCard(enterIndex = 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "每请求新设备指纹",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (freshOn)
                            "已开启：忽略账号/全局官方指纹，每次请求向 snowflake 现申请一枚新 qimei36（多一次网络往返约 50–200ms）"
                        else
                            "关闭（默认）：用账号的官方 qimei36（一码一号）。开启后适用于「一个码只能给一个账号用」的场景：每请求新码不与其他账号共用",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = freshOn,
                    onCheckedChange = { on ->
                        onUpdate(
                            settings.copy(
                                options = settings.options + (OPTION_FRESH_QIMEI to if (on) "1" else "0"),
                            ),
                        )
                    },
                )
            }
        }
        // 2026-12-31 / 2027-01-01 上游两轮收紧（try2223/magpie-marvis-2api 0.5.14/0.5.15）
        val toolsPackOn = settings.options[OPTION_TOOLS_PACK] != "0"
        val sysToUserOn = settings.options[OPTION_SYSTEM_TO_USER] != "0"
        SectionCard(enterIndex = 2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "工具打包（toolsPack）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (toolsPackOn)
                            "已开启（默认）：全部工具打包进唯一的 invoke_mcp_tool（上游 12-31 起 tools 多了就 403，部分账号 tools 非空即 403）"
                        else "已关闭：原样发送 tools 列表",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = toolsPackOn,
                    onCheckedChange = { on ->
                        onUpdate(settings.copy(options = settings.options + (OPTION_TOOLS_PACK to if (on) "1" else "0")))
                    },
                )
            }
        }
        SectionCard(enterIndex = 3) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "system 折成 user（systemToUser）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (sysToUserOn)
                            "已开启（默认）：发送前把 system 折成首条 user 消息（上游 12-28 起拒绝任何非空 system）"
                        else "已关闭：保留 system 原样发送",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = sysToUserOn,
                    onCheckedChange = { on ->
                        onUpdate(settings.copy(options = settings.options + (OPTION_SYSTEM_TO_USER to if (on) "1" else "0")))
                    },
                )
            }
        }
    }

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Chat,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        val clipboard = LocalClipboardManager.current
        val loginType = actions.providerOptionOf(id, OPTION_LOGIN_TYPE, LOGIN_QQ)
        val label = if (loginType == LOGIN_WECHAT) "微信" else "QQ"
        var raw by remember { mutableStateOf("") }
        var expanded by remember { mutableStateOf(false) }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard {
                SectionLabel("登录 Marvis 马维斯")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { actions.onUpdateProviderOption(id, OPTION_LOGIN_TYPE, LOGIN_QQ) },
                        modifier = Modifier.weight(1f),
                    ) { Text(if (loginType == LOGIN_QQ) "● QQ" else "QQ") }
                    OutlinedButton(
                        onClick = { actions.onUpdateProviderOption(id, OPTION_LOGIN_TYPE, LOGIN_WECHAT) },
                        modifier = Modifier.weight(1f),
                    ) { Text(if (loginType == LOGIN_WECHAT) "● 微信" else "微信") }
                }
                Text(
                    text = "先选 QQ 或微信。应用内登录在弹窗里扫码/授权；QQ 若提示「环境异常，禁止登录」，改点「复制授权链接」，用手机浏览器或另一台设备打开完成授权，再把地址栏链接粘贴到下面导入。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { actions.onInAppLogin(id, "") },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("$label 登录（应用内）")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            actions.onLoginUrl(id, "") { url -> clipboard.setText(AnnotatedString(url)) }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("复制授权链接") }
                    OutlinedButton(
                        onClick = {
                            actions.onLoginUrl(id, "") { url -> actions.onOpenUrl(url) }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("浏览器打开") }
                }
                OutlinedButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (expanded) "收起粘贴回调链接" else "粘贴回调链接导入")
                }
                if (expanded) {
                    OutlinedTextField(
                        value = raw,
                        onValueChange = { raw = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 6,
                        label = { Text("回调链接（含 code）") },
                    )
                    Button(
                        onClick = {
                            actions.onImport(id, raw.trim())
                            raw = ""
                        },
                        enabled = raw.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("导入")
                    }
                }
                Text(
                    text = "日额度：每号每天 1000 万计费 token（缓存读取不计费）；单号并发上限 2~3。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        SectionCard {
            SectionLabel("Marvis 额度")
            Text(
                text = if (status.creditsKnown) "${status.credits}" else "—",
                style = MaterialTheme.typography.headlineSmall,
            )
            if (status.detail.isNotEmpty()) {
                Text(
                    text = status.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { actions.onRefreshCredits(id, status.uid) }) {
                    Text("刷新额度")
                }
                OutlinedButton(
                    onClick = { actions.onAction(id, status.uid, MarvisConstants.ACTION_ROTATE_DEVICE, JsonObject()) },
                ) {
                    Text("更换设备指纹")
                }
            }
            Text(
                text = "被风控拦截（4100404）时点「更换设备指纹」：换一台设备（新 MAC / 新 qimei36）再试；" +
                    "多账号会自动切换被风控的账号，单账号冷却 60 秒后再试。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 官方真设备指纹：上游 2026-11-18 起只认官方客户端 Beacon SDK 算出的 qimei36，
            // 第三方向 snowflake 申请的指纹实测一律 4100404（形状和指纹缺一不可）。
            var qimei by remember { mutableStateOf("") }
            Text(
                text = "官方设备指纹（qimei36，可选）：填官方 Marvis 客户端算出的 36 位值，" +
                    "否则用自动申请的指纹（容易被风控拦）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = qimei,
                onValueChange = { qimei = it.trim() },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("官方 qimei36（36 位十六进制）") },
            )
            OutlinedButton(
                onClick = {
                    actions.onAction(
                        id, status.uid, MarvisConstants.ACTION_SET_QIMEI,
                        JsonObject().apply { addProperty("qimei36", qimei) },
                    )
                },
                enabled = qimei.length == 36,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("保存官方设备指纹")
            }
        }
    }
}
