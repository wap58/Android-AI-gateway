package dev.aigw.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.aigw.app.ui.theme.LocalAppColors
import dev.aigw.core.pool.AccountStatus

/** 账号状态文案：只有凭证失效与手动停用两种异常态，正常即「可用」。 */
fun accountStatusText(account: AccountStatus): String = when {
    account.disabled -> "凭证失效，需重新登录"
    !account.enabled -> "已停用"
    else -> "可用"
}

/** 编辑式页头：左侧大标题 + 副标题 + 金色短下划线，右侧动作；[leading]（二级页返回）在标题行左侧。 */
@Composable
fun PageHeader(
    title: String,
    subtitle: String,
    leading: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    onTitleClick: (() -> Unit)? = null,
) {
    val gold = LocalAppColors.current.goldStart
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            leading?.invoke()
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Light,
                    letterSpacing = 0.5.sp,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    modifier = if (onTitleClick != null) {
                        Modifier.clip(CircleShape).clickable(onClick = onTitleClick).padding(vertical = 2.dp)
                    } else {
                        Modifier
                    },
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    letterSpacing = 0.6.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                actions()
            }
        }
        Box(Modifier.size(width = 64.dp, height = 3.dp).background(gold))
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

/** 统一页面骨架：页头 + 可滚动内容区。 */
@Composable
fun PageScaffold(
    title: String,
    subtitle: String,
    leading: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    onTitleClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        PageHeader(title, subtitle, leading, actions, onTitleClick)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                // 悬浮底栏浮在内容之上，列表自己把最后一项顶上来，否则会被玻璃盖住
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = 14.dp,
                    bottom = 14.dp + LocalBottomContentPadding.current,
                ),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content,
        )
    }
}

/**
 * 悬浮底栏占用的底部内边距。
 *
 * 开启悬浮底栏时内容铺满全屏（底栏是层叠上去的），列表页必须自己把最后一项
 * 顶上来，否则会被玻璃胶囊盖住。由 MainActivity 按开关注入。
 */
val LocalBottomContentPadding = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.ui.unit.Dp> {
    androidx.compose.ui.unit.Dp(0f)
}

/**
 * 白底描边卡片：1px 细线 + 圆角，无阴影。
 *
 * [enterIndex] 非空时卡片带错峰入场动效（第 n 张延迟 40ms·n），用于列表/表单页的首屏。
 */
@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    enterIndex: Int? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (enterIndex != null) Modifier.staggeredAppear(enterIndex) else Modifier)
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.large)
            .then(modifier),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

/**
 * 账号分页：把超长账号列表切成每页固定条数，避免一次性组合全部卡片。
 *
 * 页码用不可变 Int 保存（不要用 SnapshotStateList 等快照类型做 rememberSaveable，
 * 本工程已因此类快照在保存时机被读取而闪退过）。
 *
 * [itemContent] 的第一个参数是**页内序号**（当前页从 0 起，而非全局序号）：
 * 直接喂给 `staggeredAppear` 这类按序号线性递增延迟的动效，翻到任意一页都从零开始错峰，
 * 不会因全局序号过大导致末页卡片等上好几秒才出现。
 */
@Composable
fun <T> PagedAccountList(
    items: List<T>,
    modifier: Modifier = Modifier,
    pageSize: Int = 30,
    keyOf: (T) -> String,
    itemContent: @Composable (pageIndex: Int, item: T) -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(0) }
    val pageCount = if (items.isEmpty()) 1 else (items.size + pageSize - 1) / pageSize
    // 列表变短（删账号、切区域）后旧页码可能越界：本帧先夹取显示，再由 effect 写回，
    // 否则列表重新变长时会突然跳回那个已失效的大页码。
    val currentPage = page.coerceIn(0, pageCount - 1)
    LaunchedEffect(pageCount) {
        if (page != currentPage) page = currentPage
    }
    val visible = items.drop(currentPage * pageSize).take(pageSize)

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        visible.forEachIndexed { pageIndex, item ->
            // 以 uid 建键：卡片内部的展开/编辑状态跟着账号走，而不是跟着列表位置走
            key(keyOf(item)) {
                itemContent(pageIndex, item)
            }
        }
        // 只有一个页时不渲染分页条，保持既有单页外观，避免视觉噪音
        if (items.size > pageSize) {
            PagerBar(currentPage, pageCount, items.size) { page = it }
        }
    }
}

/** 账号列表底部分页条：上一页 / 页码信息 / 下一页，边界处按钮禁用。 */
@Composable
private fun PagerBar(
    page: Int,
    pageCount: Int,
    total: Int,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PagerChip("上一页", enabled = page > 0) { onSelect(page - 1) }
        Text(
            text = "第 ${page + 1} / $pageCount 页 · 共 $total 个",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f),
        )
        PagerChip("下一页", enabled = page < pageCount - 1) { onSelect(page + 1) }
    }
}

