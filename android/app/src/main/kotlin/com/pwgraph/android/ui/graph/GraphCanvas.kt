// 职责：关系图谱画布的绘制层——背景（径向聚光 + 世界点阵）、微曲连线（分层降噪 + 端点插座）、三类节点（渐变表面 + 内高光 + 极淡外晕 + 形状/图标双编码 + 枢纽角标）与标签（胶囊底托 + 贪心防重叠），以及选中聚焦的平滑退让动效。
// 设计初心：用渐变表面与顶部微高光替代重阴影，让"纯色圆 + 直线"的毛坯观感变成精密仪表盘质感；全部为 Canvas 原生绘制，零图片资源、零第三方库，60fps 为底线。
// 数据源与口径：几何来自 ForceGraphLayout（世界坐标，1 世界单位 ≈ 1dp）；屏幕坐标 = 画布中心 + 世界坐标 × zoom + pan。本层只读，不改任何业务状态。
// 上下游调用关系：被 GraphScreen 的画布区调用；配色与尺寸参数集中在 buildPalette / nodeBox，调视觉只改本文件。

package com.pwgraph.android.ui.graph

import android.graphics.Paint
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.pwgraph.android.core.graph.GraphModel
import com.pwgraph.android.core.graph.GraphNode
import com.pwgraph.android.core.graph.GraphNodeKind
import com.pwgraph.android.core.graph.GraphPoint
import com.pwgraph.android.ui.theme.categoryAccentColor
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** 单条连线的绘制计划（按权重分层用）。 */
private data class EdgePlan(
    val from: GraphNode,
    val to: GraphNode,
    val weight: Float,
    val reuse: Boolean,
    val order: Int,
)

/** 节点视觉盒：世界单位下的宽高/圆角；circle=true 表示按正圆绘制。 */
private data class NodeBox(val w: Float, val h: Float, val corner: Float, val circle: Boolean) {
    val halfW: Float get() = w / 2f
    val halfH: Float get() = h / 2f
}

/** 单个节点的配色组合（深/浅主题由 buildPalette 决定）。 */
private data class NodeStyle(
    val fillTop: Color,
    val fillBottom: Color,
    val border: Color,
    val borderAlpha: Float,
    val innerHighlight: Color,
    val glow: Color,
    val glowAlpha: Float,
    val shadow: Color,
    val shadowAlpha: Float,
    val contentTint: Color,
)

/** 整套画布配色。 */
private data class GraphPalette(
    val dark: Boolean,
    val bgCenter: Color,
    val bgEdge: Color,
    val dot: Color,
    val dotAlpha: Float,
    val edgeNeutral: Color,
    val edgeNeutralAlpha: Float,
    val edgeMidAlpha: Float,
    val edgeActive: Color,
    val edgeActiveGlow: Color,
    val edgeActiveGlowAlpha: Float,
    val reuseEdge: Color,
    val reuseEdgeAlpha: Float,
    val accountFillTop: Color,
    val accountFillBottom: Color,
    val accountInner: Color,
    val accountShadow: Color,
    val accountShadowAlpha: Float,
    val textPrimary: Color,
    val textSecondary: Color,
    val labelBacking: Color,
    val labelBackingAlpha: Float,
    val socketCut: Color,
    val dimNodeAlpha: Float,
    val dimEdgeAlpha: Float,
)

private fun buildPalette(dark: Boolean): GraphPalette = if (dark) {
    GraphPalette(
        dark = true,
        bgCenter = Color(0xFF111827),
        bgEdge = Color(0xFF070B14),
        dot = Color(0xFF94A3B8),
        dotAlpha = 0.11f,
        edgeNeutral = Color(0xFF475569),
        edgeNeutralAlpha = 0.38f,
        edgeMidAlpha = 0.30f,
        edgeActive = Color(0xFF60A5FA),
        edgeActiveGlow = Color(0xFF3B82F6),
        edgeActiveGlowAlpha = 0.22f,
        reuseEdge = Color(0xFFF87171),
        reuseEdgeAlpha = 0.78f,
        accountFillTop = Color(0xFF44567A),
        accountFillBottom = Color(0xFF26324A),
        accountInner = Color(0x1FFFFFFF),
        accountShadow = Color.Transparent,
        accountShadowAlpha = 0f,
        textPrimary = Color(0xFFE2E8F0),
        textSecondary = Color(0xFF94A3B8),
        labelBacking = Color(0xFF0B111E),
        labelBackingAlpha = 0.85f,
        socketCut = Color(0xFF0B1220),
        dimNodeAlpha = 0.36f,
        dimEdgeAlpha = 0.10f,
    )
} else {
    GraphPalette(
        dark = false,
        bgCenter = Color(0xFFF8FAFC),
        bgEdge = Color(0xFFEBF0F7),
        dot = Color(0xFF64748B),
        dotAlpha = 0.16f,
        edgeNeutral = Color(0xFF94A3B8),
        edgeNeutralAlpha = 0.59f,
        edgeMidAlpha = 0.50f,
        edgeActive = Color(0xFF2563EB),
        edgeActiveGlow = Color(0xFF2563EB),
        edgeActiveGlowAlpha = 0.15f,
        reuseEdge = Color(0xFFDC2626),
        reuseEdgeAlpha = 0.75f,
        accountFillTop = Color(0xFFFFFFFF),
        accountFillBottom = Color(0xFFE8EFF9),
        accountInner = Color(0xF2FFFFFF),
        accountShadow = Color(0xFF0F172A),
        accountShadowAlpha = 0.15f,
        textPrimary = Color(0xFF1E293B),
        textSecondary = Color(0xFF64748B),
        labelBacking = Color(0xFFF4F7FB),
        labelBackingAlpha = 0.88f,
        socketCut = Color(0xFFF4F7FC),
        dimNodeAlpha = 0.40f,
        dimEdgeAlpha = 0.12f,
    )
}

/**
 * 关系图谱画布。
 *
 * @param highlightSet null 表示无聚焦（全部正常）；非 null 时集合外节点/连线退让。
 * @param selectedId 当前选中节点，额外放大并加呼吸环。
 */
