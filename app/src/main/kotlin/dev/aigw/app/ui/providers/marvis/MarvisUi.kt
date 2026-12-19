package dev.aigw.app.ui.providers.marvis

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
 * 登录：QQ / 微信 OAuth（系统浏览器或应用内 WebView 截 marvis_oauth 回调），
 * 登录拿到 openid + access_token，随后 uskey 每次请求现签。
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

        SectionCard {
            SectionLabel("登录 Marvis 马维斯")
            Text(
                text = "点下面的按钮，在弹出的页面里用 $label 扫码/授权登录。登录完成后返回本页即可自动添加账号。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
            Button(
                onClick = { actions.onWebLogin(id, "") },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (accounts.isEmpty()) "$label 登录" else "$label 重新登录（换号）")
            }
            if (accounts.isNotEmpty()) {
                OutlinedButton(
                    onClick = { actions.onInAppLogin(id, "") },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("应用内登录（新开账号）")
                }
            }
            Text(
                text = "日额度：每号每天 1000 万计费 token（缓存读取不计费）；单号并发上限 2~3。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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

    @Composable
    override fun SettingsSection(
        settings: dev.aigw.core.gateway.ProviderSettings,
        onUpdate: (dev.aigw.core.gateway.ProviderSettings) -> Unit,
    ) {
        val loginType = settings.options[OPTION_LOGIN_TYPE]?.ifEmpty { LOGIN_QQ } ?: LOGIN_QQ
        SectionCard {
            SectionLabel("Marvis 登录方式")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onUpdate(settings.copy(options = settings.options + (OPTION_LOGIN_TYPE to LOGIN_QQ))) },
                    modifier = Modifier.weight(1f),
                ) { Text(if (loginType == LOGIN_QQ) "● QQ" else "QQ") }
                OutlinedButton(
                    onClick = { onUpdate(settings.copy(options = settings.options + (OPTION_LOGIN_TYPE to LOGIN_WECHAT))) },
                    modifier = Modifier.weight(1f),
                ) { Text(if (loginType == LOGIN_WECHAT) "● 微信" else "微信") }
            }
            Text(
                text = "QQ 与微信登录是同一腾讯账号体系的两种入口，额度通用；换登录方式后需要重新登录。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
