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
import androidx.compose.ui.unit.dp
import dev.aigw.app.ui.SectionCard
import dev.aigw.app.ui.SectionLabel
import dev.aigw.app.ui.providers.ProviderUi
import dev.aigw.app.ui.providers.ProviderUiActions
import dev.aigw.core.pool.AccountStatus
import dev.aigw.core.provider.marvis.MarvisConstants

/**
 * 腾讯 Marvis（马维斯）供应商界面。
 *
 * 登录**只走应用内 WebView**（[ProviderUiActions.onInAppLogin]）：
 * 上游回调地址是 `yybadaccess.3g.qq.com/marvis_client_login/marvis_oauth` 这个外网地址，
 * 不是本机回环端口 —— 「系统浏览器登录」那条路会直接报「该供应商不支持浏览器登录」。
 * WebView 按该回调前缀拦截取 code。
 *
 * 登录方式（QQ / 微信）只在这一张卡片里选一次；不在设置区重复放。
 */
object MarvisUi : ProviderUi {

    override val id: String = MarvisConstants.ID

    private const val OPTION_LOGIN_TYPE = "loginType"
    private const val LOGIN_QQ = "qq"
    private const val LOGIN_WECHAT = "wechat"

    override fun description(): String =
        "腾讯 Marvis 马维斯（QQ/微信登录）：DeepSeek V4.1 Flash / HY-Vision，每天 1000 万计费 token"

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
                    text = "选 QQ 或微信后点下面的按钮，在弹出的页面里扫码/授权。登录完成后自动添加账号。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { actions.onInAppLogin(id, "") },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (accounts.isEmpty()) "$label 登录" else "$label 登录新账号")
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
            }
        }
    }
}
