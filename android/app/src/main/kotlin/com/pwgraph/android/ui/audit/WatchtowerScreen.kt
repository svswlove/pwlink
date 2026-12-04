// 职责：实现纯本机零联网「安全体检（Watchtower）」视图，展示 0–100 健康分、共用密码连坐组一锅端排查、弱密码/缺密码、超 365 天未改密、孤岛账号、他人身份关联账号、闲置号码/邮箱与 2FA 覆盖率。
// 设计初心：让用户在发现某网站泄露时秒找到全部共用密码连坐账号并直达改密，全面盘点账密薄弱环。
// 数据源与口径：直接消费 VaultSnapshot.audit（由本地内存 VaultRepository 实时计算，绝不联网查询）。
// 上下游调用关系：作为主 Tab WATCHTOWER 在 PwGraphApp 中渲染，支持直达账号编辑或切入关系图谱共用密码图层。

package com.pwgraph.android.ui.audit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.breach.BREACH_STATUS_DONE
import com.pwgraph.android.core.breach.BREACH_STATUS_IDLE
import com.pwgraph.android.core.breach.BREACH_STATUS_RUNNING
import com.pwgraph.android.core.graph.GraphFilter
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.ui.AppTab
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.vault.AccountDetailBottomSheet
import com.pwgraph.android.ui.vault.AccountEditorDialog

