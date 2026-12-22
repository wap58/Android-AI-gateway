package dev.aigw.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

/**
 * 请求改写页。
 *
 * 只改发往上游的请求体，不碰客户端收到的东西。任一改写出错会被跳过、继续下一个，
 * 所以这里配错了最坏情况是「没生效」，不会让请求失败。
 */
@Composable
fun RequestRewriteScreen(state: AppUiState, viewModel: AppViewModel, onBack: () -> Unit) {
    var aliasesText by remember(state.middleware.aliases) {
        mutableStateOf(state.middleware.aliases.entries.joinToString("\n") { "${it.key} ${it.value}" })
    }
    var systemAppend by remember(state.middleware.systemPromptAppend) {
        mutableStateOf(state.middleware.systemPromptAppend)
    }
    val stripThinkTags = state.middleware.stripThinkTags

    // 意图路由（按意图自动选模型）
    val intentCfg = state.intentRouter
    var intentEnabled by remember(intentCfg.enabled) { mutableStateOf(intentCfg.enabled) }
    var classifierModel by remember(intentCfg.classifierModel) { mutableStateOf(intentCfg.classifierModel) }
    var fallbackModel by remember(intentCfg.fallbackModel) { mutableStateOf(intentCfg.fallbackModel) }
    var intentsText by remember(intentCfg.intents) {
        mutableStateOf(intentCfg.intents.entries.joinToString("\n") { "${it.key} ${it.value}" })
    }

    PageScaffold(
        title = "请求改写",
        subtitle = "别名、system 提示词与思考标签",
        leading = { BackButton(onBack) },
    ) {
        SectionCard(enterIndex = 0) {
            Text(
                text = "改写只作用于发往上游的请求体。某个改写执行出错时会被自动跳过，" +
                    "不影响这次请求成功。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionLabel("模型别名")
        SectionCard(enterIndex = 1) {
            Text(
                text = "客户端写左边的名字，网关实际请求右边的模型。一行一条，用空格分隔。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = aliasesText,
                onValueChange = { aliasesText = it },
                label = { Text("别名表") },
                placeholder = { Text("fast glm-5.3-flash\nopus claude-opus-5-5") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlineActionButton("保存别名") {
                viewModel.updateMiddleware(state.middleware.copy(aliases = parseAliases(aliasesText)))
            }
        }

        SectionLabel("system 提示词追加")
        SectionCard(enterIndex = 2) {
            Text(
                text = "追加到第一条 system 消息的末尾；没有 system 消息时新建一条。留空表示不改。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = systemAppend,
                onValueChange = { systemAppend = it },
                label = { Text("追加内容") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlineActionButton("保存追加内容") {
                viewModel.updateMiddleware(state.middleware.copy(systemPromptAppend = systemAppend))
            }
        }

        SectionLabel("思考标签")
        SectionCard(enterIndex = 3) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "从 assistant 消息里剥离 <think> 段",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "有些客户端会把上一轮的思考内容原样回传，导致上下文越来越长、也更容易触发上游审核。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = stripThinkTags,
                    onCheckedChange = { enabled ->
                        viewModel.updateMiddleware(state.middleware.copy(stripThinkTags = enabled))
                    },
                )
            }
        }

        SectionLabel("意图路由（按意图自动选模型）")
        SectionCard(enterIndex = 4) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "开启意图路由",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "客户端只选 auto 时，网关先用一个便宜的分类器判这轮意图，再把模型改名成对应目标。" +
                            "分类失败/超时 3 秒一律走兜底模型，不会让请求失败。建议分类器挑不带提示词桥的供应商（Trae / Loomy 等）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = intentEnabled,
                    onCheckedChange = { enabled ->
                        intentEnabled = enabled
                        viewModel.updateIntentRouter(intentCfg.copy(enabled = enabled))
                    },
                )
            }
            if (intentEnabled) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                OutlinedTextField(
                    value = classifierModel,
                    onValueChange = { classifierModel = it.trim() },
                    label = { Text("分类器模型（provider/model）") },
                    placeholder = { Text("trae/deepseek-v4.1-flash") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = fallbackModel,
                    onValueChange = { fallbackModel = it.trim() },
                    label = { Text("兜底模型（分类失败/未命中时用，可留空）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = intentsText,
                    onValueChange = { intentsText = it },
                    label = { Text("意图 → 目标模型（一行一条，空格分隔）") },
                    placeholder = { Text("coding trae/deepseek-v4.1-flash\nwriting loomy/DeepSeek-V3") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlineActionButton("保存意图路由") {
                    val intents = parseIntents(intentsText)
                    viewModel.updateIntentRouter(
                        intentCfg.copy(
                            enabled = intentEnabled,
                            classifierModel = classifierModel.trim(),
                            fallbackModel = fallbackModel.trim(),
                            intents = intents,
                        ),
                    )
                    intentsText = intents.entries.joinToString("\n") { "${it.key} ${it.value}" }
                }
                Text(
                    text = "开启后 /v1/models 会多列一个 auto 模型；客户端选中它以后每次请求都会先分类再改派。" +
                        "关闭状态下不会多列 auto、也不会有任何额外调用。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 失败信息从引擎实时读（中间件出错只跳过、不影响请求成功，界面上报出来便于排查）
        val failures = viewModel.middlewareFailures()
        if (failures.isNotEmpty()) {
            SectionLabel("最近失败")
            SectionCard(enterIndex = 5) {
                failures.entries.forEachIndexed { index, (id, reason) ->
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(id, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(0.3f))
                        Text(
                            text = reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(0.7f),
                        )
                    }
                }
            }
        }
    }
}

/** 一行一条「别名 目标」，也接受用等号/箭头分隔。 */
private fun parseAliases(text: String): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for (line in text.lines()) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) continue
        val parts = trimmed.replace("->", " ").replace("=>", " ").replace("=", " ")
            .split(Regex("\\s+"), limit = 2)
        if (parts.size != 2) continue
        val from = parts[0].trim()
        val to = parts[1].trim()
        if (from.isEmpty() || to.isEmpty()) continue
        result[from] = to
    }
    return result
}

/** 一行一条「意图 目标模型」，也接受等号/箭头分隔。 */
private fun parseIntents(text: String): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for (line in text.lines()) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) continue
        val parts = trimmed.replace("->", " ").replace("=>", " ").replace("=", " ")
            .split(Regex("\\s+"), limit = 2)
        if (parts.size != 2) continue
        val key = parts[0].trim()
        val value = parts[1].trim()
        if (key.isEmpty() || value.isEmpty()) continue
        result[key] = value
    }
    return result
}
