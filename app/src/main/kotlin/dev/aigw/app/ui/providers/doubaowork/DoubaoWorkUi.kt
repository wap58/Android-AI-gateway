package dev.aigw.app.ui.providers.doubaowork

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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import dev.aigw.app.ui.ChoiceChip
import dev.aigw.app.ui.SectionCard
import dev.aigw.app.ui.SectionLabel
import dev.aigw.app.ui.providers.ProviderUi
import dev.aigw.core.gateway.ProviderSettings
import dev.aigw.app.ui.providers.ProviderUiActions
import dev.aigw.core.pool.AccountStatus

/**
 * 豆包工作（www.doubao.com 电脑版）的界面。
 *
 * 登录：粘贴 Cookie（`sessionid=…; sessionid_ss=…`），或整段 JSON（含 deviceId/webId）。
 * 对话走 `/chat/completion`，工具调用走提示词桥。
 */
object DoubaoWorkUi : ProviderUi {

    override val id: String = "doubaowork"

    override fun description(): String = "豆包工作电脑版，Cookie 登录，支持对话/思考/提示词桥工具"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Chat,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    private const val LOGIN_URL = "https://www.doubao.com/chat/"
    private const val COOKIE_HOST = "www.doubao.com"
    private const val COOKIE_NAME = "sessionid"

    /** 设置里的 option 键：对话反代开关（"1" 开 / 其它值或缺失 = 关）。默认关。 */
    const val OPTION_CHAT_ENABLED = "chatEnabled"

    @Composable
    override fun SettingsSection(settings: ProviderSettings, onUpdate: (ProviderSettings) -> Unit) {
        val chatOn = settings.options[OPTION_CHAT_ENABLED] == "1"
        SectionCard(enterIndex = 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "对话反代",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (chatOn) "已开启：模型列表会出现豆包工作模型，可发起对话（当前反代不完美，不建议开启）"
                        else "已关闭（默认）：模型列表不出现豆包模型；签到与额度查询照常可用。当前对话反代不完美，不建议开启",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = chatOn,
                    onCheckedChange = { on ->
                        onUpdate(
                            settings.copy(
                                options = settings.options + (OPTION_CHAT_ENABLED to if (on) "1" else "0"),
                            ),
                        )
                    },
                )
            }
        }
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        SectionCard {
            SectionLabel("登录豆包工作")
            Text(
                text = "点下面的按钮，在弹出的页面里登录豆包（手机号/扫码）。登录完成后返回本页即可自动添加账号。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = {
                    actions.onCookieLogin(
                        id, LOGIN_URL, COOKIE_HOST, COOKIE_NAME, "", "", accounts.isNotEmpty(),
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
                            id, LOGIN_URL, COOKIE_HOST, COOKIE_NAME, "", "", true,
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
            SectionLabel("豆包工作额度")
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
                ChoiceChip("刷新额度", false) {
                    actions.onRefreshCredits(id, status.uid)
                }
                ChoiceChip("签到", false) {
                    actions.onAction(id, status.uid, "checkin", JsonObject())
                }
            }
            Text(
                text = "签到与额度查询独立可用；对话需在下方「对话反代」开关打开后才会启用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