@Composable
fun WatchtowerScreen(
    vm: PwGraphViewModel,
    onOpenAccountEdit: (Long) -> Unit,
    onOpenAccountDetail: (Long) -> Unit,
) {
    val snap = vm.snapshot ?: return
    var detailAccountId by remember { mutableStateOf<Long?>(null) }
    var editingAcc by remember { mutableStateOf<AccountSummary?>(null) }
    var showEditor2 by remember { mutableStateOf(false) }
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

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 健康总分与指标卡片
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(84.dp)) {
                        CircularProgressIndicator(
                            progress = { summary.healthScore / 100f },
                            color = scoreColor,
                            trackColor = scoreColor.copy(alpha = 0.16f),
                            strokeWidth = 8.dp,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("${summary.healthScore}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = scoreColor)
                            Text("健康分", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("纯本地内存安全体检", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "共 ${summary.totalAccounts} 个账号 · 2FA 覆盖率 $totpPct%（${summary.totpAccounts}/${summary.totalAccounts}）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "共用密码 ${summary.reusedAccounts} · 弱/缺密码 ${summary.weakAccounts + summary.missingPwAccounts} · 孤岛 ${summary.unlinkedAccounts}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // 在线泄露检测（独立区块：健康分纯本地，这一块会联网，手动触发）
        item {
            val breach = vm.breachState
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("在线泄露检测", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "把每个密码的 SHA-1 前 5 位发给公开泄露库，查它是否在历史泄露数据里出现过。账号、网址、明文都不发出去。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    when (breach.status) {
                        BREACH_STATUS_IDLE -> {
                            Button(onClick = { showBreachIntro = true }, modifier = Modifier.fillMaxWidth()) {
                                Text("开始在线检测")
                            }
                        }
                        BREACH_STATUS_RUNNING -> {
                            LinearProgressIndicator(
                                progress = { breach.progress },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                "已查 ${breach.checkedGroups}/${breach.totalGroups} 组 · 命中 ${breach.hitCount} · 未发现 ${breach.cleanCount} · 没查成 ${breach.failedCount}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedButton(onClick = { vm.cancelBreachScan() }, modifier = Modifier.fillMaxWidth()) {
                                Text("停止")
                            }
                        }
                        else -> {
                            if (breach.hits.isEmpty() && breach.failedCount == 0) {
                                Text(
                                    "全部 ${breach.cleanCount} 个账号的密码都未出现在泄露库里。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                            Button(onClick = { showBreachIntro = true }, modifier = Modifier.fillMaxWidth()) {
                                Text("重新检测")
                            }
                        }
                    }
                }
            }
        }

        // 共用密码风险组（撞库连坐一锅端改密）
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "⚠ 共用密码连坐组 (${audit.reusedGroups.size} 组)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (audit.reusedGroups.isNotEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                if (audit.reusedGroups.isNotEmpty()) {
                    OutlinedButton(onClick = {
                        vm.graphFilter = GraphFilter.REUSE
                        vm.graphFocusNodeId = null
                        vm.navigateToTab(AppTab.GRAPH)
                    }) {
                        Icon(Icons.Default.Hub, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("图谱查看连线")
                    }
                }
            }
        }

        if (audit.reusedGroups.isEmpty()) {
            item {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                    Text("未发现共用同一密码的账号，撞库连坐风险极低。", modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        } else {
            items(audit.reusedGroups, key = { it.groupId }) { grp ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "共用密码组 #${grp.groupId}（${grp.count} 个平台共用同一密码，一处泄露全组连坐）",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold,
                        )
                        grp.accountIds.mapNotNull { accMap[it] }.forEach { acc ->
                            AccountRiskRow(acc = acc, badge = "查看", onClick = { onOpenAccountEdit(acc.id) })
                        }
                    }
                }
            }
        }

        // 弱密码 / 缺密码
        item {
            RiskSectionCard(
                title = "弱密码 / 未设密码 (${weakOrMissingAccs.size})",
                emptyTip = "所有账号密码均达到良好以上强度",
                accounts = weakOrMissingAccs,
                badgeProvider = { acc ->
                    if (!acc.hasPassword) "未设密码" else "强度 ${audit.accountHealth[acc.id]?.score ?: 1}/4"
                },
                onAccountClick = onOpenAccountEdit,
            )
        }

        // 超 365 天未改密
        item {
            RiskSectionCard(
                title = "超 365 天未更换密码 (${staleAccs.size})",
                emptyTip = "近一年内密码均保持活跃轮换",
                accounts = staleAccs,
                badgeProvider = { acc -> (acc.updatedAt.ifEmpty { acc.createdAt }).take(10) },
                onAccountClick = onOpenAccountEdit,
            )
        }

        // 孤岛账号（无绑定任何手机/邮箱）
        item {
            RiskSectionCard(
                title = "孤岛账号 · 未绑定任何手机/邮箱 (${islandAccs.size})",
                emptyTip = "所有账号均已关联找回方式",
                accounts = islandAccs,
                badgeProvider = { "去绑定" },
                onAccountClick = onOpenAccountEdit,
            )
        }

        // 他人身份关联账号
        item {
            RiskSectionCard(
                title = "绑定他人手机/邮箱的账号 (${otherIdentityAccs.size})",
                emptyTip = "没有依赖他人手机或邮箱的账号",
                accounts = otherIdentityAccs,
                badgeProvider = { "核查归属" },
                onAccountClick = { aid -> detailAccountId = aid },
            )
        }

        // 闲置身份
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("闲置手机 / 邮箱 (${idleIdents.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    if (idleIdents.isEmpty()) {
                        Text("全部手机与邮箱均有关联平台", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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

    // 安全体检页内的账号详情弹窗（不跳首页）
    val detailAcc = detailAccountId?.let { id -> snap.accounts.find { it.id == id } }
    if (detailAcc != null) {
        AccountDetailBottomSheet(
            account = detailAcc,
            snap = snap,
            vm = vm,
            onDismiss = { detailAccountId = null },
            onEdit = {
                editingAcc = detailAcc
                showEditor2 = true
            },
            onLocateInGraph = {
                detailAccountId = null
                vm.jumpToAccountInGraph(detailAcc.id)
            },
            onOpenOtherAccount = { target -> detailAccountId = target },
            onDelete = {
                detailAccountId = null
                vm.deleteAccount(detailAcc.id)
            },
        )
    }

    if (showEditor2 && editingAcc != null) {
        AccountEditorDialog(
            editing = editingAcc,
            defaultCategory = editingAcc?.category.orEmpty(),
            snap = snap,
            vm = vm,
            onDismiss = { showEditor2 = false },
            onSaved = { newId ->
                showEditor2 = false
                detailAccountId = newId
            },
        )
    }
}

@Composable
private fun RiskSectionCard(
    title: String,
    emptyTip: String,
    accounts: List<AccountSummary>,
    badgeProvider: (AccountSummary) -> String,
    onAccountClick: (Long) -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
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

@Composable
private fun AccountRiskRow(
    acc: AccountSummary,
    badge: String,
    onClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(acc.platform, fontWeight = FontWeight.SemiBold)
                if (acc.username.isNotBlank()) {
                    Text(acc.username, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(8.dp)) {
                Text(
                    text = badge,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}
