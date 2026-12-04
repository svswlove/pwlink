// 职责：定义 pwgraph Android 版的核心不可变领域模型（账号、身份、绑定、分类、体检、图谱与同步状态）。
// 设计初心：用强类型 Kotlin 数据类统一承载内存仓储、安全审计、图谱引擎与 Jetpack Compose UI 状态。
// 数据源与口径：字段结构与口径严格对齐桌面端 vault_db.py（accounts / identities / links / categories / audit）。
// 上下游调用关系：被 VaultRepository、ForceGraphLayout、SafSyncManager 与全部 UI 界面直接引用。

package com.pwgraph.android.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CustomFieldItem(
    val label: String = "",
    val value: String = "",
    val secret: Boolean = false,
)

@Serializable
data class PrivacyMaskFields(
    val username: Boolean = true,
    val identities: Boolean = true,
    val url: Boolean = false,
    val platform: Boolean = false,
    val category: Boolean = false,
) {
    fun anyEnabled(): Boolean = username || identities || url || platform || category

    companion object {
        val DEFAULT = PrivacyMaskFields()
    }
}

@Serializable
data class PrivacyMaskConfig(
    @SerialName("default_on")
    val defaultOn: Boolean = true,
    val fields: PrivacyMaskFields = PrivacyMaskFields.DEFAULT,
) {
    companion object {
        val DEFAULT = PrivacyMaskConfig()
    }
}

data class AccountSummary(
    val id: Long,
    val platform: String,
    val username: String,
    val url: String,
    val category: String,
    val note: String,
    val createdAt: String,
    val updatedAt: String,
    val pinned: Boolean,
    val hasPassword: Boolean,
    val hasTotp: Boolean,
    val hasCustomFields: Boolean,
    val historyCount: Int,
    val hasRecoveryCodes: Boolean = false,
    val recoveryCodesCount: Int = 0,
)

data class AccountDraft(
    val id: Long? = null,
    val platform: String,
    val username: String = "",
    val password: String? = null,
    val clearPassword: Boolean = false,
    val url: String = "",
    val category: String = "",
    val note: String = "",
    val pinned: Boolean = false,
    val totpSecret: String? = null,
    val totpSupplied: Boolean = false,
    val customFields: List<CustomFieldItem>? = null,
    val customFieldsSupplied: Boolean = false,
    val identityIds: List<Long>? = null,
    val newIdentities: List<NewIdentityInput> = emptyList(),
    val recordPasswordHistory: Boolean = true,
    val recoveryCodes: List<String>? = null,
    val recoveryCodesSupplied: Boolean = false,
)

data class NewIdentityInput(
    val kind: String = "email",
    val value: String,
    val ownership: String = "self",
)

data class IdentityItem(
    val id: Long,
    val kind: String, // "email" | "phone" | "other"
    val value: String,
    val label: String,
    val ownership: String, // "self" | "other"
    val ownerNote: String,
    val note: String,
    val createdAt: String,
    val updatedAt: String,
)

data class IdentityDraft(
    val id: Long? = null,
    val kind: String = "email",
    val value: String,
    val label: String = "",
    val ownership: String = "self",
    val ownerNote: String = "",
    val note: String = "",
)

data class LinkItem(
    val accountId: Long,
    val identityId: Long,
    val relation: String = "bound",
)

data class PasswordHistoryItem(
    val id: Long,
    val password: String,
    val changedAt: String,
    val kind: String = "password", // "password" | "email" | "phone"
    // value 恒等于 password，保留 password 字段向后兼容旧调用方/旧测试
    val value: String = password,
    val label: String = "",
)

/** 「更新凭据」的入参：kind 为 password / email / phone，邮箱手机可选替换旧绑定并归档旧值。 */
data class CredentialUpdateRequest(
    val accountId: Long,
    val kind: String,
    val newPassword: String = "",
    val oldIdentityId: Long? = null,
    val newIdentityId: Long? = null,
    val newValue: String = "",
    val newLabel: String = "",
    val newOwnership: String = "self",
    val saveOldToHistory: Boolean = true,
)

/** 「更新凭据」的结果：archivedOld 表示旧值是否真的写进账号历史。 */
data class CredentialUpdateResult(
    val accountId: Long,
    val kind: String,
    val archivedOld: Boolean,
    val newIdentityId: Long? = null,
)