/** 分页条上的胶囊按钮：沿用 ChoiceChip 的描边胶囊样式，禁用时整体降透明度。 */
@Composable
private fun PagerChip(text: String, enabled: Boolean, onClick: () -> Unit) {
    val content = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
    }
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = content,
        modifier = Modifier
            .clip(CircleShape)
            .border(1.dp, content, CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** 「运行中 / 已停止」状态胶囊：白底描边 + 圆点（运行中金色带浅光环）。 */
@Composable
fun StatusChip(running: Boolean) {
    val gold = LocalAppColors.current.goldStart
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (running) {
                Box(
                    Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(gold.copy(alpha = 0.18f)),
                )
            }
            Box(
                Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (running) gold else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)),
            )
        }
        Text(
            text = if (running) "运行中" else "已停止",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** 统计单元：小灰标签在上、大号细体数字在下；[indicatorColor] 作数字颜色。 */
@Composable
fun StatCell(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    highlight: Boolean = true,
    indicatorColor: Color = Color.Unspecified,
) {
    Column(modifier = modifier, horizontalAlignment = Alignment.Start) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            letterSpacing = 0.8.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Light,
            color = if (indicatorColor != Color.Unspecified) indicatorColor else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 分段/筛选胶囊。选中=黑底白字，未选中=白底细描边。 */
@Composable
fun ChoiceChip(
    text: String,
    selected: Boolean,
    // onClick 必须放在最后：大量调用点用的是尾随 lambda 形式
    // `ChoiceChip("保存", selected = false) { ... }`，一旦不是最后一个参数就全部编译失败。
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val container by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surface,
        animationSpec = tween(200),
        label = "choiceContainer",
    )
    val content = if (selected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface
    Box(
        // 内容居中：调用方给 weight 时会撑满一栏，不居中的话文字会贴左边
        contentAlignment = Alignment.Center,
        modifier = modifier
            .pressScale()
            .clip(CircleShape)
            .background(container)
            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = content,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 可点击复制的地址条（首页与接入设置共用）。 */
@Composable
fun AddressTile(value: String, onCopy: () -> Unit) {
    Text(
        text = value,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(8.dp))
            .clickable(onClick = onCopy)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    )
}

/** 二级页面的返回按钮。 */
@Composable
fun BackButton(onBack: () -> Unit) {
    Icon(
        Icons.AutoMirrored.Filled.ArrowBack,
        contentDescription = "返回",
        tint = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onBack)
            .padding(6.dp),
    )
}

/**
 * 顶栏用的方形描边图标按钮：圆角方框 + 居中图标，用于供应商页顶栏的
 * 「模型入口」与「添加自定义」。
 *
 * 与 [BackButton] 的裸图标区分开：这里是明确的按钮形态（有边框、有底色），
 * 视觉上更像可点的操作入口。
 */
@Composable
fun SquareIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    label: String? = null,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surface)
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outline,
                    shape = RoundedCornerShape(10.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
        // 图标下方的文字说明：纯图标有歧义，加上文字一眼就能知道是干什么的
        if (label != null) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

/** 全宽描边按钮。onClick 放最后以支持尾随 lambda。 */
@Composable
fun OutlineActionButton(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .border(1.dp, MaterialTheme.colorScheme.onSurface, MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
    )
}

@Composable
fun EmptyHint(title: String, message: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 28.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 小灰大写小节标签（中文 · ENGLISH）。 */
@Composable
fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.2.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 2.dp, top = 2.dp),
    )
}

/** 小节头：左小灰大写标题 + 右侧可选金色小链接。 */
@Composable
fun SectionHeader(title: String, action: String? = null, onAction: (() -> Unit)? = null) {
    val goldText = LocalAppColors.current.goldText
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (action != null) {
            Text(
                text = action,
                style = MaterialTheme.typography.labelMedium,
                color = goldText,
                modifier = if (onAction != null) Modifier.clickable(onClick = onAction) else Modifier,
            )
        }
    }
}

