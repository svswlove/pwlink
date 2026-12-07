// 职责：逻辑快照的双向转换——把本机库读成「只含合并需要的东西」的 JSON，也把远端快照读回来。
// 数据源与口径：与桌面 view_to_snapshot / view_from_snapshot 对齐。

package com.pwgraph.android.core.sync

import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.storage.SqlSession
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object SyncSnapshot {

    const val PROTOCOL_VERSION = 1

    private val IDENTITY_TEXT = listOf("kind", "value", "label", "ownership", "owner_note", "note",
        "created_at", "updated_at")

    /** 从已解锁 session 单遍构建快照 + 逻辑视图，避免同一轮同步重复全库解密。 */
    fun buildWithView(session: SqlSession, key: ByteArray): Pair<JsonObject, LogicalView> {
        fun meta(name: String): String =
            session.queryOne("SELECT value FROM meta WHERE key=?", listOf(name))
                ?.getStringOrNull("value") ?: ""

        val vaultId = meta("vault_id")
        val keyEpoch = meta("key_epoch")
        val keyId = meta("key_id")
        val vaultRev = meta("vault_rev").toIntOrNull() ?: 0
        val view = LogicalView(vaultId, keyEpoch, keyId, vaultRev)

        val accounts = buildJsonArray {
            for (r in session.query("SELECT * FROM accounts ORDER BY id")) {
                val uid = r.getStringOrNull("uid") ?: ""
                val platform = r.getStringOrNull("platform") ?: ""
                val username = r.getStringOrNull("username") ?: ""
                val url = r.getStringOrNull("url") ?: ""
                val category = r.getStringOrNull("category") ?: ""
                val note = r.getStringOrNull("note") ?: ""
                val pinned = r.getStringOrNull("pinned") ?: ""
                val pw = decrypt(key, r.getStringOrNull("password_enc"))
                val totp = decrypt(key, r.getStringOrNull("totp_enc"))
                val cf = decrypt(key, r.getStringOrNull("custom_fields_enc"))

                view.accounts.add(LogicalAccount(
                    uid = uid, platform = platform, username = username,
                    url = url, category = category, note = note, pinned = pinned,
                    password_fp = SyncProtocol.fieldFp(pw),
                    totp_fp = SyncProtocol.fieldFp(totp),
                    custom_fields_fp = SyncProtocol.fieldFp(cf),
                ))
                add(buildJsonObject {
                    put("uid", uid)
                    put("platform", platform)
                    put("username", username)
                    put("url", url)
                    put("category", category)
                    put("note", note)
                    put("pinned", pinned)
                    put("created_at", r.getStringOrNull("created_at") ?: "")
                    put("updated_at", r.getStringOrNull("updated_at") ?: "")
                    put("password", pw)
                    put("totp", totp)
                    put("custom_fields", cf)
                })
            }
        }
        val identities = buildJsonArray {
            for (r in session.query("SELECT * FROM identities ORDER BY id")) {
                val uid = r.getStringOrNull("uid") ?: ""
                val kind = r.getStringOrNull("kind") ?: ""
                val value = r.getStringOrNull("value") ?: ""
                val label = r.getStringOrNull("label") ?: ""
                val ownership = r.getStringOrNull("ownership") ?: ""
                val ownerNote = r.getStringOrNull("owner_note") ?: ""
                val note = r.getStringOrNull("note") ?: ""

                view.identities.add(LogicalIdentity(
                    uid = uid, kind = kind, value = value, label = label,
                    ownership = ownership, owner_note = ownerNote, note = note,
                ))
                add(buildJsonObject {
                    put("uid", uid)
                    for (f in IDENTITY_TEXT) put(f, r.getStringOrNull(f) ?: "")
                })
            }
        }
        val links = buildJsonArray {
            for (r in session.query("SELECT * FROM links")) {
                val uid = r.getStringOrNull("uid") ?: ""
                val aid = r.getStringOrNull("account_uid") ?: ""
                val iid = r.getStringOrNull("identity_uid") ?: ""
                val rel = r.getStringOrNull("relation") ?: "bound"
                view.links.add(LogicalLink(uid, aid, iid, rel))
                add(buildJsonObject {
                    put("uid", uid)
                    put("account_uid", aid)
                    put("identity_uid", iid)
                    put("relation", rel)
                })
            }
        }
        val categories = buildJsonArray {
            for (r in session.query("SELECT * FROM categories")) {
                val uid = r.getStringOrNull("uid") ?: ""
                val name = r.getStringOrNull("name") ?: ""
                val sortOrder = r.getStringOrNull("sort_order") ?: ""
                view.categories.add(LogicalCategory(uid, name, sortOrder))
                add(buildJsonObject {
                    put("uid", uid)
                    put("name", name)
                    put("sort_order", sortOrder)
                })
            }
        }
        val history = buildJsonArray {
            for (r in session.query("SELECT * FROM password_history ORDER BY id")) {
                val uid = r.getStringOrNull("uid") ?: ""
                val aid = r.getStringOrNull("account_uid") ?: ""
                val pw = decrypt(key, r.getStringOrNull("password_enc"))
                view.history.add(LogicalHistory(uid, aid, SyncProtocol.fieldFp(pw)))
                add(buildJsonObject {
                    put("uid", uid)
                    put("account_uid", aid)
                    put("changed_at", r.getStringOrNull("changed_at") ?: "")
                    put("password", pw)
                })
            }
        }

        val snapshot = buildJsonObject {
            put("protocol_version", PROTOCOL_VERSION)
            put("vault_id", vaultId)
            put("key_epoch", keyEpoch)
            put("key_id", keyId)
            put("vault_rev", vaultRev)
            put("accounts", accounts)
            put("identities", identities)
            put("links", links)
            put("categories", categories)
            put("history", history)
        }
        return snapshot to view
    }

    fun buildFrom(session: SqlSession, key: ByteArray): JsonObject =
        buildWithView(session, key).first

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

    private fun decrypt(key: ByteArray, blob: String?): String {
        if (blob.isNullOrEmpty()) return ""
        return try {
            VaultCrypto.decryptField(key, blob)
        } catch (e: Exception) {
            throw SyncRemoteException("decrypt_failed", "本地密文损坏，拒绝生成不完整同步快照：${e.message}")
        }
    }

    private fun JsonObject.str(name: String): String =
        (this[name] as? JsonPrimitive)?.content ?: ""

    private fun JsonObject.array(name: String): List<JsonObject> =
        (this[name] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
}

data class SyncPlanMeta(
    val targetSyncId: String,
    val baseSyncId: String,
    val containerSha256: String,
    val expectedDigest: String,
    val requirePeerRekey: Boolean,
    val size: Int,
) {
    companion object {
        fun from(json: JsonObject): SyncPlanMeta {
            val rekeyPrim = json["require_peer_rekey"] as? JsonPrimitive
            val rekey = rekeyPrim?.booleanOrNull ?: (rekeyPrim?.content == "true")
            return SyncPlanMeta(
                targetSyncId = (json["target_sync_id"] as? JsonPrimitive)?.content ?: "",
                baseSyncId = (json["base_sync_id"] as? JsonPrimitive)?.content ?: "",
                containerSha256 = (json["container_sha256"] as? JsonPrimitive)?.content ?: "",
                expectedDigest = (json["expected_digest"] as? JsonPrimitive)?.content ?: "",
                requirePeerRekey = rekey,
                size = (json["size"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
            )
        }
    }
}
