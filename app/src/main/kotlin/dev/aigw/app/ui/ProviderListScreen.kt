package dev.aigw.app.ui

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
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.aigw.app.ui.providers.ProviderUiRegistry

/**
 * 已经没有免费额度、要沉到账号列表最下面的供应商。
 *
 * 用户在 2026-12-18 指定：Qoder 已无免费分 → 沉底。
 */
private val SUNK_PROVIDER_IDS = setOf("qoder")

/**
 * 需要往后挪一位供应商的规则：**排在 [ANCHOR_AFTER] 之后**（用户 2026-12-18 指定：
 * AutoClaw 放到 WPS 灵犀之后、Qoder 之前）。只影响账号页显示顺序，不动 state.providers。
 */
private val MOVE_AFTER = mapOf("autoclaw" to "lingxi")

/**
 * 供应商列表：每个供应商一张卡片（图标、说明、账号统计、启用开关），点进详情。
 *
 * 页面本身不认识任何具体供应商——图标与说明都由各自的 [ProviderUi] 组件提供。
 */
@Composable
fun ProviderListScreen(
    state: AppUiState,
    onOpen: (String) -> Unit,
    onAddCustom: () -> Unit,
    onOpenModels: () -> Unit,
) {
    // ★ 显示层排序（2026-12-18 用户要求）：
    //   1. 无免费额度的供应商沉底（Qoder）
    //   2. AutoClaw 放到 WPS 灵犀之后（第 6 位，灵犀之后、Qoder 之前）
    //   只在这里排序，不动 state.providers 本身（别处按它分组的顺序不变）。
    val orderedProviders = remember(state.providers) {
        val (sunk, normal) = state.providers.partition { it.id in SUNK_PROVIDER_IDS }
        val base = normal.toMutableList()
        for ((moverId, anchorId) in MOVE_AFTER) {
            val from = base.indexOfFirst { it.id == moverId }
            if (from < 0) continue
            val anchor = base.indexOfFirst { it.id == anchorId }
            if (anchor < 0) continue
            val item = base.removeAt(from)
            val after = base.indexOfFirst { it.id == anchorId }
            base.add((after + 1).coerceAtMost(base.size), item)
        }
        base + sunk
    }
    PageScaffold(
        title = "账号",
        subtitle = "共 ${state.providers.size} 个供应商 · ${state.accounts.size} 个账号",
        actions = {
            // 模型入口：底栏已不设独立 tab，改从这里进（图标方框）
            SquareIconButton(
                icon = Icons.Filled.Storage,
                contentDescription = "模型",
                onClick = onOpenModels,
                label = "模型",
            )
            // 添加自定义供应商（加号方框）
            SquareIconButton(
                icon = Icons.Filled.Add,
                contentDescription = "添加自定义供应商",
                onClick = onAddCustom,
                label = "添加",
            )
        },
    ) {
        if (state.providers.isEmpty()) {
            SectionCard {
                EmptyHint("还没有供应商", "内置供应商会在启动时自动登记；自定义供应商可点右上角「+」添加。")
            }
            return@PageScaffold
        }
        // 图标底色渐变整页只建一次，不随每张卡片重建
        val primaryContainer = MaterialTheme.colorScheme.primaryContainer
        val secondaryContainer = MaterialTheme.colorScheme.secondaryContainer
        val iconBrush = remember(primaryContainer, secondaryContainer) {
            Brush.linearGradient(listOf(primaryContainer, secondaryContainer))
        }
        for ((index, provider) in orderedProviders.withIndex()) {
            val ui = remember(provider.id) { ProviderUiRegistry.of(provider.id) }
            SectionCard(modifier = Modifier.staggeredAppear(index).clickable { onOpen(provider.id) }) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // 渐变背景图标框
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(iconBrush),
                        contentAlignment = Alignment.Center,
                    ) {
                        ui?.Icon(Modifier.size(28.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = provider.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = ui?.description() ?: provider.id,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // 账号统计胶囊
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AccountBadge(
                                text = "账号 ${provider.accountCount}",
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (provider.usableCount > 0) {
                                AccountBadge(
                                    text = "可用 ${provider.usableCount}",
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            } else if (provider.accountCount > 0) {
                                // 有账号但一个都用不了才叫「不可用」；一个账号都没添加是正常状态，不该报红
                                AccountBadge(
                                    text = "不可用",
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    textColor = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun AccountBadge(text: String, color: androidx.compose.ui.graphics.Color, textColor: androidx.compose.ui.graphics.Color) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(color)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = textColor)
    }
}