@Composable
internal fun GraphCanvas(
    model: GraphModel,
    positions: Map<String, GraphPoint>,
    focusIds: Set<String>?,
    highlightSet: Set<String>?,
    selectedId: String?,
    pan: Offset,
    zoom: Float,
    fitZoom: Float,
    dark: Boolean,
    pulseNodeId: String? = null,
    pulseToken: Int = 0,
    modifier: Modifier = Modifier,
) {
    val palette = remember(dark) { buildPalette(dark) }
    // 权重状态在 draw 阶段读取，动画每帧只重绘、不重组
    val weightsState = rememberFocusWeights(model, highlightSet)
    // 入场脉冲同样只在 draw 阶段读：880ms 内每帧重绘，不触发重组
    val pulseState = rememberFocusPulse(pulseNodeId, pulseToken)
    val labelPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER } }
    val innerPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER } }

    // 无障碍 / 自动化核对文案：只暴露标题（已按隐私开关脱敏），不含任何密码
    val visibleCount = remember(model, focusIds) {
        if (focusIds == null) model.nodes.size else model.nodes.count { it.id in focusIds }
    }
    val selectedTitle = remember(model, selectedId, focusIds) {
        if (selectedId == null || (focusIds != null && selectedId !in focusIds)) {
            null
        } else {
            model.nodes.find { it.id == selectedId }?.title?.takeIf { it.isNotBlank() }
        }
    }
    val a11yDesc = if (selectedTitle != null) {
        "关系图谱，${visibleCount} 个节点，当前焦点：$selectedTitle"
    } else {
        "关系图谱，${visibleCount} 个节点"
    }

    Canvas(modifier.semantics { contentDescription = a11yDesc }) {
        val (activePulseId, activePulseT) = pulseState.value
        drawGraphScene(
            model = model,
            positions = positions,
            focusIds = focusIds,
            weights = weightsState.value,
            focused = highlightSet != null,
            selectedId = selectedId,
            pan = pan,
            zoom = zoom,
            fitZoom = fitZoom,
            pulseNodeId = activePulseId,
            pulseT = activePulseT,
            pal = palette,
            labelPaint = labelPaint,
            innerPaint = innerPaint,
        )
    }
}

/** 入场脉冲：只在定位时播一次，880ms 收束；不常驻闪烁。 */
@Composable
private fun rememberFocusPulse(pulseNodeId: String?, pulseToken: Int): State<Pair<String?, Float>> {
    val state = remember { mutableStateOf<Pair<String?, Float>>(null to 1f) }
    LaunchedEffect(pulseNodeId, pulseToken) {
        if (pulseNodeId == null || pulseToken <= 0) {
            state.value = null to 1f
            return@LaunchedEffect
        }
        try {
            animate(
                0f,
                1f,
                animationSpec = tween(durationMillis = 880, easing = LinearEasing),
            ) { t, _ ->
                state.value = pulseNodeId to t
            }
        } finally {
            state.value = null to 1f
        }
    }
    return state
}

/** 聚焦权重动画：1=正常，0=退让。进入 260ms / 切换 220ms / 退出 200ms。 */
@Composable
private fun rememberFocusWeights(model: GraphModel, highlightSet: Set<String>?): State<Map<String, Float>> {
    val state = remember { mutableStateOf<Map<String, Float>>(emptyMap()) }
    val target = remember(model, highlightSet) {
        val m = HashMap<String, Float>(model.nodes.size)
        for (n in model.nodes) {
            m[n.id] = if (highlightSet == null || n.id in highlightSet) 1f else 0f
        }
        m
    }
    LaunchedEffect(target) {
        val from = if (state.value.isEmpty()) target else state.value
        var rising = 0
        var falling = 0
        for ((k, v) in target) {
            val f = from[k] ?: v
            if (v > f + 0.01f) rising++
            if (v < f - 0.01f) falling++
        }
        val duration = if (falling > 0 && rising > 0) 220 else if (falling > 0) 260 else 200
        val easing = if (falling > 0) {
            CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)
        } else {
            CubicBezierEasing(0.3f, 0.0f, 0.8f, 0.15f)
        }
        animate(0f, 1f, animationSpec = tween(durationMillis = duration, easing = easing)) { t, _ ->
            val m = HashMap<String, Float>(target.size)
            for ((k, v) in target) {
                val f = from[k] ?: v
                m[k] = f + (v - f) * t
            }
            state.value = m
        }
    }
    return state
}

// ---------------------------------------------------------------------------------------------
// 绘制主流程：背景 → 连线（按权重分层）→ 节点光晕 → 节点主体 → 节点内容 → 标签
// ---------------------------------------------------------------------------------------------

