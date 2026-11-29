// 职责：把桌面导出的黄金向量逐条喂给安卓端实现，验两端算出的字节完全一样。
// 设计初心：跨语言同步最贵的 bug 是「摘要差一个字节」——它不报错，只让两端永远对不上，
//          而且事后极难倒推是转义、排序还是空值处理错了。所以这里先比规范化 JSON 原文，
//          再比哈希：原文对上说明拼装规则一致，哈希对上说明整体一致。
// 数据源与口径：android/app/src/test/resources/golden_vectors.json，由 tools/export_golden_vectors.py
//              从桌面实现直接导出，禁止手工编辑。
// 上下游调用关系：被 Gradle 的 JVM 单测（testDebugUnitTest）收集；依赖 core/sync/SyncProtocol.kt。

package com.pwgraph.android

import com.pwgraph.android.core.sync.LogicalAccount
import com.pwgraph.android.core.sync.LogicalCategory
import com.pwgraph.android.core.sync.LogicalHistory
import com.pwgraph.android.core.sync.LogicalIdentity
import com.pwgraph.android.core.sync.LogicalLink
import com.pwgraph.android.core.sync.LogicalView
import com.pwgraph.android.core.sync.SyncProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncGoldenVectorTest {

    private val vectors: JsonObject by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("golden_vectors.json")
            ?: error("找不到 golden_vectors.json，先跑 tools/export_golden_vectors.py")
        Json.parseToJsonElement(stream.readBytes().toString(Charsets.UTF_8)).jsonObject
    }

    private fun JsonObject.str(key: String): String =
        this[key]?.jsonPrimitive?.content ?: error("向量缺少字段 $key")

    private fun hex(s: String): ByteArray =
        if (s.isEmpty()) ByteArray(0) else s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun b64(s: String): ByteArray = java.util.Base64.getDecoder().decode(s)

    @Test
    fun sasVectorsMatch() {
        val items = vectors["sas"]!!.jsonArray
        assertTrue("SAS 向量不能为空", items.isNotEmpty())
        for (item in items) {
            val o = item.jsonObject
            val got = SyncProtocol.computeSas(
                hex(o.str("pc_cert_der_hex")),
                hex(o.str("phone_cert_der_hex")),
                o.str("pair_token"),
            )
            assertEquals("SAS 不一致（${o.str("label")}）", o.str("expected"), got)
            assertEquals(6, got.length)
        }
    }

    @Test
    fun pairKeyVectorsMatch() {
        for (item in vectors["pair_key"]!!.jsonArray) {
            val o = item.jsonObject
            val got = SyncProtocol.derivePairKey(
                hex(o.str("phone_entropy_hex")),
                hex(o.str("server_entropy_hex")),
                o.str("pair_token"),
            )
            assertEquals("配对密钥不一致（${o.str("label")}）", o.str("expected_hex"), got.toHex())
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun pairKeyWrapVectorsMatch() {
        for (item in vectors["pair_key_wrap"]!!.jsonArray) {
            val o = item.jsonObject
            val masterKey = hex(o.str("master_key_hex"))
            val pairKey = hex(o.str("pair_key_hex"))
            val nonce = hex(o.str("nonce_hex"))
            val wrapKey = SyncProtocol.pairKeyWrapKey(masterKey)
            assertEquals("封装子密钥不一致（${o.str("label")}）", o.str("expected_wrap_key_hex"),
                wrapKey.toHex())

            val ct = SyncProtocol.aesGcmEncrypt(wrapKey, nonce, pairKey)
            val blob = java.util.Base64.getEncoder().encodeToString(nonce + ct)
            assertEquals("封装结果不一致（${o.str("label")}）", o.str("expected_blob_b64"), blob)

            val back = b64(blob)
            val plain = SyncProtocol.aesGcmDecrypt(wrapKey, back.copyOfRange(0, 12),
                back.copyOfRange(12, back.size))
            assertEquals(pairKey.toHex(), plain.toHex())
        }
    }

    @Test
    fun unlockMacVectorsMatch() {
        for (item in vectors["unlock_mac"]!!.jsonArray) {
            val o = item.jsonObject
            val ctx = SyncProtocol.sessionCtx(
                o.str("pc_cert_sha256"), o.str("phone_cert_sha256"),
                o.str("nonce_pc"), o.str("nonce_phone"),
            )
            val got = SyncProtocol.unlockMac(hex(o.str("pair_key_hex")), ctx, o.str("vault_id"))
            assertEquals("解锁 MAC 不一致（${o.str("label")}）", o.str("expected"), got)
        }
    }

    @Test
    fun epochMacVectorsMatch() {
        for (item in vectors["epoch_mac"]!!.jsonArray) {
            val o = item.jsonObject
            val masterKey = hex(o.str("master_key_hex"))
            assertEquals("世代子密钥不一致（${o.str("label")}）",
                o.str("expected_subkey_hex"), SyncProtocol.epochSubkey(masterKey).toHex())
            val ctx = SyncProtocol.sessionCtx(
                o.str("pc_cert_sha256"), o.str("phone_cert_sha256"),
                o.str("nonce_pc"), o.str("nonce_phone"),
            )
            val got = SyncProtocol.epochMac(masterKey, ctx, o.str("vault_id"),
                o.str("key_epoch"), o.str("key_id"))
            assertEquals("世代 MAC 不一致（${o.str("label")}）", o.str("expected"), got)
        }
    }

    @Test
    fun logicalDigestVectorsMatch() {
        for (item in vectors["logical_digest"]!!.jsonArray) {
            val o = item.jsonObject
            val view = parseView(o["view"]!!.jsonObject)
            val canonical = SyncProtocol.canonicalJson(view)
            assertEquals("规范化 JSON 不一致（${o.str("label")}）", o.str("canonical_json"), canonical)
            assertEquals("摘要不一致（${o.str("label")}）", o.str("expected"),
                SyncProtocol.logicalDigest(view))
        }
    }

    @Test
    fun uidLooksLikeSixteenLowerHex() {
        repeat(50) {
            val uid = SyncProtocol.newUid()
            assertEquals(16, uid.length)
            assertTrue("uid 必须是小写 hex：$uid", Regex("^[0-9a-f]{16}$").matches(uid))
        }
        // 生成 50 个不该有重复
        val seen = (0 until 50).map { SyncProtocol.newUid() }.toSet()
        assertEquals(50, seen.size)
    }

    private fun parseView(o: JsonObject): LogicalView {
        val view = LogicalView(
            vaultId = o.str("vault_id"),
            keyEpoch = o.str("key_epoch"),
            keyId = o.str("key_id"),
            vaultRev = o.str("vault_rev").toIntOrNull() ?: 0,
        )
        for (row in (o["accounts"]?.jsonArray ?: emptyList())) {
            val r = row.jsonObject
            view.accounts.add(LogicalAccount(
                uid = r.str("uid"),
                platform = r.str("platform"),
                username = r.str("username"),
                url = r.str("url"),
                category = r.str("category"),
                note = r.str("note"),
                pinned = r.str("pinned"),
                password_fp = r.str("password_fp"),
                totp_fp = r.str("totp_fp"),
                custom_fields_fp = r.str("custom_fields_fp"),
            ))
        }
        for (row in (o["identities"]?.jsonArray ?: emptyList())) {
            val r = row.jsonObject
            view.identities.add(LogicalIdentity(
                uid = r.str("uid"), kind = r.str("kind"), value = r.str("value"),
                label = r.str("label"), ownership = r.str("ownership"),
                owner_note = r.str("owner_note"), note = r.str("note"),
            ))
        }
        for (row in (o["links"]?.jsonArray ?: emptyList())) {
            val r = row.jsonObject
            view.links.add(LogicalLink(
                uid = r.str("uid"), account_uid = r.str("account_uid"),
                identity_uid = r.str("identity_uid"), relation = r.str("relation"),
            ))
        }
        for (row in (o["categories"]?.jsonArray ?: emptyList())) {
            val r = row.jsonObject
            view.categories.add(LogicalCategory(
                uid = r.str("uid"), name = r.str("name"), sort_order = r.str("sort_order"),
            ))
        }
        for (row in (o["history"]?.jsonArray ?: emptyList())) {
            val r = row.jsonObject
            view.history.add(LogicalHistory(
                uid = r.str("uid"), account_uid = r.str("account_uid"),
                password_fp = r.str("password_fp"),
            ))
        }
        return view
    }
}
