// 职责：实现移动端「账号 × 手机 × 邮箱」全景关系图谱画布，支持单指平移、双指缩放、按点击向量展开节点详情卡、双击局部子图聚焦、原生邮箱宿主合一、他人身份红虚线框与共用密码红色虚线连线。
// 设计初心：完全适配手机触屏手势，顶栏收拢为悬浮半透明 Material You 药丸条释放全屏画布高度，镜头缩放与居中适配均走平滑补间动画。
// 数据源与口径：由 ForceGraphLayout 计算图模型、邻域拓扑与力导向坐标。
// 上下游调用关系：作为主 Tab AppTab.GRAPH 在 PwGraphApp 中渲染，点击详情通过 onOpenAccountDetail 唤起全局 AccountSheetHost。

package com.pwgraph.android.ui.graph

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.graph.ForceGraphLayout
import com.pwgraph.android.core.graph.GraphFilter
import com.pwgraph.android.core.graph.GraphModel
import com.pwgraph.android.core.graph.GraphNode
import com.pwgraph.android.core.graph.GraphPoint
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.PwEmptyState
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

@Composable
fun GraphScreen(
    vm: PwGraphViewModel,
    onOpenAccountDetail: (Long) -> Unit,
) {
    val snap = vm.snapshot ?: return
    val includeReuseInLayout = vm.graphFilter == GraphFilter.REUSE
    val layoutModel = remember(snap, includeReuseInLayout) {
        ForceGraphLayout.buildGraphModel(
            snap,
            if (includeReuseInLayout) GraphFilter.REUSE else GraphFilter.ALL,
            privacyMask = false,
        )
    }
    val graphModel = remember(snap, vm.graphFilter, vm.privacyMask) {
        ForceGraphLayout.buildGraphModel(snap, vm.graphFilter, vm.privacyMask)
    }
    var positions by remember { mutableStateOf<Map<String, GraphPoint>>(emptyMap()) }
    LaunchedEffect(layoutModel) {
        val computed = withContext(Dispatchers.Default) {
            val stretched = ForceGraphLayout.computeLayout(layoutModel, iterations = 180)
                .mapValues { (_, p) -> GraphPoint(p.x * 0.84f, p.y * 1.42f) }
            relaxOverlaps(layoutModel.nodes, stretched)
        }
        positions = computed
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
    var fitZoom by remember { mutableFloatStateOf(1f) }

    var cardNode by remember { mutableStateOf<GraphNode?>(null) }
    var cardClick by remember { mutableStateOf(Offset.Zero) }
    var cardClosing by remember { mutableStateOf(false) }
    var cardBounds by remember { mutableStateOf(Rect.Zero) }
    val cardProgress = remember { Animatable(0f) }

    var filterOpen by remember { mutableStateOf(false) }
    var filterClosing by remember { mutableStateOf(false) }
    var filterAnchor by remember { mutableStateOf(Offset.Zero) }
    val filterProgress = remember { Animatable(0f) }
    var canvasOrigin by remember { mutableStateOf(Offset.Zero) }
    var rootPos by remember { mutableStateOf(Offset.Zero) }
    val scope = rememberCoroutineScope()

    var initialFramed by remember { mutableStateOf(false) }
    var userHasTransformed by remember { mutableStateOf(false) }
    var pulseTargetId by remember { mutableStateOf<String?>(null) }
    var pulseToken by remember { mutableIntStateOf(0) }
    var panAnimJob by remember { mutableStateOf<Job?>(null) }

    fun computeFitParams(): Pair<Float, Offset> {
        val visibleNodes = if (focusSubgraphIds != null) {
            graphModel.nodes.filter { it.id in focusSubgraphIds }
        } else {
            graphModel.nodes
        }
        if (visibleNodes.isEmpty() || canvasSize.width <= 0 || canvasSize.height <= 0) {
            return 1f to Offset.Zero
        }
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (n in visibleNodes) {
            val pt = positions[n.id] ?: continue
            val (hw, hh) = graphNodeHalfSize(n)
            if (pt.x - hw < minX) minX = pt.x - hw
            if (pt.x + hw > maxX) maxX = pt.x + hw
            if (pt.y - hh < minY) minY = pt.y - hh
            if (pt.y + hh > maxY) maxY = pt.y + hh
        }
        val spanW = (maxX - minX).coerceAtLeast(120f)
        val spanH = (maxY - minY).coerceAtLeast(120f)
        val fitScale = minOf(canvasSize.width * 0.92f / spanW, canvasSize.height * 0.80f / spanH)
            .coerceIn(0.4f, 2.2f)
        val cx = (minX + maxX) / 2f
        val cy = (minY + maxY) / 2f
        return fitScale to Offset(-cx * fitScale, -cy * fitScale)
    }

    fun fitToVisible(animated: Boolean = true) {
        panAnimJob?.cancel()
        val (fs, fp) = computeFitParams()
        fitZoom = fs
        userHasTransformed = false
        if (!animated || canvasSize.width <= 0) {
            zoomScale = fs
            panOffset = fp
            return
        }
        val startScale = zoomScale
        val startPan = panOffset
        panAnimJob = scope.launch {
            animate(
                0f,
                1f,
                animationSpec = tween(280, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)),
            ) { t, _ ->
                zoomScale = startScale + (fs - startScale) * t
                panOffset = startPan + (fp - startPan) * t
            }
        }
    }

    fun locateFocalNode(nodeId: String, animateCamera: Boolean) {
        panAnimJob?.cancel()
        val pt = positions[nodeId] ?: return
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return

        var targetScale = zoomScale
        var targetPan = panOffset
        var needMove = true

        if (!userHasTransformed) {
            targetScale = computeFocalEntryScale(
                nodeId = nodeId,
                model = graphModel,
                positions = positions,
                focusIds = focusSubgraphIds,
                canvasSize = canvasSize,
                fitScale = fitZoom,
            )
            targetPan = focalTargetPan(pt, canvasSize, targetScale, 0.36f)
        } else {
            val center = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
            val sc = center + Offset(pt.x, pt.y) * zoomScale + panOffset
            val safeX = sc.x in (canvasSize.width * 0.12f)..(canvasSize.width * 0.88f)
            val safeY = sc.y in (canvasSize.height * 0.10f)..(canvasSize.height * 0.56f)
            if (safeX && safeY) {
                needMove = false
            } else {
                targetPan = focalTargetPan(pt, canvasSize, zoomScale, 0.36f)
            }
        }

        if (needMove) {
            if (animateCamera) {
                val startScale = zoomScale
                val startPan = panOffset
                panAnimJob = scope.launch {
                    animate(
                        0f,
                        1f,
                        animationSpec = tween(
                            280,
                            easing = CubicBezierEasing(0.2f, 0f, 0f, 1f),
                        ),
                    ) { t, _ ->
                        zoomScale = startScale + (targetScale - startScale) * t
                        panOffset = startPan + (targetPan - startPan) * t
                    }
                }
            } else {
                zoomScale = targetScale
                panOffset = targetPan
            }
        }

        pulseTargetId = nodeId
        pulseToken += 1
    }

    LaunchedEffect(canvasSize, positions) {
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return@LaunchedEffect
        val (fs, fp) = computeFitParams()
        fitZoom = fs
        if (!initialFramed) {
            if (positions.isEmpty()) {
                zoomScale = fs
                panOffset = fp
                if (graphModel.nodes.isEmpty()) initialFramed = true
                return@LaunchedEffect
            }
            val sel = vm.graphSelectedNodeId
            val selVisible = sel != null && positions[sel] != null &&
                (focusSubgraphIds == null || sel in focusSubgraphIds)
            if (selVisible) {
                locateFocalNode(sel, animateCamera = false)
            } else {
                zoomScale = fs
                panOffset = fp
            }
            initialFramed = true
        } else if (!userHasTransformed && vm.graphSelectedNodeId == null) {
            zoomScale = fs
            panOffset = fp
        }
    }

    // 跨页或在图谱内点击全局详情「定位」时，平滑飞镜并脉冲高亮目标节点
    var handledLocateToken by remember { mutableIntStateOf(vm.graphLocateToken) }
    LaunchedEffect(vm.graphLocateToken) {
        if (vm.graphLocateToken > handledLocateToken) {
            handledLocateToken = vm.graphLocateToken
            val targetId = vm.graphSelectedNodeId
            if (initialFramed && targetId != null && positions[targetId] != null) {
                locateFocalNode(targetId, animateCamera = true)
            }
        }
    }

    LaunchedEffect(focusSubgraphIds) {
        if (!initialFramed || canvasSize.width <= 0 || canvasSize.height <= 0) return@LaunchedEffect
        val sel = vm.graphSelectedNodeId
        if (focusSubgraphIds == null && sel != null && positions[sel] != null) {
            fitZoom = computeFitParams().first
            locateFocalNode(sel, animateCamera = true)
        } else {
            fitToVisible(animated = true)
        }
    }

    fun openCard(node: GraphNode, tapRoot: Offset) {
        cardClick = tapRoot
        cardClosing = false
        if (cardNode == null) {
            cardNode = node
            scope.launch {
                cardProgress.snapTo(0f)
                cardProgress.animateTo(
                    1f,
                    tween(260, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)),
                )
            }
        } else {
            cardNode = node
        }
    }

    fun closeCard() {
        val cur = cardNode ?: return
        cardClosing = true
        scope.launch {
            cardProgress.animateTo(
                0f,
                tween(190, easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)),
            )
            if (cardNode === cur) cardNode = null
            cardClosing = false
        }
    }

    fun openFilter() {
        filterClosing = false
        filterOpen = true
        scope.launch {
            filterProgress.snapTo(0f)
            filterProgress.animateTo(
                1f,
                tween(220, easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)),
            )
        }
    }

    fun closeFilter() {
        if (!filterOpen) return
        filterClosing = true
        scope.launch {
            filterProgress.animateTo(
                0f,
                tween(160, easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)),
            )
            filterOpen = false
            filterClosing = false
        }
    }

    BackHandler(enabled = filterOpen || cardNode != null || vm.graphFocusNodeId != null) {
        when {
            filterOpen -> closeFilter()
            cardNode != null -> {
                closeCard()
                vm.graphSelectedNodeId = null
                pulseTargetId = null
            }
            vm.graphFocusNodeId != null -> {
                vm.graphFocusNodeId = null
                pulseTargetId = null
            }
        }
    }

    fun panNodeIntoView(nodeId: String) {
        val pt = positions[nodeId] ?: return
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return
        val centerScreen = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
        val targetScreen = Offset(canvasSize.width / 2f, canvasSize.height * 0.25f)
        val target = targetScreen - centerScreen - Offset(pt.x, pt.y) * zoomScale
        val start = panOffset
        if ((target - start).getDistance() < 12f) return
        panAnimJob?.cancel()
        panAnimJob = scope.launch {
            animate(
                0f,
                1f,
                animationSpec = tween(260, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)),
            ) { t, _ ->
                panOffset = start + (target - start) * t
            }
        }
    }

    val isDark = vm.darkTheme

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { rootPos = it.positionInRoot() },
    ) {
        // 全屏画布区
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .onSizeChanged { canvasSize = it }
                .onGloballyPositioned { canvasOrigin = it.positionInRoot() }
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        vm.touchActivity()
                        panAnimJob?.cancel()
                        userHasTransformed = true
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
                                panAnimJob?.cancel()
                                vm.graphSelectedNodeId = hit.id
                                pulseTargetId = null
                                openCard(hit, canvasOrigin + tap)
                                panNodeIntoView(hit.id)
                            } else {
                                vm.graphSelectedNodeId = null
                                pulseTargetId = null
                                if (cardNode != null) closeCard()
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
                PwEmptyState(
                    icon = Icons.Rounded.Hub,
                    title = "暂无图谱数据",
                    subtitle = "先添加账号并绑定手机/邮箱，即可在此全景排查换绑影响面与共用密码连线",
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
                    fitZoom = fitZoom,
                    dark = isDark,
                    pulseNodeId = pulseTargetId,
                    pulseToken = pulseToken,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // 顶部悬浮轻量 Material You 药丸工具条 + 聚焦横幅
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(horizontal = PwSpacing.md, vertical = PwSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(PwSpacing.xs),
        ) {
            Surface(
                shape = RoundedCornerShape(PwRadius.pill),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                tonalElevation = 4.dp,
                shadowElevation = 6.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(
                        onClick = { if (filterOpen) closeFilter() else openFilter() },
                        modifier = Modifier.onGloballyPositioned { coords ->
                            val pos = coords.positionInRoot()
                            filterAnchor = Offset(pos.x, pos.y + coords.size.height + 6f) - rootPos
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FilterList,
                            contentDescription = "筛选图层",
                            tint = if (vm.graphFilter != GraphFilter.ALL) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(PwRadius.pill),
                        modifier = Modifier
                            .clip(RoundedCornerShape(PwRadius.pill))
                            .clickable { vm.graphHops = if (vm.graphHops == 1) 2 else 1 },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = if (vm.graphHops == 1) "1 跳" else "2 跳",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }

                    if (vm.graphFilter != GraphFilter.ALL) {
                        Text(
                            text = vm.graphFilter.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }

                    Spacer(Modifier.weight(1f))

                    IconButton(onClick = { fitToVisible(animated = true) }) {
                        Icon(Icons.Rounded.CenterFocusStrong, contentDescription = "居中适配画布")
                    }
                    IconButton(onClick = { vm.togglePrivacyMask() }) {
                        Icon(
                            imageVector = if (vm.privacyMask) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = "隐私小眼睛",
                            tint = if (vm.privacyMask) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = vm.graphFocusNodeId != null,
                enter = PwMotion.expandVerticallySmooth(),
                exit = PwMotion.shrinkVerticallySmooth(),
            ) {
                val focusedNode = graphModel.nodes.find { it.id == vm.graphFocusNodeId }
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.94f),
                    shape = RoundedCornerShape(PwRadius.pill),
                    shadowElevation = 4.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 16.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "局部子图聚焦：${focusedNode?.title.orEmpty()}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { vm.graphFocusNodeId = null }) {
                            Text("退出聚焦")
                        }
                    }
                }
            }
        }

        // 筛选面板
        if (filterOpen) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                    ) { closeFilter() },
            )
            FilterPanel(
                anchor = filterAnchor,
                progress = filterProgress.value,
                closing = filterClosing,
                current = vm.graphFilter,
                onPick = { gf ->
                    vm.graphFilter = gf
                    closeFilter()
                },
            )
        }

        // 节点详情卡
        val node = cardNode
        if (node != null) {
            val maxDx = with(LocalDensity.current) { 64.dp.toPx() }
            val maxUp = with(LocalDensity.current) { 72.dp.toPx() }
            val maxDown = with(LocalDensity.current) { 48.dp.toPx() }
            val origin = remember(node, cardClick, cardBounds, maxDx, maxUp, maxDown) {
                computeCardOrigin(cardClick.x, cardClick.y, cardBounds, maxDx, maxUp, maxDown)
            }
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val maxCardH = maxHeight * 0.58f
                NodeDetailCard(
                    node = node,
                    snap = snap,
                    vm = vm,
                    progress = cardProgress.value,
                    closing = cardClosing,
                    origin = origin,
                    onBoundsChanged = { cardBounds = it },
                    onToggleFocus = {
                        vm.graphFocusNodeId = if (vm.graphFocusNodeId == node.id) null else node.id
                        closeCard()
                    },
                    onOpenAccount = { aid ->
                        closeCard()
                        onOpenAccountDetail(aid)
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(start = PwSpacing.md, end = PwSpacing.md, bottom = PwSpacing.lg)
                        .heightIn(max = maxCardH),
                )
            }
        }
    }
}