private fun DrawScope.drawGraphScene(
    model: GraphModel,
    positions: Map<String, GraphPoint>,
    focusIds: Set<String>?,
    weights: Map<String, Float>,
    focused: Boolean,
    selectedId: String?,
    pan: Offset,
    zoom: Float,
    fitZoom: Float,
    pulseNodeId: String?,
    pulseT: Float,
    pal: GraphPalette,
    labelPaint: Paint,
    innerPaint: Paint,
) {
    if (size.width <= 0f || size.height <= 0f || !pan.x.isFinite() || !pan.y.isFinite() || !zoom.isFinite() || zoom <= 0f) {
        return
    }
    val center = Offset(size.width / 2f, size.height / 2f)
    // 线宽/间隙补偿：缩得越小时相对加粗，放大时不至于粗成蜡笔
    val comp = zoom / zoom.coerceIn(0.65f, 1.6f)
    val textDamp = zoom.pow(0.65f).coerceIn(0.78f, 1.30f)

    drawBackdrop(pal, center, pan, zoom)

    // 屏幕坐标预计算一次：跳过缺失或非有限坐标的节点，后续连线、节点、标签全部复用
    val visible = ArrayList<GraphNode>(model.nodes.size)
    val screenMap = HashMap<String, Offset>(model.nodes.size)
    for (n in model.nodes) {
        if (focusIds != null && n.id !in focusIds) continue
        val pt = positions[n.id] ?: continue
        if (!pt.x.isFinite() || !pt.y.isFinite()) continue
        val sc = center + Offset(pt.x, pt.y) * zoom + pan
        if (!sc.x.isFinite() || !sc.y.isFinite()) continue
        visible.add(n)
        screenMap[n.id] = sc
    }

    fun screenOf(n: GraphNode): Offset = screenMap[n.id] ?: Offset.Zero

    // 视口裁剪：屏幕外留一屏余量（含标签与连线的外扩），大图时只画看得见的部分
    val cullMargin = max(160f, 160f * zoom)
    val cullLeft = -cullMargin
    val cullTop = -cullMargin
    val cullRight = size.width + cullMargin
    val cullBottom = size.height + cullMargin
    fun inCullRect(p: Offset): Boolean =
        p.x >= cullLeft && p.x <= cullRight && p.y >= cullTop && p.y <= cullBottom

    val inView = ArrayList<GraphNode>(visible.size)
    for (n in visible) {
        // 焦点节点即使被平移到画布外也保留，否则定位瞬间会闪一下
        if (n.id == selectedId || inCullRect(screenOf(n))) inView.add(n)
    }
    // 大图降噪：>90 个可见节点时跳过柔光与双层柔影，只留单层淡影
    val fastPerf = inView.size > 90

    // ---- 1. 连线（权重升序：退让的先画，高亮的压在上面） ----
    val visibleById = HashMap<String, GraphNode>(visible.size)
    for (n in visible) visibleById[n.id] = n

    val plans = ArrayList<EdgePlan>(model.edges.size)
    for ((idx, e) in model.edges.withIndex()) {
        if (focusIds != null && (e.from !in focusIds || e.to !in focusIds)) continue
        val a = visibleById[e.from] ?: continue
        val b = visibleById[e.to] ?: continue
        val ca = screenOf(a)
        val cb = screenOf(b)
        // 两端都在同一侧的裁剪框外，整条线不可能落进视口
        val offLeft = ca.x < cullLeft && cb.x < cullLeft
        val offRight = ca.x > cullRight && cb.x > cullRight
        val offTop = ca.y < cullTop && cb.y < cullTop
        val offBottom = ca.y > cullBottom && cb.y > cullBottom
        if (offLeft || offRight || offTop || offBottom) continue
        val w = min(weights[a.id] ?: 1f, weights[b.id] ?: 1f)
        plans.add(EdgePlan(a, b, w, e.isReuseEdge, idx))
    }
    plans.sortWith(compareBy<EdgePlan> { it.weight }.thenBy { it.order })

    val sockets = ArrayList<Triple<Offset, Offset, Float>>()
    // 复用同一条 Path：137 条边每帧各 new 一个 Path 是纯浪费
    val edgePath = Path()
    for (p in plans) {
        val ca = screenOf(p.from)
        val cb = screenOf(p.to)
        if (!ca.x.isFinite() || !ca.y.isFinite() || !cb.x.isFinite() || !cb.y.isFinite()) continue
        val boxA = nodeBox(p.from)
        val boxB = nodeBox(p.to)
        val dir = cb - ca
        val len = dir.getDistance()
        if (!len.isFinite() || len < 1f) continue
        val unit = dir / len

        val gap = 2f * zoom
        val ra = anchorDistance(boxA, unit) * zoom + gap
        val rb = anchorDistance(boxB, -unit) * zoom + gap
        val sa = ca + unit * ra
        val sb = cb - unit * rb

        val chord = sb - sa
        val chordLen = chord.getDistance()
        if (!chordLen.isFinite() || chordLen < 2f) continue
        val normal = Offset(-chord.y, chord.x) / chordLen
        val sign = if (sa.x <= sb.x) 1f else -1f
        val curve = if (p.reuse) {
            -min(chordLen * 0.18f, 42f * zoom) * sign
        } else {
            min(chordLen * 0.10f, 26f * zoom) * sign
        }
        val control = (sa + sb) / 2f + normal * curve
        if (!sa.x.isFinite() || !sa.y.isFinite() ||
            !sb.x.isFinite() || !sb.y.isFinite() ||
            !control.x.isFinite() || !control.y.isFinite()
        ) {
            continue
        }

        val w = p.weight
        val hot = focused && w > 0.6f
        edgePath.reset()
        edgePath.moveTo(sa.x, sa.y)
        edgePath.quadraticTo(control.x, control.y, sb.x, sb.y)
        val path = edgePath

        if (w < 0.35f) {
            // 退让发丝线：只留极淡轮廓
            drawPath(
                path = path,
                color = if (p.reuse) pal.reuseEdge else pal.edgeNeutral,
                alpha = pal.dimEdgeAlpha,
                style = Stroke(width = max(1f, 1.25f * comp), cap = StrokeCap.Round),
            )
            continue
        }

        if (p.reuse) {
            drawPath(
                path = path,
                color = pal.reuseEdge,
                alpha = pal.reuseEdgeAlpha * w,
                style = Stroke(
                    width = 1.5f * comp,
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f * zoom, 3.5f * zoom), 0f),
                ),
            )
            // 共用密码风险锚点：中点小红点
            val mid = (sa + sb) / 2f + Offset(control.x - (sa.x + sb.x) / 2f, control.y - (sa.y + sb.y) / 2f) * 0.5f
            drawCircle(color = pal.reuseEdge.copy(alpha = 0.9f * w), radius = 3.5f * zoom, center = mid)
            drawCircle(color = pal.socketCut.copy(alpha = 0.9f * w), radius = 1.3f * zoom, center = mid)
        } else {
            if (hot) {
                // 高亮光带 + 实线双遍
                drawPath(
                    path = path,
                    color = pal.edgeActiveGlow,
                    alpha = pal.edgeActiveGlowAlpha * w,
                    style = Stroke(width = 5f * comp, cap = StrokeCap.Round),
                )
                drawPath(
                    path = path,
                    color = pal.edgeActive,
                    alpha = 0.95f * w,
                    style = Stroke(width = 2.25f * comp, cap = StrokeCap.Round),
                )
            } else if (fastPerf) {
                // 大图：纯色细线替代三色渐变，省掉每条边一个 linearGradient Shader
                drawPath(
                    path = path,
                    color = pal.edgeNeutral.copy(alpha = pal.edgeNeutralAlpha * w),
                    style = Stroke(width = 1.7f * comp, cap = StrokeCap.Round),
                )
            } else {
                // 普通绑定线：身份侧主色 → 账号侧中性灰的走向渐变
                val identitySide = if (p.to.kind == GraphNodeKind.IDENTITY) p.to else p.from
                val fromAlpha = if (focused) 0.45f else 0.62f
                val fromColor = identityAccentColor(identitySide, pal).copy(alpha = fromAlpha * w)
                val toColor = pal.edgeNeutral.copy(alpha = pal.edgeNeutralAlpha * w)
                // 三色停靠：中段仍走中性灰但更实，避免与身份色直接混成橄榄泥色
                val midColor = pal.edgeNeutral.copy(alpha = pal.edgeMidAlpha * w)
                val gradStart = if (identitySide.id == p.to.id) sb else sa
                val gradEnd = if (identitySide.id == p.to.id) sa else sb
                val gradSpan = (gradEnd - gradStart).getDistance()
                if (gradStart.x.isFinite() && gradStart.y.isFinite() &&
                    gradEnd.x.isFinite() && gradEnd.y.isFinite() &&
                    gradSpan.isFinite() && gradSpan >= 0.5f
                ) {
                    val brush = Brush.linearGradient(
                        colors = listOf(fromColor, midColor, toColor),
                        start = gradStart,
                        end = gradEnd,
                    )
                    drawPath(
                        path = path,
                        brush = brush,
                        style = Stroke(width = 1.7f * comp, cap = StrokeCap.Round),
                    )
                } else {
                    drawPath(
                        path = path,
                        color = pal.edgeNeutral.copy(alpha = pal.edgeNeutralAlpha * w),
                        style = Stroke(width = 1.7f * comp, cap = StrokeCap.Round),
                    )
                }
            }
        }

        if (hot && !p.reuse) {
            sockets.add(Triple(sa, sb, w))
        }
    }

    // 端点插座：连线插进节点的那一点画个实心小圆，衬一圈画布底色做切口
    for ((s, e, w) in sockets) {
        val r = 2.2f * zoom
        for (pt in arrayOf(s, e)) {
            drawCircle(color = pal.socketCut.copy(alpha = 0.85f * w), radius = r + 1.3f * zoom, center = pt)
            drawCircle(color = pal.edgeActive.copy(alpha = 0.95f * w), radius = r, center = pt)
        }
    }

    val ordered = inView.sortedBy { weights[it.id] ?: 1f }

    // 焦点环尺寸：按屏幕密度锚定，缩放时只做温和跟随，保证任何缩放档位都能看清
    val ringGap = 3.2f * density * zoom.coerceIn(0.65f, 1.25f)
    val haloWidth = 6.5f * density
    val ringWidth = 2.2f * density

    // ---- 2. 光晕 / 柔影（先铺一层，避免互相盖住主体） ----
    for (n in ordered) {
        val c = screenOf(n)
        val box = nodeBox(n)
        val style = styleOf(n, pal)
        val wt = weights[n.id] ?: 1f
        val alpha = lerpF(pal.dimNodeAlpha, 1f, wt)
        val isSel = n.id == selectedId
        val grow = if (isSel) 1.08f else lerpF(0.97f, 1f, wt)
        val half = max(box.halfW, box.halfH) * zoom * grow

        if (style.glowAlpha > 0.01f && wt > 0.2f && !(fastPerf && !isSel) && c.x.isFinite() && c.y.isFinite()) {
            val glowR = half + 9f * zoom
            if (glowR.isFinite() && glowR > 0f) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(style.glow.copy(alpha = style.glowAlpha * wt), Color.Transparent),
                        center = c,
                        radius = glowR,
                    ),
                    radius = glowR,
                    center = c,
                )
            }
            val glow2 = half + 20f * zoom
            if (glow2.isFinite() && glow2 > 0f) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(style.glow.copy(alpha = style.glowAlpha * 0.45f * wt), Color.Transparent),
                        center = c,
                        radius = glow2,
                    ),
                    radius = glow2,
                    center = c,
                )
            }
        }
        if (style.shadowAlpha > 0.01f && c.x.isFinite() && c.y.isFinite()) {
            if (fastPerf && !isSel) {
                // 大图：单层纯色淡影，省掉两次 radialGradient 构建
                drawCircle(
                    color = style.shadow.copy(alpha = style.shadowAlpha * alpha * 0.45f),
                    radius = half + 2f * zoom,
                    center = c + Offset(0f, 2.5f * zoom),
                )
            } else {
                // 浅色主题：双层柔影，宽而淡 + 窄而深，替代昂贵的模糊
                val wide = half + 10f * zoom
                val wideC = c + Offset(0f, 3f * zoom)
                if (wide.isFinite() && wide > 0f && wideC.x.isFinite() && wideC.y.isFinite()) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(style.shadow.copy(alpha = style.shadowAlpha * alpha), Color.Transparent),
                            center = wideC,
                            radius = wide,
                        ),
                        radius = wide,
                        center = wideC,
                    )
                }
                val tight = half + 3f * zoom
                val tightC = c + Offset(0f, 2f * zoom)
                if (tight.isFinite() && tight > 0f && tightC.x.isFinite() && tightC.y.isFinite()) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(style.shadow.copy(alpha = style.shadowAlpha * 1.2f * alpha), Color.Transparent),
                            center = tightC,
                            radius = tight,
                        ),
                        radius = tight,
                        center = tightC,
                    )
                }
            }
        }

        if (isSel) {
            // 焦点柔光晕：贴在节点外缘的一圈宽而淡的蓝，先于主体绘制，不会盖住图标与角标
            drawNodeOutline(
                box = box,
                center = c,
                halfW = box.halfW * zoom * grow,
                halfH = box.halfH * zoom * grow,
                cornerRadius = box.corner * zoom * grow,
                pad = ringGap + 1.5f * density,
                color = pal.edgeActive.copy(alpha = if (pal.dark) 0.28f else 0.20f),
                strokeWidth = haloWidth,
            )
        }

        if (pulseNodeId != null && n.id == pulseNodeId && pulseT < 1f) {
            // 一次性入场脉冲：向外扩散一圈后消失
            val ease = 1f - (1f - pulseT).pow(3)
            val pulseAlpha = 0.78f * (1f - pulseT)
            if (pulseAlpha > 0.01f) {
                drawNodeOutline(
                    box = box,
                    center = c,
                    halfW = box.halfW * zoom * grow,
                    halfH = box.halfH * zoom * grow,
                    cornerRadius = box.corner * zoom * grow,
                    pad = ringGap + 24f * density * ease,
                    color = pal.edgeActive.copy(alpha = pulseAlpha),
                    strokeWidth = (2.8f - 1.6f * pulseT) * density,
                )
            }
        }
    }

    // ---- 3. 节点主体 ----
    for (n in ordered) {
        val c = screenOf(n)
        val box = nodeBox(n)
        val style = styleOf(n, pal)
        val wt = weights[n.id] ?: 1f
        val alpha = lerpF(pal.dimNodeAlpha, 1f, wt)
        val isSel = n.id == selectedId
        val grow = if (isSel) 1.08f else lerpF(0.97f, 1f, wt)
        val halfW = box.halfW * zoom * grow
        val halfH = box.halfH * zoom * grow
        val bodyAlpha = alpha

        // 大图且非焦点：单色填充 + 跳过内高光，省掉每个节点两个 linearGradient Shader
        val canUseGradient = c.x.isFinite() && c.y.isFinite() && halfW.isFinite() && halfH.isFinite() && halfW > 0.5f && halfH > 0.5f
        val flat = (fastPerf && !isSel) || !canUseGradient
        val brush = if (flat) {
            null
        } else {
            Brush.linearGradient(
                colors = listOf(
                    style.fillTop.copy(alpha = bodyAlpha),
                    style.fillBottom.copy(alpha = bodyAlpha),
                ),
                start = Offset(c.x - halfW, c.y - halfH),
                end = Offset(c.x + halfW, c.y + halfH),
            )
        }
        val flatFill = if (flat) style.fillTop.mixWith(style.fillBottom, 0.5f).copy(alpha = bodyAlpha) else Color.Transparent

        if (box.circle) {
            if (brush != null) {
                drawCircle(brush = brush, radius = halfW, center = c)
            } else {
                drawCircle(color = flatFill, radius = halfW, center = c)
            }
            if (!flat) {
                // 顶部内高光：半边渐变描环
                drawCircle(
                    brush = Brush.linearGradient(
                        colors = listOf(style.innerHighlight.copy(alpha = style.innerHighlight.alpha * bodyAlpha), Color.Transparent),
                        start = Offset(c.x - halfW * 0.6f, c.y - halfH),
                        end = Offset(c.x + halfW * 0.4f, c.y + halfH * 0.55f),
                    ),
                    radius = halfW - 1.2f * comp,
                    center = c,
                    style = Stroke(width = 1.6f * comp),
                )
            }
        } else {
            val topLeft = Offset(c.x - halfW, c.y - halfH)
            val rectSize = Size(halfW * 2f, halfH * 2f)
            val corner = CornerRadius(box.corner * zoom * grow, box.corner * zoom * grow)
            if (brush != null) {
                drawRoundRect(brush = brush, topLeft = topLeft, size = rectSize, cornerRadius = corner)
            } else {
                drawRoundRect(color = flatFill, topLeft = topLeft, size = rectSize, cornerRadius = corner)
            }
            if (!flat) {
                drawRoundRect(
                    brush = Brush.linearGradient(
                        colors = listOf(style.innerHighlight.copy(alpha = style.innerHighlight.alpha * bodyAlpha), Color.Transparent),
                        start = Offset(c.x - halfW * 0.6f, c.y - halfH),
                        end = Offset(c.x + halfW * 0.4f, c.y + halfH * 0.55f),
                    ),
                    topLeft = Offset(topLeft.x + 1.2f * zoom, topLeft.y + 1.2f * zoom),
                    size = Size(rectSize.width - 2.4f * zoom, rectSize.height - 2.4f * zoom),
                    cornerRadius = CornerRadius(max(0f, corner.x - 1.2f * zoom), max(0f, corner.y - 1.2f * zoom)),
                    style = Stroke(width = 1.2f * comp),
                )
            }
        }
    }

    // ---- 4. 节点描边（单独一遍，保证压在内高光之上） ----
    for (n in ordered) {
        val c = screenOf(n)
        val box = nodeBox(n)
        val style = styleOf(n, pal)
        val wt = weights[n.id] ?: 1f
        val alpha = lerpF(pal.dimNodeAlpha, 1f, wt)
        val isSel = n.id == selectedId
        val grow = if (isSel) 1.08f else lerpF(0.97f, 1f, wt)
        val halfW = box.halfW * zoom * grow
        val halfH = box.halfH * zoom * grow
        val baseW = if (box.circle) 1.9f else 2.0f
        val strokeW = when {
            isSel -> 2.5f
            wt > 0.95f && wt < 1f -> lerpF(1f, baseW, wt)
            wt >= 1f -> baseW
            else -> 1f
        } * comp
        val borderAlpha = lerpF(0.45f, style.borderAlpha, wt) * (if (wt < 0.5f) 0.7f else 1f)
        val borderColor = style.border.copy(alpha = borderAlpha)
        val dash = if (n.isOtherIdentity) {
            PathEffect.dashPathEffect(floatArrayOf(5f * zoom, 3.5f * zoom), 0f)
        } else {
            null
        }

        if (box.circle) {
            // 孤立账号：外圈极细点虚线，一眼看出"没绑身份的孤岛"
            if (n.kind == GraphNodeKind.ACCOUNT && n.degree == 0) {
                drawCircle(
                    color = (if (pal.dark) Color(0xFF64748B) else Color(0xFF94A3B8)).copy(
                        alpha = (if (pal.dark) 0.45f else 0.55f) * alpha,
                    ),
                    radius = halfW + 3.5f * zoom,
                    center = c,
                    style = Stroke(
                        width = 1f * comp,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(2f * zoom, 3f * zoom), 0f),
                    ),
                )
            }
            drawCircle(
                color = borderColor,
                radius = halfW,
                center = c,
                style = Stroke(width = strokeW, pathEffect = dash),
            )
        } else {
            drawRoundRect(
                color = borderColor,
                topLeft = Offset(c.x - halfW, c.y - halfH),
                size = Size(halfW * 2f, halfH * 2f),
                cornerRadius = CornerRadius(box.corner * zoom * grow, box.corner * zoom * grow),
                style = Stroke(width = strokeW, pathEffect = dash),
            )
        }

        // 焦点：高对比外描边环（双层之一），画在内容层之前，不遮挡图标/首字/计数角标
        if (isSel) {
            drawNodeOutline(
                box = box,
                center = c,
                halfW = halfW,
                halfH = halfH,
                cornerRadius = box.corner * zoom * grow,
                pad = ringGap,
                color = pal.edgeActive.copy(alpha = if (pal.dark) 0.96f else 0.92f),
                strokeWidth = ringWidth,
            )
        }
    }

    // ---- 5. 节点内容：账号首字 / 手机图标 / 邮箱图标 / 枢纽计数角标 ----
    for (n in ordered) {
        val c = screenOf(n)
        val box = nodeBox(n)
        val style = styleOf(n, pal)
        val wt = weights[n.id] ?: 1f
        if (wt < 0.5f) continue
        val alpha = lerpF(pal.dimNodeAlpha, 1f, wt)
        val isSel = n.id == selectedId
        val grow = if (isSel) 1.08f else 1f
        val halfW = box.halfW * zoom * grow
        val halfH = box.halfH * zoom * grow

        if (n.kind == GraphNodeKind.ACCOUNT) {
            // 圈内放一个平台首字当头像，全名交给下面那行标签
            val ch = n.title.take(1)
            if (ch.isNotBlank() && zoom > 0.5f) {
                val twoChars = false
                innerPaint.textSize = (if (twoChars) 13.5f else 16f) * zoom * grow * textDamp
                innerPaint.color = style.contentTint.copy(alpha = alpha).toArgb()
                innerPaint.isFakeBoldText = true
                val metrics = innerPaint.fontMetrics
                val baseline = c.y - (metrics.ascent + metrics.descent) / 2f
                drawContext.canvas.nativeCanvas.drawText(ch, c.x, baseline, innerPaint)
                innerPaint.isFakeBoldText = false
            }
        } else {
            val iconColor = style.contentTint.copy(alpha = alpha)
            // 图标水平垂直双居中，不再靠左留一大片空白
            if (n.identKind == "phone") {
                drawPhoneGlyph(c.x, c.y, zoom * grow * 1.18f, iconColor)
            } else {
                drawMailGlyph(c.x, c.y, zoom * grow * 1.18f, iconColor)
            }

            // 枢纽计数角标：右上角挂绑定的账号数
            if (n.degree > 0 && zoom > 0.55f) {
                val br = 8f * zoom * grow
                val bc = Offset(c.x + halfW - br * 0.55f, c.y - halfH + br * 0.55f)
                drawCircle(color = pal.socketCut.copy(alpha = 0.95f * alpha), radius = br + 1.2f * zoom, center = bc)
                drawCircle(color = style.border.copy(alpha = alpha), radius = br, center = bc)
                innerPaint.textSize = 9.5f * zoom * grow * textDamp
                innerPaint.color = if (pal.dark) Color(0xFF0B1220).toArgb() else Color.White.toArgb()
                innerPaint.isFakeBoldText = true
                val m = innerPaint.fontMetrics
                drawContext.canvas.nativeCanvas.drawText(n.degree.toString(), bc.x, bc.y - (m.ascent + m.descent) / 2f, innerPaint)
                innerPaint.isFakeBoldText = false
            }
        }
    }

    // ---- 6. 标签：胶囊底托 + 贪心四方位防重叠 ----
    drawLabels(
        nodes = ordered,
        weights = weights,
        focused = focused,
        selectedId = selectedId,
        zoom = zoom,
        fitZoom = fitZoom,
        comp = comp,
        textDamp = textDamp,
        pal = pal,
        screenOf = { n -> screenOf(n) },
        paint = labelPaint,
    )
}

