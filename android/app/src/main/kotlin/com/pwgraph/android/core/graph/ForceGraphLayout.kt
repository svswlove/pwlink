// 职责：实现全景「账号 × 手机 × 邮箱」关系图谱数据构建与纯 Kotlin 力导向布局计算引擎。
// 设计初心：以原生 Compose Canvas 实现丝滑触屏图谱体验，内置原生邮箱宿主合一、1跳/2跳邻域遍历、图层筛选、他人身份红虚线框与共用密码红色虚线连接。
// 数据源与口径：节点与边合并规则严格对齐桌面端 static/app.js 的 buildGraph / computeMergedEmailMap / neighborsOf。
// 上下游调用关系：输入 VaultSnapshot，输出 GraphModel 与稳定二维坐标供 GraphScreen 绘制与手势命中测试。

package com.pwgraph.android.core.graph

import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.IdentityItem
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.core.storage.VaultRepository
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

enum class GraphFilter(val label: String) {
    ALL("全部"),
    EMAIL("仅邮箱"),
    PHONE("仅手机"),
    OTHER("他人号"),
    REUSE("⚠ 共用密码连线"),
}

enum class GraphNodeKind {
    ACCOUNT,
    IDENTITY,
}

data class GraphNode(
    val id: String, // "a1" | "i2"
    val kind: GraphNodeKind,
    val entityId: Long,
    val title: String,
    val subtitle: String,
    val degree: Int,
    val radius: Float,
    val category: String = "",
    val identKind: String = "", // "email" | "phone" | "other" | ""
    val isOtherIdentity: Boolean = false,
    val isEmailHost: Boolean = false,
    val isReused: Boolean = false,
)

data class GraphEdge(
    val id: String,
    val from: String,
    val to: String,
    val isReuseEdge: Boolean = false,
    val reuseGroupId: Int = 0,
)

data class GraphModel(
    val nodes: List<GraphNode>,
    val edges: List<GraphEdge>,
    val identToAcc: Map<Long, Long>,
    val accToIdent: Map<Long, IdentityItem>,
)

data class GraphPoint(val x: Float, val y: Float)

object ForceGraphLayout {

    fun buildGraphModel(
        snapshot: VaultSnapshot,
        filter: GraphFilter,
        privacyMask: Boolean,
    ): GraphModel {
        val (identToAcc, accToIdent) = VaultRepository.computeMergedEmailMap(
            snapshot.accounts,
            snapshot.identities,
        )

        val resolvedLinks = ArrayList<GraphEdge>()
        val edgeSeen = HashSet<String>()
        for (l in snapshot.links) {
            val mergedHostId = identToAcc[l.identityId]
            val fromNode = "a${l.accountId}"
            val toNode = if (mergedHostId != null) "a$mergedHostId" else "i${l.identityId}"
            if (fromNode == toNode) continue
            val pairKey = if (fromNode < toNode) "$fromNode|$toNode" else "$toNode|$fromNode"
            if (!edgeSeen.add(pairKey)) continue
            resolvedLinks.add(GraphEdge(id = "e_${fromNode}_$toNode", from = fromNode, to = toNode))
        }

        val deg = HashMap<String, Int>()
        for (e in resolvedLinks) {
            deg[e.from] = (deg[e.from] ?: 0) + 1
            deg[e.to] = (deg[e.to] ?: 0) + 1
        }

        val healthMap = snapshot.audit.accountHealth
        val maskFields = snapshot.privacyMaskConfig.fields
        val maskPlat = privacyMask && maskFields.platform
        val maskUser = privacyMask && maskFields.username
        val maskIdent = privacyMask && maskFields.identities

        val nodes = ArrayList<GraphNode>()
        for (a in snapshot.accounts) {
            val nid = "a${a.id}"
            val d = deg[nid] ?: 0
            val h = healthMap[a.id]
            val isReused = h?.issues?.contains("reused") == true
            val isEmailHost = accToIdent.containsKey(a.id)
            val pTxt = if (maskPlat) "账号 #${a.id}" else a.platform
            val uTxt = if (a.username.isNotEmpty()) {
                if (maskUser) "••••••" else a.username
            } else {
                ""
            }
            nodes.add(
                GraphNode(
                    id = nid,
                    kind = GraphNodeKind.ACCOUNT,
                    entityId = a.id,
                    title = pTxt,
                    subtitle = uTxt,
                    degree = d,
                    radius = 22f + min(d, 8) * 3.2f,
                    category = a.category,
                    identKind = if (isEmailHost) "email" else "",
                    isEmailHost = isEmailHost,
                    isReused = isReused,
                ),
            )
        }

        for (i in snapshot.identities) {
            if (identToAcc.containsKey(i.id)) continue
            val nid = "i${i.id}"
            val d = deg[nid] ?: 0
            val isOther = i.ownership == "other"
            val kindLbl = when (i.kind) {
                "phone" -> "手机"
                "email" -> "邮箱"
                else -> "身份"
            }
            val title: String
            val sub: String
            if (maskIdent) {
                title = "$kindLbl #${i.id}"
                sub = if (isOther) "他人身份" else ""
            } else if (i.label.isNotEmpty() && i.label.length <= 6) {
                title = i.label
                sub = i.value
            } else {
                title = i.value
                sub = if (isOther) (i.ownerNote.ifEmpty { "他人身份" }) else kindLbl
            }
            nodes.add(
                GraphNode(
                    id = nid,
                    kind = GraphNodeKind.IDENTITY,
                    entityId = i.id,
                    title = title,
                    subtitle = sub,
                    degree = d,
                    radius = 24f + min(d, 6) * 2.5f,
                    identKind = i.kind,
                    isOtherIdentity = isOther,
                ),
            )
        }

        val edges = ArrayList<GraphEdge>(resolvedLinks)
        if (filter == GraphFilter.REUSE) {
            for (grp in snapshot.audit.reusedGroups) {
                val ids = grp.accountIds
                for (idx in 0 until ids.size - 1) {
                    edges.add(
                        GraphEdge(
                            id = "reuse_${grp.groupId}_${ids[idx]}_${ids[idx + 1]}",
                            from = "a${ids[idx]}",
                            to = "a${ids[idx + 1]}",
                            isReuseEdge = true,
                            reuseGroupId = grp.groupId,
                        ),
                    )
                }
            }
        }

        return GraphModel(nodes = nodes, edges = edges, identToAcc = identToAcc, accToIdent = accToIdent)
    }

