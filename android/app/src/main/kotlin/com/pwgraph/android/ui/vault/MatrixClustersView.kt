// 职责：实现密码库「分组卡片簇矩阵」视图，按自定义分组顺序展示各组占比进度条与所属账号卡片，支持长按分组触发操作面板。
// 设计初心：用 Material You 圆润分组簇卡片呈现全局资产分布与分组密度，触控留白与动画节奏与列表模式保持一致。
// 数据源与口径：消费 VaultScreen 过滤排序后的账号列表与有序分组槽位。
// 上下游调用关系：被 VaultScreen 在 VaultLayoutMode.MATRIX 下调用。

package com.pwgraph.android.ui.vault

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.IdentityItem
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.categoryAccentColor
import com.pwgraph.android.ui.theme.pressScale

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MatrixClustersView(
    accounts: List<AccountSummary>,
    orderedCategories: List<String>,
    snap: VaultSnapshot,
    linksByAcc: Map<Long, List<Long>>,
    identMap: Map<Long, IdentityItem>,
    vm: PwGraphViewModel,
    onClickAccount: (AccountSummary) -> Unit,
    onLongClickAccount: (AccountSummary) -> Unit,
    onLongClickCategory: (String) -> Unit,
) {
    val total = accounts.size.coerceAtLeast(1)
    val grouped = remember(accounts) {
        accounts.groupBy { it.category.ifBlank { "__uncat__" } }
    }
    val clusterOrder = remember(orderedCategories, grouped) {
        val list = orderedCategories.filter { grouped.containsKey(it) }.toMutableList()
        grouped.keys.forEach { if (it !in list) list.add(it) }
        list
    }

    LazyColumn(
        contentPadding = PaddingValues(
            start = PwSpacing.md,
            end = PwSpacing.md,
            top = PwSpacing.sm,
            bottom = if (vm.selectedAccountIds.isNotEmpty()) 96.dp else 88.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
    ) {
        clusterOrder.forEach { catKey ->
            val items = grouped[catKey].orEmpty()
            val isUncat = catKey == "__uncat__"
            val title = if (isUncat) "未分类" else catKey
            val pct = ((items.size * 100f) / total).toInt()
            val accent = if (isUncat) Color(0xFF64748B) else categoryAccentColor(catKey)
            val maskCat = vm.privacyMask && snap.privacyMaskConfig.fields.category

            item(key = "cluster_hdr_$catKey") {
                val hdrInteraction = remember { MutableInteractionSource() }
                val animatedRatio by animateFloatAsState(
                    targetValue = (items.size.toFloat() / total).coerceIn(0.05f, 1f),
                    animationSpec = PwMotion.gentleSpring(),
                    label = "cluster_ratio_$catKey",
                )
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = PwSpacing.xs)
                        .animateItem(placementSpec = PwMotion.itemPlacementSpring())
                        .pressScale(hdrInteraction, pressedScale = 0.985f)
                        .clip(RoundedCornerShape(PwRadius.lg))
                        .combinedClickable(
                            interactionSource = hdrInteraction,
                            indication = LocalIndication.current,
                            onClick = { vm.categoryFilter = if (vm.categoryFilter == catKey) "" else catKey },
                            onLongClick = { if (!isUncat) onLongClickCategory(catKey) },
                        ),
                    shape = RoundedCornerShape(PwRadius.lg),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 1.dp,
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.3f)),
                ) {
                    Column(
                        modifier = Modifier.padding(PwSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(accent),
                            )
                            Spacer(Modifier.width(PwSpacing.sm))
                            Text(
                                text = if (maskCat && !isUncat) "分组" else title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.width(PwSpacing.xs))
                            Surface(
                                color = accent.copy(alpha = 0.14f),
                                shape = RoundedCornerShape(PwRadius.pill),
                            ) {
                                Text(
                                    text = "${items.size} 条 · $pct%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = accent,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            if (!isUncat) {
                                Text(
                                    text = "长按管理",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        LinearProgressIndicator(
                            progress = { animatedRatio },
                            color = accent,
                            trackColor = accent.copy(alpha = 0.14f),
                            strokeCap = StrokeCap.Round,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(PwRadius.pill)),
                        )
                    }
                }
            }

            items(items, key = { acc -> "cluster_${catKey}_${acc.id}" }) { acc ->
                val bound = remember(linksByAcc, identMap, acc.id) {
                    linksByAcc[acc.id].orEmpty().mapNotNull { identMap[it] }
                }
                AccountRowCard(
                    account = acc,
                    boundIdents = bound,
                    snap = snap,
                    globalPrivacyMask = vm.privacyMask,
                    privacyMask = vm.privacyMask && acc.id !in vm.revealedAccountIds,
                    isRevealedSingle = acc.id in vm.revealedAccountIds,
                    selected = acc.id in vm.selectedAccountIds,
                    inSelectionMode = vm.selectedAccountIds.isNotEmpty(),
                    modifier = Modifier.animateItem(placementSpec = PwMotion.itemPlacementSpring()),
                    onToggleSingleReveal = { vm.toggleRevealAccount(acc.id) },
                    onClick = { onClickAccount(acc) },
                    onLongClick = { onLongClickAccount(acc) },
                    onTogglePin = { vm.togglePinAccount(acc.id, !acc.pinned) },
                    onQuickCopyPassword = { vm.quickCopyAccountPassword(acc.id, acc.platform) },
                    onQuickCopyTotp = { vm.quickCopyAccountTotp(acc.id, acc.platform) },
                )
            }
        }
    }
}
