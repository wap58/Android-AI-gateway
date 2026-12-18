package dev.aigw.app.ui.providers.lingxi

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.aigw.app.ui.ChoiceChip
import dev.aigw.app.ui.SectionCard
import dev.aigw.app.ui.SectionLabel
import dev.aigw.app.ui.providers.ProviderUi
import dev.aigw.app.ui.providers.ProviderUiActions
import dev.aigw.core.pool.AccountStatus

/**
 * WPS 灵犀「网页 0 智点」节点的界面。
 *
 * 与主节点 [LingxiUi] 是同一份 wps_sid cookie，只是对话走网页 aigc 平面（不扣智点）。
 */
object LingxiWebUi : ProviderUi {

    override val id: String = "lingxi-web"

    override fun description(): String = "WPS 灵犀网页端（aigc 平面）：不扣智点，回答质量一般，偶尔用得上"

    private const val LOGIN_URL = "https://lingxi.kdocs.cn/"
    private const val COOKIE_HOST = "lingxi.kdocs.cn"
    private const val COOKIE_NAME = "wps_sid"
    private const val SSO_URL = "https://www.wps.cn/"
    private const val VERIFY_URL = "https://lingxi.kdocs.cn/api/aioffice/v1/sessions/plans"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Language,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        SectionCard {
            SectionLabel("登录 WPS 灵犀（网页 0 智点）")
            Text(
                text = "与主节点共用同一份 wps_sid。这个节点走网页端 aigc 平面，**不扣智点**。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = {
                    actions.onCookieLogin(
                        id, LOGIN_URL, COOKIE_HOST, COOKIE_NAME, SSO_URL, VERIFY_URL,
                        accounts.isNotEmpty(),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (accounts.isEmpty()) "网页登录" else "重新获取当前账号")
            }
            if (accounts.isNotEmpty()) {
                OutlinedButton(
                    onClick = {
                        actions.onCookieLogin(
                            id, LOGIN_URL, COOKIE_HOST, COOKIE_NAME, SSO_URL, VERIFY_URL,
                            true,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("登录其他账号")
                }
            }
        }
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        SectionCard {
            SectionLabel("智点余额（与主节点同账号）")
            Text(
                text = if (status.creditsKnown) "${status.credits}" else "—",
                style = MaterialTheme.typography.headlineSmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip("刷新额度", false) {
                    actions.onRefreshCredits(id, status.uid)
                }
            }
            Text(
                text = "网页 aigc 平面不扣智点；回答质量一般。签到在主节点的 WPS 灵犀里（同一份账号）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