    fun neighborsOf(model: GraphModel, nodeId: String, hops: Int): Set<String> {
        if (model.nodes.none { it.id == nodeId }) return emptySet()
        val visited = linkedSetOf(nodeId)
        var frontier = listOf(nodeId)
        repeat(hops.coerceIn(1, 2)) {
            val next = ArrayList<String>()
            for (cur in frontier) {
                for (e in model.edges) {
                    if (e.isReuseEdge) continue
                    if (e.from == cur && visited.add(e.to)) next.add(e.to)
                    else if (e.to == cur && visited.add(e.from)) next.add(e.from)
                }
            }
            frontier = next
        }
        return visited
    }

    fun computeFilterHighlightSet(
        model: GraphModel,
        filter: GraphFilter,
        selectedNodeId: String?,
        hops: Int,
        query: String,
    ): Set<String>? {
        val q = query.trim().lowercase()
        // 当前焦点账号（从密码库/身份簿跳进来的那个）无论被搜索还是筛选排除，都必须保持满权重：
        // 它是用户「一眼要找到」的目标，淡掉就等于定位失败。
        val focalKeepId = selectedNodeId?.takeIf { id -> model.nodes.any { it.id == id } }
        if (q.isNotEmpty()) {
            val matched = model.nodes.filter {
                "${it.title} ${it.subtitle}".lowercase().contains(q)
            }.map { it.id }.toSet()
            if (matched.isNotEmpty()) {
                val keep = linkedSetOf<String>()
                for (id in matched) {
                    keep.add(id)
                    for (e in model.edges) {
                        if (e.from == id) keep.add(e.to)
                        if (e.to == id) keep.add(e.from)
                    }
                }
                if (focalKeepId != null) keep.add(focalKeepId)
                return keep
            }
        }

        if (filter != GraphFilter.ALL) {
            val keep = linkedSetOf<String>()
            for (n in model.nodes) {
                val match = when (filter) {
                    GraphFilter.ALL -> true
                    GraphFilter.EMAIL -> n.identKind == "email"
                    GraphFilter.PHONE -> n.kind == GraphNodeKind.IDENTITY && n.identKind == "phone"
                    GraphFilter.OTHER -> n.kind == GraphNodeKind.IDENTITY && n.isOtherIdentity
                    GraphFilter.REUSE -> n.kind == GraphNodeKind.ACCOUNT && n.isReused
                }
                if (match) {
                    keep.add(n.id)
                    for (e in model.edges) {
                        if (e.from == n.id) keep.add(e.to)
                        if (e.to == n.id) keep.add(e.from)
                    }
                }
            }
            if (keep.isNotEmpty()) {
                if (focalKeepId != null) keep.add(focalKeepId)
                return keep
            }
        }

        if (selectedNodeId != null) {
            val neigh = neighborsOf(model, selectedNodeId, hops)
            if (neigh.isNotEmpty()) return neigh
        }
        return null
    }

