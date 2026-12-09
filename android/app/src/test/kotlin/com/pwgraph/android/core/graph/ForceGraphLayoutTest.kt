// 职责：验证关系图谱布局引擎、首帧视口适配防 NaN、节点规模迭代降级、拓扑遍历与大规模合成性能基线。
// 设计初心：用纯 JVM 单测守住真机闪退根因（空坐标 NaN 传播）与 Section 5.2 加固不变量。
// 数据源与口径：全部使用内存合成 GraphModel，不触碰真实密码库。
// 上下游调用关系：测试 ForceGraphLayout、computeGraphFitParams 与 relaxOverlaps。

package com.pwgraph.android.core.graph

import androidx.compose.ui.geometry.Offset
import com.pwgraph.android.ui.graph.computeGraphFitParams
import com.pwgraph.android.ui.graph.relaxOverlaps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ForceGraphLayoutTest {

    private fun accountNode(
        id: Long,
        title: String = "App$id",
        degree: Int = 1,
        isReused: Boolean = false,
        isEmailHost: Boolean = false,
    ): GraphNode = GraphNode(
        id = "a$id",
        kind = GraphNodeKind.ACCOUNT,
        entityId = id,
        title = title,
        subtitle = "user$id",
        degree = degree,
        radius = 25f,
        category = "开发",
        identKind = if (isEmailHost) "email" else "",
        isEmailHost = isEmailHost,
        isReused = isReused,
    )

    private fun identityNode(
        id: Long,
        identKind: String,
        isOther: Boolean = false,
        degree: Int = 1,
    ): GraphNode = GraphNode(
        id = "i$id",
        kind = GraphNodeKind.IDENTITY,
        entityId = id,
        title = "${identKind}_$id",
        subtitle = "",
        degree = degree,
        radius = 26f,
        identKind = identKind,
        isOtherIdentity = isOther,
    )

    private fun buildSyntheticModel(nodeCount: Int): GraphModel {
        val identCount = (nodeCount / 5).coerceAtLeast(1)
        val accCount = (nodeCount - identCount).coerceAtLeast(1)
        val nodes = ArrayList<GraphNode>(accCount + identCount)
        val edges = ArrayList<GraphEdge>(accCount * 2)

        for (i in 1..identCount) {
            val kind = if (i % 2 == 0) "phone" else "email"
            nodes.add(identityNode(id = i.toLong(), identKind = kind, isOther = i % 11 == 0, degree = 4))
        }
        for (a in 1..accCount) {
            nodes.add(accountNode(id = a.toLong(), degree = 2, isReused = a % 17 == 0))
            val primaryIdent = ((a - 1) % identCount) + 1
            edges.add(GraphEdge(id = "e_a${a}_i$primaryIdent", from = "a$a", to = "i$primaryIdent"))
            if (a % 3 == 0 && identCount > 1) {
                val secondaryIdent = (a % identCount) + 1
                edges.add(GraphEdge(id = "e2_a${a}_i$secondaryIdent", from = "a$a", to = "i$secondaryIdent"))
            }
        }
        return GraphModel(nodes = nodes, edges = edges, identToAcc = emptyMap(), accToIdent = emptyMap())
    }

    @Test
    fun computeGraphFitParams_emptyPositionsWithNonEmptyNodes_neverReturnsNaN() {
        val nodes = listOf(accountNode(1), identityNode(1, "email"))
        val (scale, pan) = computeGraphFitParams(
            visibleNodes = nodes,
            positions = emptyMap(),
            canvasWidth = 1080,
            canvasHeight = 2000,
        )
        assertEquals(1f, scale, 0.0001f)
        assertEquals(Offset.Zero, pan)
        assertTrue(scale.isFinite())
        assertTrue(pan.x.isFinite() && pan.y.isFinite())
    }

    @Test
    fun computeGraphFitParams_partialAndNonFinitePositions_stayFinite() {
        val nodes = listOf(accountNode(1), accountNode(2), identityNode(1, "phone"))

        val (onlyNonFiniteScale, onlyNonFinitePan) = computeGraphFitParams(
            visibleNodes = nodes,
            positions = mapOf(
                "a1" to GraphPoint(Float.NaN, Float.POSITIVE_INFINITY),
                "a2" to GraphPoint(Float.NEGATIVE_INFINITY, Float.NaN),
            ),
            canvasWidth = 1080,
            canvasHeight = 2000,
        )
        assertEquals(1f, onlyNonFiniteScale, 0.0001f)
        assertEquals(Offset.Zero, onlyNonFinitePan)

        val (partialScale, partialPan) = computeGraphFitParams(
            visibleNodes = nodes,
            positions = mapOf(
                "a1" to GraphPoint(Float.NaN, Float.POSITIVE_INFINITY),
                "i1" to GraphPoint(120f, -80f),
            ),
            canvasWidth = 1080,
            canvasHeight = 2000,
        )
        assertTrue(partialScale.isFinite() && partialScale in 0.4f..2.2f)
        assertTrue(partialPan.x.isFinite() && partialPan.y.isFinite())

        val (zeroCanvasScale, zeroCanvasPan) = computeGraphFitParams(
            visibleNodes = nodes,
            positions = mapOf("a1" to GraphPoint(10f, 20f)),
            canvasWidth = 0,
            canvasHeight = 2000,
        )
        assertEquals(1f, zeroCanvasScale, 0.0001f)
        assertEquals(Offset.Zero, zeroCanvasPan)
    }

    @Test
    fun effectiveIterationsFor_respectsThresholds() {
        assertEquals(180, ForceGraphLayout.effectiveIterationsFor(500, 180))
        assertEquals(90, ForceGraphLayout.effectiveIterationsFor(601, 180))
        assertEquals(90, ForceGraphLayout.effectiveIterationsFor(800, 180))
        assertEquals(60, ForceGraphLayout.effectiveIterationsFor(801, 180))
        assertEquals(60, ForceGraphLayout.effectiveIterationsFor(1200, 180))
    }

    @Test
    fun computeLayoutAndRelaxOverlaps_edgeCasesAndLargeGraphAreFinite() {
        val empty = GraphModel(emptyList(), emptyList(), emptyMap(), emptyMap())
        assertTrue(ForceGraphLayout.computeLayout(empty).isEmpty())

        val single = GraphModel(listOf(accountNode(1)), emptyList(), emptyMap(), emptyMap())
        val singlePos = ForceGraphLayout.computeLayout(single)
        assertEquals(1, singlePos.size)
        assertEquals(GraphPoint(0f, 0f), singlePos["a1"])

        val dangling = GraphModel(
            nodes = listOf(accountNode(1), identityNode(2, "email")),
            edges = listOf(
                GraphEdge("e1", "a1", "i2"),
                GraphEdge("e_dangling", "a1", "missing_node"),
            ),
            identToAcc = emptyMap(),
            accToIdent = emptyMap(),
        )
        val danglingPos = ForceGraphLayout.computeLayout(dangling, iterations = 60)
        assertEquals(2, danglingPos.size)
        danglingPos.values.forEach { pt ->
            assertTrue(pt.x.isFinite() && pt.y.isFinite())
        }

        val overlapNodes = listOf(accountNode(1), accountNode(2))
        val relaxed = relaxOverlaps(
            overlapNodes,
            mapOf("a1" to GraphPoint(0f, 0f), "a2" to GraphPoint(0f, 0f)),
            iterations = 6,
        )
        val p1 = relaxed["a1"]!!
        val p2 = relaxed["a2"]!!
        assertTrue(abs(p1.x - p2.x) > 10f || abs(p1.y - p2.y) > 10f)

        val largeModel = buildSyntheticModel(850)
        val largePos = ForceGraphLayout.computeLayout(largeModel, iterations = 180)
        assertEquals(largeModel.nodes.size, largePos.size)
        largePos.values.forEach { pt ->
            assertTrue(pt.x.isFinite() && pt.y.isFinite())
        }
        val largeRelaxed = relaxOverlaps(largeModel.nodes, largePos)
        assertEquals(largeModel.nodes.size, largeRelaxed.size)
        largeRelaxed.values.forEach { pt ->
            assertTrue(pt.x.isFinite() && pt.y.isFinite())
        }
    }

    @Test
    fun topologyRegression_neighborsAndAllFiveFilterModes() {
        val nodes = listOf(
            accountNode(1, title = "GitHub", isReused = true),
            accountNode(2, title = "GitLab", isReused = true),
            accountNode(3, title = "Bank"),
            identityNode(10, identKind = "email", isOther = false),
            identityNode(11, identKind = "phone", isOther = true),
        )
        val edges = listOf(
            GraphEdge("e1", "a1", "i10"),
            GraphEdge("e2", "a2", "i10"),
            GraphEdge("e3", "a2", "i11"),
            GraphEdge("e4", "a3", "i11"),
            GraphEdge("r1", "a1", "a2", isReuseEdge = true, reuseGroupId = 1),
        )
        val model = GraphModel(nodes, edges, emptyMap(), emptyMap())

        val hop1 = ForceGraphLayout.neighborsOf(model, "a1", hops = 1)
        assertEquals(setOf("a1", "i10"), hop1)
        assertFalse("a2" in hop1)

        val hop2 = ForceGraphLayout.neighborsOf(model, "a1", hops = 2)
        assertEquals(setOf("a1", "i10", "a2"), hop2)

        assertNull(
            ForceGraphLayout.computeFilterHighlightSet(
                model = model,
                filter = GraphFilter.ALL,
                selectedNodeId = null,
                hops = 2,
                query = "",
            ),
        )

        val emailSet = ForceGraphLayout.computeFilterHighlightSet(model, GraphFilter.EMAIL, null, 2, "")
        assertNotNull(emailSet)
        assertTrue(setOf("i10", "a1", "a2").all { it in emailSet!! })

        val phoneSet = ForceGraphLayout.computeFilterHighlightSet(model, GraphFilter.PHONE, null, 2, "")
        assertNotNull(phoneSet)
        assertTrue(setOf("i11", "a2", "a3").all { it in phoneSet!! })

        val otherSet = ForceGraphLayout.computeFilterHighlightSet(model, GraphFilter.OTHER, null, 2, "")
        assertNotNull(otherSet)
        assertTrue(setOf("i11", "a2", "a3").all { it in otherSet!! })

        val reuseSet = ForceGraphLayout.computeFilterHighlightSet(model, GraphFilter.REUSE, null, 2, "")
        assertNotNull(reuseSet)
        assertTrue(setOf("a1", "a2").all { it in reuseSet!! })
    }

    @Test
    fun syntheticPerfBenchmark_printsTimingsAndValidatesFiniteOutputs() {
        val sizes = listOf(50, 200, 500, 800, 1000)
        for (size in sizes) {
            val model = buildSyntheticModel(size)
            val iters = ForceGraphLayout.effectiveIterationsFor(model.nodes.size, 180)
            val t0 = System.nanoTime()
            val laid = ForceGraphLayout.computeLayout(model, iterations = 180)
            val t1 = System.nanoTime()
            val relaxed = relaxOverlaps(model.nodes, laid)
            val t2 = System.nanoTime()

            assertEquals(model.nodes.size, relaxed.size)
            relaxed.values.forEach { pt ->
                assertTrue(pt.x.isFinite() && pt.y.isFinite())
            }
            val layoutMs = (t1 - t0) / 1_000_000L
            val relaxMs = (t2 - t1) / 1_000_000L
            val totalMs = (t2 - t0) / 1_000_000L
            println(
                "PW_GRAPH_BENCH | nodes=${model.nodes.size} | edges=${model.edges.size} | iters=$iters | layoutMs=$layoutMs | relaxMs=$relaxMs | totalMs=$totalMs",
            )
        }
    }
}