data class PasswordEvaluation(
    val score: Int, // 0..4
    val entropy: Double,
    val level: String, // missing | weak | fair | good | strong
    val issues: List<String>,
)

data class AccountHealthItem(
    val score: Int,
    val level: String,
    val strengthIssues: List<String>,
    val issues: List<String>, // missing_pw | weak | reused | no_identity | other_identity | stale
    val reusedCount: Int,
)

data class ReusedGroup(
    val groupId: Int,
    val accountIds: List<Long>,
    val count: Int,
)

data class AuditSummary(
    val healthScore: Int,
    val totalAccounts: Int,
    val totalIdentities: Int,
    val totalLinks: Int,
    val reusedAccounts: Int,
    val reusedGroupsCount: Int,
    val weakAccounts: Int,
    val missingPwAccounts: Int,
    val unlinkedAccounts: Int,
    val otherIdentityAccounts: Int,
    val totpAccounts: Int,
    val pinnedAccounts: Int,
    val idleIdentities: Int,
)

data class AuditReport(
    val summary: AuditSummary,
    val reusedGroups: List<ReusedGroup>,
    val accountHealth: Map<Long, AccountHealthItem>,
)

data class VaultSnapshot(
    val accounts: List<AccountSummary>,
    val identities: List<IdentityItem>,
    val links: List<LinkItem>,
    val categories: List<String>,
    val uncategorizedIndex: Int?,
    val privacyMaskConfig: PrivacyMaskConfig,
    val audit: AuditReport,
)

data class TotpMeta(
    val secret: String,
    val keyBytes: ByteArray,
    val digits: Int,
    val period: Int,
    val algorithm: String,
    val issuer: String,
    val label: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TotpMeta) return false
        return secret == other.secret &&
            keyBytes.contentEquals(other.keyBytes) &&
            digits == other.digits &&
            period == other.period &&
            algorithm == other.algorithm &&
            issuer == other.issuer &&
            label == other.label
    }

    override fun hashCode(): Int {
        var result = secret.hashCode()
        result = 31 * result + keyBytes.contentHashCode()
        result = 31 * result + digits
        result = 31 * result + period
        result = 31 * result + algorithm.hashCode()
        result = 31 * result + issuer.hashCode()
        result = 31 * result + label.hashCode()
        return result
    }
}

data class TotpCodeResult(
    val code: String,
    val remaining: Int,
    val period: Int,
    val digits: Int,
    val algorithm: String,
)

data class StoredTotpAccount(
    val id: Long,
    val platform: String,
    val username: String,
    val url: String,
    val category: String,
    val pinned: Boolean,
    val code: String = "",
    val remaining: Int = 30,
    val period: Int = 30,
    val digits: Int = 6,
    val algorithm: String = "SHA1",
    val issuer: String = "",
    val label: String = "",
    val error: String? = null,
)

data class VaultPublicStatus(
    val exists: Boolean,
    val initialized: Boolean,
    val isPwv1: Boolean,
    val hasQuick: Boolean,
    val hasKeyfile: Boolean,
    val pwMode: String, // "single" | "words"
    val pwGroups: Int,
    val name: String,
    val hintText: String,
    val bootLock: Boolean,
    val salt: String,
    val check: String,
    val kdfN: Int,
)

data class VaultSummaryInfo(
    val rev: Int,
    val updatedAt: String,
    val editId: String,
    val editHistory: List<String>,
    val accounts: Int,
    val identities: Int,
    val contentHash: String,
)

data class PendingQuickAddItem(
    val pid: Long,
    val platform: String,
    val username: String,
    val password: String,
    val url: String,
    val phone: String,
    val email: String,
    val note: String,
    val category: String,
    val createdAt: String,
)

data class PlainImportStats(
    val addedAccounts: Int,
    val skippedAccounts: Int,
    val addedIdentities: Int,
    val addedLinks: Int,
    val addedCategories: Int,
)

/** 回收站条目摘要：只带展示信息，不带 payload（里面是整条密文与历史）。 */
data class TrashItem(
    val id: Long,
    val entity: String,
    val label: String,
    val deletedAt: String,
)
