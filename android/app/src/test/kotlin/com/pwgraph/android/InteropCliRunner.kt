// 职责：供 Python pytest 跨端互通测试调用的 JVM CLI 入口，执行 PWV1 解锁、读取校验、增改与回写。
// 设计初心：用真实编译后的 Kotlin VaultCrypto + VaultRepository 与 Python VaultRepository 做真刀真枪双向字节对拍。
// 数据源与口径：仅读写命令行传入的隔离临时目录文件，绝不触碰任何固定库路径。
// 上下游调用关系：被 tests/test_android_interop.py 通过 java 子进程调用。

package com.pwgraph.android

import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.CredentialUpdateRequest
import com.pwgraph.android.core.model.CustomFieldItem
import com.pwgraph.android.core.model.NewIdentityInput
import com.pwgraph.android.core.model.PrivacyMaskConfig
import com.pwgraph.android.core.model.PrivacyMaskFields
import com.pwgraph.android.core.storage.VaultRepository
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

object InteropCliRunner {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 4 || args[0] != "roundtrip") {
            System.err.println("Usage: roundtrip <dbPath> <masterPassword> <keyfileB64>")
            kotlin.system.exitProcess(2)
        }
        val dbFile = File(args[1])
        val masterPw = args[2]
        val keyfileB64 = args[3]

        val engine = JdbcSqliteEngine()
        // 1. 测试用 .key 救援密钥也能解开 Python 生成的库
        val kfRepo = VaultRepository(dbFile, engine)
        val kfKey = kfRepo.unlockWithKeyfile(keyfileB64)
        val kfSnap = kfRepo.buildGraphAndAudit()
        kfKey.fill(0)
        kfRepo.closeVault()

        // 2. 用主密码解锁并做读写操作
        val repo = VaultRepository(dbFile, engine)
        val statusBefore = repo.readPublicStatus()
        val key = repo.unlockWithMasterPassword(masterPw)
        val snapBefore = repo.buildGraphAndAudit()
        val totpListBefore = repo.listTotp()
        val revBefore = repo.inspectLocalSummary().rev

        // 校验旧密码、自定义字段、历史密码、2FA 备用验证码
        val firstAcc = snapBefore.accounts.first()
        val revealedFirstPw = repo.revealPassword(firstAcc.id).orEmpty()
        val cfFirst = repo.getCustomFields(firstAcc.id).orEmpty()
        val rcFirst = repo.getRecoveryCodes(firstAcc.id).orEmpty()
        val histFirst = repo.getHistory(firstAcc.id).orEmpty()
        val histFirstKinds = histFirst.map { it.kind }

        // 3. 在 Android 仓储侧执行写入：新增账号、改密留存历史、新建并安全删除分组
        val newAccId = repo.saveAccount(
            AccountDraft(
                platform = "AndroidBridgeApp",
                username = "droid_user",
                password = "DroidSecret#2026!",
                url = "https://droid.example.org",
                category = "MobileGroup",
                note = "created on android core",
                pinned = true,
                totpSecret = "JBSWY3DPEHPK3PXP",
                totpSupplied = true,
                customFields = listOf(CustomFieldItem("RecoveryPin", "884422", secret = true)),
                customFieldsSupplied = true,
                newIdentities = listOf(NewIdentityInput(kind = "phone", value = "13900008888", ownership = "self")),
            ),
        )
        // 覆盖首条账号的备用验证码（普通自定义字段必须原样保留）
        val rcB = "PYRC" + "2222"
        val rcC = "DRRC" + "3333"
        repo.saveRecoveryCodes(firstAcc.id, listOf(rcB, rcC))

        // 换绑手机并归档旧号码：只解绑 links，identities 里的旧号码必须仍在
        val oldPhoneIid = snapBefore.identities
            .first { it.kind == "phone" && it.value == "13800001234" }.id
        val phoneCredRes = repo.updateAccountCredential(
            CredentialUpdateRequest(
                accountId = firstAcc.id,
                kind = "phone",
                oldIdentityId = oldPhoneIid,
                newValue = "13911112222",
                saveOldToHistory = true,
            ),
        )

        // 修改首条账号密码，验证保留历史
        repo.saveAccount(
            AccountDraft(
                id = firstAcc.id,
                platform = firstAcc.platform,
                username = firstAcc.username,
                password = "UpdatedFromAndroid#99",
                url = firstAcc.url,
                category = firstAcc.category,
                note = firstAcc.note,
                pinned = firstAcc.pinned,
            ),
        )

        // 新建分组 -> 放一个账号进去 -> 删除该分组，验证账号绝不被删除且归回未分类
        repo.createCategory("TempAndroidCat")
        val tempCatAccId = repo.saveAccount(
            AccountDraft(
                platform = "TempCatSurvivor",
                username = "survivor",
                password = "Survive#2026",
                category = "TempAndroidCat",
            ),
        )
        val movedCnt = repo.deleteCategory("TempAndroidCat")

        // 排序分类 + 修改隐私遮罩配置
        repo.reorderCategories(listOf("MobileGroup") + snapBefore.categories, uncategorizedIndex = 0)
        repo.updatePreferences(
            privacyMaskConfig = PrivacyMaskConfig(
                defaultOn = true,
                fields = PrivacyMaskFields(username = true, identities = true, url = true, platform = false, category = false),
            ),
        )

        val summaryAfter = repo.inspectLocalSummary()
        val snapAfter = repo.buildGraphAndAudit()
        val totpPreview = TotpEngine.generateTotp(
            "otpauth://totp/Example:alice@example.com?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&digits=8&period=30&algorithm=SHA1",
            59.0,
        )

        key.fill(0)
        repo.closeVault()

        val resultJson = buildJsonObject {
            put("ok", true)
            put("keyfile_accounts", kfSnap.accounts.size)
            put("status_has_quick", statusBefore.hasQuick)
            put("status_has_keyfile", statusBefore.hasKeyfile)
            put("status_pw_mode", statusBefore.pwMode)
            put("status_pw_groups", statusBefore.pwGroups)
            put("accounts_before", snapBefore.accounts.size)
            put("identities_before", snapBefore.identities.size)
            put("links_before", snapBefore.links.size)
            put("categories_before", buildJsonArray { snapBefore.categories.forEach { add(JsonPrimitive(it)) } })
            put("uncat_index_before", snapBefore.uncategorizedIndex ?: -1)
            put("first_pw", revealedFirstPw)
            put("first_cf_count", cfFirst.size)
            put("first_rc", buildJsonArray { rcFirst.forEach { add(JsonPrimitive(it)) } })
            put("first_hist_count", histFirst.size)
            put("first_hist_kinds", buildJsonArray { histFirstKinds.forEach { add(JsonPrimitive(it)) } })
            put("phone_update_archived", phoneCredRes.archivedOld)
            put("totp_before_count", totpListBefore.size)
            put("totp_rfc_vector", totpPreview.code)
            put("new_account_id", newAccId)
            put("survivor_account_id", tempCatAccId)
            put("deleted_cat_moved_count", movedCnt)
            put("rev_before", revBefore)
            put("rev_after", summaryAfter.rev)
            put("edit_id_after", summaryAfter.editId)
            put("accounts_after", snapAfter.accounts.size)
            put("health_score_after", snapAfter.audit.summary.healthScore)
        }
        println(resultJson.toString())
    }
}
