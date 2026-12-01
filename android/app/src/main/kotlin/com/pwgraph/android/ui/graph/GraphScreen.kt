// 职责：实现移动端「账号 × 手机 × 邮箱」全景关系图谱画布，支持单指平移、双指缩放、单击弹关联换绑清单 Bottom Sheet、双击局部子图聚焦、原生邮箱宿主合一、他人身份红虚线框与共用密码红色虚线连线。
// 设计初心：完全适配手机触屏手势，摒弃鼠标悬停与右键思维，让用户在手机上随时排查撞库连坐与换号换绑影响面。
// 数据源与口径：由 ForceGraphLayout 计算图模型、邻域拓扑与力导向坐标。
// 上下游调用关系：作为主 Tab GRAPH 在 PwGraphApp 中渲染，可与密码库详情和身份簿双向跳转。

package com.pwgraph.android.ui.graph

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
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
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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
    // 初始适配倍率：副标题、点阵等阈值都以它为基准，避免绝对 zoom 在不同屏幕密度上跑偏
    var fitZoom by remember { mutableFloatStateOf(1f) }
    // 详情卡：cardNode 非空即显示；progress 驱动 graphicsLayer，closing 决定收回方向
    var cardNode by remember { mutableStateOf<GraphNode?>(null) }
    var cardClick by remember { mutableStateOf(Offset.Zero) }
    var cardClosing by remember { mutableStateOf(false) }
    var cardBounds by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    val cardProgress = remember { androidx.compose.animation.core.Animatable(0f) }
    // 顶栏筛选面板：锚在筛选按钮正下方
    var filterOpen by remember { mutableStateOf(false) }
    var filterClosing by remember { mutableStateOf(false) }
    var filterAnchor by remember { mutableStateOf(Offset.Zero) }
    val filterProgress = remember { androidx.compose.animation.core.Animatable(0f) }
    var canvasOrigin by remember { mutableStateOf(Offset.Zero) }
    // 根容器在 window 里的原点：面板/卡片定位一律用「相对根」的坐标，消掉状态栏偏移
    var rootPos by remember { mutableStateOf(Offset.Zero) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // 图谱内直接弹账号详情，不跳回密码库首页
    var detailAccountId by remember { mutableStateOf<Long?>(null) }
    var editingAcc by remember { mutableStateOf<AccountSummary?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    // 入场定位：首帧是否已落位、用户是否手动平移/缩放过（手动后不再抢镜头）
    var initialFramed by remember { mutableStateOf(false) }
    var userHasTransformed by remember { mutableStateOf(false) }
    // 入场脉冲：pulseToken 每次 +1 触发一次 880ms 扩散，不做常驻闪烁
    var pulseTargetId by remember { mutableStateOf<String?>(null) }
    var pulseToken by remember { mutableIntStateOf(0) }
    var panAnimJob by remember { mutableStateOf<Job?>(null) }

    /** 全图/子图适配的纯计算：返回 (倍率, 平移)，不改状态，供首次落位与「居中适配」共用。 */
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
        return fitScale to Offset(-cx * fitScale, -cy * fitScale)
    }

    fun fitToVisible() {
        panAnimJob?.cancel()
        val (fs, fp) = computeFitParams()
        zoomScale = fs
        fitZoom = fs
        panOffset = fp
        userHasTransformed = false
    }

    /**
     * 把焦点节点摆到「上半屏 36% 处」，避开底部悬浮卡，并播一次入场脉冲。
     * 用户还没手动操作过镜头时按自适应倍率重新取景；已经手动操作过就只做必要的微调，不抢视角。
     */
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
            // 用户已经调过视角：保留当前倍率，只在焦点跑出安全区时才挪一下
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
                    androidx.compose.animation.core.animate(
                        0f,
                        1f,
                        animationSpec = androidx.compose.animation.core.tween(
                            280,
                            easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f),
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
                // 布局还没算出来：先按适配值占位，等 positions 到位再落位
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
            // 没有焦点、用户也没动过镜头：模型/筛选变了就重新适配
            zoomScale = fs
            panOffset = fp
        }
    }

    // 子图聚焦变化：退出聚焦时回到全图，有焦点账号则重新取景到它
    LaunchedEffect(focusSubgraphIds) {
        if (!initialFramed || canvasSize.width <= 0 || canvasSize.height <= 0) return@LaunchedEffect
        val sel = vm.graphSelectedNodeId
        if (focusSubgraphIds == null && sel != null && positions[sel] != null) {
            fitZoom = computeFitParams().first
            locateFocalNode(sel, animateCamera = true)
        } else {
            fitToVisible()
        }
    }

    /** 弹详情卡：先记录点击位置（根坐标），首次弹出走全段动画，A→B 直接换内容不重播。 */
    fun openCard(node: GraphNode, tapRoot: Offset) {
        cardClick = tapRoot
        cardClosing = false
        if (cardNode == null) {
            cardNode = node
            scope.launch {
                cardProgress.snapTo(0f)
                cardProgress.animateTo(
                    1f,
                    androidx.compose.animation.core.tween(
                        260,
                        easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f),
                    ),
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
                androidx.compose.animation.core.tween(
                    190,
                    easing = androidx.compose.animation.core.CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f),
                ),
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
                androidx.compose.animation.core.tween(
                    220,
                    easing = androidx.compose.animation.core.CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f),
                ),
            )
        }
    }

    fun closeFilter() {
        if (!filterOpen) return
        filterClosing = true
        scope.launch {
            filterProgress.animateTo(
                0f,
                androidx.compose.animation.core.tween(
                    160,
                    easing = androidx.compose.animation.core.CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f),
                ),
            )
            filterOpen = false
            filterClosing = false
        }
    }

    // 页内浮层或子图聚焦优先由返回键收起，收起后再按才退出图谱回到上一页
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

    /** 把被点节点平移到上半屏 25% 处，避开底部详情卡；已经在附近就不动。 */
    fun panNodeIntoView(nodeId: String) {
        val pt = positions[nodeId] ?: return
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return
        val centerScreen = Offset(canvasSize.width / 2f, canvasSize.height / 2f)
        // 目标：水平居中、竖向落在上半屏 25% 处
        val targetScreen = Offset(canvasSize.width / 2f, canvasSize.height * 0.25f)
        val target = targetScreen - centerScreen - Offset(pt.x, pt.y) * zoomScale
        val start = panOffset
        if ((target - start).getDistance() < 12f) return
        panAnimJob?.cancel()
        panAnimJob = scope.launch {
            androidx.compose.animation.core.animate(
                0f,
                1f,
                animationSpec = androidx.compose.animation.core.tween(
                    260,
                    easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f),
                ),
            ) { t, _ ->
                panOffset = start + (target - start) * t
            }
        }
    }

    val isDark = vm.darkTheme

    Box(modifier = Modifier
        .fillMaxSize()
        .onGloballyPositioned { rootPos = it.positionInRoot() }) {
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
            IconButton(
                onClick = { if (filterOpen) closeFilter() else openFilter() },
                modifier = Modifier.onGloballyPositioned { coords ->
                    val pos = coords.positionInRoot()
                    filterAnchor = Offset(pos.x, pos.y + coords.size.height + 2f) - rootPos
                },
            ) {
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
                .onGloballyPositioned { canvasOrigin = it.positionInRoot() }
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        vm.touchActivity()
                        // 用户开始自己调视角：取消正在跑的镜头动画，并让入场取景不再抢镜头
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
                                // 手动点开的节点不再重播入场脉冲，避免每次点击都闪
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
                    fitZoom = fitZoom,
                    dark = isDark,
                    pulseNodeId = pulseTargetId,
                    pulseToken = pulseToken,
                    modifier = Modifier.fillMaxSize(),
                )
            }

        }
    }

    // 筛选面板：以筛选按钮为锚点就地展开（透明点击层兼做收起）
        if (filterOpen) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(
                        indication = null,
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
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

        // 节点详情卡：底部悬浮，按点击方向展开；A→B 时原地换内容不重播
        val node = cardNode
        if (node != null) {
            val maxDx = with(androidx.compose.ui.platform.LocalDensity.current) { 64.dp.toPx() }
            val maxUp = with(androidx.compose.ui.platform.LocalDensity.current) { 72.dp.toPx() }
            val maxDown = with(androidx.compose.ui.platform.LocalDensity.current) { 48.dp.toPx() }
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
                        detailAccountId = aid
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(start = 12.dp, end = 12.dp, bottom = 20.dp)
                        .heightIn(max = maxCardH),
                )
            }
        }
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
                val targetId = "a${detailAcc.id}"
                // 目标被当前的子图聚焦排除时，先退出聚焦，否则节点不在可见集里，定位等于没做
                val needClearFocus = focusSubgraphIds != null && targetId !in focusSubgraphIds
                vm.graphSelectedNodeId = targetId
                detailAccountId = null
                if (needClearFocus) {
                    vm.graphFocusNodeId = null
                } else {
                    locateFocalNode(targetId, animateCamera = true)
                }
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

/**
 * 入场取景倍率：让焦点节点与它的一跳邻居刚好落在「上半屏可用区」内。
 *
 * 为什么不用全图适配倍率：120 个节点时全图倍率约 0.45，焦点节点只有 ~20px，看不清；
 * 而放到 1.8 倍又只剩它自己，看不出关系。这里按邻居的实际跨度反算，再夹到
 * [minZoom, maxZoom] 的人眼舒适区间，做到「一眼看到它 + 它的关系」。
 */
private fun computeFocalEntryScale(
    nodeId: String,
    model: com.pwgraph.android.core.graph.GraphModel,
    positions: Map<String, com.pwgraph.android.core.graph.GraphPoint>,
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

/**
 * 让节点落在屏幕指定竖向比例处（默认 36%：避开底部悬浮卡）所需的 pan。
 * 屏幕坐标 = 画布中心 + 世界坐标 × scale + pan，反解得 pan。
 */
private fun focalTargetPan(
    pt: com.pwgraph.android.core.graph.GraphPoint,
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

