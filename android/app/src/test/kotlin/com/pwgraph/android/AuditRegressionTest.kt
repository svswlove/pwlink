package com.pwgraph.android

import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.graph.ForceGraphLayout
import com.pwgraph.android.core.graph.GraphEdge
import com.pwgraph.android.core.graph.GraphModel
import com.pwgraph.android.core.graph.GraphNode
import com.pwgraph.android.core.graph.GraphNodeKind
import com.pwgraph.android.core.storage.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AuditRegressionTest {

    @Test
    fun totpPreservesPlusInOtpauthPathLabel() {
        val uri = "otpauth://totp/Acme+Prod:alice+1@example.com?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Acme%20Prod"
        val meta = TotpEngine.parseTotpSecret(uri)
        assertEquals("Acme+Prod:alice+1@example.com", meta.label)
        assertEquals("Acme Prod", meta.issuer)
    }

    @Test
    fun totpRejectsNonCanonicalBase32RemainderLengths() {
        // Remainder mod 8 in {1, 3, 6} is invalid Base32 (lengths 17, 19, 22 -> >= 10 decoded bytes)
        for (bad in listOf("GEZDGNBVGY3TQOJQA", "GEZDGNBVGY3TQOJQGEZ", "GEZDGNBVGY3TQOJQGEZDGN")) {
            try {
                TotpEngine.parseTotpSecret(bad)
                fail("Expected IllegalArgumentException for invalid Base32 length: $bad")
            } catch (e: IllegalArgumentException) {
                assertTrue("Expected Base32 error for $bad, got: ${e.message}", (e.message ?: "").contains("Base32"))
            }
        }
    }

    @Test
    fun pwv1HeaderOmitsEmptyKfEntriesAndRoundTrips() {
        val dir = Files.createTempDirectory("pwgraph-audit-reg-").toFile()
        try {
            val dbFile = File(dir, "vault.db")
            val repo = VaultRepository(dbFile, JdbcSqliteEngine())
            repo.initNewVault("RegressMaster#2026!", name = "Regress")
            repo.closeVault()

            val parts = VaultCrypto.parsePwv1Bytes(dbFile.readBytes())
            assertFalse("Empty kf_entries must be omitted from public header", parts.headerMeta.containsKey("kf_entries"))
            assertTrue(parts.headerMeta.containsKey("salt"))
            assertTrue(parts.headerMeta.containsKey("check"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun forceGraphLayoutProducesFinitePositionsAtScale() {
        val nodes = ArrayList<GraphNode>()
        for (i in 1..260) {
            nodes.add(
                GraphNode(
                    id = "a$i",
                    kind = GraphNodeKind.ACCOUNT,
                    entityId = i.toLong(),
                    title = "Svc$i",
                    subtitle = "u$i",
                    degree = 1,
                    radius = 24f,
                    category = "Cat${i % 6}",
                ),
            )
        }
        for (i in 1..26) {
            nodes.add(
                GraphNode(
                    id = "i$i",
                    kind = GraphNodeKind.IDENTITY,
                    entityId = i.toLong(),
                    title = "id$i@example.com",
                    subtitle = "email",
                    degree = 10,
                    radius = 22f,
                    identKind = "email",
                ),
            )
        }
        val edges = (1..240).map { i ->
            GraphEdge(id = "e_$i", from = "a$i", to = "i${(i % 26) + 1}")
        }
        val model = GraphModel(nodes = nodes, edges = edges, identToAcc = emptyMap(), accToIdent = emptyMap())
        val points = ForceGraphLayout.computeLayout(model)
        assertEquals(260 + 26, points.size)
        assertTrue(points.values.all { it.x.isFinite() && it.y.isFinite() })
    }
}