// ---------------------------------------------------------------------------------------------
// 标签：主标题在节点下方，四方位贪心占位；低缩放时宁可不画也不叠字
// ---------------------------------------------------------------------------------------------

private fun DrawScope.drawLabels(
    nodes: List<GraphNode>,
    weights: Map<String, Float>,
    focused: Boolean,
    selectedId: String?,
    zoom: Float,
    fitZoom: Float,
    comp: Float,
    textDamp: Float,
    pal: GraphPalette,
    screenOf: (GraphNode) -> Offset,
    paint: Paint,
) {
    if (zoom < 0.42f) return

    val occupied = ArrayList<Rect>(nodes.size + 24)
    val halves = HashMap<String, Pair<Float, Float>>(nodes.size)
    // 焦点节点的占位框额外外扩一圈，避免标签压住外描边环
    val selExtra = 3.2f * density * zoom.coerceIn(0.65f, 1.25f) + 2.5f * density
    for (n in nodes) {
        val c = screenOf(n)
        val box = nodeBox(n)
        val grow = if (n.id == selectedId) 1.08f else 1f
        val extra = if (n.id == selectedId) selExtra else 0f
        val hw = box.halfW * zoom * grow + extra
        val hh = box.halfH * zoom * grow + extra
        halves[n.id] = hw to hh
        occupied.add(Rect(c.x - hw, c.y - hh, c.x + hw, c.y + hh))
    }

    // 优先级：选中 > 关联 > 身份枢纽 > 连接度高的账号 > 孤立账号
    val priority = Comparator<GraphNode> { a, b ->
        fun rank(n: GraphNode): Int = when {
            n.id == selectedId -> 0
            (weights[n.id] ?: 1f) > 0.99f -> 1
            n.kind == GraphNodeKind.IDENTITY -> 2
            n.degree > 0 -> 3
            else -> 4
        }
        val d = rank(a) - rank(b)
        if (d != 0) d else b.degree - a.degree
    }
    val sorted = nodes.sortedWith(priority)

    paint.textSize = 24f * textDamp
    val padH = 5f * zoom
    val padV = 1.5f * zoom
    val gap = 9f * zoom

    for (n in sorted) {
        val wt = weights[n.id] ?: 1f
        val text = n.title
        if (text.isBlank()) continue

        val maxW = 150f * zoom
        val shown = ellipsize(paint, text, maxW)
        val tw = paint.measureText(shown)
        val fm = paint.fontMetrics
        val th = fm.descent - fm.ascent
        val c = screenOf(n)
        val (hw, hh) = halves[n.id] ?: continue

        val w = tw + padH * 2f
        val h = th + padV * 2f
        val candidates = arrayOf(
            Offset(c.x, c.y + hh + gap + h / 2f),
            Offset(c.x, c.y - hh - gap - h / 2f),
            Offset(c.x + hw + gap + w / 2f, c.y),
            Offset(c.x - hw - gap - w / 2f, c.y),
        )

        var placed: Rect? = null
        for (p in candidates) {
            val r = Rect(p.x - w / 2f, p.y - h / 2f, p.x + w / 2f, p.y + h / 2f)
            var clash = false
            for (o in occupied) {
                if (r.overlaps(o)) {
                    clash = true
                    break
                }
            }
            if (!clash) {
                placed = r
                break
            }
        }
        if (placed == null) {
            // 四方位都撞：身份节点和当前选中必须露出（5 个邮箱长相一样，标签一没就分不出）；其余低缩放下宁可不画
            val mustShow = n.kind == GraphNodeKind.IDENTITY || n.id == selectedId
            if (!mustShow && zoom < 1.05f) continue
            val p = candidates[0]
            placed = Rect(p.x - w / 2f, p.y - h / 2f, p.x + w / 2f, p.y + h / 2f)
        }
        occupied.add(placed)

        val alpha = lerpF(pal.dimNodeAlpha, 1f, wt)
        // 胶囊底托：干净隔断穿过文字背后的连线
        drawRoundRect(
            color = pal.labelBacking.copy(alpha = pal.labelBackingAlpha * alpha),
            topLeft = placed.topLeft,
            size = Size(placed.width, placed.height),
            cornerRadius = CornerRadius(4f * zoom, 4f * zoom),
        )
        paint.color = pal.textPrimary.copy(alpha = alpha).toArgb()
        paint.isFakeBoldText = false
        val baseline = placed.center.y - (fm.ascent + fm.descent) / 2f
        drawContext.canvas.nativeCanvas.drawText(shown, placed.center.x, baseline, paint)

        // 副标题按适配倍率的相对阈值触发：默认全图不显示，放大到 1.45 倍适配才出
        val subThreshold = fitZoom * 1.45f
        val forced = focused && wt > 0.99f
        if ((forced || zoom > subThreshold) && n.subtitle.isNotBlank()) {
            val fade = if (forced) 1f else ((zoom - subThreshold) / (subThreshold * 0.15f)).coerceIn(0f, 1f)
            val mainSize = paint.textSize
            paint.textSize = mainSize * 0.72f
            val sub = ellipsize(paint, n.subtitle, maxW * 1.2f)
            val sw = paint.measureText(sub)
            val sfm = paint.fontMetrics
            val sh = sfm.descent - sfm.ascent
            val subRect = Rect(
                placed.center.x - sw / 2f - padH,
                placed.bottom + gap * 0.35f,
                placed.center.x + sw / 2f + padH,
                placed.bottom + gap * 0.35f + sh + padV * 2f,
            )
            drawRoundRect(
                color = pal.labelBacking.copy(alpha = pal.labelBackingAlpha * alpha * fade),
                topLeft = subRect.topLeft,
                size = Size(subRect.width, subRect.height),
                cornerRadius = CornerRadius(4f * zoom, 4f * zoom),
            )
            paint.color = pal.textSecondary.copy(alpha = alpha * fade).toArgb()
            val subBaseline = subRect.center.y - (sfm.ascent + sfm.descent) / 2f
            drawContext.canvas.nativeCanvas.drawText(sub, subRect.center.x, subBaseline, paint)
            occupied.add(subRect)
            paint.textSize = mainSize
        }
        paint.isFakeBoldText = false
    }
}

