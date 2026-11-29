// 职责：逻辑快照的双向转换——把本机库读成「只含合并需要的东西」的 JSON，也把远端快照读回来。
// 设计初心：快照里带明文密码（只在 TLS 隧道内存里走），但字段口径必须与桌面 sync_protocol.py
//          一字不差：空值是空串不是 null、指纹是 sha256 前 16 位、字段顺序固定。
//          差一点，两端的摘要就永远对不上。
// 数据源与口径：与桌面 view_to_snapshot / view_from_snapshot 对齐。
// 上下游调用关系：被 SyncClient（上传/校验）与 SyncApply（算落盘摘要）使用。

package com.pwgraph.android.core.sync

import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.storage.SqlSession
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

object SyncSnapshot {

    const val PROTOCOL_VERSION = 1

    private val ACCOUNT_TEXT = listOf("platform", "username", "url", "category", "note", "pinned",
        "created_at", "updated_at")
    private val IDENTITY_TEXT = listOf("kind", "value", "label", "ownership", "owner_note", "note",
        "created_at", "updated_at")
    private val SECRETS = listOf("password", "totp", "custom_fields")

    /** 从一份已解锁的 session 读成快照。密文字段解成明文——只在本机内存里存在。 */
    fun buildFrom(session: SqlSession, key: ByteArray): JsonObject {
        val accounts = buildJsonArray {
            for (r in session.query("SELECT * FROM accounts ORDER BY id")) {
                add(buildJsonObject {
                    put("uid", r.getStringOrNull("uid") ?: "")
                    for (f in ACCOUNT_TEXT) put(f, r.getStringOrNull(f) ?: "")
                    put("password", decrypt(session, key, r.getStringOrNull("password_enc")))
                    put("totp", decrypt(session, key, r.getStringOrNull("totp_enc")))
                    put("custom_fields", decrypt(session, key, r.getStringOrNull("custom_fields_enc")))
                })
            }
        }
        val identities = buildJsonArray {
            for (r in session.query("SELECT * FROM identities ORDER BY id")) {
                add(buildJsonObject {
                    put("uid", r.getStringOrNull("uid") ?: "")
                    for (f in IDENTITY_TEXT) put(f, r.getStringOrNull(f) ?: "")
                })
            }
        }
        val links = buildJsonArray {
            for (r in session.query("SELECT * FROM links")) {
                add(buildJsonObject {
                    put("uid", r.getStringOrNull("uid") ?: "")
                    put("account_uid", r.getStringOrNull("account_uid") ?: "")
                    put("identity_uid", r.getStringOrNull("identity_uid") ?: "")
                    put("relation", r.getStringOrNull("relation") ?: "bound")
                })
            }
        }
        val categories = buildJsonArray {
            for (r in session.query("SELECT * FROM categories")) {
                add(buildJsonObject {
                    put("uid", r.getStringOrNull("uid") ?: "")
                    put("name", r.getStringOrNull("name") ?: "")
                    put("sort_order", r.getStringOrNull("sort_order")?.toString() ?: "")
                })
            }
        }
        val history = buildJsonArray {
            for (r in session.query("SELECT * FROM password_history ORDER BY id")) {
                add(buildJsonObject {
                    put("uid", r.getStringOrNull("uid") ?: "")
                    put("account_uid", r.getStringOrNull("account_uid") ?: "")
                    put("changed_at", r.getStringOrNull("changed_at") ?: "")
                    put("password", decrypt(session, key, r.getStringOrNull("password_enc")))
                })
            }
        }

        fun meta(name: String): String =
            session.queryOne("SELECT value FROM meta WHERE key=?", listOf(name))
                ?.getStringOrNull("value") ?: ""

        return buildJsonObject {
            put("protocol_version", PROTOCOL_VERSION)
            put("vault_id", meta("vault_id"))
            put("key_epoch", meta("key_epoch"))
            put("key_id", meta("key_id"))
            put("vault_rev", meta("vault_rev").toIntOrNull() ?: 0)
            put("accounts", accounts)
            put("identities", identities)
            put("links", links)
            put("categories", categories)
            put("history", history)
        }
    }

    /** 把快照读成逻辑视图（只用于算摘要与核对，不回写）。 */
    fun toLogicalView(snapshot: JsonObject): LogicalView {
        val view = LogicalView(
            vaultId = snapshot.str("vault_id"),
            keyEpoch = snapshot.str("key_epoch"),
            keyId = snapshot.str("key_id"),
            vaultRev = snapshot.str("vault_rev").toIntOrNull() ?: 0,
        )
        for (row in snapshot.array("accounts")) {
            view.accounts.add(LogicalAccount(
                uid = row.str("uid"),
                platform = row.str("platform"), username = row.str("username"),
                url = row.str("url"), category = row.str("category"),
                note = row.str("note"), pinned = row.str("pinned"),
                password_fp = SyncProtocol.fieldFp(row.str("password")),
                totp_fp = SyncProtocol.fieldFp(row.str("totp")),
                custom_fields_fp = SyncProtocol.fieldFp(row.str("custom_fields")),
            ))
        }
        for (row in snapshot.array("identities")) {
            view.identities.add(LogicalIdentity(
                uid = row.str("uid"), kind = row.str("kind"), value = row.str("value"),
                label = row.str("label"), ownership = row.str("ownership"),
                owner_note = row.str("owner_note"), note = row.str("note"),
            ))
        }
        for (row in snapshot.array("links")) {
            view.links.add(LogicalLink(
                uid = row.str("uid"), account_uid = row.str("account_uid"),
                identity_uid = row.str("identity_uid"), relation = row.str("relation"),
            ))
        }
        for (row in snapshot.array("categories")) {
            view.categories.add(LogicalCategory(
                uid = row.str("uid"), name = row.str("name"), sort_order = row.str("sort_order"),
            ))
        }
        for (row in snapshot.array("history")) {
            view.history.add(LogicalHistory(
                uid = row.str("uid"), account_uid = row.str("account_uid"),
                password_fp = SyncProtocol.fieldFp(row.str("password")),
            ))
        }
        return view
    }

    fun digestOf(snapshot: JsonObject): String = SyncProtocol.logicalDigest(toLogicalView(snapshot))

    private fun decrypt(session: SqlSession, key: ByteArray, blob: String?): String {
        if (blob.isNullOrEmpty()) return ""
        return try {
            VaultCrypto.decryptField(key, blob)
        } catch (_: Exception) {
            ""
        }
    }

    private fun JsonObject.str(name: String): String =
        (this[name] as? JsonPrimitive)?.content ?: ""

    private fun JsonObject.array(name: String): List<JsonObject> =
        (this[name] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
}

/** 下发通知里那几个必须核对的字段。 */
data class SyncPlanMeta(
    val targetSyncId: String,
    val baseSyncId: String,
    val containerSha256: String,
    val expectedDigest: String,
    val requirePeerRekey: Boolean,
    val size: Int,
) {
    companion object {
        fun from(json: JsonObject): SyncPlanMeta = SyncPlanMeta(
            targetSyncId = (json["target_sync_id"] as? JsonPrimitive)?.content ?: "",
            baseSyncId = (json["base_sync_id"] as? JsonPrimitive)?.content ?: "",
            containerSha256 = (json["container_sha256"] as? JsonPrimitive)?.content ?: "",
            expectedDigest = (json["expected_digest"] as? JsonPrimitive)?.content ?: "",
            requirePeerRekey = (json["require_peer_rekey"] as? JsonPrimitive)?.content == "true",
            size = (json["size"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
        )
    }
}
