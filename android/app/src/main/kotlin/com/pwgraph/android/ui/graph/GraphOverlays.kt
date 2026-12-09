// 职责：图谱页两个"方向展开"覆盖层的实现——顶栏筛选的就地锚点面板、节点详情的底部悬浮卡（按点击方向向量展开）。
// 设计初心：点击发生在哪里，面板就从哪里长出来，避免"点上面、弹下面"的方向割裂；位移全部走 graphicsLayer，不触发重组与重测量，也不使用带回弹过冲的弹簧。
// 数据源与口径：坐标由调用方在根容器坐标系里换算传入；动画进度由外部 Animatable 驱动，本文件只读取、不自持状态。
// 上下游调用关系：被 GraphScreen 的根 Box 调用；详情卡内容复用原有节点检查清单（换绑 / 下游平台 / 共用密码）。

package com.pwgraph.android.ui.graph

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.graph.GraphFilter
import com.pwgraph.android.core.graph.GraphNode
import com.pwgraph.android.core.graph.GraphNodeKind
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.ui.PwGraphViewModel

/** 详情卡展开向量：位移量（px）与原点比例。 */
internal data class CardOrigin(val dx: Float, val dy: Float, val ox: Float, val oy: Float) {
    companion object {
        val None = CardOrigin(0f, 0f, 0.5f, 0.95f)
    }
}

/**
 * 按任务书口径算展开起点：位移取点击点相对卡片中心的 25%（截断到 -64/+64dp、-72/+48dp），
 * 原点取点击点在卡片内的相对位置（横向 0.15–0.85 夹逼，纵向按点击在卡片上方/下方取 0.05/0.95）。
 */
internal fun computeCardOrigin(
    clickX: Float,
    clickY: Float,
    card: Rect,
    maxDxPx: Float,
    maxUpPx: Float,
    maxDownPx: Float,
): CardOrigin {
    if (card.width <= 0f || card.height <= 0f) return CardOrigin.None
    val dx = ((clickX - card.center.x) * 0.25f).coerceIn(-maxDxPx, maxDxPx)
    val dy = ((clickY - card.center.y) * 0.25f).coerceIn(-maxUpPx, maxDownPx)
    val ox = ((clickX - card.left) / card.width).coerceIn(0.15f, 0.85f)
    val oy = if (clickY < card.top) 0.05f else 0.95f
    return CardOrigin(dx, dy, ox, oy)
}

// ---------------------------------------------------------------------------------------------
// 顶栏筛选：挂在按钮正下方的悬浮面板
// ---------------------------------------------------------------------------------------------