// ---------------------------------------------------------------------------------------------
// 背景：屏幕空间径向聚光 + 世界空间点阵（随缩放换挡，避免密成灰块）
// ---------------------------------------------------------------------------------------------

private fun DrawScope.drawBackdrop(pal: GraphPalette, center: Offset, pan: Offset, zoom: Float) {
    if (size.width <= 0f || size.height <= 0f) return
    val bgRadius = (size.height * 0.78f).coerceAtLeast(1f)
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(pal.bgCenter, pal.bgEdge),
            center = Offset(size.width * 0.5f, size.height * 0.42f),
            radius = bgRadius,
        ),
    )

    // 点阵只在 0.95x→0.55x 之间平滑淡出（smoothstep），不在临界点硬闪
    val fadeT = ((zoom - 0.55f) / 0.40f).coerceIn(0f, 1f)
    val lod = fadeT * fadeT * (3f - 2f * fadeT)
    if (lod <= 0.02f) return

    var step = 32f
    while (step * zoom < 38f) step *= 2f
    while (step * zoom > 76f) step /= 2f

    val left = (-center.x - pan.x) / zoom
    val top = (-center.y - pan.y) / zoom
    val right = (size.width - center.x - pan.x) / zoom
    val bottom = (size.height - center.y - pan.y) / zoom
    if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) return
    if ((right - left) / step > 120f || (bottom - top) / step > 200f) return

    val points = ArrayList<Offset>(2048)
    var x = floor(left / step) * step
    while (x <= right) {
        var y = floor(top / step) * step
        while (y <= bottom) {
            points.add(center + Offset(x, y) * zoom + pan)
            y += step
        }
        x += step
    }
    if (points.isEmpty()) return
    drawPoints(
        points = points,
        pointMode = PointMode.Points,
        color = pal.dot.copy(alpha = pal.dotAlpha * lod),
        strokeWidth = 2.2f * density,
        cap = StrokeCap.Round,
    )
}