    /**
     * 计算确定性力导向布局（Fruchterman-Reingold + 中心引力 + 节点防重叠碰撞）。
     */
    fun computeLayout(model: GraphModel, iterations: Int = 180): Map<String, GraphPoint> {
        val nodes = model.nodes
        if (nodes.isEmpty()) return emptyMap()
        if (nodes.size == 1) return mapOf(nodes[0].id to GraphPoint(0f, 0f))

        val n = nodes.size
        val px = FloatArray(n)
        val py = FloatArray(n)
        val vx = FloatArray(n)
        val vy = FloatArray(n)
        val idxMap = HashMap<String, Int>(n)

        // 确定性黄金角螺旋初始化，避免节点重叠并保证图谱稳定
        val goldenAngle = 2.3999632f
        for (i in 0 until n) {
            idxMap[nodes[i].id] = i
            val r = 65f * sqrt((i + 1).toFloat())
            val theta = i * goldenAngle
            px[i] = r * cos(theta)
            py[i] = r * sin(theta)
        }

        val edgePairs = model.edges.mapNotNull { e ->
            val a = idxMap[e.from] ?: return@mapNotNull null
            val b = idxMap[e.to] ?: return@mapNotNull null
            Triple(a, b, e.isReuseEdge)
        }

        val idealDist = 145f
        val repulsion = 18500f
        val springK = 0.045f
        val gravity = 0.015f
        val damping = 0.78f

        for (iter in 0 until iterations) {
            val fx = FloatArray(n)
            val fy = FloatArray(n)

            // 斥力 + 碰撞避让
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    var dx = px[i] - px[j]
                    var dy = py[i] - py[j]
                    var distSq = dx * dx + dy * dy
                    if (distSq < 1f) {
                        dx = 0.7f
                        dy = 0.7f
                        distSq = 1f
                    }
                    val dist = sqrt(distSq)
                    val nx = dx / dist
                    val ny = dy / dist
                    var force = repulsion / distSq
                    val minSep = nodes[i].radius + nodes[j].radius + 46f
                    if (dist < minSep) {
                        force += (minSep - dist) * 0.45f
                    }
                    fx[i] += nx * force
                    fy[i] += ny * force
                    fx[j] -= nx * force
                    fy[j] -= ny * force
                }
            }

            // 边引力
            for ((a, b, isReuse) in edgePairs) {
                val dx = px[b] - px[a]
                val dy = py[b] - py[a]
                val dist = max(1f, sqrt(dx * dx + dy * dy))
                val target = if (isReuse) idealDist * 0.85f else idealDist
                val k = if (isReuse) springK * 0.6f else springK
                val force = (dist - target) * k
                val nx = dx / dist
                val ny = dy / dist
                fx[a] += nx * force
                fy[a] += ny * force
                fx[b] -= nx * force
                fy[b] -= ny * force
            }

            // 中心弱引力
            for (i in 0 until n) {
                fx[i] -= px[i] * gravity
                fy[i] -= py[i] * gravity
            }

            val maxStep = max(6f, 28f * (1f - iter.toFloat() / iterations))
            for (i in 0 until n) {
                vx[i] = (vx[i] + fx[i]) * damping
                vy[i] = (vy[i] + fy[i]) * damping
                val speed = sqrt(vx[i] * vx[i] + vy[i] * vy[i])
                if (speed > maxStep) {
                    vx[i] = vx[i] / speed * maxStep
                    vy[i] = vy[i] / speed * maxStep
                }
                px[i] += vx[i]
                py[i] += vy[i]
            }
        }

        // 平移质心到原点
        var cx = 0f
        var cy = 0f
        for (i in 0 until n) {
            cx += px[i]
            cy += py[i]
        }
        cx /= n
        cy /= n

        val out = LinkedHashMap<String, GraphPoint>(n)
        for (i in 0 until n) {
            val x = px[i] - cx
            val y = py[i] - cy
            out[nodes[i].id] = GraphPoint(
                if (abs(x) < 0.01f) 0f else x,
                if (abs(y) < 0.01f) 0f else y,
            )
        }
        return out
    }
}
