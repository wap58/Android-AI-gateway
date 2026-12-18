package dev.aigw.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.aigw.app.ui.login.WebCookieLoginActivity


/**
 * 任务中心：批量签到与额度维护。
 *
 * 只对声明了签到能力的供应商（Trae / WorkBuddy）执行签到；
 * 额度刷新对所有供应商生效（自定义供应商没有额度接口，会返回「不支持」）。
 */
/** 折叠时仍然展示的账号数：超过这个数才值得折叠。 */
private const val COLLAPSE_THRESHOLD = 3

@Composable
fun TaskCenterScreen(state: AppUiState, viewModel: AppViewModel, onBack: () -> Unit) {
    BatchOutcomeHost(state.batchOutcome) { viewModel.dismissBatchOutcome() }

    // 豆包登录：复用通用的 WebView cookie 登录页（豆包没有 OAuth 回调）。
    // 拿到 sessionid 后作为一条豆包签到账号存进去。
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val doubaoLogin = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        val cookie = res.data?.getStringExtra(WebCookieLoginActivity.EXTRA_RESULT_COOKIE).orEmpty()
        // 只有真的拿到 sessionid 才存：否则会存进一条永远签不上的空账号
        if (cookie.contains("sessionid=")) {
            val uid = runCatching {
                cookie.split(";").map { it.trim() }
                    .firstOrNull { it.startsWith("sessionid=") }
                    ?.substringAfter("=")?.take(12)
            }.getOrNull() ?: System.currentTimeMillis().toString()
            viewModel.addDoubaoAccount(uid, "豆包 " + uid.takeLast(4), cookie)
        }
    }
    PageScaffold(
        title = "任务中心",
        subtitle = "签到与额度",
        leading = { BackButton(onBack) },
    ) {
        BatchProgressHost(state.batchProgress)

        SectionCard(enterIndex = 0) {
            SectionLabel("批量操作")
            val checkinTargets = remember(state) {
                viewModel.batchTargetSummary(
                    dev.aigw.core.provider.ACTION_CHECKIN,
                    dev.aigw.core.provider.ProviderCapability.CHECKIN,
                )
            }
            val taskTargets = remember(state) {
                viewModel.batchTargetSummary(
                    dev.aigw.core.provider.ACTION_TASKS,
                    dev.aigw.core.provider.ProviderCapability.TASKS,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { viewModel.checkinAll() },
                    // 一个可执行账号都没有就置灰：省得点了毫无反应，还以为是坏了
                    enabled = checkinTargets.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("批量签到")
                }
                OutlinedButton(
                    onClick = { viewModel.runAllTasks() },
                    enabled = taskTargets.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("批量任务")
                }
            }
            OutlinedButton(
                onClick = { viewModel.refreshAllCredits() },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("刷新全部额度")
            }
            Text(
                text = buildString {
                    append("签到作用于 Trae、WorkBuddy、小浣熊、豆包（国际版没有签到制度，自动跳过）；")
                    append("任务作用于 Loomy 新手任务与 WorkBuddy 一键任务；额度刷新作用于全部账号。")
                    if (state.doubaoAccounts.isNotEmpty()) {
                        append("\n豆包 ${state.doubaoAccounts.size} 个账号也参与每日自动签到。")
                    }
                    if (checkinTargets.isNotEmpty()) {
                        append("\n本次签到会动到：")
                        append(checkinTargets.entries.joinToString("、") { "${it.key} ${it.value} 个" })
                    }
                    if (taskTargets.isNotEmpty()) {
                        append("\n本次任务会动到：")
                        append(taskTargets.entries.joinToString("、") { "${it.key} ${it.value} 个" })
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (state.providers.none { state.accountsOf(it.id).isNotEmpty() }) {
            SectionCard(enterIndex = 1) {
                EmptyHint("还没有账号", "先去「账号」页添加账号，再回来签到。")
            }
            return@PageScaffold
        }

        // ★ 豆包签到账号（独立表）：签到走页面上下文里发请求。
        //   对话反代已上线（doubaowork 供应商），同一份 Cookie 会自动同步进账号池，
        //   所以这里只负责签到与额度刷新。
        SectionCard(enterIndex = 2) {
            SectionLabel("豆包")
            if (state.doubaoAccounts.isEmpty()) {
                Text(
                    text = "还没有豆包账号。登录后 Cookie 会同时用于对话（豆包工作供应商）与这里签到。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = {
                        val intent = android.content.Intent(ctx, WebCookieLoginActivity::class.java).apply {
                            putExtra(WebCookieLoginActivity.EXTRA_START_URL, "https://www.doubao.com/chat/")
                            putExtra(WebCookieLoginActivity.EXTRA_COOKIE_HOST, "https://www.doubao.com")
                            putExtra(WebCookieLoginActivity.EXTRA_COOKIE_NAME, "sessionid")
                            putExtra(WebCookieLoginActivity.EXTRA_CLEAR_FIRST, true)
                            // 豆包登录必须用手机 UA：桌面 UA 下登录 SDK 走客户端签名链路，
                            // 在 WebView 里会提示 Network Error，验证码发不出去。
                            putExtra(
                                WebCookieLoginActivity.EXTRA_USER_AGENT,
                                "Mozilla/5.0 (Linux; Android 16; MEIZU 21 Pro) AppleWebKit/537.36 " +
                                    "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36",
                            )
                        }
                        doubaoLogin.launch(intent)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("登录豆包（扫码/手机号）")
                }
            } else {
                state.doubaoAccounts.forEach { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.nickname.ifEmpty { entry.uid },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = buildString {
                                    // ★ 这里显示的是**活动累计领取额度**，不是账户余额。
                                    //   `data.progress.total_amount` 来自活动详情接口，
                                    //   它只统计「通过这个活动领到多少」；账户真实可用额度
                                    //   在「设置-订阅与额度管理」里，目前没有可用的接口
                                    //   （豆包网关和 DoubaoWork2API 都没逆向出来）。
                                    //   标成「累计领取」而不是「积分」，避免被当成余额。
                                    append("累计领取 ${entry.points}")
                                    if (entry.lastMessage.isNotEmpty()) {
                                        append(" · ").append(entry.lastMessage)
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                OutlinedButton(
                    onClick = { viewModel.doubaoCheckinAll() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("豆包签到（${state.doubaoAccounts.size} 个）")
                }
                // 只刷额度不做签到：签到是每天一次的动作，额度想什么时候看都行。
                // 走同一个接口（detail），不会触发领取。
                OutlinedButton(
                    onClick = { viewModel.doubaoRefreshAll() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("刷新豆包额度")
                }
                OutlinedButton(
                    onClick = {
                        val intent = android.content.Intent(ctx, WebCookieLoginActivity::class.java).apply {
                            putExtra(WebCookieLoginActivity.EXTRA_START_URL, "https://www.doubao.com/chat/")
                            putExtra(WebCookieLoginActivity.EXTRA_COOKIE_HOST, "https://www.doubao.com")
                            putExtra(WebCookieLoginActivity.EXTRA_COOKIE_NAME, "sessionid")
                            putExtra(WebCookieLoginActivity.EXTRA_CLEAR_FIRST, true)
                            // 豆包登录必须用手机 UA：桌面 UA 下登录 SDK 走客户端签名链路，
                            // 在 WebView 里会提示 Network Error，验证码发不出去。
                            putExtra(
                                WebCookieLoginActivity.EXTRA_USER_AGENT,
                                "Mozilla/5.0 (Linux; Android 16; MEIZU 21 Pro) AppleWebKit/537.36 " +
                                    "(KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36",
                            )
                        }
                        doubaoLogin.launch(intent)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("再添加一个豆包账号")
                }
            }
        }

        // ★ 只列有额度/签到概念的供应商。
        //   Agnes 这类免费且无余额可查的供应商原样列出只会显示「额度 —」，
        //   看着像数据缺失；它们也没有签到，放进任务中心没有意义。
        val shown = state.providers.filter {
            it.capabilities.any { c ->
                c == dev.aigw.core.provider.ProviderCapability.CREDIT_REFRESH ||
                    c == dev.aigw.core.provider.ProviderCapability.CHECKIN ||
                    c == dev.aigw.core.provider.ProviderCapability.TASKS
            }
        }
        // 折叠状态按供应商记住（键 = providerId）：账号多的供应商默认收起，
        // 避免一屏被某个供应商占满、其它账号翻不到。
        // 用 ArrayList 而不是 Set：rememberSaveable 只认 Bundle 可序列化类型，
        // Set<String> 存不进去，旋转屏幕会崩（IllegalArgumentException: cannot be saved）。
        var expandedIds by rememberSaveable { mutableStateOf(arrayListOf<String>()) }

        for (info in shown) {
            val accounts = state.accountsOf(info.id)
            if (accounts.isEmpty()) continue
            val collapsible = accounts.size > COLLAPSE_THRESHOLD
            val isExpanded = !collapsible || expandedIds.contains(info.id)
            val visible = if (isExpanded) accounts else accounts.take(COLLAPSE_THRESHOLD)
            SectionCard(enterIndex = 2) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .then(
                            if (collapsible) Modifier.clickable {
                                expandedIds = ArrayList(expandedIds).apply {
                                    if (isExpanded) remove(info.id) else add(info.id)
                                }
                            } else {
                                Modifier
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        SectionLabel(info.displayName)
                        Text(
                            text = "${accounts.size} 个账号 · 可用 ${accounts.count { it.usable }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (collapsible) {
                        Text(
                            text = if (isExpanded) "收起" else "展开",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Icon(
                            imageVector = if (isExpanded) {
                                Icons.Filled.KeyboardArrowUp
                            } else {
                                Icons.Filled.KeyboardArrowDown
                            },
                            contentDescription = if (isExpanded) "收起" else "展开",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                for (account in visible) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = account.nickname.ifEmpty { account.uid },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = buildString {
                                append("额度 ")
                                append(if (account.creditsKnown) account.credits.toString() else "—")
                                append(" · ")
                                append(accountStatusText(account))
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (account.detail.isNotEmpty()) {
                            Text(
                                text = account.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}
