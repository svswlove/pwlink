// 职责：实现纯本机零联网「安全体检（Watchtower）」视图，展示动画化健康分圆环、2×2 KPI 卡片、手动在线泄露检测、共用密码连坐组排查、以及可折叠展开的弱/缺密码、超 365 天未改密、孤岛账号、他人身份关联与闲置身份清单。
// 设计初心：用动画化健康分与可折叠风险卡片降低视觉压迫感，同时保证共用密码、弱密码与他人代绑等高危信号一目了然并可原地直达编辑。
// 数据源与口径：本地内存审计来自 VaultSnapshot.audit；在线泄露检测仅发送密码 SHA-1 前 5 位并保持结果仅驻留内存。
// 上下游调用关系：作为主 Tab AppTab.WATCHTOWER 在 PwGraphApp 中渲染，点账号原地唤起全局 AccountSheetHost。

package com.pwgraph.android.ui.audit

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.breach.BREACH_STATUS_DONE
import com.pwgraph.android.core.breach.BREACH_STATUS_IDLE
import com.pwgraph.android.core.breach.BREACH_STATUS_RUNNING
import com.pwgraph.android.core.graph.GraphFilter
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.ui.AppTab
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.PwSectionCard
import com.pwgraph.android.ui.common.PwStatusChip
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.pressScale

