// 职责：验证 pwgraph 核心层密码学原语、RFC 6238 TOTP、分组删组不删号铁律、Windows wrap 头无损保留、安全体检评分与新鲜度冲突判定。
// 设计初心：在完全隔离的临时目录执行纯内存 JVM 单测，确保任何变更均不破坏核心安全与跨端兼容契约。
// 数据源与口径：使用临时目录与虚拟样例数据（禁止真实个人账号/邮箱/手机号）。
// 上下游调用关系：依赖 VaultCrypto、TotpEngine、PasswordTools、AuthRateLimiter、VaultRepository 与 JdbcSqliteEngine。

package com.pwgraph.android

import com.pwgraph.android.core.crypto.AuthRateLimiter
import com.pwgraph.android.core.crypto.HISTORY_ENVELOPE_PREFIX
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.crypto.RECOVERY_CODES_FIELD_LABEL
import com.pwgraph.android.core.crypto.RecoveryCodes
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.graph.ForceGraphLayout
import com.pwgraph.android.core.graph.GraphFilter
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.CredentialUpdateRequest
import com.pwgraph.android.core.model.CustomFieldItem
import com.pwgraph.android.core.model.IdentityDraft
import com.pwgraph.android.core.model.NewIdentityInput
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
    fun recoveryCodesParserAndHistoryEnvelopeMatchDesktop() {
        // 信封编解码：密码原样、邮箱/手机加前缀、损坏信封回退成纯密码
        val pwPlain = "Plain" + "Pass" + "77!"
        assertEquals(pwPlain, RecoveryCodes.encodeHistoryEntry("password", pwPlain))

        val mailEnv = RecoveryCodes.encodeHistoryEntry("email", "  demo@example.com ", "备份邮箱")
        assertTrue(mailEnv.startsWith(HISTORY_ENVELOPE_PREFIX))
        val mailDecoded = RecoveryCodes.decodeHistoryEntry(mailEnv)
        assertEquals("email", mailDecoded.kind)
        assertEquals("demo@example.com", mailDecoded.value)
        assertEquals("备份邮箱", mailDecoded.label)

        val phoneEnv = RecoveryCodes.encodeHistoryEntry("phone", "138" + "00009999")
        val phoneDecoded = RecoveryCodes.decodeHistoryEntry(phoneEnv)
        assertEquals("phone", phoneDecoded.kind)
        assertEquals("13800009999", phoneDecoded.value)
        assertEquals("", phoneDecoded.label)

        val broken = RecoveryCodes.decodeHistoryEntry(HISTORY_ENVELOPE_PREFIX + "{not-json")
        assertEquals("password", broken.kind)
        assertEquals(HISTORY_ENVELOPE_PREFIX + "{not-json", broken.value)

        // Google 常见「1234 5678」整行保留为一条
        val spaced = RecoveryCodes.parse("1234 5678\n8765 4321")
        assertEquals(listOf("1234 5678", "8765 4321"), spaced.codes)
        assertEquals(0, spaced.autoChunk)

        // 编号行 + 纯说明文字混排：说明文字被跳过
        val numbered = RecoveryCodes.parse("1. ABCD2345\n2) EFGH6789\n这里是一段说明文字")
        assertEquals(listOf("ABCD2345", "EFGH6789"), numbered.codes)

        // 单条多段连字符恢复码整体保留为一条（绝不 split("-") 拆散）
        val multiSeg = listOf("A1B2", "C3D4", "E5F6").joinToString("-")
        val kept = RecoveryCodes.parse(multiSeg)
        assertEquals(listOf(multiSeg), kept.codes)

        // 成对 4-4 连字符组被粘连：按对切开
        val glued4 = listOf("A1B2", "C3D4").joinToString("-") + listOf("E5F6", "G7H8").joinToString("-")
        val split4 = RecoveryCodes.parse(glued4)
        assertEquals(listOf("A1B2-C3D4", "E5F6-G7H8"), split4.codes)

        // 成对 5-5 连字符组被粘连：同样按对切开
        val glued5 = listOf("ABCDE", "12345").joinToString("-") + listOf("FGHIJ", "67890").joinToString("-")
        val split5 = RecoveryCodes.parse(glued5)
        assertEquals(listOf("ABCDE-12345", "FGHIJ-67890"), split5.codes)

        // 32 位纯字母数字粘连串：自动按 8 位等分成 4 条
        val glued32 = "ABCDEFGH" + "IJKLMNOP" + "QRSTUVWX" + "YZ234567"
        val auto8 = RecoveryCodes.parse(glued32)
        assertEquals(4, auto8.codes.size)
        assertEquals("ABCDEFGH", auto8.codes[0])
        assertEquals("YZ234567", auto8.codes[3])
        assertEquals(8, auto8.autoChunk)

        // 指定位宽优先于自动识别
        val byChunk = RecoveryCodes.parse("ABCD" + "1234" + "EFGH" + "5678", chunkLen = 4)
        assertEquals(listOf("ABCD", "1234", "EFGH", "5678"), byChunk.codes)
        assertEquals(4, byChunk.autoChunk)

        // 去重保序
        val dup = RecoveryCodes.parse("AAAA1111\nAAAA1111\nBBBB2222")
        assertEquals(listOf("AAAA1111", "BBBB" + "2222"), dup.codes)
    }

    @Test
    fun recoveryCodesAndCredentialUpdateRoundtrip() {
        val dbFile = File(tmpFolder.newFolder(), "rc_vault.db")
        val engine = JdbcSqliteEngine()
        val repo = VaultRepository(dbFile, engine)
        val master = "MasterTest!2026"
        repo.initNewVault(master, name = "备用码测试库")

        val rcA = "PYRC" + "1111"
        val rcB = "PYRC" + "2222"
        val rcC = "PYRC" + "3333"
        val oldMail = "old_backup@example.com"
        val newMail = "new_backup@example.com"
        val oldPhone = "138" + "00001234"
        val newPhone = "139" + "11112222"
        val oldPw = "Old" + "Pass" + "2026!"
        val newPw = "New" + "Pass" + "2026!"

        val accId = repo.saveAccount(
            AccountDraft(
                platform = "ExampleSite",
                username = "demo_dev",
                password = oldPw,
                customFields = listOf(CustomFieldItem("RecoveryPin", "884422", secret = true)),
                customFieldsSupplied = true,
                recoveryCodes = listOf(rcA, rcB),
                recoveryCodesSupplied = true,
                newIdentities = listOf(
                    NewIdentityInput(kind = "email", value = oldMail, ownership = "self"),
                    NewIdentityInput(kind = "phone", value = oldPhone, ownership = "other"),
                ),
            ),
        )

        // 普通自定义字段与备用码严格隔离
        val cf = repo.getCustomFields(accId).orEmpty()
        assertEquals(1, cf.size)
        assertEquals("RecoveryPin", cf[0].label)
        assertEquals(listOf(rcA, rcB), repo.getRecoveryCodes(accId))
        var summary = repo.buildGraphAndAudit().accounts.first { it.id == accId }
        assertTrue(summary.hasCustomFields)
        assertTrue(summary.hasRecoveryCodes)
        assertEquals(2, summary.recoveryCodesCount)

        // 改密并归档旧密码
        repo.updateAccountCredential(
            CredentialUpdateRequest(
                accountId = accId,
                kind = "password",
                newPassword = newPw,
                saveOldToHistory = true,
            ),
        )
        assertEquals(newPw, repo.revealPassword(accId))
        var hist = repo.getHistory(accId).orEmpty()
        assertEquals(1, hist.size)
        assertEquals("password", hist[0].kind)
        assertEquals(oldPw, hist[0].value)

        // 换绑邮箱并归档旧邮箱；旧身份仍留在 identities 表里
        val oldMailIid = repo.buildGraphAndAudit().identities.first { it.value == oldMail }.id
        repo.updateAccountCredential(
            CredentialUpdateRequest(
                accountId = accId,
                kind = "email",
                oldIdentityId = oldMailIid,
                newValue = newMail,
                newLabel = "新备份邮箱",
                saveOldToHistory = true,
            ),
        )
        hist = repo.getHistory(accId).orEmpty()
        assertEquals(2, hist.size)
        val mailEntry = hist.first { it.kind == "email" }
        assertEquals(oldMail, mailEntry.value)
        assertEquals("", mailEntry.label)
        assertTrue(repo.buildGraphAndAudit().identities.any { it.id == oldMailIid && it.value == oldMail })

        // 换绑手机但不归档：历史条数不变
        val oldPhoneIid = repo.buildGraphAndAudit().identities.first { it.value == oldPhone }.id
        repo.updateAccountCredential(
            CredentialUpdateRequest(
                accountId = accId,
                kind = "phone",
                oldIdentityId = oldPhoneIid,
                newValue = newPhone,
                saveOldToHistory = false,
            ),
        )
        assertEquals(2, repo.getHistory(accId).orEmpty().size)

        // 覆盖保存备用码：普通字段原样保留
        assertEquals(listOf(rcB, rcC), repo.saveRecoveryCodes(accId, listOf(rcB, rcC)))
        assertEquals(1, repo.getCustomFields(accId).orEmpty().size)
        assertEquals(listOf(rcB, rcC), repo.getRecoveryCodes(accId))

        // 导出：普通字段与备用码分列，保留名绝不外泄
        val exported = repo.exportPlainJson()
        assertTrue(exported.contains("\"recovery_codes\""))
        assertTrue(exported.contains(rcC))
        assertFalse(exported.contains(RECOVERY_CODES_FIELD_LABEL))

        // 换主密码重加密后，备用码与信封历史都还能正常解开
        repo.changeMasterPassword(master, master + "#2", onKeyChanged = { _, _ -> true })
        assertEquals(listOf(rcB, rcC), repo.getRecoveryCodes(accId))
        val histAfterReenc = repo.getHistory(accId).orEmpty()
        assertEquals(2, histAfterReenc.size)
        assertTrue(histAfterReenc.any { it.kind == "email" && it.value == oldMail })

        // 导出到新库再导入：分列无损
        val exportedAgain = repo.exportPlainJson()
        repo.closeVault()

        val db2 = File(tmpFolder.newFolder(), "rc_vault2.db")
        val repo2 = VaultRepository(db2, JdbcSqliteEngine())
        repo2.initNewVault("AnotherMaster!2026")
        val stats = repo2.importPlainJson(exportedAgain, mode = "merge")
        assertEquals(1, stats.addedAccounts)
        val imported = repo2.buildGraphAndAudit().accounts.first()
        assertEquals(2, imported.recoveryCodesCount)
        assertEquals(listOf(rcB, rcC), repo2.getRecoveryCodes(imported.id))
        assertEquals(1, repo2.getCustomFields(imported.id).orEmpty().size)

        // 兼容旧导出：备用码混在 custom_fields 的保留名条目里、且没有 recovery_codes 列
        val legacyPw = "Legacy" + "Pass" + "1!"
        val legacyJson = """
            {
              "version": 2,
              "accounts": [
                {
                  "id": 900,
                  "platform": "LegacySite",
                  "username": "legacy_user",
                  "password": "$legacyPw",
                  "custom_fields": [
                    {"label": "Note", "value": "普通字段", "secret": false},
                    {"label": "$RECOVERY_CODES_FIELD_LABEL", "value": "[\"$rcA\",\"$rcB\"]", "secret": true}
                  ]
                }
              ],
              "identities": [],
              "links": [],
              "categories": []
            }
        """.trimIndent()
        val legacyStats = repo2.importPlainJson(legacyJson, mode = "merge")
        assertEquals(1, legacyStats.addedAccounts)
        val legacyAcc = repo2.buildGraphAndAudit().accounts.first { it.platform == "LegacySite" }
        assertEquals(listOf(rcA, rcB), repo2.getRecoveryCodes(legacyAcc.id))
        val legacyCf = repo2.getCustomFields(legacyAcc.id).orEmpty()
        assertEquals(1, legacyCf.size)
        assertEquals("Note", legacyCf[0].label)
        repo2.closeVault()
    }

    }
