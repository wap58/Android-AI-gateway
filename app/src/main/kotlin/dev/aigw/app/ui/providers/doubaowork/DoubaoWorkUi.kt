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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import dev.aigw.app.ui.ChoiceChip
import dev.aigw.app.ui.SectionCard
import dev.aigw.app.ui.SectionLabel
import dev.aigw.app.ui.providers.ProviderUi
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

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var raw by remember { mutableStateOf("") }
        var note by remember { mutableStateOf("") }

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

        SectionCard {
            SectionLabel("或者粘贴 Cookie")
            Text(
                text = "在 www.doubao.com 登录后，从浏览器 F12 里复制完整 Cookie（至少含 sessionid / sessionid_ss）。" +
                    "也可粘贴 JSON（含 deviceId、webId）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = raw,
                onValueChange = { raw = it },
                label = { Text("Cookie 或账号 JSON") },
                singleLine = false,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("备注名（可选）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    val text = raw.trim()
                    if (text.isEmpty()) {
                        actions.onNotice("请先粘贴 Cookie")
                        return@Button
                    }
                    // 备注名放 JSON 里（凭证解析认 name）
                    val payload = if (text.startsWith("{")) {
                        text
                    } else if (note.trim().isNotEmpty()) {
                        JsonObject().apply {
                            addProperty("cookie", text)
                            addProperty("name", note.trim())
                        }.toString()
                    } else text
                    actions.onImport(id, payload)
                    raw = ""
                    note = ""
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("添加豆包工作账号")
            }
            Text(
                text = "deviceId 缺省时会自动向官方启动接口补齐。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
                text = "对话走官方网页接口；签到复用任务中心那套官方活动页脚本（打开页面自动完成）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

