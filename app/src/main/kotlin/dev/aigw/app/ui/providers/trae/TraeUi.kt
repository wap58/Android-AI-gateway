package dev.aigw.app.ui.providers.trae

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.Button
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import dev.aigw.app.ui.AccountCardShell
import dev.aigw.app.ui.ChoiceChip
import dev.aigw.app.ui.OutlineActionButton
import dev.aigw.app.ui.PagedAccountList
import dev.aigw.app.ui.RegionSelector
import dev.aigw.app.ui.SectionCard
import dev.aigw.app.ui.SectionLabel
import dev.aigw.app.ui.accountStatusText
import dev.aigw.app.ui.providers.ProviderUi
import dev.aigw.app.ui.providers.ProviderUiActions
import dev.aigw.core.gateway.ProviderSettings
import dev.aigw.core.pool.AccountStatus
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.trae.TraeRegion

object TraeUi : ProviderUi {

    override val id: String = "trae"

    // 国内 / 国际是两套独立账号：账号列表由本组件按滑块区域过滤后自行渲染
    override val managesOwnAccounts: Boolean get() = true

    override fun description(): String = "网页登录导入，走 SOLO 免费通道（国内/国际）"

    /** 设置里的 option 键：对话反代开关（"0" 关 / 其它值或缺失 = 开）。默认开。 */
    const val OPTION_CHAT_ENABLED = "chatEnabled"

    @Composable
    override fun SettingsSection(settings: ProviderSettings, onUpdate: (ProviderSettings) -> Unit) {
        val chatOn = settings.options[OPTION_CHAT_ENABLED] != "0"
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
                        text = if (chatOn) "已开启：模型列表会出现 Trae 模型，可发起对话（上游昨夜起开始端点风控，随时可能被拒；被拒时关掉这个开关即可）"
                        else "已关闭：模型列表不出现 Trae 模型；额度查询与签到照常可用。上游风控收紧时可以先关掉",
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
    override fun Icon(modifier: Modifier) {
        MaterialIcon(
            imageVector = Icons.Filled.SmartToy,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var expanded by remember { mutableStateOf(false) }
        var raw by remember { mutableStateOf("") }
        // 滑块状态持久化在供应商设置里（region=cn/global）；引擎开登录页时按它选 host
        var global by rememberSaveable {
            mutableStateOf(actions.providerOptionOf(id, "region", "cn") == "global")
        }
        val region = if (global) TraeRegion.INTL.id else TraeRegion.CN.id

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard(enterIndex = 0) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MaterialIcon(
                            Icons.Filled.Language,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        SectionLabel("服务区域")
                    }
                    RegionSelector(
                        isGlobal = global,
                        onSelectGlobal = { isGlobal ->
                            global = isGlobal
                            actions.onUpdateProviderOption(id, "region", if (isGlobal) "global" else "cn")
                        },
                    )
                }
                SectionLabel(if (global) "登录 · 国际版 trae.ai" else "登录 · 国内版 trae.cn")
                Button(
                    onClick = { actions.onWebLogin(id, region) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (global) "在浏览器中打开国际版登录页" else "在浏览器中打开国内版登录页")
                }
                // 部分手机浏览器禁止访问本机回环地址（实测 Alook 连 127.0.0.1 都打不开），
                // 授权成功后跳本地端口的回调会停在空白页。内置 WebView 由 App 自己截回调。
                OutlineActionButton(text = "在应用内登录（不用跳出 App）") {
                    actions.onInAppLogin(id, region)
                }
                OutlineActionButton(
                    text = if (expanded) "收起粘贴导入" else "粘贴凭证 JSON 导入",
                ) { expanded = !expanded }
                if (expanded) {
                    OutlinedTextField(
                        value = raw,
                        onValueChange = { raw = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        maxLines = 8,
                        label = { Text("回调链接 / 凭证 JSON") },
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
            }
            if (accounts.isNotEmpty()) {
                AccountRegionSection(global, accounts, actions)
            }
        }
    }

    /** 按当前滑块区域过滤账号：国内版只列 trae.cn 账号，国际版只列 trae.ai 账号。 */
    @Composable
    private fun AccountRegionSection(global: Boolean, accounts: List<AccountStatus>, actions: ProviderUiActions) {
        val current = if (global) "global" else "cn"
        // 读快照里的 region（随账号状态下发），不要实时查 engine：
        // 两个数据源刷新不同步，会出现「账号时有时无」。
        val scoped = remember(accounts, current) { accounts.filter { it.region == current } }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (scoped.isEmpty()) {
                SectionCard(enterIndex = 1) {
                    SectionLabel("账号")
                    Text(
                        text = if (global) "还没有国际版账号，先登录" else "还没有国内版账号，先登录",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return
            }
            SectionCard(enterIndex = 1) {
                SectionLabel("账号 · ${scoped.size} 个")
                PagedAccountList(scoped, keyOf = { it.uid }) { _, account ->
                    AccountBlock(account, actions)
                }
                OutlineActionButton("刷新额度") { actions.onRefreshCredits(id, null) }
            }
        }
    }

    @Composable
    private fun AccountBlock(status: AccountStatus, actions: ProviderUiActions) {
        AccountCardShell(
            account = status,
            providerId = id,
            actions = actions,
            extra = { AccountExtra(status, actions) },
        )
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        val deviceId = actions.deviceIdOf(id, status.uid)
        var manual by remember(status.uid) { mutableStateOf("") }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("额度", style = MaterialTheme.typography.titleSmall)
            Text(
                text = if (status.creditsKnown) status.credits.toString() else "—",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (status.detail.isNotEmpty()) {
                Text(
                    text = status.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 国际版没有签到制度，只给国内账号渲染签到入口（设备指纹校验也只对国内有效）
            if (status.region != "global") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("签到", false) {
                        actions.onAction(id, status.uid, ACTION_CHECKIN, JsonObject())
                    }
                }
            }
            Text("设备指纹", style = MaterialTheme.typography.titleSmall)
            Text(
                text = deviceId.ifEmpty { "—" },
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "设备指纹用于签到校验，非数字格式会被上游拒绝。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip("重新生成", false) { actions.onRegenerateDeviceId(id, status.uid) }
            }
            OutlinedTextField(
                value = manual,
                onValueChange = { manual = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("手动填写设备指纹") },
            )
            Button(
                onClick = {
                    actions.onSetDeviceId(id, status.uid, manual.trim())
                    manual = ""
                },
                enabled = manual.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("保存")
            }
        }
    }
}