/** 编辑式分组头：金色小竖条 + 「index / 标题」小灰大写 + 右侧可选元信息。 */
@Composable
fun EditorialGroupHeader(index: String, title: String, meta: String? = null) {
    val gold = LocalAppColors.current.goldStart
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(width = 4.dp, height = 15.dp).background(gold))
        Text(
            // index 为空时不显示序号前缀，只留标题
            text = if (index.isBlank()) title else "$index / $title",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (meta != null) {
            Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * 额度包进度条：一行「名称（分组）+ 过期时间」，下方细进度条 + 右侧百分比。
 * 用权重绘制而不是 LinearProgressIndicator，保证在所有背景下颜色可控。
 */
@Composable
fun QuotaPackBar(pack: dev.aigw.core.provider.QuotaPack) {
    val gold = LocalAppColors.current.goldStart
    // 格式化器创建成本不低，按过期时间缓存结果，避免每张额度条每次重组都新建
    val expireText = remember(pack.expireAt) {
        if (pack.expireAt > 0) {
            java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.SHORT,
                java.text.DateFormat.SHORT,
            ).format(java.util.Date(pack.expireAt * 1000))
        } else {
            ""
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(
                text = if (pack.group.isEmpty()) pack.name else "${pack.name}（${pack.group}）",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = expireText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val fraction = if (pack.limit > 0) {
                (pack.remain.toFloat() / pack.limit).coerceIn(0f, 1f)
            } else {
                0f
            }
            Box(
                Modifier
                    .weight(1f)
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            ) {
                val barFraction by animateFloatAsState(
                    targetValue = fraction,
                    animationSpec = tween(Motion.BAR_FILL_MILLIS, easing = FastOutSlowInEasing),
                    label = "quotaBar",
                )
                Box(
                    Modifier
                        .fillMaxWidth(barFraction)
                        .height(6.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                fraction > 0.5f -> MaterialTheme.colorScheme.onSurface
                                fraction > 0.2f -> gold
                                else -> MaterialTheme.colorScheme.error
                            },
                        ),
                )
            }
            Text(
                text = if (pack.limit > 0) {
                    "${(fraction * 100).toInt()}% (${pack.remain}/${pack.limit})"
                } else {
                    "—"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 一笔积分/额度流水：左侧事件名与时间，右侧带符号的变动值。
 *
 * 供应商无关：小浣熊的积分明细与「额度中心」的流水共用这一处渲染。
 */
@Composable
fun PointsBillRow(bill: dev.aigw.core.provider.PointsBill, modifier: Modifier = Modifier) {
    val time = remember(bill.createdAtMillis) {
        if (bill.createdAtMillis > 0) {
            java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.SHORT,
                java.text.DateFormat.SHORT,
            ).format(java.util.Date(bill.createdAtMillis))
        } else {
            ""
        }
    }
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = bill.title,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (time.isNotEmpty()) {
                Text(
                    text = time,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text = if (bill.points > 0) "+${bill.points}" else bill.points.toString(),
            style = MaterialTheme.typography.bodySmall,
            color = when {
                bill.points > 0 -> MaterialTheme.colorScheme.tertiary
                bill.points < 0 -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

/**
 * 可折叠的积分明细区块（默认折叠，只显示条数 + 展开/收起）。
 *
 * 用户的抱怨（2026-12-18）：每日 300 + 到期清零两天一条，几十行把账号卡撑到几屏长，
 * 底下别的内容全被顶下去。折叠后标题行一句「共 N 笔」，点一下才展开。
 *
 * 两处共用：小浣熊账号卡（[RaccoonUi.PointsBillsSection]）与额度中心（[CreditCenterScreen]）。
 * [view] 为 null 表示还没拉到（自动触发一次 [onLoad]）。
 */
@Composable
fun PointsBillsSection(
    view: dev.aigw.core.provider.PointsBillListView?,
    onLoad: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = "积分明细",
) {
    // 记住展开状态：换账号/刷新后保持用户的选择（key 由调用方的 rememberSaveable 外置也可）
    var expanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(view == null) { if (view == null) onLoad() }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = if (expanded) "收起积分明细" else "展开积分明细",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            SectionLabel(title)
            Text(
                text = when {
                    view == null -> "加载中…"
                    view.error.isNotEmpty() -> "加载失败"
                    else -> "共 ${view.bills.size} 笔"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Box(Modifier.weight(1f))
            Text(
                text = if (expanded) "收起" else "展开",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            // 刷新按钮仍然独立可点（不触发折叠）
            Icon(
                Icons.Filled.Refresh,
                contentDescription = "刷新积分明细",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable { onLoad() }
                    .padding(start = 2.dp),
            )
        }
        if (expanded) {
            when {
                view == null -> PointsBillsHint("正在加载积分明细…")
                view.error.isNotEmpty() -> PointsBillsHint("加载失败：${view.error}", error = true)
                view.bills.isEmpty() -> PointsBillsHint("暂无积分明细")
                else -> for (bill in view.bills) PointsBillRow(bill)
            }
        }
    }
}

/** 流水区块的提示行（加载中 / 失败 / 空）；[error] 为 true 时用错误色。 */
@Composable
fun PointsBillsHint(text: String, error: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