@Composable
internal fun FilterPanel(
    anchor: Offset,
    progress: Float,
    closing: Boolean,
    current: GraphFilter,
    onPick: (GraphFilter) -> Unit,
) {
    val scale = if (closing) 0.88f + 0.12f * progress else 0.86f + 0.14f * progress
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        shadowElevation = 12.dp,
        modifier = Modifier
            .offset { androidx.compose.ui.unit.IntOffset(anchor.x.toInt(), anchor.y.toInt()) }
            .width(240.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationY = -9f * density * (1f - progress)
                alpha = (progress / 0.6f).coerceIn(0f, 1f)
                transformOrigin = TransformOrigin(0.14f, 0f)
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                "显示哪些节点",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
            GraphFilter.entries.forEach { gf ->
                val selected = current == gf
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (selected) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                        )
                        .clickable { onPick(gf) }
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(gf.label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (selected) Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// 节点详情：底部悬浮卡，按点击方向展开
// ---------------------------------------------------------------------------------------------

@Composable
internal fun NodeDetailCard(
    node: GraphNode,
    snap: VaultSnapshot,
    vm: PwGraphViewModel,
    progress: Float,
    closing: Boolean,
    origin: CardOrigin,
    modifier: Modifier = Modifier,
    onBoundsChanged: (Rect) -> Unit,
    onToggleFocus: () -> Unit,
    onOpenAccount: (Long) -> Unit,
) {
    val scale = if (closing) 1f - 0.12f * (1f - progress) else 0.86f + 0.14f * progress
    val travel = if (closing) 0.75f else 1f

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        shadowElevation = 16.dp,
        modifier = modifier
            .onGloballyPositioned { onBoundsChanged(it.boundsInRoot()) }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = origin.dx * (1f - progress) * travel
                translationY = origin.dy * (1f - progress) * travel
                alpha = (progress / 0.42f).coerceIn(0f, 1f)
                transformOrigin = TransformOrigin(origin.ox, origin.oy)
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .animateContentSize(tween(180, easing = FastOutSlowInEasing))
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NodeInspectorContent(
                node = node,
                snap = snap,
                vm = vm,
                onToggleFocus = onToggleFocus,
                onOpenAccount = onOpenAccount,
            )
            Spacer(Modifier.height(6.dp))
        }
    }
}

/** 节点检查清单正文（原 ModalBottomSheet 里的内容，原样搬过来）。 */
@Composable
private fun NodeInspectorContent(
    node: GraphNode,
    snap: VaultSnapshot,
    vm: PwGraphViewModel,
    onToggleFocus: () -> Unit,
    onOpenAccount: (Long) -> Unit,
) {
    val (_, accToIdent) = remember(snap.accounts, snap.identities) {
        com.pwgraph.android.core.storage.VaultRepository.computeMergedEmailMap(snap.accounts, snap.identities)
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(node.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (node.subtitle.isNotEmpty()) {
                Text(
                    node.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        OutlinedButton(onClick = onToggleFocus) {
            Text(if (vm.graphFocusNodeId == node.id) "退出聚焦" else "聚焦子图")
        }
    }

    if (node.kind == GraphNodeKind.IDENTITY) {
        val ident = snap.identities.find { it.id == node.entityId }
        val linkedAccIds = snap.links.filter { it.identityId == node.entityId }.map { it.accountId }.toSet()
        val linkedAccs = snap.accounts.filter { it.id in linkedAccIds }
        if (ident?.ownership == "other") {
            Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(10.dp)) {
                Text(
                    text = "⚠ 此身份标记为「他人所有」（${ident.ownerNote.ifEmpty { "代绑" }}），建议逐步换绑为本人手机/邮箱。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
        Text(
            "已绑定的平台（${linkedAccs.size} 个）",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        if (linkedAccs.isEmpty()) {
            Text(
                "该身份当前未绑定任何平台（闲置状态）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            linkedAccs.forEach { acc ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenAccount(acc.id) },
                ) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(acc.platform, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text(
                            if (vm.privacyMask && snap.privacyMaskConfig.fields.username) "••••••" else acc.username,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    } else {
        val acc = snap.accounts.find { it.id == node.entityId }
        val boundIdentIds = snap.links.filter { it.accountId == node.entityId }.map { it.identityId }.toSet()
        val boundIdents = snap.identities.filter { it.id in boundIdentIds }
        val mirroredIdent = accToIdent[node.entityId]
        val downstreamAccs = if (mirroredIdent != null) {
            val dIds = snap.links.filter { it.identityId == mirroredIdent.id }.map { it.accountId }.toSet()
            snap.accounts.filter { it.id in dIds && it.id != node.entityId }
        } else {
            emptyList()
        }

        if (boundIdents.isNotEmpty()) {
            Text("绑定的手机 / 邮箱 (${boundIdents.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            boundIdents.forEach { ident ->
                Surface(
                    color = if (ident.ownership == "other") MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "${if (ident.kind == "phone") "手机" else "邮箱"}：${if (vm.privacyMask && snap.privacyMaskConfig.fields.identities) "••••••" else ident.value}",
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }

        if (downstreamAccs.isNotEmpty()) {
            Text(
                "原生主邮箱合一 · 下游绑定平台 (${downstreamAccs.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            downstreamAccs.forEach { da ->
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenAccount(da.id) },
                ) {
                    Row(modifier = Modifier.padding(10.dp)) {
                        Text(da.platform, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text(da.username, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        if (acc != null) {
            Button(onClick = { onOpenAccount(acc.id) }, modifier = Modifier.fillMaxWidth()) {
                Text("查看/编辑账号详情与改密")
            }
        }
    }
}