// ---------------------------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------------------------

private fun nodeBox(node: GraphNode): NodeBox = when (node.kind) {
    GraphNodeKind.ACCOUNT -> {
        val r = node.radius.coerceIn(24f, 36f)
        NodeBox(r * 2f, r * 2f, r, true)
    }
    // 手机=横胶囊、邮箱=锐角矩形：形状本身就是一级编码，灰度下也能分辨
    GraphNodeKind.IDENTITY -> if (node.identKind == "phone") {
        NodeBox(56f, 34f, 17f, false)
    } else {
        NodeBox(50f, 36f, 7f, false)
    }
}

/** 节点视觉半宽/半高（世界单位）：绘制、适配、防重叠三处共用同一口径，避免尺寸走散。 */
internal fun graphNodeHalfSize(node: GraphNode): Pair<Float, Float> {
    val box = nodeBox(node)
    return box.halfW to box.halfH
}

/**
 * 沿节点外廓画一圈描边（外扩 pad）：圆形节点画圆、胶囊/矩形画圆角矩形。
 * 焦点光晕、高对比外环、入场脉冲三处共用，保证任何形状的焦点标识都贴合节点外缘。
 */
private fun DrawScope.drawNodeOutline(
    box: NodeBox,
    center: Offset,
    halfW: Float,
    halfH: Float,
    cornerRadius: Float,
    pad: Float,
    color: Color,
    strokeWidth: Float,
) {
    if (box.circle) {
        drawCircle(
            color = color,
            radius = max(halfW, halfH) + pad,
            center = center,
            style = Stroke(width = strokeWidth),
        )
    } else {
        drawRoundRect(
            color = color,
            topLeft = Offset(center.x - halfW - pad, center.y - halfH - pad),
            size = Size(halfW * 2f + pad * 2f, halfH * 2f + pad * 2f),
            cornerRadius = CornerRadius(cornerRadius + pad, cornerRadius + pad),
            style = Stroke(width = strokeWidth),
        )
    }
}