@Composable
fun WatchtowerScreen(
    vm: PwGraphViewModel,
    onOpenAccountEdit: (Long) -> Unit,
    onOpenAccountDetail: (Long) -> Unit,
) {
    val snap = vm.snapshot ?: return
    var showBreachIntro by remember { mutableStateOf(false) }
    val audit = snap.audit
    val summary = audit.summary
    val accMap = remember(snap.accounts) { snap.accounts.associateBy { it.id } }

    val weakOrMissingAccs = remember(snap.accounts, audit) {
        snap.accounts.filter { a ->
            val h = audit.accountHealth[a.id]?.issues.orEmpty()
            "weak" in h || "missing_pw" in h
        }
    }
    val staleAccs = remember(snap.accounts, audit) {
        snap.accounts.filter { "stale" in audit.accountHealth[it.id]?.issues.orEmpty() }
    }
    val islandAccs = remember(snap.accounts, audit) {
        snap.accounts.filter { "no_identity" in audit.accountHealth[it.id]?.issues.orEmpty() }
    }
    val otherIdentityAccs = remember(snap.accounts, audit) {
        snap.accounts.filter { "other_identity" in audit.accountHealth[it.id]?.issues.orEmpty() }
    }
    val linkedIdentIds = remember(snap.links) { snap.links.map { it.identityId }.toSet() }
    val idleIdents = remember(snap.identities, linkedIdentIds) {
        snap.identities.filter { it.id !in linkedIdentIds }
    }

    val scoreColor = when {
        summary.healthScore >= 80 -> Color(0xFF16A34A)
        summary.healthScore >= 60 -> Color(0xFFD97706)
        else -> Color(0xFFDC2626)
    }
    val totpPct = if (summary.totalAccounts > 0) (summary.totpAccounts * 100 / summary.totalAccounts) else 0

    var animateScore by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { animateScore = true }
    val animatedRing by animateFloatAsState(
        targetValue = if (animateScore) summary.healthScore / 100f else 0f,
        animationSpec = tween(720, easing = PwMotion.EmphasizedDecelerate),
        label = "health_ring_anim",
    )
    val animatedNum by animateIntAsState(
        targetValue = if (animateScore) summary.healthScore else 0,
        animationSpec = tween(680, easing = PwMotion.EmphasizedDecelerate),
        label = "health_score_num",
    )

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(PwSpacing.md),
        verticalArrangement = Arrangement.spacedBy(PwSpacing.md),
    ) {
        // 健康总分 + 2×2 KPI 卡片
        item(key = "watchtower_hero") {
            PwSectionCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(92.dp)) {
                        CircularProgressIndicator(
                            progress = { animatedRing },
                            color = scoreColor,
                            trackColor = scoreColor.copy(alpha = 0.16f),
                            strokeWidth = 9.dp,
                            strokeCap = StrokeCap.Round,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "$animatedNum",
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontFeatureSettings = "tnum",
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = scoreColor,
                            )
                            Text("健康分", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Spacer(Modifier.width(PwSpacing.lg))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(PwSpacing.sm)) {
                        Text("纯本地内存安全体检", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm), modifier = Modifier.fillMaxWidth()) {
                            KpiMiniTile(
                                label = "共用密码",
                                value = "${summary.reusedAccounts}",
                                warn = summary.reusedAccounts > 0,
                                modifier = Modifier.weight(1f),
                            )
                            KpiMiniTile(
                                label = "弱/缺密码",
                                value = "${summary.weakAccounts + summary.missingPwAccounts}",
                                warn = (summary.weakAccounts + summary.missingPwAccounts) > 0,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm), modifier = Modifier.fillMaxWidth()) {
                            KpiMiniTile(
                                label = "2FA 覆盖",
                                value = "$totpPct%",
                                warn = false,
                                modifier = Modifier.weight(1f),
                            )
                            KpiMiniTile(
                                label = "孤岛账号",
                                value = "${summary.unlinkedAccounts}",
                                warn = summary.unlinkedAccounts > 0,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        // 在线泄露检测
        item(key = "watchtower_breach") {
            val breach = vm.breachState
            PwSectionCard(
                title = "在线泄露检测",
                subtitle = "仅发送密码 SHA-1 前 5 位，账号、网址与明文绝不发出",
                icon = Icons.Rounded.PrivacyTip,
                iconTint = MaterialTheme.colorScheme.tertiary,
            ) {
                when (breach.status) {
                    BREACH_STATUS_IDLE -> {
                        Button(
                            onClick = { showBreachIntro = true },
                            shape = RoundedCornerShape(PwRadius.pill),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("开始在线检测")
                        }
                    }

                    BREACH_STATUS_RUNNING -> {
                        val animProg by animateFloatAsState(
                            targetValue = breach.progress,
                            animationSpec = tween(220),
                            label = "breach_progress_anim",
                        )
                        LinearProgressIndicator(
                            progress = { animProg },
                            strokeCap = StrokeCap.Round,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(PwRadius.pill)),
                        )
                        Text(
                            "已查 ${breach.checkedGroups}/${breach.totalGroups} 组 · 命中 ${breach.hitCount} · 未发现 ${breach.cleanCount} · 没查成 ${breach.failedCount}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedButton(
                            onClick = { vm.cancelBreachScan() },
                            shape = RoundedCornerShape(PwRadius.pill),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("停止")
                        }
                    }

                    else -> {
                        if (breach.hits.isEmpty() && breach.failedCount == 0) {
                            Text(
                                "全部 ${breach.cleanCount} 个账号的密码都未出现在公开泄露库里。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        if (breach.hits.isNotEmpty()) {
                            Text(
                                "命中 ${breach.hitCount} 个账号（${breach.hits.size} 组密码）",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Bold,
                            )
                            breach.hits.forEachIndexed { i, hit ->
                                Text(
                                    "第 ${i + 1} 组 · 泄露库中出现 ${hit.count} 次",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                hit.accountIds.mapNotNull { accMap[it] }.forEach { acc ->
                                    AccountRiskRow(acc = acc, badge = "去改密", onClick = { onOpenAccountDetail(acc.id) })
                                }
                            }
                        }
                        if (breach.cleanCount > 0 && breach.hits.isNotEmpty()) {
                            Text(
                                "未发现泄露：${breach.cleanCount} 个账号",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (breach.failedCount > 0) {
                            Text(
                                "没检测成：${breach.failedCount} 个账号（网络或服务问题，这些不算安全）",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.tertiary,
                                fontWeight = FontWeight.Bold,
                            )
                            breach.failedAccountIds.mapNotNull { accMap[it] }.forEach { acc ->
                                AccountRiskRow(acc = acc, badge = "重试", onClick = { onOpenAccountDetail(acc.id) })
                            }
                        }
                        Text(
                            if (breach.status == BREACH_STATUS_DONE) "锁定密码本后这些结果立即清空" else "已停止，上面是已经查完的部分",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = { showBreachIntro = true },
                            shape = RoundedCornerShape(PwRadius.pill),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("重新检测")
                        }
                    }
                }
            }
        }

        // 共用密码风险组
        item(key = "watchtower_reuse_header") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Icon(
                    imageVector = if (audit.reusedGroups.isNotEmpty()) Icons.Rounded.WarningAmber else Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = if (audit.reusedGroups.isNotEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "共用密码连坐组 (${audit.reusedGroups.size} 组)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (audit.reusedGroups.isNotEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                if (audit.reusedGroups.isNotEmpty()) {
                    OutlinedButton(
                        onClick = {
                            vm.graphFilter = GraphFilter.REUSE
                            vm.graphFocusNodeId = null
                            vm.navigateToTab(AppTab.GRAPH)
                        },
                        shape = RoundedCornerShape(PwRadius.pill),
                    ) {
                        Icon(Icons.Rounded.Hub, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("图谱查看连线")
                    }
                }
            }
        }

        if (audit.reusedGroups.isEmpty()) {
            item(key = "watchtower_reuse_empty") {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(PwRadius.md),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "未发现共用同一密码的账号，撞库连坐风险极低。",
                        modifier = Modifier.padding(PwSpacing.md),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        } else {
            items(audit.reusedGroups, key = { it.groupId }) { grp ->
                PwSectionCard(
                    borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.35f),
                ) {
                    Text(
                        "共用密码组 #${grp.groupId}（${grp.count} 个平台共用同一密码，一处泄露全组连坐）",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold,
                    )
                    grp.accountIds.mapNotNull { accMap[it] }.forEach { acc ->
                        AccountRiskRow(acc = acc, badge = "去改密", onClick = { onOpenAccountEdit(acc.id) })
                    }
                }
            }
        }

        // 可折叠风险分类区块
        item(key = "watchtower_weak") {
            CollapsibleRiskSectionCard(
                title = "弱密码 / 未设密码",
                count = weakOrMissingAccs.size,
                emptyTip = "所有账号密码均达到良好以上强度",
                accounts = weakOrMissingAccs,
                defaultExpanded = weakOrMissingAccs.isNotEmpty(),
                badgeProvider = { acc ->
                    if (!acc.hasPassword) "未设密码" else "强度 ${audit.accountHealth[acc.id]?.score ?: 1}/4"
                },
                onAccountClick = onOpenAccountEdit,
            )
        }

        item(key = "watchtower_stale") {
            CollapsibleRiskSectionCard(
                title = "超 365 天未更换密码",
                count = staleAccs.size,
                emptyTip = "近一年内密码均保持活跃轮换",
                accounts = staleAccs,
                defaultExpanded = false,
                badgeProvider = { acc -> (acc.updatedAt.ifEmpty { acc.createdAt }).take(10) },
                onAccountClick = onOpenAccountEdit,
            )
        }

        item(key = "watchtower_island") {
            CollapsibleRiskSectionCard(
                title = "孤岛账号 · 未绑手机/邮箱",
                count = islandAccs.size,
                emptyTip = "所有账号均已关联找回方式",
                accounts = islandAccs,
                defaultExpanded = false,
                badgeProvider = { "去绑定" },
                onAccountClick = onOpenAccountEdit,
            )
        }

        item(key = "watchtower_other_ident") {
            CollapsibleRiskSectionCard(
                title = "绑定他人手机/邮箱的账号",
                count = otherIdentityAccs.size,
                emptyTip = "没有依赖他人手机或邮箱的账号",
                accounts = otherIdentityAccs,
                defaultExpanded = otherIdentityAccs.isNotEmpty(),
                badgeProvider = { "核查归属" },
                onAccountClick = onOpenAccountDetail,
            )
        }

        item(key = "watchtower_idle_ident") {
            PwSectionCard(
                title = "闲置手机 / 邮箱 (${idleIdents.size})",
            ) {
                if (idleIdents.isEmpty()) {
                    Text(
                        "全部手机与邮箱均有关联平台",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    idleIdents.forEach { ident ->
                        Text(
                            "• ${if (ident.kind == "phone") "手机" else "邮箱"}：${ident.value}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }

    if (showBreachIntro) {
        AlertDialog(
            onDismissRequest = { showBreachIntro = false },
            title = { Text("开始在线泄露检测？") },
            text = {
                Text(
                    "只把每个密码的 SHA-1 前 5 位发给 Have I Been Pwned（公开泄露库的免费查询接口），\n" +
                        "不发账号名、网址、完整密码。\n\n" +
                        "代价：对方能看到你的 IP，也能从请求数量大致猜出库里有多少个不同的密码。\n\n" +
                        "结果只存在内存里，锁定密码本立即清空，连「上次查过」都不记。",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showBreachIntro = false
                    vm.startBreachScan()
                }) { Text("开始检测") }
            },
            dismissButton = {
                TextButton(onClick = { showBreachIntro = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun KpiMiniTile(
    label: String,
    value: String,
    warn: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = if (warn) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        shape = RoundedCornerShape(PwRadius.md),
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontFeatureSettings = "tnum",
                    fontWeight = FontWeight.Bold,
                ),
                color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CollapsibleRiskSectionCard(
    title: String,
    count: Int,
    emptyTip: String,
    accounts: List<AccountSummary>,
    defaultExpanded: Boolean,
    badgeProvider: (AccountSummary) -> String,
    onAccountClick: (Long) -> Unit,
) {
    var expanded by remember(count > 0) { mutableStateOf(defaultExpanded) }
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = PwMotion.snappySpring(),
        label = "risk_chevron_rot",
    )

    PwSectionCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(PwRadius.sm))
                .clickable { expanded = !expanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            PwStatusChip(
                text = "$count",
                containerColor = if (count > 0) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.secondaryContainer
                },
                contentColor = if (count > 0) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.secondary
                },
            )
            Icon(
                imageVector = Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "收起" else "展开",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.graphicsLayer { rotationZ = arrowRotation },
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = PwMotion.expandVerticallySmooth(),
            exit = PwMotion.shrinkVerticallySmooth(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(PwSpacing.xs)) {
                if (accounts.isEmpty()) {
                    Text(emptyTip, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    accounts.forEach { acc ->
                        AccountRiskRow(acc = acc, badge = badgeProvider(acc), onClick = { onAccountClick(acc.id) })
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountRiskRow(
    acc: AccountSummary,
    badge: String,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(PwRadius.md),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
        modifier = Modifier
            .fillMaxWidth()
            .pressScale(interactionSource, pressedScale = 0.985f)
            .clip(RoundedCornerShape(PwRadius.md))
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = PwSpacing.md, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(acc.platform, fontWeight = FontWeight.SemiBold)
                if (acc.username.isNotBlank()) {
                    Text(acc.username, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            PwStatusChip(
                text = badge,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
