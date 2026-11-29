// 职责：实现移动端「账号 × 手机 × 邮箱」全景关系图谱画布，支持单指平移、双指缩放、单击弹关联换绑清单 Bottom Sheet、双击局部子图聚焦、原生邮箱宿主合一、他人身份红虚线框与共用密码红色虚线连线。
// 设计初心：完全适配手机触屏手势，摒弃鼠标悬停与右键思维，让用户在手机上随时排查撞库连坐与换号换绑影响面。
// 数据源与口径：由 ForceGraphLayout 计算图模型、邻域拓扑与力导向坐标。
// 上下游调用关系：作为主 Tab GRAPH 在 PwGraphApp 中渲染，可与密码库详情和身份簿双向跳转。

package com.pwgraph.android.ui.graph

import android.graphics.Paint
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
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
import com.pwgraph.android.ui.theme.categoryAccentColor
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
        ForceGraphLayout.computeLayout(graphModel, iterations = 180)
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
            if (pt.x - n.radius < minX) minX = pt.x - n.radius
            if (pt.x + n.radius > maxX) maxX = pt.x + n.radius
            if (pt.y - n.radius < minY) minY = pt.y - n.radius
            if (pt.y + n.radius > maxY) maxY = pt.y + n.radius
        }
        val spanW = (maxX - minX).coerceAtLeast(120f)
        val spanH = (maxY - minY).coerceAtLeast(120f)
        val fitScale = minOf(canvasSize.width * 0.78f / spanW, canvasSize.height * 0.72f / spanH)
            .coerceIn(0.4f, 1.8f)
        val cx = (minX + maxX) / 2f
        val cy = (minY + maxY) / 2f
        zoomScale = fitScale
        panOffset = Offset(-cx * fitScale, -cy * fitScale)
    }

    LaunchedEffect(graphModel, focusSubgraphIds, canvasSize) {
        fitToVisible()
    }

    val isDark = vm.darkTheme
    val labelPaint = remember(isDark) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 28f
            color = if (isDark) android.graphics.Color.parseColor("#EEF1F7") else android.graphics.Color.parseColor("#16181F")
        }
    }
    val subLabelPaint = remember(isDark) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 22f
            color = if (isDark) android.graphics.Color.parseColor("#94A3B8") else android.graphics.Color.parseColor("#475569")
        }
    }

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
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val edgeNormalColor = if (isDark) Color(0xFF354159) else Color(0xFFCBD5E1)
                    val edgeActiveColor = Color(0xFF3B82F6)
                    val edgeDimColor = if (isDark) Color(0xFF1E2636) else Color(0xFFEAECEF)
                    val reuseEdgeColor = Color(0xFFDC2626)
                    val dashEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f)
                    val scrimColor = if (isDark) Color(0xCC0B101A) else Color(0xCCFFFFFF)

                    // 1. 绘制连线
                    for (edge in graphModel.edges) {
                        if (focusSubgraphIds != null && (edge.from !in focusSubgraphIds || edge.to !in focusSubgraphIds)) {
                            continue
                        }
                        val p1 = positions[edge.from] ?: continue
                        val p2 = positions[edge.to] ?: continue
                        val s1 = center + Offset(p1.x, p1.y) * zoomScale + panOffset
                        val s2 = center + Offset(p2.x, p2.y) * zoomScale + panOffset
                        val active = highlightSet == null || (edge.from in highlightSet && edge.to in highlightSet)

                        if (edge.isReuseEdge) {
                            drawLine(
                                color = if (active) reuseEdgeColor else edgeDimColor,
                                start = s1,
                                end = s2,
                                strokeWidth = if (active) 4.5f else 2f,
                                pathEffect = dashEffect,
                            )
                        } else {
                            drawLine(
                                color = if (highlightSet != null) {
                                    if (active) edgeActiveColor else edgeDimColor
                                } else {
                                    edgeNormalColor
                                },
                                start = s1,
                                end = s2,
                                strokeWidth = if (active && highlightSet != null) 4f else 2.5f,
                            )
                        }
                    }

                    // 2. 绘制节点
                    for (node in graphModel.nodes) {
                        if (focusSubgraphIds != null && node.id !in focusSubgraphIds) continue
                        val pt = positions[node.id] ?: continue
                        val sc = center + Offset(pt.x, pt.y) * zoomScale + panOffset
                        val r = node.radius * zoomScale.coerceIn(0.65f, 1.45f)
                        val active = highlightSet == null || node.id in highlightSet
                        val alpha = if (active) 1f else 0.2f

                        if (node.kind == GraphNodeKind.ACCOUNT) {
                            val bg = (if (isDark) Color(0xFF1E2738) else Color(0xFFEFF5FF)).copy(alpha = alpha)
                            val strokeCol = if (node.isReused && vm.graphFilter == GraphFilter.REUSE) {
                                Color(0xFFDC2626)
                            } else {
                                categoryAccentColor(node.category)
                            }.copy(alpha = alpha)
                            drawCircle(color = bg, radius = r, center = sc)
                            drawCircle(
                                color = strokeCol,
                                radius = r,
                                center = sc,
                                style = Stroke(width = if (node.isEmailHost) 6f else 4f),
                            )
                        } else {
                            val bg: Color
                            val border: Color
                            if (node.isOtherIdentity) {
                                bg = if (isDark) Color(0xFF33171B) else Color(0xFFFEF2F2)
                                border = Color(0xFFDC2626)
                            } else if (node.identKind == "phone") {
                                bg = if (isDark) Color(0xFF2D2112) else Color(0xFFFFF3DC)
                                border = Color(0xFFD97706)
                            } else {
                                bg = if (isDark) Color(0xFF142C22) else Color(0xFFE6F7EE)
                                border = Color(0xFF16A34A)
                            }
                            val boxW = r * 2.5f
                            val boxH = r * 1.45f
                            val topLeft = Offset(sc.x - boxW / 2f, sc.y - boxH / 2f)
                            val cr = if (node.identKind == "phone") CornerRadius(boxH / 2f, boxH / 2f) else CornerRadius(14f, 14f)
                            drawRoundRect(color = bg.copy(alpha = alpha), topLeft = topLeft, size = Size(boxW, boxH), cornerRadius = cr)
                            drawRoundRect(
                                color = border.copy(alpha = alpha),
                                topLeft = topLeft,
                                size = Size(boxW, boxH),
                                cornerRadius = cr,
                                style = Stroke(
                                    width = if (node.isOtherIdentity) 5.5f else 4f,
                                    pathEffect = if (node.isOtherIdentity) dashEffect else null,
                                ),
                            )
                        }

                    }

                    // 高亮时压暗底图并把文字单独一层：非关联节点不画字，避免满屏文字糊在一起
                    if (highlightSet != null) {
                        drawRect(color = scrimColor)
                    }
                    for (node in graphModel.nodes) {
                        if (focusSubgraphIds != null && node.id !in focusSubgraphIds) continue
                        if (highlightSet != null && node.id !in highlightSet) continue
                        if (zoomScale < 0.48f) continue
                        val pt = positions[node.id] ?: continue
                        val sc = center + Offset(pt.x, pt.y) * zoomScale + panOffset
                        val r = node.radius * zoomScale.coerceIn(0.65f, 1.45f)
                        val yText = sc.y + r + 26f
                        labelPaint.alpha = 255
                        drawContext.canvas.nativeCanvas.drawText(
                            if (node.title.length > 8) node.title.take(8) + "…" else node.title,
                            sc.x,
                            yText,
                            labelPaint,
                        )
                        // 放大到一定程度才补第二行（账号 / 号码），小屏默认不堆字
                        if (zoomScale >= 1.6f && node.subtitle.isNotBlank()) {
                            subLabelPaint.alpha = 255
                            drawContext.canvas.nativeCanvas.drawText(
                                if (node.subtitle.length > 14) node.subtitle.take(14) + "…" else node.subtitle,
                                sc.x,
                                yText + 30f,
                                subLabelPaint,
                            )
                        }
                    }
                }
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
                detailAccountId = null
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