/** 从中心沿 unit 方向到边界的世界距离（圆形精确；圆角矩形按矩形近似）。 */
private fun anchorDistance(box: NodeBox, unit: Offset): Float {
    if (box.circle) return box.halfW
    val tx = if (abs(unit.x) > 1e-4f) box.halfW / abs(unit.x) else Float.MAX_VALUE
    val ty = if (abs(unit.y) > 1e-4f) box.halfH / abs(unit.y) else Float.MAX_VALUE
    return min(tx, ty)
}

private fun identityAccentColor(node: GraphNode, pal: GraphPalette): Color = when {
    node.kind == GraphNodeKind.ACCOUNT -> categoryAccentColor(node.category)
    node.isOtherIdentity -> Color(0xFFF43F5E)
    node.identKind == "phone" -> if (pal.dark) Color(0xFFF59E0B) else Color(0xFFD97706)
    else -> if (pal.dark) Color(0xFF10B981) else Color(0xFF059669)
}

private fun styleOf(node: GraphNode, pal: GraphPalette): NodeStyle {
    if (node.kind == GraphNodeKind.ACCOUNT) {
        val accent = categoryAccentColor(node.category)
        // 账号节点掺一点分类色：深色主题提亮、浅色主题当底色，避免所有圈长一个样
        val top = if (pal.dark) pal.accountFillTop.mixWith(accent, 0.10f) else Color.White
        val bottom = if (pal.dark) pal.accountFillBottom.mixWith(accent, 0.12f) else accent.mixWith(Color.White, 0.80f)
        return NodeStyle(
            fillTop = top,
            fillBottom = bottom,
            border = if (node.isReused) Color(0xFFDC2626) else accent,
            borderAlpha = if (pal.dark) 0.85f else 1f,
            innerHighlight = pal.accountInner,
            glow = accent,
            glowAlpha = if (pal.dark) 0.14f else 0f,
            shadow = pal.accountShadow,
            shadowAlpha = pal.accountShadowAlpha,
            contentTint = if (pal.dark) accent.mixWith(Color.White, 0.35f) else accent.mixWith(Color.Black, 0.15f),
        )
    }
    return when {
        node.isOtherIdentity -> NodeStyle(
            fillTop = if (pal.dark) Color(0xFF401B23) else Color(0xFFFFF5F6),
            fillBottom = if (pal.dark) Color(0xFF291016) else Color(0xFFFFE4E6),
            border = if (pal.dark) Color(0xFFF43F5E) else Color(0xFFE11D48),
            borderAlpha = 1f,
            innerHighlight = if (pal.dark) Color(0x1FFFE4E6) else Color(0xCCFFFFFF),
            glow = Color(0xFFF43F5E),
            glowAlpha = if (pal.dark) 0.13f else 0f,
            shadow = Color(0xFF9F1239),
            shadowAlpha = if (pal.dark) 0f else 0.13f,
            contentTint = if (pal.dark) Color(0xFFFDA4AF) else Color(0xFFBE123C),
        )
        node.identKind == "phone" -> NodeStyle(
            fillTop = if (pal.dark) Color(0xFF3A2914) else Color(0xFFFFFDF2),
            fillBottom = if (pal.dark) Color(0xFF24190B) else Color(0xFFFEF3C7),
            border = if (pal.dark) Color(0xFFF59E0B) else Color(0xFFD97706),
            borderAlpha = 1f,
            innerHighlight = if (pal.dark) Color(0x1FFFEFC0) else Color(0xCCFFFFFF),
            glow = Color(0xFFF59E0B),
            glowAlpha = if (pal.dark) 0.11f else 0f,
            shadow = Color(0xFF78350F),
            shadowAlpha = if (pal.dark) 0f else 0.13f,
            contentTint = if (pal.dark) Color(0xFFFCD34D) else Color(0xFFB45309),
        )
        else -> NodeStyle(
            fillTop = if (pal.dark) Color(0xFF17392C) else Color(0xFFF2FDF8),
            fillBottom = if (pal.dark) Color(0xFF0E231B) else Color(0xFFD1FAE5),
            border = if (pal.dark) Color(0xFF10B981) else Color(0xFF059669),
            borderAlpha = 1f,
            innerHighlight = if (pal.dark) Color(0x1FECFDF5) else Color(0xCCFFFFFF),
            glow = Color(0xFF10B981),
            glowAlpha = if (pal.dark) 0.11f else 0f,
            shadow = Color(0xFF064E3B),
            shadowAlpha = if (pal.dark) 0f else 0.13f,
            contentTint = if (pal.dark) Color(0xFF6EE7B7) else Color(0xFF047857),
        )
    }
}

