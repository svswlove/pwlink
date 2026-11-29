// 职责：实现移动端「账号 × 手机 × 邮箱」全景关系图谱画布，支持单指平移、双指缩放、单击弹关联换绑清单 Bottom Sheet、双击局部子图聚焦、原生邮箱宿主合一、他人身份红虚线框与共用密码红色虚线连线。
// 设计初心：完全适配手机触屏手势，摒弃鼠标悬停与右键思维，让用户在手机上随时排查撞库连坐与换号换绑影响面。
// 数据源与口径：由 ForceGraphLayout 计算图模型、邻域拓扑与力导向坐标。
// 上下游调用关系：作为主 Tab GRAPH 在 PwGraphApp 中渲染，可与密码库详情和身份簿双向跳转。

package com.pwgraph.android.ui.graph

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.graph.ForceGraphLayout
import com.pwgraph.android.ui.vault.AccountDetailBottomSheet
import com.pwgraph.android.ui.vault.AccountEditorDialog
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.graph.GraphFilter
import com.pwgraph.android.core.graph.GraphNode
import com.pwgraph.android.core.graph.GraphNodeKind
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.ui.PwGraphViewModel
import kotlin.math.hypot

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GraphScreen(
    vm: PwGraphViewModel,
    onOpenAccountDetail: (Long) -> Unit,
) {
    val snap = vm.snapshot ?: return
    val graphModel = remember(snap, vm.graphFilter, vm.privacyMask) {
        ForceGraphLayout.buildGraphModel(snap, vm.graphFilter, vm.privacyMask)
    }
    val positions = remember(graphModel) {
        // 手机画布是瘦高的，力导向默认近似圆形；横向压一点、纵向拉一点，让图多占三成高度
        val stretched = ForceGraphLayout.computeLayout(graphModel, iterations = 180)
            .mapValues { (_, p) ->
                com.pwgraph.android.core.graph.GraphPoint(p.x * 0.84f, p.y * 1.42f)
            }
        // 横向压缩会把原本刚好错开的节点挤到一起，按视觉外廓再做几轮推开
        relaxOverlaps(graphModel.nodes, stretched)
    }

    val focusSubgraphIds = remember(graphModel, vm.graphFocusNodeId, vm.graphHops) {
        val fid = vm.graphFocusNodeId
        if (fid != null && graphModel.nodes.any { it.id == fid }) {
            ForceGraphLayout.neighborsOf(graphModel, fid, vm.graphHops)
        } else {
            null
        }
    }

    val highlightSet = remember(
        graphModel,
        vm.graphFilter,
        vm.graphSelectedNodeId,
        vm.graphHops,
        vm.searchQuery,
    ) {
        ForceGraphLayout.computeFilterHighlightSet(
            model = graphModel,
            filter = vm.graphFilter,
            selectedNodeId = vm.graphSelectedNodeId,
            hops = vm.graphHops,
            query = vm.searchQuery,
        )
    }

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var sheetNode by remember { mutableStateOf<GraphNode?>(null) }
    var showFilterSheet by remember { mutableStateOf(false) }
    // 图谱内直接弹账号详情，不跳回密码库首页
    var detailAccountId by remember { mutableStateOf<Long?>(null) }
    var editingAcc by remember { mutableStateOf<AccountSummary?>(null) }
    var showEditor by remember { mutableStateOf(false) }

    fun fitToVisible() {
        val visibleNodes = if (focusSubgraphIds != null) {
            graphModel.nodes.filter { it.id in focusSubgraphIds }
        } else {
            graphModel.nodes
        }
        if (visibleNodes.isEmpty() || canvasSize.width <= 0 || canvasSize.height <= 0) {
            panOffset = Offset.Zero
            zoomScale = 1f
            return
        }
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (n in visibleNodes) {
            val pt = positions[n.id] ?: continue
            // 身份节点是横胶囊，比半径宽，适配时按实际外廓算，避免贴边
            val (hw, hh) = graphNodeHalfSize(n)
            if (pt.x - hw < minX) minX = pt.x - hw
            if (pt.x + hw > maxX) maxX = pt.x + hw
            if (pt.y - hh < minY) minY = pt.y - hh
            if (pt.y + hh > maxY) maxY = pt.y + hh
        }
        val spanW = (maxX - minX).coerceAtLeast(120f)
        val spanH = (maxY - minY).coerceAtLeast(120f)
        val fitScale = minOf(canvasSize.width * 0.92f / spanW, canvasSize.height * 0.82f / spanH)
            .coerceIn(0.4f, 2.2f)
        val cx = (minX + maxX) / 2f
        val cy = (minY + maxY) / 2f
        zoomScale = fitScale
        panOffset = Offset(-cx * fitScale, -cy * fitScale)
    }

    LaunchedEffect(graphModel, focusSubgraphIds, canvasSize) {
        fitToVisible()
    }

    val isDark = vm.darkTheme

    Column(modifier = Modifier.fillMaxSize()) {
        // 顶部单行：筛选 / 跳数 / 重置视角 / 隐私（给画布让出高度）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = { showFilterSheet = true }) {
                Icon(Icons.Default.FilterList, contentDescription = "筛选图层")
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { vm.graphHops = if (vm.graphHops == 1) 2 else 1 },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (vm.graphHops == 1) "1 跳" else "2 跳",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { fitToVisible() }) {
                Icon(Icons.Default.CenterFocusStrong, contentDescription = "居中适配画布")
            }
            IconButton(onClick = { vm.togglePrivacyMask() }) {
                Icon(
                    if (vm.privacyMask) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = "隐私小眼睛",
                )
            }
        }

        if (vm.graphFocusNodeId != null) {
            val focusedNode = graphModel.nodes.find { it.id == vm.graphFocusNodeId }
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "局部子图聚焦：${focusedNode?.title.orEmpty()}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { vm.graphFocusNodeId = null }) {
                        Text("退出聚焦")
                    }
                }
            }
        }

        // 画布区
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .onSizeChanged { canvasSize = it }
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        vm.touchActivity()
                        val oldScale = zoomScale
                        val newScale = (oldScale * zoom).coerceIn(0.35f, 3.6f)
                        val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
                        val factor = newScale / oldScale
                        val deltaCenter = centroid - center
                        panOffset = (panOffset - deltaCenter) * factor + deltaCenter + pan
                        zoomScale = newScale
                    }
                }
                .pointerInput(graphModel, positions, focusSubgraphIds) {
                    detectTapGestures(
                        onTap = { tap ->
                            vm.touchActivity()
                            val hit = hitTestNode(
                                tap = tap,
                                canvasSize = canvasSize,
                                pan = panOffset,
                                scale = zoomScale,
                                nodes = graphModel.nodes,
                                positions = positions,
                                focusIds = focusSubgraphIds,
                            )
                            if (hit != null) {
                                vm.graphSelectedNodeId = hit.id
                                sheetNode = hit
                            } else {
                                vm.graphSelectedNodeId = null
                            }
                        },
                        onDoubleTap = { tap ->
                            vm.touchActivity()
                            val hit = hitTestNode(
                                tap = tap,
                                canvasSize = canvasSize,
                                pan = panOffset,
                                scale = zoomScale,
                                nodes = graphModel.nodes,
                                positions = positions,
                                focusIds = focusSubgraphIds,
                            )
                            if (hit != null) {
                                vm.graphFocusNodeId = if (vm.graphFocusNodeId == hit.id) null else hit.id
                                vm.graphSelectedNodeId = hit.id
                            } else {
                                vm.graphFocusNodeId = null
                            }
                        },
                    )
                },
        ) {
            if (graphModel.nodes.isEmpty()) {
                Text(
                    "暂无图谱数据，请先添加账号与手机/邮箱绑定",
                    modifier = Modifier.align(Alignment.Center),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                GraphCanvas(
                    model = graphModel,
                    positions = positions,
                    focusIds = focusSubgraphIds,
                    highlightSet = highlightSet,
                    selectedId = vm.graphSelectedNodeId,
                    pan = panOffset,
                    zoom = zoomScale,
                    dark = isDark,
                    modifier = Modifier.fillMaxSize(),
                )
            }

        }
    }

    // 图层筛选：从顶部单行点开，不再常驻一排芯片
    if (showFilterSheet) {
        ModalBottomSheet(onDismissRequest = { showFilterSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("显示哪些节点", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                GraphFilter.entries.forEach { gf ->
                    val selected = vm.graphFilter == gf
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                            .clickable {
                                vm.graphFilter = gf
                                showFilterSheet = false
                            }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(gf.label, modifier = Modifier.weight(1f))
                        if (selected) Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    // 单击节点 Bottom Sheet：直出换绑清单 / 下游平台 / 共用密码连坐列表
    if (sheetNode != null) {
        val node = sheetNode!!
        GraphNodeInspectorSheet(
            node = node,
            snap = snap,
            vm = vm,
            onDismiss = { sheetNode = null },
            onToggleFocus = {
                vm.graphFocusNodeId = if (vm.graphFocusNodeId == node.id) null else node.id
                sheetNode = null
            },
            onOpenAccount = { aid ->
                sheetNode = null
                detailAccountId = aid
            },
        )
    }

    // 图谱页内的账号详情弹窗（不切 Tab，关掉就回到图）
    val detailAcc = detailAccountId?.let { id -> snap.accounts.find { it.id == id } }
    if (detailAcc != null) {
        AccountDetailBottomSheet(
            account = detailAcc,
            snap = snap,
            vm = vm,
            onDismiss = { detailAccountId = null },
            onEdit = {
                editingAcc = detailAcc
                showEditor = true
            },
            onLocateInGraph = {
                vm.graphSelectedNodeId = "a${detailAcc.id}"
                detailAccountId = null
            },
            onOpenOtherAccount = { target -> detailAccountId = target },
            onDelete = {
                detailAccountId = null
                vm.deleteAccount(detailAcc.id)
            },
        )
    }

    if (showEditor && editingAcc != null) {
        AccountEditorDialog(
            editing = editingAcc,
            defaultCategory = editingAcc?.category.orEmpty(),
            snap = snap,
            vm = vm,
            onDismiss = { showEditor = false },
            onSaved = { newId ->
                showEditor = false
                detailAccountId = newId
            },
        )
    }
}

/**
 * 拉伸后的防重叠松弛：横向压缩 0.84 会把原本刚好错开的节点挤到一起。
 * 按视觉外廓（半径 + 10dp 留白）迭代推开，保证圆片与胶囊不叠、标签有落脚处。
 */
private fun relaxOverlaps(
    nodes: List<GraphNode>,
    src: Map<String, com.pwgraph.android.core.graph.GraphPoint>,
    iterations: Int = 6,
): Map<String, com.pwgraph.android.core.graph.GraphPoint> {
    if (nodes.size < 2) return src
    val px = HashMap<String, Float>(nodes.size)
    val py = HashMap<String, Float>(nodes.size)
    for (n in nodes) {
        val p = src[n.id] ?: continue
        px[n.id] = p.x
        py[n.id] = p.y
    }
    val half = HashMap<String, Pair<Float, Float>>(nodes.size)
    for (n in nodes) half[n.id] = graphNodeHalfSize(n)

    repeat(iterations) {
        var moved = false
        for (i in 0 until nodes.size) {
            val a = nodes[i]
            for (j in i + 1 until nodes.size) {
                val b = nodes[j]
                val ax = px[a.id] ?: continue
                val ay = py[a.id] ?: continue
                val bx = px[b.id] ?: continue
                val by = py[b.id] ?: continue
                val ha = half[a.id] ?: continue
                val hb = half[b.id] ?: continue
                val ox = (ha.first + hb.first + 10f) - kotlin.math.abs(bx - ax)
                val oy = (ha.second + hb.second + 10f) - kotlin.math.abs(by - ay)
                if (ox <= 0f || oy <= 0f) continue
                moved = true
                // 沿重叠较小的轴推开，位移对半分，尽量不改变整体形状
                if (ox < oy) {
                    val push = ox / 2f * (if (bx >= ax) 1f else -1f)
                    px[a.id] = ax - push
                    px[b.id] = bx + push
                } else {
                    val push = oy / 2f * (if (by >= ay) 1f else -1f)
                    py[a.id] = ay - push
                    py[b.id] = by + push
                }
            }
        }
        if (!moved) return@repeat
    }

    val out = HashMap<String, com.pwgraph.android.core.graph.GraphPoint>(nodes.size)
    for (n in nodes) {
        val x = px[n.id] ?: continue
        val y = py[n.id] ?: continue
        out[n.id] = com.pwgraph.android.core.graph.GraphPoint(x, y)
    }
    return out
}

private fun hitTestNode(
    tap: Offset,
    canvasSize: IntSize,
    pan: Offset,
    scale: Float,
    nodes: List<GraphNode>,
    positions: Map<String, com.pwgraph.android.core.graph.GraphPoint>,
    focusIds: Set<String>?,
): GraphNode? {
    val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
    for (n in nodes.asReversed()) {
        if (focusIds != null && n.id !in focusIds) continue
        val pt = positions[n.id] ?: continue
        val sc = center + Offset(pt.x, pt.y) * scale + pan
        val hitR = (n.radius * scale.coerceIn(0.65f, 1.45f) * 1.35f).coerceAtLeast(38f)
        if (hypot(tap.x - sc.x, tap.y - sc.y) <= hitR) {
            return n
        }
    }
    return null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GraphNodeInspectorSheet(
    node: GraphNode,
    snap: VaultSnapshot,
    vm: PwGraphViewModel,
    onDismiss: () -> Unit,
    onToggleFocus: () -> Unit,
    onOpenAccount: (Long) -> Unit,
) {
    val (_, accToIdent) = remember(snap.accounts, snap.identities) {
        com.pwgraph.android.core.storage.VaultRepository.computeMergedEmailMap(snap.accounts, snap.identities)
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(node.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    if (node.subtitle.isNotEmpty()) {
                        Text(node.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    Text("该身份当前未绑定任何平台（闲置状态）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                } else emptyList()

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
                    Button(
                        onClick = { onOpenAccount(acc.id) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("查看/编辑账号详情与改密") }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