private fun relaxOverlaps(
    nodes: List<GraphNode>,
    src: Map<String, GraphPoint>,
    iterations: Int = 6,
): Map<String, GraphPoint> {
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
                val ox = (ha.first + hb.first + 10f) - abs(bx - ax)
                val oy = (ha.second + hb.second + 10f) - abs(by - ay)
                if (ox <= 0f || oy <= 0f) continue
                moved = true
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

    val out = HashMap<String, GraphPoint>(nodes.size)
    for (n in nodes) {
        val x = px[n.id] ?: continue
        val y = py[n.id] ?: continue
        out[n.id] = GraphPoint(x, y)
    }
    return out
}

private fun computeFocalEntryScale(
    nodeId: String,
    model: GraphModel,
    positions: Map<String, GraphPoint>,
    focusIds: Set<String>?,
    canvasSize: IntSize,
    fitScale: Float,
): Float {
    val minZoom = (canvasSize.width / 1150f).coerceIn(0.75f, 1.05f)
    val maxZoom = (canvasSize.width / 760f).coerceIn(1.15f, 1.55f)
    val self = positions[nodeId] ?: return fitScale.coerceIn(minZoom, maxZoom)

    var maxDx = 0f
    var maxDy = 0f
    var neighborCount = 0
    for (id in ForceGraphLayout.neighborsOf(model, nodeId, 1)) {
        if (id == nodeId) continue
        if (focusIds != null && id !in focusIds) continue
        val p = positions[id] ?: continue
        neighborCount++
        maxDx = maxOf(maxDx, abs(p.x - self.x))
        maxDy = maxOf(maxDy, abs(p.y - self.y))
    }
    if (neighborCount == 0) return fitScale.coerceIn(minZoom, maxZoom)

    val availHalfW = canvasSize.width * 0.44f
    val availHalfH = canvasSize.height * 0.26f
    val scale = minOf(availHalfW / maxDx.coerceAtLeast(80f), availHalfH / maxDy.coerceAtLeast(80f))
    return scale.coerceIn(minZoom, maxZoom)
}

private fun focalTargetPan(
    pt: GraphPoint,
    canvasSize: IntSize,
    scale: Float,
    targetYRatio: Float = 0.36f,
): Offset = Offset(0f, canvasSize.height * (targetYRatio - 0.5f)) - Offset(pt.x, pt.y) * scale

private fun hitTestNode(
    tap: Offset,
    canvasSize: IntSize,
    pan: Offset,
    scale: Float,
    nodes: List<GraphNode>,
    positions: Map<String, GraphPoint>,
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
