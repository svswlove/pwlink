// 职责：验证 pwgraph 核心层密码学原语、RFC 6238 TOTP、分组删组不删号铁律、Windows wrap 头无损保留、安全体检评分与新鲜度冲突判定。
// 设计初心：在完全隔离的临时目录执行纯内存 JVM 单测，确保任何变更均不破坏核心安全与跨端兼容契约。
// 数据源与口径：使用临时目录与虚拟样例数据（禁止真实个人账号/邮箱/手机号）。
// 上下游调用关系：依赖 VaultCrypto、TotpEngine、PasswordTools、AuthRateLimiter、VaultRepository 与 JdbcSqliteEngine。

package com.pwgraph.android

import com.pwgraph.android.core.crypto.AuthRateLimiter
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.graph.ForceGraphLayout
import com.pwgraph.android.core.graph.GraphFilter
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.IdentityDraft
import com.pwgraph.android.core.model.NewIdentityInput
import com.pwgraph.android.core.model.SyncRelation
import com.pwgraph.android.core.model.VaultSummaryInfo
import com.pwgraph.android.core.storage.VaultRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VaultCoreUnitTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    @Test
    fun totpRfc6238VectorMatches() {
        val uri = "otpauth://totp/Example:alice@example.com?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&digits=8&period=30&algorithm=SHA1"
        val res = TotpEngine.generateTotp(uri, nowSeconds = 59.0)
        assertEquals("94287082", res.code)
        assertEquals(8, res.digits)
        assertEquals(30, res.period)

        val bare = TotpEngine.generateTotp("gezd gnbv gy3t qojq gezd gnbv gy3t qojq", nowSeconds = 59.0)
        assertEquals(6, bare.code.length)
    }

    @Test
    fun passwordGeneratorAndEvaluatorMatchDesktopRules() {
        val pw = PasswordTools.generatePassword(length = 20, excludeAmbiguous = true)
        assertEquals(20, pw.length)
        for (ch in "0O1lI|") {
            assertFalse(ch in pw)
        }
        val ev = PasswordTools.evaluatePassword(pw)
        assertEquals(4, ev.score)

        val seg = PasswordTools.generatePassword(length = 16, mode = "segments", segments = 4)
        assertEquals(4, seg.split("-").size)

        val weak = PasswordTools.evaluatePassword("123456")
        assertEquals(1, weak.score)
        assertEquals("weak", weak.level)
    }

    @Test
    fun rateLimiterAppliesExponentialCooldown() {
        var now = 100.0
        val limiter = AuthRateLimiter { now }
        repeat(4) {
            assertEquals(0, limiter.recordFailure())
        }
        assertEquals(15, limiter.recordFailure())
        assertEquals(15, limiter.check())
        now += 16.0
        assertEquals(0, limiter.check())
        limiter.recordFailure()
        assertEquals(30, limiter.recordFailure())
        limiter.recordSuccess()
        assertEquals(0, limiter.check())
    }

    @Test
    fun deleteCategoryPreservesAccountsAndMovesToUncategorized() {
        val dbFile = File(tmpFolder.newFolder(), "vault.db")
        val engine = JdbcSqliteEngine()
        val repo = VaultRepository(dbFile, engine)
        val master = "MasterTest!2026"
        repo.initNewVault(master, name = "测试库", pwMode = "words", pwGroups = 4)

        val id1 = repo.saveAccount(AccountDraft(platform = "GitHub", username = "u1", password = "SamePassword#123", category = "开发"))
        val id2 = repo.saveAccount(AccountDraft(platform = "GitLab", username = "u2", password = "SamePassword#123", category = "开发"))
        repo.createCategory("空分组")

        val moved = repo.deleteCategory("开发")
        assertEquals(2, moved)

        val snap = repo.buildGraphAndAudit()
        assertEquals(2, snap.accounts.size)
        assertTrue(snap.accounts.all { it.category.isEmpty() })
        assertEquals(listOf("空分组"), snap.categories)
        assertEquals(1, snap.audit.reusedGroups.size)
        assertEquals(setOf(id1, id2), snap.audit.reusedGroups[0].accountIds.toSet())
        assertEquals("SamePassword#123", repo.revealPassword(id1))
        repo.closeVault()
    }

    @Test
    fun nativeEmailHostMergesAndPreservesWindowsWrapHeader() {
        val dbFile = File(tmpFolder.newFolder(), "win_vault.db")
        val engine = JdbcSqliteEngine()

        // 构造带 Windows qsalt/wrap/qver/qenv/boot_lock/last_boot 的 PWV1 容器
        val salt = java.util.Base64.getEncoder().encodeToString(VaultCrypto.randomBytes(16))
        val key = VaultCrypto.deriveKey("WinMaster#2026", salt, VaultCrypto.SCRYPT_N_STRONG)
        val check = VaultCrypto.encryptField(key, "vault-ok")!!
        val emptySess = engine.createEmptySession()
        emptySess.exec("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);")
        val winHeader = mapOf(
            "salt" to salt,
            "kdf_n" to VaultCrypto.SCRYPT_N_STRONG.toString(),
            "check" to check,
            "qsalt" to "dGVzdC1xc2FsdA==",
            "wrap" to "dGVzdC13cmFw",
            "qver" to "3",
            "qenv" to "deadbeef01234567",
            "boot_lock" to "1",
            "last_boot" to "29876543",
            "pw_mode" to "single",
            "name" to "跨端库",
            "hint_text" to "测试提示",
        )
        val blob = VaultCrypto.buildPwv1Bytes(winHeader, emptySess.serializeBytes(), key)
        emptySess.close()
        dbFile.writeBytes(blob)

        val repo = VaultRepository(dbFile, engine)
        repo.unlockWithMasterPassword("WinMaster#2026")
        val mailAcc = repo.saveAccount(
            AccountDraft(
                platform = "Gmail",
                username = "demo_owner@gmail.com",
                password = "StrongMailPass!99",
            ),
        )
        val identId = repo.saveIdentity(
            IdentityDraft(kind = "email", value = "demo_owner@gmail.com", ownership = "self"),
        )
        val downAcc = repo.saveAccount(
            AccountDraft(
                platform = "ExampleForum",
                username = "forum_user",
                password = "ForumPass!88",
                identityIds = listOf(identId),
                newIdentities = listOf(NewIdentityInput("phone", "13800001111", "other")),
            ),
        )

        val snap = repo.buildGraphAndAudit()
        val graph = ForceGraphLayout.buildGraphModel(snap, GraphFilter.REUSE, privacyMask = false)
        assertEquals(mailAcc, graph.identToAcc[identId])
        assertNotNull(graph.accToIdent[mailAcc])
        assertTrue(graph.edges.any { it.from == "a$downAcc" && it.to == "a$mailAcc" })
        val layout = ForceGraphLayout.computeLayout(graph)
        assertEquals(graph.nodes.size, layout.size)
        repo.closeVault()

        // 校验写回磁盘后的 PWV1 公开头原样保留 Windows quick wrap 字段且不泄漏私有元数据
        val parsed = VaultCrypto.parsePwv1Bytes(dbFile.readBytes())
        assertEquals("dGVzdC1xc2FsdA==", parsed.headerMeta["qsalt"])
        assertEquals("dGVzdC13cmFw", parsed.headerMeta["wrap"])
        assertEquals("3", parsed.headerMeta["qver"])
        assertEquals("deadbeef01234567", parsed.headerMeta["qenv"])
        assertEquals("1", parsed.headerMeta["boot_lock"])
        assertEquals("29876543", parsed.headerMeta["last_boot"])
        assertFalse(parsed.headerMeta.keys.any { it in VaultCrypto.PRIVATE_META_KEYS })
        assertNotEquals("WinMaster#2026", parsed.headerMeta["hint_text"])
    }

    @Test
    fun syncFreshnessComparisonDetectsAllStates() {
        val base = VaultSummaryInfo(1, "2026-11-27T00:00:00Z", "e1", listOf("e1"), 2, 1, "h1")
        val same = base.copy()
        val newerLocal = VaultSummaryInfo(2, "2026-11-27T00:01:00Z", "e2", listOf("e1", "e2"), 3, 1, "h2")
        val forked = VaultSummaryInfo(2, "2026-11-27T00:02:00Z", "e3", listOf("e1", "e3"), 2, 2, "h3")

        assertEquals(SyncRelation.IN_SYNC, VaultRepository.compareFreshness(base, same))
        assertEquals(SyncRelation.LOCAL_NEWER, VaultRepository.compareFreshness(newerLocal, base))
        assertEquals(SyncRelation.CLOUD_NEWER, VaultRepository.compareFreshness(base, newerLocal))
        assertEquals(SyncRelation.DIVERGED, VaultRepository.compareFreshness(newerLocal, forked))
    }
}