/** 手机图标：圆角外框 + 底部横条，13×17 世界单位，以 (cx, cy) 为中心。 */
private fun DrawScope.drawPhoneGlyph(cx: Float, cy: Float, s: Float, color: Color) {
    val w = 13f * s
    val h = 17f * s
    val left = cx - w / 2f
    val r = 2.6f * s
    drawRoundRect(
        color = color,
        topLeft = Offset(left, cy - h / 2f),
        size = Size(w, h),
        cornerRadius = CornerRadius(r, r),
        style = Stroke(width = 1.8f * s),
    )
    drawLine(
        color = color,
        start = Offset(left + w * 0.28f, cy + h / 2f - 3.4f * s),
        end = Offset(left + w * 0.72f, cy + h / 2f - 3.4f * s),
        strokeWidth = 1.8f * s,
        cap = StrokeCap.Round,
    )
}

/** 邮箱图标：矩形外框 + 顶部 V 形折盖，16×12 世界单位，以 (cx, cy) 为中心。 */
private fun DrawScope.drawMailGlyph(cx: Float, cy: Float, s: Float, color: Color) {
    val w = 16f * s
    val h = 12f * s
    val left = cx - w / 2f
    drawRoundRect(
        color = color,
        topLeft = Offset(left, cy - h / 2f),
        size = Size(w, h),
        cornerRadius = CornerRadius(1.8f * s, 1.8f * s),
        style = Stroke(width = 1.8f * s),
    )
    drawLine(
        color = color,
        start = Offset(left + 1.4f * s, cy - h / 2f + 1.8f * s),
        end = Offset(left + w / 2f, cy + 1.4f * s),
        strokeWidth = 1.7f * s,
        cap = StrokeCap.Round,
    )
    drawLine(
        color = color,
        start = Offset(left + w / 2f, cy + 1.4f * s),
        end = Offset(left + w - 1.4f * s, cy - h / 2f + 1.8f * s),
        strokeWidth = 1.7f * s,
        cap = StrokeCap.Round,
    )
}

private fun Color.mixWith(other: Color, t: Float): Color = Color(
    red = red + (other.red - red) * t,
    green = green + (other.green - green) * t,
    blue = blue + (other.blue - blue) * t,
    alpha = 1f,
)

private fun lerpF(a: Float, b: Float, t: Float): Float = a + (b - a) * t

private fun ellipsize(paint: Paint, text: String, maxWidth: Float): String {
    if (text.isEmpty()) return text
    if (paint.measureText(text) <= maxWidth) return text
    var lo = 1
    var hi = text.length - 1
    var best = 1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (paint.measureText(text.substring(0, mid) + "…") <= maxWidth) {
            best = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return text.substring(0, best) + "…"
}
