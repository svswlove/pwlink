// 职责：实现 pwgraph 核心加密仓储层，负责 PWV1 容器读写、内存 SQLite 会话管理、账号/身份/绑定/分组排序 CRUD、15 条密码历史、安全删组、原子重加密、修订血缘比对、JSON 导入导出与内存态安全体检。
// 设计初心：零 android.* 依赖并与桌面端 vault_db.py 保持字节级与契约级完全一致，且在写回 PWV1 时严守保留 Windows 端 qsalt/wrap/qver/qenv/boot_lock/last_boot 的跨端互不破坏护栏。
// 数据源与口径：通过 SqlEngine 接口驱动纯内存 SQLite，磁盘文件仅保存 PWV1 整库密文容器。
// 上下游调用关系：下游依赖 VaultCrypto、TotpEngine、PasswordTools；上游被 PwGraphViewModel、SafSyncManager 与跨端互通测试调用。

package com.pwgraph.android.core.storage

import com.pwgraph.android.core.crypto.KeyChangeRules
import com.pwgraph.android.core.crypto.KeyfileCrypto
import com.pwgraph.android.core.crypto.KeyfileException
import com.pwgraph.android.core.crypto.KfEntry
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.crypto.RECOVERY_CODES_FIELD_LABEL
import com.pwgraph.android.core.crypto.RecoveryCodes
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.AccountHealthItem
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.AuditReport
import com.pwgraph.android.core.model.AuditSummary
import com.pwgraph.android.core.model.CredentialUpdateRequest
import com.pwgraph.android.core.model.CredentialUpdateResult
import com.pwgraph.android.core.model.CustomFieldItem
import com.pwgraph.android.core.model.IdentityDraft
import com.pwgraph.android.core.model.IdentityItem
import com.pwgraph.android.core.model.LinkItem
import com.pwgraph.android.core.model.PasswordHistoryItem
import com.pwgraph.android.core.model.PendingQuickAddItem
import com.pwgraph.android.core.model.PlainImportStats
import com.pwgraph.android.core.model.PrivacyMaskConfig
import com.pwgraph.android.core.model.PrivacyMaskFields
import com.pwgraph.android.core.model.ReusedGroup
import com.pwgraph.android.core.model.StoredTotpAccount
import com.pwgraph.android.core.model.TrashItem
import com.pwgraph.android.core.model.VaultPublicStatus
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.core.model.VaultSummaryInfo
import com.pwgraph.android.core.sync.SyncProtocol
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import kotlin.math.roundToInt

/**
 * 换钥匙时发现解不开的密文行。
 *
 * 这类错误必须 Fail-Closed：整批回滚、一行不改，把清单交给上层由用户决定。
 * 静默跳过是最坏的做法——库换成了新钥匙，那几行还带着旧钥匙的密文，从此永久打不开。
 */
class CorruptedVaultRowsException(
    val rows: List<Triple<String, Long, String>>,
) : IllegalStateException("有 ${rows.size} 条已损坏的数据解不开，已取消本次改密")

class VaultRepository(
    private val dbFile: File,
    private val sqlEngine: SqlEngine,
    // 本机标识由库外状态目录提供（绝不存 meta：整库下发会把它覆盖成对方的）
    private val deviceIdProvider: () -> String = { "" },
) {
    private val ioLock = Any()
    private var keyBytes: ByteArray? = null
    private var memSession: SqlSession? = null
    private var headerMeta: MutableMap<String, String> = linkedMapOf()
    private var syncIdentityEnsured: Boolean = false

    private val json = Json { ignoreUnknownKeys = true }

    // 打包 custom_fields_enc 专用：必须把 CustomFieldItem 的默认值（secret=false）也写出来，
    // 才能与桌面端 json.dumps 产出的三键对象保持同一形状。
    private val cfJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    companion object {
        const val MAX_HISTORY_PER_ACCOUNT = 15  // 仅 UI 默认折叠条数；库内不再按此截断
        const val DEFAULT_AUTO_LOCK_MINUTES = 15

        private val NATIVE_EMAIL_HOSTS: List<Pair<List<String>, List<String>>> = listOf(
            listOf("@gmail.com", "@googlemail.com") to listOf("谷歌", "google", "gmail"),
            listOf("@163.com", "@126.com", "@yeah.net") to listOf("网易", "163", "126", "yeah"),
            listOf("@qq.com", "@foxmail.com") to listOf("qq", "腾讯", "foxmail"),
            listOf("@outlook.com", "@hotmail.com", "@live.com") to listOf("outlook", "hotmail", "微软", "microsoft"),
            listOf("@icloud.com") to listOf("icloud", "apple", "苹果"),
        )

        fun isNativeEmailAccount(platform: String, username: String): Boolean {
            val u = username.trim().lowercase()
            val p = platform.trim().lowercase()
            if ('@' !in u || p.isEmpty()) return false
            return NATIVE_EMAIL_HOSTS.any { (domains, keywords) ->
                domains.any { u.endsWith(it) } && keywords.any { it in p }
            }
        }

        fun computeMergedEmailMap(
            accounts: List<AccountSummary>,
            identities: List<IdentityItem>,
        ): Pair<Map<Long, Long>, Map<Long, IdentityItem>> {
            val hostByEmail = HashMap<String, AccountSummary>(accounts.size)
            for (a in accounts) {
                val u = a.username.trim().lowercase()
                if ('@' in u && isNativeEmailAccount(a.platform, u)) {
                    hostByEmail.putIfAbsent(u, a)
                }
            }
            val identToAcc = linkedMapOf<Long, Long>()
            val accToIdent = linkedMapOf<Long, IdentityItem>()
            for (ident in identities) {
                if (ident.kind != "email") continue
                val valLower = ident.value.trim().lowercase()
                if (valLower.isEmpty()) continue
                val host = hostByEmail[valLower]
                if (host != null && !accToIdent.containsKey(host.id)) {
                    identToAcc[ident.id] = host.id
                    accToIdent[host.id] = ident
                }
            }
            return identToAcc to accToIdent
        }

        fun normalizeCategoryInput(raw: String?): String {
            val s = raw?.trim().orEmpty()
            return if (s.isEmpty() || s == "未分类") "" else s
        }

        fun normalizePrivacyMaskConfig(raw: String?, strict: Boolean = false): PrivacyMaskConfig {
            if (raw.isNullOrBlank()) {
                if (strict) throw IllegalArgumentException("隐私遮罩配置格式无效")
                return PrivacyMaskConfig.DEFAULT
            }
            val obj = try {
                Json.parseToJsonElement(raw).jsonObject
            } catch (e: Exception) {
                if (strict) throw IllegalArgumentException("隐私遮罩配置格式无效", e)
                return PrivacyMaskConfig.DEFAULT
            }
            val defaultOn = obj["default_on"]?.jsonPrimitive?.booleanOrNull ?: true
            val fObj = obj["fields"] as? JsonObject
            val fields = PrivacyMaskFields(
                username = fObj?.get("username")?.jsonPrimitive?.booleanOrNull ?: true,
                identities = fObj?.get("identities")?.jsonPrimitive?.booleanOrNull ?: true,
                url = fObj?.get("url")?.jsonPrimitive?.booleanOrNull ?: false,
                platform = fObj?.get("platform")?.jsonPrimitive?.booleanOrNull ?: false,
                category = fObj?.get("category")?.jsonPrimitive?.booleanOrNull ?: false,
            )
            if (!fields.anyEnabled()) {
                if (strict) throw IllegalArgumentException("请至少勾选一项需要遮蔽的内容")
                return PrivacyMaskConfig(defaultOn = defaultOn, fields = PrivacyMaskFields.DEFAULT)
            }
            return PrivacyMaskConfig(defaultOn = defaultOn, fields = fields)
        }

        fun inspectPwv1Bytes(
            raw: ByteArray,
            key: ByteArray? = null,
            password: String? = null,
            sqlEngine: SqlEngine,
        ): Pair<VaultSummaryInfo, ByteArray> {
            val parts = VaultCrypto.parsePwv1Bytes(raw)
            var sqliteBytes: ByteArray? = null
            var matchedKey: ByteArray? = null

            if (key != null) {
                try {
                    sqliteBytes = VaultCrypto.decryptPwv1Payload(key, parts.nonce, parts.ciphertext)
                    matchedKey = key.copyOf()
                } catch (_: Exception) {
                    sqliteBytes = null
                }
            }

            if (sqliteBytes == null && !password.isNullOrEmpty()) {
                val foundKey = VaultCrypto.verifyMasterPasswordForHeader(parts.headerMeta, password)
                if (foundKey != null) {
                    try {
                        sqliteBytes = VaultCrypto.decryptPwv1Payload(foundKey, parts.nonce, parts.ciphertext)
                        matchedKey = foundKey
                    } catch (_: Exception) {
                        foundKey.fill(0)
                        sqliteBytes = null
                    }
                }
            }

            if (sqliteBytes == null || matchedKey == null) {
                throw SecurityException("云端备份密钥不匹配")
            }

            return try {
                sqlEngine.openFromBytes(sqliteBytes).use { tmp ->
                    val tables = tmp.query(
                        "SELECT name FROM sqlite_master WHERE type='table'",
                    ).map { it.getString("name") }.toSet()
                    if (!tables.containsAll(setOf("meta", "accounts", "identities"))) {
                        matchedKey.fill(0)
                        throw IllegalArgumentException("密码库结构不完整")
                    }
                    summarizeSession(tmp) to matchedKey
                }
            } finally {
                sqliteBytes.fill(0)
            }
        }

        private fun summarizeSession(session: SqlSession): VaultSummaryInfo {
            val rev = getMeta(session, "vault_rev")?.toIntOrNull() ?: 0
            val updatedAt = getMeta(session, "vault_updated_at").orEmpty()
            val editId = getMeta(session, "vault_edit_id").orEmpty()
            val histRaw = getMeta(session, "vault_edit_history") ?: "[]"
            val hist = try {
                Json.parseToJsonElement(histRaw).jsonArray
                    .mapNotNull { it.jsonPrimitive.content.takeIf { s -> s.isNotEmpty() } }
            } catch (_: Exception) {
                emptyList()
            }

            val accRows = session.query(
                "SELECT id, platform, username, url, category, note, COALESCE(pinned, 0) AS pinned, updated_at, " +
                    "(password_enc IS NOT NULL) AS hp, (totp_enc IS NOT NULL) AS ht, (custom_fields_enc IS NOT NULL) AS hc " +
                    "FROM accounts ORDER BY id",
            )
            val idRows = session.query(
                "SELECT id, kind, value, label, ownership, owner_note, note, updated_at " +
                    "FROM identities ORDER BY id",
            )
            val lnkRows = session.query(
                "SELECT account_id, identity_id, relation FROM links ORDER BY account_id, identity_id",
            )
            val histCnt = session.queryOne("SELECT COUNT(*) AS c FROM password_history")?.getInt("c") ?: 0
            val hasCatTbl = session.queryOne(
                "SELECT 1 AS ok FROM sqlite_master WHERE type='table' AND name='categories'",
            ) != null
            val catRows = if (hasCatTbl) {
                session.query("SELECT name, sort_order FROM categories ORDER BY sort_order, name")
            } else {
                emptyList()
            }
            val uncatIdx = getMeta(session, "cat_uncat_index").orEmpty()
            val pmCfg = getMeta(session, "privacy_mask_config").orEmpty()

            val digestObj = buildJsonObject {
                put(
                    "a",
                    buildJsonArray {
                        for (r in accRows) {
                            add(
                                buildJsonArray {
                                    add(JsonPrimitive(r.getLong("id")))
                                    add(JsonPrimitive(r.getString("platform")))
                                    add(JsonPrimitive(r.getStringOrNull("username") ?: ""))
                                    add(JsonPrimitive(r.getStringOrNull("url") ?: ""))
                                    add(JsonPrimitive(r.getStringOrNull("category") ?: ""))
                                    add(JsonPrimitive(r.getStringOrNull("note") ?: ""))
                                    add(JsonPrimitive(r.getInt("pinned")))
                                    add(JsonPrimitive(r.getStringOrNull("updated_at") ?: ""))
                                    add(JsonPrimitive(r.getInt("hp")))
                                    add(JsonPrimitive(r.getInt("ht")))
                                    add(JsonPrimitive(r.getInt("hc")))
                                },
                            )
                        }
                    },
                )
                put(
                    "i",
                    buildJsonArray {
                        for (r in idRows) {
                            add(
                                buildJsonArray {
                                    add(JsonPrimitive(r.getLong("id")))
                                    add(JsonPrimitive(r.getString("kind")))
                                    add(JsonPrimitive(r.getString("value")))
                                    add(JsonPrimitive(r.getStringOrNull("label") ?: ""))
                                    add(JsonPrimitive(r.getString("ownership")))
                                    add(JsonPrimitive(r.getStringOrNull("owner_note") ?: ""))
                                    add(JsonPrimitive(r.getStringOrNull("note") ?: ""))
                                    add(JsonPrimitive(r.getStringOrNull("updated_at") ?: ""))
                                },
                            )
                        }
                    },
                )
                put(
                    "l",
                    buildJsonArray {
                        for (r in lnkRows) {
                            add(
                                buildJsonArray {
                                    add(JsonPrimitive(r.getLong("account_id")))
                                    add(JsonPrimitive(r.getLong("identity_id")))
                                    add(JsonPrimitive(r.getString("relation")))
                                },
                            )
                        }
                    },
                )
                put("h", histCnt)
                put(
                    "c",
                    buildJsonArray {
                        for (r in catRows) {
                            add(
                                buildJsonArray {
                                    add(JsonPrimitive(r.getString("name")))
                                    add(JsonPrimitive(r.getInt("sort_order")))
                                },
                            )
                        }
                    },
                )
                put("cu", uncatIdx)
                put("pm", pmCfg)
            }

            return VaultSummaryInfo(
                rev = rev,
                updatedAt = updatedAt,
                editId = editId,
                editHistory = hist,
                accounts = accRows.size,
                identities = idRows.size,
                contentHash = VaultCrypto.sha256Hex(digestObj.toString()),
            )
        }

        private fun getMeta(session: SqlSession, key: String): String? =
            session.queryOne("SELECT value FROM meta WHERE key=?", listOf(key))?.getStringOrNull("value")

        private fun setMeta(session: SqlSession, key: String, value: String) {
            session.execute(
                "INSERT INTO meta(key,value) VALUES(?,?) " +
                    "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                listOf(key, value),
            )
        }

        private fun deleteMeta(session: SqlSession, key: String) {
            session.execute("DELETE FROM meta WHERE key=?", listOf(key))
        }
    }

    fun isUnlocked(): Boolean = synchronized(ioLock) { keyBytes != null && memSession != null }

    /**
     * 仅供测试与排障：在锁内直接跑一段 SQL。
     *
     * 生产代码一律走上面的业务方法；这里单独开口，是为了让「uid / 外键 / 墓碑真的落盘了」
     * 这类断言能直接查库，而不是靠业务方法反推。
     */
    internal fun <T> inspectSession(block: (SqlSession) -> T): T = synchronized(ioLock) {
        syncIdentityEnsured = false
        block(requireSession())
    }

    /** 同步落盘时要拿它解析下发的容器，自己造一个 session 核对摘要。 */
    internal fun sqlEngineRef(): SqlEngine = sqlEngine

    fun currentKeyCopy(): ByteArray? = synchronized(ioLock) { keyBytes?.copyOf() }

    /**
     * 当前库的「钥匙身份」=(salt, key_epoch)。落盘路径前后各取一次，变了就说明换过钥匙。
     * 解锁态读加密区 meta；锁定态只能读明文头里的 salt（key_epoch 不在公开头，按 "1" 兼容）。
     */
    fun currentKeyIdentity(): Pair<String, String> = synchronized(ioLock) { currentKeyIdentityLocked() }

    private fun currentKeyIdentityLocked(): Pair<String, String> {
        val s = memSession
        if (s != null) {
            return getMeta(s, "salt").orEmpty() to (getMeta(s, "key_epoch") ?: "1")
        }
        if (dbFile.exists() && dbFile.length() > 0L) {
            val raw = dbFile.readBytes()
            if (VaultCrypto.isPwv1(raw)) {
                val m = VaultCrypto.parsePwv1Bytes(raw).headerMeta
                return m["salt"].orEmpty() to (m["key_epoch"] ?: "1")
            }
        }
        return headerMeta["salt"].orEmpty() to (headerMeta["key_epoch"] ?: "1")
    }

    private fun buildPublicStatus(
        exists: Boolean,
        isPwv1: Boolean,
        get: (String) -> String?,
    ): VaultPublicStatus {
        val salt = get("salt").orEmpty()
        val check = get("check").orEmpty()
        val qsalt = get("qsalt").orEmpty()
        val fwrap = get("fwrap").orEmpty()
        val pwMode = get("pw_mode")?.trim()?.ifEmpty { "single" } ?: "single"
        val pwGroups = (get("pw_groups")?.toIntOrNull() ?: 4).coerceIn(2, 8)
        return VaultPublicStatus(
            exists = exists,
            initialized = salt.isNotEmpty() && check.isNotEmpty(),
            isPwv1 = isPwv1,
            hasQuick = qsalt.isNotEmpty(),
            hasKeyfile = fwrap.isNotEmpty(),
            pwMode = pwMode,
            pwGroups = pwGroups,
            name = get("name").orEmpty(),
            hintText = get("hint_text").orEmpty(),
            bootLock = get("boot_lock") == "1",
            salt = salt,
            check = check,
            kdfN = VaultCrypto.parseKdfN(get("kdf_n")),
        )
    }

    fun readPublicStatus(): VaultPublicStatus = synchronized(ioLock) {
        if (memSession != null) {
            val s = memSession!!
            return@synchronized buildPublicStatus(
                exists = dbFile.exists() && dbFile.length() > 0,
                isPwv1 = true,
            ) { getMeta(s, it) }
        }

        if (!dbFile.exists() || dbFile.length() == 0L) {
            return@synchronized VaultPublicStatus(
                exists = false,
                initialized = false,
                isPwv1 = false,
                hasQuick = false,
                hasKeyfile = false,
                pwMode = "single",
                pwGroups = 4,
                name = "",
                hintText = "",
                bootLock = false,
                salt = "",
                check = "",
                kdfN = VaultCrypto.SCRYPT_N_STRONG,
            )
        }

        val raw = dbFile.readBytes()
        if (VaultCrypto.isPwv1(raw)) {
            val parts = VaultCrypto.parsePwv1Bytes(raw)
            headerMeta = parts.headerMeta.toMutableMap()
            return@synchronized buildPublicStatus(
                exists = true,
                isPwv1 = true,
            ) { parts.headerMeta[it] }
        }

        if (VaultCrypto.isLegacySqlite(raw)) {
            sqlEngine.openLegacyFile(dbFile.absolutePath).use { con ->
                return@synchronized buildPublicStatus(
                    exists = true,
                    isPwv1 = false,
                ) { getMeta(con, it) }
            }
        }

        throw IllegalArgumentException("密码库文件格式损坏或不受支持")
    }

    fun initNewVault(
        masterPassword: String,
        name: String = "",
        hintText: String = "",
        pwMode: String = "single",
        pwGroups: Int = 4,
    ): ByteArray = synchronized(ioLock) {
        if (dbFile.exists() && dbFile.length() > 0L) {
            throw IllegalStateException("密码库已初始化")
        }
        val cleanMaster = VaultCrypto.normalizePassword(masterPassword.trim())
        if (cleanMaster.length < 8) {
            throw IllegalArgumentException("主密码至少 8 位")
        }
        val salt = Base64.getEncoder().encodeToString(VaultCrypto.randomBytes(16))
        val key = VaultCrypto.deriveKey(cleanMaster, salt, VaultCrypto.SCRYPT_N_STRONG)
        val check = VaultCrypto.encryptField(key, "vault-ok")
            ?: throw IllegalStateException("check encryption failed")

        closeSessionLocked()
        val session = sqlEngine.createEmptySession()
        try {
            ensureSchema(session)
            setMeta(session, "salt", salt)
            setMeta(session, "kdf_n", VaultCrypto.SCRYPT_N_STRONG.toString())
            setMeta(session, "check", check)
            // 当前主钥匙的出生时间：旧备份并排时不输密码就能比对钥匙时间
            setMeta(session, "key_created_at", System.currentTimeMillis().toString())
            if (name.trim().isNotEmpty()) setMeta(session, "name", name.trim())
            val ht = hintText.trim().take(200)
            if (ht.isNotEmpty()) setMeta(session, "hint_text", ht)
            if (pwMode == "words") {
                setMeta(session, "pw_mode", "words")
                setMeta(session, "pw_groups", pwGroups.coerceIn(2, 8).toString())
            } else {
                setMeta(session, "pw_mode", "single")
            }
            bumpRevisionCon(session)
            keyBytes = key.copyOf()
            memSession = session
            flushLocked()
            return key
        } catch (e: Exception) {
            key.fill(0)
            session.close()
            closeSessionLocked()
            throw e
        }
    }

    fun unlockWithMasterPassword(password: String): ByteArray = synchronized(ioLock) {
        val status = readPublicStatus()
        if (!status.exists || !status.initialized) {
            throw IllegalStateException("密码库尚未初始化")
        }
        val header = if (status.isPwv1) {
            VaultCrypto.parsePwv1Bytes(dbFile.readBytes()).headerMeta
        } else {
            mapOf(
                "salt" to status.salt,
                "check" to status.check,
                "kdf_n" to status.kdfN.toString(),
            )
        }
        val key = VaultCrypto.verifyMasterPasswordForHeader(header, password)
            ?: throw SecurityException("主密码不对")
        openVault(key)
        return key
    }

    fun unlockWithKeyfile(keyfileText: String): ByteArray = synchronized(ioLock) {
        val status = readPublicStatus()
        if (!status.exists || !status.initialized) {
            throw IllegalStateException("密码库尚未初始化")
        }
        val header = if (status.isPwv1) {
            VaultCrypto.parsePwv1Bytes(dbFile.readBytes()).headerMeta
        } else {
            sqlEngine.openLegacyFile(dbFile.absolutePath).use { con ->
                mapOf(
                    "fwrap" to (getMeta(con, "fwrap") ?: ""),
                    "kf_entries" to (getMeta(con, "kf_entries") ?: ""),
                    "salt" to (getMeta(con, "salt") ?: ""),
                    "check" to (getMeta(con, "check") ?: ""),
                )
            }
        }
        val (version, raw32) = try {
            KeyfileCrypto.parseKeyfile(keyfileText)
        } catch (e: KeyfileException) {
            // 文件本身坏了和「不是这把钥匙」是两回事，提示要分开，否则用户会一直换 U 盘
            throw SecurityException("密钥文件格式不对")
        }
        try {
            val key = if (version == "v2") {
                // 先算出 derived_pub 在清单里精确匹配，不做盲试：才能把「没登记」和「盒子坏了」分开报
                val entry = KeyfileCrypto.findByPub(header["kf_entries"], raw32)
                    ?: throw SecurityException("该密钥未登记在当前库中（可能已被移除，或属于其他密码库）")
                val box = try {
                    Base64.getDecoder().decode(entry.wrap)
                } catch (e: Exception) {
                    throw SecurityException("密钥文件内容已损坏")
                }
                try {
                    KeyfileCrypto.unsealMasterKey(
                        box, raw32, header["salt"].orEmpty(), header["check"].orEmpty()
                    )
                } catch (e: KeyfileException) {
                    throw SecurityException("这把密钥打不开当前库（库已换过主密码，或该文件已作废）")
                }
            } else {
                // 旧版 v1：对称包裹，行为与以前完全一致，不因新版上线而改变
                if (header["fwrap"].isNullOrEmpty()) {
                    throw IllegalStateException("当前库尚未启用旧版救援密钥")
                }
                VaultCrypto.verifyKeyfileForHeader(header, Base64.getEncoder().encodeToString(raw32))
                    ?: throw SecurityException("救援密钥不对或已作废")
            }
            openVault(key)
            return key
        } finally {
            // 私钥就是这把 U 盘的全部秘密：解完立即抹掉，不管成功还是失败都不留给 GC
            raw32.fill(0)
        }
    }

    fun openVault(key: ByteArray): Boolean = synchronized(ioLock) {
        val cur = keyBytes
        if (memSession != null && cur != null && VaultCrypto.constantTimeEquals(cur, key)) {
            return@synchronized false
        }
        closeSessionLocked()

        if (!dbFile.exists() || dbFile.length() == 0L) {
            val session = sqlEngine.createEmptySession()
            try {
                ensureSchema(session)
                for ((mk, mv) in headerMeta) {
                    if (mk in VaultCrypto.PUBLIC_HEADER_META_KEYS) {
                        setMeta(session, mk, mv)
                    }
                }
                keyBytes = key.copyOf()
                memSession = session
                flushLocked()
                return@synchronized false
            } catch (e: Exception) {
                session.close()
                closeSessionLocked()
                throw e
            }
        }

        val raw = dbFile.readBytes()
        if (VaultCrypto.isPwv1(raw)) {
            val parts = VaultCrypto.parsePwv1Bytes(raw)
            val sqliteBytes = VaultCrypto.decryptPwv1Payload(key, parts.nonce, parts.ciphertext)
            val needsHeaderScrub = parts.headerMeta.keys.any { it !in VaultCrypto.PUBLIC_HEADER_META_KEYS }
            val session = try {
                sqlEngine.openFromBytes(sqliteBytes)
            } finally {
                sqliteBytes.fill(0)
            }
            try {
                ensureSchema(session)
                val pubHeader = mountPwv1Con(session, parts.headerMeta)
                keyBytes = key.copyOf()
                memSession = session
                headerMeta = pubHeader.toMutableMap()
                // 解锁后两阶段自愈：先用当前钥匙重封过期密封盒，再把明文头对齐加密区。
                // 旧版客户端不认识 kf_entries，可能把它从明文头抹掉、也可能改了密码却没重封；
                // 加密区的公钥清单还在，手里又有当前主钥匙，当场重封就能救活，不用插 U 盘。
                val healed = healKfLocked(parts.headerMeta)
                if (needsHeaderScrub || healed) {
                    flushLocked()
                }
                return@synchronized false
            } catch (e: Exception) {
                session.close()
                closeSessionLocked()
                throw e
            }
        }

        if (VaultCrypto.isLegacySqlite(raw)) {
            val session = sqlEngine.openLegacyFile(dbFile.absolutePath)
            try {
                ensureSchema(session)
                session.execute("DELETE FROM meta WHERE key IN ('hint', 'hint_positions')")
                val expAcc = session.queryOne("SELECT COUNT(*) AS c FROM accounts")?.getInt("c") ?: 0
                val expId = session.queryOne("SELECT COUNT(*) AS c FROM identities")?.getInt("c") ?: 0
                val pubHeader = extractHeaderMeta(session)
                val blob = VaultCrypto.buildPwv1Bytes(pubHeader, session.serializeBytes(), key)
                verifyPwv1Roundtrip(blob, key, expAcc, expId)
                atomicWriteBytes(blob)
                keyBytes = key.copyOf()
                memSession = session
                headerMeta = pubHeader.toMutableMap()
                secureUnlink(File(dbFile.absolutePath + "-wal"))
                secureUnlink(File(dbFile.absolutePath + "-shm"))
                return@synchronized true
            } catch (e: Exception) {
                session.close()
                closeSessionLocked()
                throw e
            }
        }

        throw IllegalArgumentException("密码库文件格式损坏或不受支持")
    }

    fun closeVault() = synchronized(ioLock) {
        closeSessionLocked()
    }

    private fun closeSessionLocked() {
        try {
            memSession?.close()
        } catch (_: Exception) {
        }
        memSession = null
        syncIdentityEnsured = false
        keyBytes?.fill(0)
        keyBytes = null
    }

    fun backupPwv1Bytes(): ByteArray = synchronized(ioLock) {
        val s = memSession
        val k = keyBytes
        if (s != null && k != null) {
            val hdr = extractHeaderMeta(s)
            return@synchronized VaultCrypto.buildPwv1Bytes(hdr, s.serializeBytes(), k)
        }
        if (dbFile.exists()) {
            return@synchronized dbFile.readBytes()
        }
        throw IllegalStateException("密码库不存在")
    }

    /**
     * 用另一份 PWV1 容器整包替换本机库（冷备回滚、同步落盘）。
     * 返回true 表示 salt/key_epoch 变了——调用方据此失效旧的生物识别/PIN 绑定：
     * Keystore 里包的还是旧 master_key，验过指纹也解不开新库。
     */
    fun replaceWithPwv1Bytes(raw: ByteArray, key: ByteArray): Boolean = synchronized(ioLock) {
        val before = currentKeyIdentityLocked()
        val parts = VaultCrypto.parsePwv1Bytes(raw)
        val sqliteBytes = VaultCrypto.decryptPwv1Payload(key, parts.nonce, parts.ciphertext)
        val needsHeaderScrub = parts.headerMeta.keys.any { it !in VaultCrypto.PUBLIC_HEADER_META_KEYS }
        val newSession = try {
            sqlEngine.openFromBytes(sqliteBytes)
        } finally {
            sqliteBytes.fill(0)
        }
        try {
            syncIdentityEnsured = false
            ensureSchema(newSession)
            val pubHeader = mountPwv1Con(newSession, parts.headerMeta)
            val outBlob = if (needsHeaderScrub) {
                newSession.execute("DELETE FROM meta WHERE key IN ('hint', 'hint_positions')")
                VaultCrypto.buildPwv1Bytes(extractHeaderMeta(newSession), newSession.serializeBytes(), key)
            } else {
                raw
            }
            atomicWriteBytes(outBlob)
            closeSessionLocked()
            memSession = newSession
            keyBytes = key.copyOf()
            headerMeta = pubHeader.toMutableMap()
            val after = currentKeyIdentityLocked()
            KeyChangeRules.keyIdentityChanged(before.first, before.second, after.first, after.second)
        } catch (e: Exception) {
            newSession.close()
            throw e
        }
    }

    fun inspectLocalSummary(): VaultSummaryInfo = synchronized(ioLock) {
        val s = requireSession()
        summarizeSession(s)
    }

    fun ensureRevision() = synchronized(ioLock) {
        val s = requireSession()
        val curId = getMeta(s, "vault_edit_id").orEmpty()
        val curRev = getMeta(s, "vault_rev")?.toIntOrNull() ?: 0
        if (curId.isEmpty() || curRev <= 0) {
            withWriteTransaction(s) {
                bumpRevisionCon(s)
            }
        }
    }

    fun getAutoLockMinutes(): Int = synchronized(ioLock) {
        val s = memSession ?: return@synchronized DEFAULT_AUTO_LOCK_MINUTES
        val raw = getMeta(s, "auto_lock_minutes")?.toIntOrNull() ?: DEFAULT_AUTO_LOCK_MINUTES
        raw.coerceIn(0, 240)
    }

    fun getPreferences(): Map<String, String> = synchronized(ioLock) {
        val s = requireSession()
        mapOf(
            "name" to getMeta(s, "name").orEmpty(),
            "auto_lock_minutes" to getAutoLockMinutes().toString(),
            "boot_lock" to (if (getMeta(s, "boot_lock") == "1") "1" else "0"),
            "hint_text" to getMeta(s, "hint_text").orEmpty(),
            "pw_mode" to (getMeta(s, "pw_mode") ?: "single"),
            "pw_groups" to (getMeta(s, "pw_groups") ?: "4"),
            "has_keyfile" to (if (!getMeta(s, "fwrap").isNullOrEmpty()) "1" else "0"),
            // 密钥文件生成时间（毫秒字符串），设置页用来告诉用户 U 盘里那份是哪一版
            "keyfile_created_at" to getMeta(s, "fwrap_created_at").orEmpty(),
            // 当前主钥匙的出生时间（毫秒字符串），与密钥文件生成时间对照看
            "key_created_at" to getMeta(s, "key_created_at").orEmpty(),
            // 密钥文件包的是哪一代钥匙；与当前世代不同 = 它打不开现在的库，只对旧备份有效
            "keyfile_stale" to (if (isKeyfileStaleCon(s)) "1" else "0"),
        )
    }

    /** 已登记的救援密钥（含备注名，仅解锁态可读）；界面只展示，增删一律回电脑端。 */
    fun listKfEntries(): List<KfEntry> = synchronized(ioLock) {
        KeyfileCrypto.parseEntries(getMeta(requireSession(), "kf_entries"))
    }

    /** 密钥文件是否已落后于当前世代：它有 fwrap、且包裹的世代号与 key_epoch 不一致。 */
    private fun isKeyfileStaleCon(s: SqlSession): Boolean {
        if (getMeta(s, "fwrap").isNullOrEmpty()) return false
        val fwrapEpoch = getMeta(s, "fwrap_key_epoch").orEmpty().trim()
        val keyEpoch = getMeta(s, "key_epoch").orEmpty().trim()
        return fwrapEpoch.isNotEmpty() && keyEpoch.isNotEmpty() && fwrapEpoch != keyEpoch
    }

    fun updatePreferences(
        name: String? = null,
        autoLockMinutes: Int? = null,
        hintText: String? = null,
        pwMode: String? = null,
        pwGroups: Int? = null,
        privacyMaskConfig: PrivacyMaskConfig? = null,
    ) = synchronized(ioLock) {
        val s = requireSession()
        withWriteTransaction(s) {
            var bumped = false
            if (name != null) setMeta(s, "name", name.trim())
            if (autoLockMinutes != null) {
                setMeta(s, "auto_lock_minutes", autoLockMinutes.coerceIn(0, 240).toString())
            }
            if (hintText != null) {
                setMeta(s, "hint_text", hintText.trim().take(200))
            }
            if (pwMode != null) {
                val m = if (pwMode == "words") "words" else "single"
                setMeta(s, "pw_mode", m)
                if (m == "words" && pwGroups != null) {
                    setMeta(s, "pw_groups", pwGroups.coerceIn(2, 8).toString())
                }
            }
            if (privacyMaskConfig != null) {
                if (!privacyMaskConfig.fields.anyEnabled()) {
                    throw IllegalArgumentException("请至少勾选一项需要遮蔽的内容")
                }
                val encoded = encodePrivacyMaskConfig(privacyMaskConfig)
                val old = getMeta(s, "privacy_mask_config").orEmpty()
                if (old != encoded) {
                    setMeta(s, "privacy_mask_config", encoded)
                    bumpRevisionCon(s)
                    bumped = true
                }
            }
            if (!bumped && (name != null || hintText != null || pwMode != null)) {
                // Header preference changes still flush PWV1
            }
        }
    }

    fun createAndSaveKeyfile(): String = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val (kfB64, fwrap) = VaultCrypto.createKeyfileWrap(k)
        withWriteTransaction(s) {
            setMeta(s, "fwrap", fwrap)
            // 新密钥文件直接包当前钥匙：记下它包的是哪一代（老库没有世代号时按第一代算）
            setMeta(s, "fwrap_key_epoch", getMeta(s, "key_epoch").orEmpty().ifEmpty { "1" })
            // 生成时间给用户比对 U 盘里那份是不是同一版；属于界面信息，只存加密区
            setMeta(s, "fwrap_created_at", System.currentTimeMillis().toString())
        }
        kfB64
    }

    /**
     * 密钥文件名带生成时间（本地时间）：多个旧备份并排时不打开也能分辨，与桌面端同名规则一致。
     * 手机端不提供生成入口（救援统一走电脑端），这里供导入/导出与将来入口复用同一套命名。
     */
    fun keyfileFileName(nowMillis: Long = System.currentTimeMillis()): String {
        val stamp = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm"))
        return "pwgraph-key-$stamp.key"
    }

    fun disableKeyfile() = synchronized(ioLock) {
        val s = requireSession()
        withWriteTransaction(s) {
            deleteMeta(s, "fwrap")
            // 主动停用密钥文件：生成时间与世代号一并清掉，不留半截状态
            deleteMeta(s, "fwrap_created_at")
            deleteMeta(s, "fwrap_key_epoch")
        }
    }

    fun changeMasterPassword(
        oldPassword: String,
        newPassword: String,
        hintText: String? = null,
        pwMode: String? = null,
        pwGroups: Int? = null,
        /**
         * 换钥匙成功、新库已落盘之后的联动口（必填，故意不给默认值）：
         * 漏传一次就会让库外配对密钥继续包在旧钥匙下，下次同步必报「配对密钥解不开」。
         * 仓储层不依赖 AndroidSyncState，所以用回调把旧/新主钥匙的副本交给持有两者的上层。
         * 返回 false 表示旧封装已解不开，由调用方清理并提示重新扫码。
         */
        onKeyChanged: (oldKey: ByteArray, newKey: ByteArray) -> Boolean,
    ): Int = synchronized(ioLock) {
        val s = requireSession()
        val curKey = requireKey()
        val header = extractHeaderMeta(s)
        val verified = VaultCrypto.verifyMasterPasswordForHeader(header, oldPassword)
            ?: throw SecurityException("原主密码不对")
        val sameKey = VaultCrypto.constantTimeEquals(verified, curKey)
        verified.fill(0)
        if (!sameKey) {
            throw SecurityException("原主密码不对")
        }
        val cleanNew = VaultCrypto.normalizePassword(newPassword.trim())
        if (cleanNew.length < 8) {
            throw IllegalArgumentException("新主密码至少 8 位")
        }
        val newSalt = Base64.getEncoder().encodeToString(VaultCrypto.randomBytes(16))
        val newKey = VaultCrypto.deriveKey(cleanNew, newSalt, VaultCrypto.SCRYPT_N_STRONG)
        val newCheck = VaultCrypto.encryptField(newKey, "vault-ok")
            ?: throw IllegalStateException("check encryption failed")

        val metaUpdates = linkedMapOf(
            "salt" to newSalt,
            "kdf_n" to VaultCrypto.SCRYPT_N_STRONG.toString(),
            "check" to newCheck,
        )
        if (hintText != null) {
            metaUpdates["hint_text"] = hintText.trim().take(200)
        }
        if (pwMode != null) {
            val m = if (pwMode == "words") "words" else "single"
            metaUpdates["pw_mode"] = m
            if (m == "words") {
                metaUpdates["pw_groups"] = (pwGroups ?: 4).coerceIn(2, 8).toString()
            }
        }
        // 主密码切换后旧的 Windows quick wrap 绑定旧主密钥，必须同步清除；
        // 但救援密钥不删：密钥文件保留在原位，只把它的世代号落在旧一代，
        // 界面上会写明「它打不开现在的库，只能开那一代之前的旧备份」。
        // reencrypt 会就地抹掉旧钥匙，先留一份副本给回调去解旧封装。
        val prevKeyCopy = curKey.copyOf()
        try {
            val changed = reencryptAllInternal(
                s = s,
                oldKey = curKey,
                newKey = newKey,
                metaUpdates = metaUpdates,
                deleteMetaKeys = listOf("qsalt", "wrap", "qver", "qenv", "hint", "hint_positions"),
            )
            // 顺序：新库已经落盘（reencrypt 内部 flush）之后才重封库外配对密钥。
            // 注意不能直接传 newKey：reencrypt 在 finally 里已经把它零化了，真钥匙在 keyBytes。
            val rotatedKey = requireKey().copyOf()
            try {
                notifyKeyRotated(prevKeyCopy, rotatedKey, onKeyChanged)
            } finally {
                rotatedKey.fill(0)
            }
            return@synchronized changed
        } finally {
            prevKeyCopy.fill(0)
        }
    }

    fun resetMasterByKeyfile(
        keyfileB64: String,
        newMasterPassword: String,
        /** 与 changeMasterPassword 同一个必填联动口：漏传就会留下解不开的配对密钥，交给编译器拦。 */
        onKeyChanged: (oldKey: ByteArray, newKey: ByteArray) -> Boolean,
    ): Int = synchronized(ioLock) {
        if (keyfileB64.trim().startsWith(KeyfileCrypto.KEYFILE_V2_PREFIX)) {
            throw UnsupportedOperationException(
                "这是新版救援密钥：手机端可以用它直接解锁，重置主密码请到电脑端操作。"
            )
        }
        val cleanNew = VaultCrypto.normalizePassword(newMasterPassword.trim())
        if (cleanNew.length < 8) {
            throw IllegalArgumentException("新主密码至少 8 位")
        }
        val kfBytes = try {
            Base64.getDecoder().decode(keyfileB64.trim())
        } catch (_: Exception) {
            throw SecurityException("救援密钥不对或已作废")
        }
        if (kfBytes.size != VaultCrypto.KEY_LEN) {
            kfBytes.fill(0)
            throw SecurityException("救援密钥不对或已作废")
        }
        val oldKey = try {
            unlockWithKeyfile(keyfileB64)
        } catch (e: Exception) {
            kfBytes.fill(0)
            throw e
        }
        try {
            val s = requireSession()
            val newSalt = Base64.getEncoder().encodeToString(VaultCrypto.randomBytes(16))
            val newKey = VaultCrypto.deriveKey(cleanNew, newSalt, VaultCrypto.SCRYPT_N_STRONG)
            val newCheck = VaultCrypto.encryptField(newKey, "vault-ok")
                ?: run {
                    newKey.fill(0)
                    throw IllegalStateException("check encryption failed")
                }
            val metaUpdates = linkedMapOf(
                "salt" to newSalt,
                "kdf_n" to VaultCrypto.SCRYPT_N_STRONG.toString(),
                "check" to newCheck,
                "fwrap" to (VaultCrypto.encryptField(kfBytes, Base64.getEncoder().encodeToString(newKey))
                    ?: run {
                        newKey.fill(0)
                        throw IllegalStateException("fwrap encryption failed")
                    }),
            )
            val changed = reencryptAllInternal(
                s = s,
                oldKey = oldKey,
                newKey = newKey,
                metaUpdates = metaUpdates,
                deleteMetaKeys = listOf("qsalt", "wrap", "qver", "qenv", "hint", "hint_positions"),
            )
            val rotatedKey = requireKey().copyOf()
            try {
                notifyKeyRotated(oldKey, rotatedKey, onKeyChanged)
            } finally {
                rotatedKey.fill(0)
            }
            return@synchronized changed
        } finally {
            kfBytes.fill(0)
            oldKey.fill(0)
        }
    }

    /**
     * 换钥匙成功后的统一联动口。仓储层不依赖 AndroidSyncState：只把旧/新主钥匙副本交给上层。
     * 回调抛错一律当「旧封装解不开」处理（返回 false），不能让收尾失败把整次改密报成失败。
     */
    private fun notifyKeyRotated(
        oldKey: ByteArray,
        newKey: ByteArray,
        onKeyChanged: (ByteArray, ByteArray) -> Boolean,
    ): Boolean {
        val newCopy = newKey.copyOf()
        return try {
            onKeyChanged(oldKey, newCopy)
        } catch (_: Exception) {
            false
        } finally {
            newCopy.fill(0)
        }
    }

    // internal 而非 private：跨世代换钥匙（同步采纳对方那一代）走的就是这条路径，
    // 单测需要直接打它来验证密钥文件世代号规则，不另开旁路。
    internal fun reencryptAllInternal(
        s: SqlSession,
        oldKey: ByteArray,
        newKey: ByteArray,
        metaUpdates: Map<String, String>,
        deleteMetaKeys: List<String>,
    ): Int {
        val prevKey = oldKey.copyOf()
        var restoredPrevKey = false
        try {
            val accRows = s.query("SELECT id, password_enc, totp_enc, custom_fields_enc FROM accounts")
            val histRows = s.query("SELECT id, password_enc FROM password_history")

            data class AccEncUpdate(val id: Long, val pw: String?, val totp: String?, val cf: String?)
            val accUpdates = ArrayList<AccEncUpdate>()
            var changed = 0
            val corrupted = ArrayList<Triple<String, Long, String>>()

            for (r in accRows) {
                val id = r.getLong("id")
                val pwEnc = r.getStringOrNull("password_enc")
                val totpEnc = r.getStringOrNull("totp_enc")
                val cfEnc = r.getStringOrNull("custom_fields_enc")
                var newPw = pwEnc
                var newTotp = totpEnc
                var newCf = cfEnc
                var touched = false
                try {
                    if (!pwEnc.isNullOrEmpty()) {
                        val plain = VaultCrypto.decryptField(oldKey, pwEnc)
                        newPw = VaultCrypto.encryptField(newKey, plain)
                        changed++
                        touched = true
                    }
                    if (!totpEnc.isNullOrEmpty()) {
                        val plain = VaultCrypto.decryptField(oldKey, totpEnc)
                        newTotp = VaultCrypto.encryptField(newKey, plain)
                        touched = true
                    }
                    if (!cfEnc.isNullOrEmpty()) {
                        val plain = VaultCrypto.decryptField(oldKey, cfEnc)
                        newCf = VaultCrypto.encryptField(newKey, plain)
                        touched = true
                    }
                    if (touched) {
                        accUpdates.add(AccEncUpdate(id, newPw, newTotp, newCf))
                    }
                } catch (_: Exception) {
                    corrupted.add(Triple("accounts", id, "账号密文解不开"))
                }
            }

            val histUpdates = ArrayList<Pair<Long, String>>()
            for (r in histRows) {
                val hid = r.getLong("id")
                val pwEnc = r.getStringOrNull("password_enc") ?: continue
                try {
                    val plain = VaultCrypto.decryptField(oldKey, pwEnc)
                    val reEnc = VaultCrypto.encryptField(newKey, plain)
                    if (reEnc != null) histUpdates.add(hid to reEnc)
                } catch (_: Exception) {
                    // 解不开就是不参与重封，但绝不能默默放过：整批会因它而取消
                    corrupted.add(Triple("password_history", hid, "历史密码密文解不开"))
                }
            }

            // 附件与回收站快照里的密文同样要跟着换钥匙：漏了它们，换完主密码后附件打不开、
            // 回收站恢复出来的密码/2FA/自定义字段全是解不开的旧密文（数据看似还在，其实已废）。
            val attachUpdates = ArrayList<Pair<Long, ByteArray>>()
            for (r in s.query("SELECT id, data_enc FROM attachments")) {
                val atid = r.getLong("id")
                val blob = r.getBlob("data_enc")
                // 合法密文至少是 12 字节 nonce + 16 字节认证标签；不足的肯定是坏数据
                if (blob == null || blob.size < 28) {
                    corrupted.add(Triple("attachments", atid, "附件密文长度不对"))
                    continue
                }
                try {
                    val plain = VaultCrypto.decryptAesGcm(
                        oldKey,
                        blob.copyOfRange(0, 12),
                        blob.copyOfRange(12, blob.size),
                        ATTACH_AAD,
                    )
                    try {
                        val (nonce, ct) = VaultCrypto.encryptAesGcm(newKey, plain, ATTACH_AAD)
                        val out = ByteArray(nonce.size + ct.size)
                        System.arraycopy(nonce, 0, out, 0, nonce.size)
                        System.arraycopy(ct, 0, out, nonce.size, ct.size)
                        attachUpdates.add(atid to out)
                    } finally {
                        plain.fill(0)
                    }
                } catch (_: Exception) {
                    corrupted.add(Triple("attachments", atid, "附件密文解不开"))
                }
            }

            val trashUpdates = ArrayList<Pair<Long, String>>()
            for (r in s.query("SELECT id, payload FROM trash")) {
                val tid = r.getLong("id")
                try {
                    val flag = booleanArrayOf(false)
                    val next = rekeyEncFields(
                        trashJson.parseToJsonElement(r.getString("payload")),
                        oldKey,
                        newKey,
                        flag,
                    )
                    if (flag[0]) trashUpdates.add(tid to next.toString())
                } catch (_: Exception) {
                    corrupted.add(Triple("trash", tid, "回收站快照里的密文解不开"))
                }
            }

            // 关键一步：只要有一行解不开，整批取消，库里一行也不改。
            // 否则旧密钥随新密钥落盘而销毁，那几行就永久变成死密文，而用户还以为改密成功了。
            if (corrupted.isNotEmpty()) {
                throw CorruptedVaultRowsException(corrupted)
            }

            s.beginTransaction()
            try {
                for (u in accUpdates) {
                    s.execute(
                        "UPDATE accounts SET password_enc=?, totp_enc=?, custom_fields_enc=? WHERE id=?",
                        listOf(u.pw, u.totp, u.cf, u.id),
                    )
                }
                for ((hid, enc) in histUpdates) {
                    s.execute("UPDATE password_history SET password_enc=? WHERE id=?", listOf(enc, hid))
                }
                for ((atid, blob) in attachUpdates) {
                    s.execute("UPDATE attachments SET data_enc=? WHERE id=?", listOf(blob, atid))
                }
                for ((tid, payload) in trashUpdates) {
                    s.execute("UPDATE trash SET payload=? WHERE id=?", listOf(payload, tid))
                }
                for ((k, v) in metaUpdates) {
                    setMeta(s, k, v)
                }
                for (dk in deleteMetaKeys) {
                    deleteMeta(s, dk)
                }
                // 换钥匙后救援密钥必须跟着重封：密封盒是拿当前主钥匙 + salt/check 做的，
                // 不重封的话，用户改完密码、同步前又忘了密码，U 盘里那份就成了废纸。
                // 重封只需要公钥和当前主钥匙，不靠 U 盘到场。
                val kfEntries = KeyfileCrypto.parseEntries(getMeta(s, "kf_entries"))
                val newSalt = metaUpdates["salt"] ?: getMeta(s, "salt").orEmpty()
                val newCheck = metaUpdates["check"] ?: getMeta(s, "check").orEmpty()
                if (kfEntries.isEmpty()) {
                    // 清单被清空：三个配套键一起删，别在库和明文头里留空数组与孤儿标记
                    for (orphan in listOf("kf_entries", "kf_sealed_salt", "kf_sealed_check")) {
                        deleteMeta(s, orphan)
                    }
                } else {
                    val resealed = ArrayList<KfEntry>(kfEntries.size)
                    for (entry in kfEntries) {
                        val pub = Base64.getDecoder().decode(entry.pub)
                        val box = KeyfileCrypto.sealMasterKey(newKey, pub, newSalt, newCheck)
                        resealed.add(entry.copy(wrap = Base64.getEncoder().encodeToString(box)))
                    }
                    setMeta(s, "kf_entries", KeyfileCrypto.serializeEntries(resealed))
                    setMeta(s, "kf_sealed_salt", newSalt)
                    setMeta(s, "kf_sealed_check", newCheck)
                }
                // 密钥文件世代号规则（与桌面端 vault_db.py reencrypt_all 同一套）：
                // 库不记历史、密钥文件不删，只用世代号标出它包的是哪一代钥匙。
                //   1. 本次要删 fwrap（停用）：时间与世代号一并清掉；
                //   2. 本次 meta 带 fwrap（重包了密钥文件）：它包的就是新钥匙，写新的世代号；
                //   3. 其余情况（换钥匙但没重包）：什么都不动，让 fwrap_key_epoch 自然落后于 key_epoch。
                // 主密码/密钥重加密 = 库进入新的一代：世代号递增、换新 key_id。
                // vault_id 不变——同一个库换了密码，仍然是同一个库。
                // 不推世代的话，两端各改一次密码后会“同代不同钥匙”，同步时会被当成同代合并而算错。
                val epoch = getMeta(s, "key_epoch")?.toIntOrNull() ?: 1
                val nextEpoch = (epoch + 1).toString()
                if (deleteMetaKeys.contains("fwrap")) {
                    deleteMeta(s, "fwrap_created_at")
                    deleteMeta(s, "fwrap_key_epoch")
                } else if ("fwrap" in metaUpdates) {
                    setMeta(s, "fwrap_key_epoch", nextEpoch)
                }
                setMeta(s, "key_epoch", nextEpoch)
                setMeta(s, "key_id", SyncProtocol.newUid())
                // 换钥匙同时刷新它的出生时间：旧备份靠这个时间对新旧，找对 U 盘密钥。
                setMeta(s, "key_created_at", System.currentTimeMillis().toString())
                bumpRevisionCon(s)
                s.setTransactionSuccessful()
            } finally {
                s.endTransaction()
            }
            keyBytes?.fill(0)
            keyBytes = newKey.copyOf()
            flushLocked()
            return changed
        } catch (e: Exception) {
            keyBytes?.fill(0)
            keyBytes = prevKey
            restoredPrevKey = true
            throw e
        } finally {
            if (!restoredPrevKey) prevKey.fill(0)
            newKey.fill(0)
        }
    }

    fun commitPending(items: List<PendingQuickAddItem>): Int = synchronized(ioLock) {
        if (items.isEmpty()) return@synchronized 0
        val s = requireSession()
        val k = requireKey()
        val today = todayIso()
        val now = nowIso()
        var count = 0
        withWriteTransaction(s) {
            materializeCategoriesCon(s, now)
            for (item in items) {
                val platform = item.platform.trim()
                if (platform.isEmpty()) continue
                val pwEnc = if (item.password.isNotEmpty()) VaultCrypto.encryptField(k, item.password) else null
                val cat = normalizeCategoryInput(item.category)
                if (cat.isNotEmpty()) ensureCategoryExistsCon(s, cat, now)
                val aid = s.insert(
                    "INSERT INTO accounts(platform,username,url,category,note,password_enc,created_at,updated_at) " +
                        "VALUES(?,?,?,?,?,?,?,?)",
                    listOf(
                        platform,
                        item.username.trim(),
                        item.url.trim(),
                        cat,
                        item.note.trim(),
                        pwEnc,
                        item.createdAt.ifEmpty { today },
                        now,
                    ),
                )
                val unameLower = item.username.trim().lowercase()
                val isHost = isNativeEmailAccount(platform, unameLower)
                for ((kind, rawVal) in listOf("phone" to item.phone, "email" to item.email)) {
                    val v = rawVal.trim()
                    if (v.isEmpty()) continue
                    if (kind == "email" && isHost && v.lowercase() == unameLower) continue
                    val existing = s.queryOne(
                        "SELECT id FROM identities WHERE kind=? AND lower(value)=lower(?)",
                        listOf(kind, v),
                    )
                    val iid = existing?.getLong("id") ?: s.insert(
                        "INSERT INTO identities(kind,value,ownership,created_at,updated_at) VALUES(?,?,?,?,?)",
                        listOf(kind, v, "self", today, now),
                    )
                    s.execute(
                        "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                        listOf(aid, iid, "bound"),
                    )
                }
                count++
            }
            if (count > 0) bumpRevisionCon(s)
        }
        count
    }

    fun saveAccount(draft: AccountDraft): Long = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val platform = draft.platform.trim()
        if (platform.isEmpty()) throw IllegalArgumentException("平台名不能为空")
        val username = draft.username.trim()
        val url = draft.url.trim()
        val category = normalizeCategoryInput(draft.category)
        val note = draft.note.trim()
        val today = todayIso()
        val now = nowIso()

        var totpEnc: String? = null
        if (draft.totpSupplied) {
            val rawTotp = draft.totpSecret?.trim().orEmpty()
            if (rawTotp.isNotEmpty()) {
                TotpEngine.parseTotpSecret(rawTotp)
                totpEnc = VaultCrypto.encryptField(k, rawTotp)
            }
        }

        var normalCf: List<CustomFieldItem> = emptyList()
        if (draft.customFieldsSupplied) {
            normalCf = (draft.customFields ?: emptyList()).mapNotNull { item ->
                val lbl = item.label.trim()
                val v = item.value.trim()
                // 防止普通自定义字段误占或伪造备用验证码保留名
                if (lbl == RECOVERY_CODES_FIELD_LABEL) null
                else if (lbl.isEmpty() && v.isEmpty()) null
                else CustomFieldItem(label = lbl.ifEmpty { "字段" }, value = v, secret = item.secret)
            }
        }
        val cleanedRc: List<String> = if (draft.recoveryCodesSupplied) {
            RecoveryCodes.normalizeList(draft.recoveryCodes.orEmpty())
        } else {
            emptyList()
        }

        var aid = draft.id
        withWriteTransaction(s) {
            materializeCategoriesCon(s, now)
            if (category.isNotEmpty()) ensureCategoryExistsCon(s, category, now)
            val oldEnc: String?
            val oldCfEnc: String?
            if (aid != null && aid > 0L) {
                val existing = s.queryOne(
                    "SELECT id, password_enc, custom_fields_enc FROM accounts WHERE id=?",
                    listOf(aid),
                ) ?: throw NoSuchElementException("账号不存在")
                s.execute(
                    "UPDATE accounts SET platform=?,username=?,url=?,category=?,note=?,pinned=?,updated_at=? WHERE id=?",
                    listOf(platform, username, url, category, note, if (draft.pinned) 1 else 0, now, aid),
                )
                oldEnc = existing.getStringOrNull("password_enc")
                oldCfEnc = existing.getStringOrNull("custom_fields_enc")
            } else {
                aid = s.insert(
                    "INSERT INTO accounts(platform,username,url,category,note,password_enc,pinned,created_at,updated_at) " +
                        "VALUES(?,?,?,?,?,?,?,?,?)",
                    listOf(platform, username, url, category, note, null, if (draft.pinned) 1 else 0, today, now),
                )
                oldEnc = null
                oldCfEnc = null
            }

            val targetId = aid!!
            if (draft.clearPassword) {
                if (draft.recordPasswordHistory) recordPasswordHistory(s, targetId, oldEnc)
                s.execute("UPDATE accounts SET password_enc=NULL, updated_at=? WHERE id=?", listOf(now, targetId))
            } else {
                val newPw = draft.password
                if (!newPw.isNullOrEmpty() && newPw != "\u2022".repeat(8)) {
                    val sameAsOld = if (!oldEnc.isNullOrEmpty()) {
                        try {
                            VaultCrypto.decryptField(k, oldEnc) == newPw
                        } catch (_: Exception) {
                            false
                        }
                    } else {
                        false
                    }
                    if (!sameAsOld) {
                        if (draft.recordPasswordHistory) recordPasswordHistory(s, targetId, oldEnc)
                        s.execute(
                            "UPDATE accounts SET password_enc=?, updated_at=? WHERE id=?",
                            listOf(VaultCrypto.encryptField(k, newPw), now, targetId),
                        )
                    }
                }
            }

            if (draft.totpSupplied) {
                s.execute("UPDATE accounts SET totp_enc=?, updated_at=? WHERE id=?", listOf(totpEnc, now, targetId))
            }
            if (draft.customFieldsSupplied || draft.recoveryCodesSupplied) {
                // 普通字段与备用码共用一列：各自按 supplied 标志覆盖，未提供的部分保持库里原值
                val (curNormal, curRc) = splitCustomFieldsEnc(k, oldCfEnc, ignoreErrors = true)
                val finalNormal = if (draft.customFieldsSupplied) normalCf else curNormal
                val finalRc = if (draft.recoveryCodesSupplied) cleanedRc else curRc
                val finalCfEnc = packCustomFieldsEnc(k, finalNormal, finalRc)
                s.execute(
                    "UPDATE accounts SET custom_fields_enc=?, updated_at=? WHERE id=?",
                    listOf(finalCfEnc, now, targetId),
                )
            }

            if (draft.identityIds != null) {
                val wanted = draft.identityIds.toSet()
                val current = s.query("SELECT identity_id FROM links WHERE account_id=?", listOf(targetId))
                    .map { it.getLong("identity_id") }.toSet()
                for (iid in current - wanted) {
                    s.execute("DELETE FROM links WHERE account_id=? AND identity_id=?", listOf(targetId, iid))
                }
                for (iid in wanted) {
                    s.execute(
                        "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                        listOf(targetId, iid, "bound"),
                    )
                }
            }

            if (draft.newIdentities.isNotEmpty()) {
                val isHost = isNativeEmailAccount(platform, username)
                for (ni in draft.newIdentities) {
                    val kind = ni.kind.trim().ifEmpty { "email" }
                    val v = ni.value.trim()
                    if (v.isEmpty()) continue
                    if (kind == "email" && isHost && v.lowercase() == username.lowercase()) continue
                    val row = s.queryOne(
                        "SELECT id FROM identities WHERE kind=? AND lower(value)=lower(?)",
                        listOf(kind, v),
                    )
                    val iid = row?.getLong("id") ?: s.insert(
                        "INSERT INTO identities(kind,value,ownership,created_at,updated_at) VALUES(?,?,?,?,?)",
                        listOf(kind, v, ni.ownership.trim().ifEmpty { "self" }, today, now),
                    )
                    s.execute(
                        "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                        listOf(targetId, iid, "bound"),
                    )
                }
            }

            bumpRevisionCon(s)
        }
        return aid!!
    }

    fun pinAccount(accountId: Long, pinned: Boolean): Boolean = synchronized(ioLock) {
        val s = requireSession()
        var ok = false
        withWriteTransaction(s) {
            val changed = s.execute(
                "UPDATE accounts SET pinned=? WHERE id=?",
                listOf(if (pinned) 1 else 0, accountId),
            )
            if (changed > 0) {
                bumpRevisionCon(s)
                ok = true
            }
        }
        ok
    }

    fun deleteAccount(accountId: Long) = synchronized(ioLock) {
        val s = requireSession()
        withWriteTransaction(s) {
            val uid = s.queryOne("SELECT uid FROM accounts WHERE id=?", listOf(accountId))
                ?.getStringOrNull("uid")
            // 先整条快照进回收站，再做原来的真删：同步语义完全不变（删就是删），
            // 回收站只是本机一份可恢复的备份，不参与同步。
            snapshotAccountCon(s, accountId)?.let { (label, payload) ->
                pushTrashCon(s, "account", uid ?: "", label, payload)
            }
            val c1 = s.execute("DELETE FROM password_history WHERE account_id=?", listOf(accountId))
            val c2 = s.execute("DELETE FROM links WHERE account_id=?", listOf(accountId))
            // 附件不进回收站：跟账号一起硬删，否则会变成永远打不开的孤儿行
            s.execute("DELETE FROM attachments WHERE account_id=?", listOf(accountId))
            val c3 = s.execute("DELETE FROM accounts WHERE id=?", listOf(accountId))
            if (c1 + c2 + c3 > 0) {
                writeTombstone(s, "account", uid)
                bumpRevisionCon(s)
            }
        }
    }

    fun saveIdentity(draft: IdentityDraft): Long = synchronized(ioLock) {
        val s = requireSession()
        val kind = draft.kind.trim().let { if (it in setOf("email", "phone", "other")) it else "other" }
        val value = draft.value.trim()
        if (value.isEmpty()) throw IllegalArgumentException("邮箱/号码不能为空")
        val label = draft.label.trim()
        val ownership = draft.ownership.trim().let { if (it in setOf("self", "other")) it else "self" }
        val ownerNote = draft.ownerNote.trim()
        val note = draft.note.trim()
        val today = todayIso()
        val now = nowIso()

        var iid = draft.id
        withWriteTransaction(s) {
            if (iid != null && iid > 0L) {
                s.execute(
                    "UPDATE identities SET kind=?,value=?,label=?,ownership=?,owner_note=?,note=?,updated_at=? WHERE id=?",
                    listOf(kind, value, label, ownership, ownerNote, note, now, iid),
                )
            } else {
                iid = s.insert(
                    "INSERT INTO identities(kind,value,label,ownership,owner_note,note,created_at,updated_at) " +
                        "VALUES(?,?,?,?,?,?,?,?)",
                    listOf(kind, value, label, ownership, ownerNote, note, today, now),
                )
            }
            bumpRevisionCon(s)
        }
        return iid!!
    }

    fun deleteIdentity(identityId: Long) = synchronized(ioLock) {
        val s = requireSession()
        withWriteTransaction(s) {
            val uid = s.queryOne("SELECT uid FROM identities WHERE id=?", listOf(identityId))
                ?.getStringOrNull("uid")
            snapshotIdentityCon(s, identityId)?.let { (label, payload) ->
                pushTrashCon(s, "identity", uid ?: "", label, payload)
            }
            val c1 = s.execute("DELETE FROM links WHERE identity_id=?", listOf(identityId))
            val c2 = s.execute("DELETE FROM identities WHERE id=?", listOf(identityId))
            if (c1 + c2 > 0) {
                writeTombstone(s, "identity", uid)
                bumpRevisionCon(s)
            }
        }
    }

    // ---------- 回收站 ----------
    // 口径与桌面端 vault_db.py 完全一致：payload 是 {"account":{...},"history":[...],"links":[...]}
    // 或 {"identity":{...},"links":[...]}，字符串化后存在 trash.payload。

    private val trashJson = Json { ignoreUnknownKeys = true }

    /** 附件密文的 AAD：与桌面端 vault_db.py 的 _ATTACH_AAD 必须逐字节一致，否则换完钥匙解不开。 */
    private val ATTACH_AAD = "pwgraph-attachment-v1".toByteArray(Charsets.UTF_8)

    /** 把快照 JSON 里所有 *_enc 字段换成新钥匙的密文；递归处理嵌套的 history / links。 */
    private fun rekeyEncFields(
        el: JsonElement,
        oldKey: ByteArray,
        newKey: ByteArray,
        changed: BooleanArray,
    ): JsonElement = when (el) {
        is JsonObject -> JsonObject(
            el.mapValues { (k, v) ->
                if (v is JsonPrimitive && v.isString && k.endsWith("_enc") && v.content.isNotEmpty()) {
                    val plain = VaultCrypto.decryptField(oldKey, v.content)
                    changed[0] = true
                    JsonPrimitive(VaultCrypto.encryptField(newKey, plain) ?: v.content)
                } else {
                    rekeyEncFields(v, oldKey, newKey, changed)
                }
            },
        )
        is JsonArray -> JsonArray(el.map { rekeyEncFields(it, oldKey, newKey, changed) })
        else -> el
    }

    /** 回收站只留最近 200 条，超出的按先进先出清掉（否则库会越删越大）。 */
    private val trashLimit = 200

    private fun columnNames(s: SqlSession, table: String): List<String> =
        s.query("PRAGMA table_info($table)").map { it.getString("name") }

    private fun rowToJsonObject(row: SqlRow, cols: List<String>): JsonObject = buildJsonObject {
        for (c in cols) {
            if (row.isNull(c)) put(c, JsonNull) else put(c, JsonPrimitive(row.getString(c)))
        }
    }

    private fun JsonElement?.asText(): String = (this as? JsonPrimitive)?.content.orEmpty()

    private fun JsonElement?.asTextOrNull(): String? {
        if (this == null || this is JsonNull) return null
        return (this as? JsonPrimitive)?.content
    }

    private fun snapshotLinksCon(
        s: SqlSession,
        whereCol: String,
        uidCol: String,
        joinTable: String,
        joinOnCol: String,
        entityId: Long,
    ): List<JsonObject> = s.query(
        "SELECT l.relation, l.$uidCol, p.uid AS peer_uid FROM links l " +
            "LEFT JOIN $joinTable p ON p.id = l.$joinOnCol WHERE l.$whereCol=?",
        listOf(entityId),
    ).map { l ->
        buildJsonObject {
            put("relation", JsonPrimitive(l.getStringOrNull("relation") ?: "bound"))
            // uid 回填是写盘时才做的，删得早的时候外键列可能还是空，用父表 uid 兜底
            put(
                uidCol,
                JsonPrimitive(
                    l.getStringOrNull(uidCol)?.takeIf { it.isNotEmpty() }
                        ?: l.getStringOrNull("peer_uid") ?: "",
                ),
            )
        }
    }

    /** 账号整条快照：账号行 + 密码历史 + 绑定关系（带 identity_uid，否则恢复后同步关联会断）。 */
    private fun snapshotAccountCon(s: SqlSession, accountId: Long): Pair<String, JsonObject>? {
        val row = s.queryOne("SELECT * FROM accounts WHERE id=?", listOf(accountId)) ?: return null
        val accCols = columnNames(s, "accounts")
        val history = s.query(
            "SELECT password_enc, changed_at FROM password_history WHERE account_id=? ORDER BY id",
            listOf(accountId),
        ).map { h ->
            buildJsonObject {
                put("password_enc", JsonPrimitive(h.getStringOrNull("password_enc") ?: ""))
                put("changed_at", JsonPrimitive(h.getStringOrNull("changed_at") ?: ""))
            }
        }
        val links = snapshotLinksCon(s, "account_id", "identity_uid", "identities", "identity_id", accountId)
        val payload = buildJsonObject {
            put("account", rowToJsonObject(row, accCols))
            put("history", JsonArray(history))
            put("links", JsonArray(links))
        }
        return (row.getStringOrNull("platform") ?: "") to payload
    }

    private fun snapshotIdentityCon(s: SqlSession, identityId: Long): Pair<String, JsonObject>? {
        val row = s.queryOne("SELECT * FROM identities WHERE id=?", listOf(identityId)) ?: return null
        val idCols = columnNames(s, "identities")
        val links = snapshotLinksCon(s, "identity_id", "account_uid", "accounts", "account_id", identityId)
        val payload = buildJsonObject {
            put("identity", rowToJsonObject(row, idCols))
            put("links", JsonArray(links))
        }
        return (row.getStringOrNull("value") ?: "") to payload
    }

    private fun pushTrashCon(s: SqlSession, entity: String, entityUid: String, label: String, payload: JsonObject) {
        s.execute(
            "INSERT INTO trash(entity, entity_uid, label, payload, deleted_at) VALUES(?,?,?,?,?)",
            listOf(entity, entityUid, label, payload.toString(), nowIso()),
        )
        val count = s.queryOne("SELECT COUNT(*) AS c FROM trash")?.getInt("c") ?: 0
        val overflow = count - trashLimit
        if (overflow > 0) {
            s.execute("DELETE FROM trash WHERE id IN (SELECT id FROM trash ORDER BY id LIMIT ?)", listOf(overflow))
        }
    }

    fun listTrash(): List<TrashItem> = synchronized(ioLock) {
        val s = requireSession()
        s.query("SELECT id, entity, label, deleted_at FROM trash ORDER BY id DESC").map { r ->
            TrashItem(
                id = r.getLong("id"),
                entity = r.getString("entity"),
                label = r.getStringOrNull("label").orEmpty(),
                deletedAt = r.getString("deleted_at"),
            )
        }
    }

    /** 把一条回收站记录恢复成正式条目；返回新行号。 */
    fun restoreTrash(trashId: Long): Long = synchronized(ioLock) {
        val s = requireSession()
        var newId = -1L
        withWriteTransaction(s) {
            val row = s.queryOne("SELECT entity, payload FROM trash WHERE id=?", listOf(trashId))
                ?: throw IllegalArgumentException("回收站里没有这条记录")
            val payload = trashJson.parseToJsonElement(row.getString("payload")) as? JsonObject
                ?: throw IllegalArgumentException("这条快照已损坏，无法恢复")
            newId = when (row.getString("entity")) {
                "account" -> restoreAccountCon(s, payload)
                "identity" -> restoreIdentityCon(s, payload)
                else -> throw IllegalArgumentException("未知的回收站类型")
            }
            if (newId <= 0L) throw IllegalStateException("恢复失败：没能写入新记录")
            s.execute("DELETE FROM trash WHERE id=?", listOf(trashId))
            bumpRevisionCon(s)
        }
        newId
    }

    private fun restoreRowFromSnapshot(
        s: SqlSession,
        table: String,
        entityEl: JsonObject,
        dupMsg: String,
    ): Pair<Long, String> {
        var uid = entityEl["uid"].asText()
        if (uid.isNotEmpty() && s.queryOne("SELECT 1 AS x FROM $table WHERE uid=?", listOf(uid)) != null) {
            throw IllegalArgumentException(dupMsg)
        }
        if (uid.isEmpty()) uid = SyncProtocol.newUid()
        val validCols = columnNames(s, table).toSet()
        val cols = mutableListOf<String>()
        val vals = mutableListOf<Any?>()
        for ((k, v) in entityEl) {
            if (k == "id" || k !in validCols) continue
            cols.add(k)
            vals.add(if (k == "updated_at") nowIso() else v.asTextOrNull())
        }
        if ("uid" !in cols) {
            cols.add("uid")
            vals.add(uid)
        }
        val newId = s.insert(
            "INSERT INTO $table(${cols.joinToString(",")}) VALUES(${cols.joinToString(",") { "?" }})",
            vals,
        )
        return newId to uid
    }

    private fun restoreLinksFromSnapshot(
        s: SqlSession,
        linksArr: JsonArray?,
        isAccount: Boolean,
        selfId: Long,
        selfUid: String,
    ) {
        val linkCols = columnNames(s, "links").toSet()
        val peerUidKey = if (isAccount) "identity_uid" else "account_uid"
        val peerTable = if (isAccount) "identities" else "accounts"
        for (l in linksArr.orEmpty()) {
            val lo = l as? JsonObject ?: continue
            val peerUid = lo[peerUidKey].asText()
            if (peerUid.isEmpty()) continue
            val peer = s.queryOne("SELECT id FROM $peerTable WHERE uid=?", listOf(peerUid)) ?: continue
            val accId = if (isAccount) selfId else peer.getLong("id")
            val identId = if (isAccount) peer.getLong("id") else selfId
            val accUid = if (isAccount) selfUid else peerUid
            val identUid = if (isAccount) peerUid else selfUid
            val sqlCols = mutableListOf("account_id", "identity_id", "relation")
            val sqlVals = mutableListOf<Any?>(accId, identId, lo["relation"].asText().ifEmpty { "bound" })
            if ("account_uid" in linkCols) {
                sqlCols.add("account_uid")
                sqlVals.add(accUid)
            }
            if ("identity_uid" in linkCols) {
                sqlCols.add("identity_uid")
                sqlVals.add(identUid)
            }
            s.execute(
                "INSERT OR IGNORE INTO links(${sqlCols.joinToString(",")}) VALUES(${sqlCols.joinToString(",") { "?" }})",
                sqlVals,
            )
        }
    }

    private fun restoreAccountCon(s: SqlSession, payload: JsonObject): Long {
        val accEl = payload["account"] as? JsonObject
            ?: throw IllegalArgumentException("这条快照已损坏，无法恢复")
        val (newId, uid) = restoreRowFromSnapshot(
            s, "accounts", accEl, "这个账号已经恢复过，或已在另一端重建，不用再恢复",
        )
        for (h in (payload["history"] as? JsonArray).orEmpty()) {
            val ho = h as? JsonObject ?: continue
            s.execute(
                "INSERT INTO password_history(account_id, account_uid, password_enc, changed_at) VALUES(?,?,?,?)",
                listOf(newId, uid, ho["password_enc"].asText(), ho["changed_at"].asText()),
            )
        }
        restoreLinksFromSnapshot(s, payload["links"] as? JsonArray, true, newId, uid)
        return newId
    }

    private fun restoreIdentityCon(s: SqlSession, payload: JsonObject): Long {
        val identEl = payload["identity"] as? JsonObject
            ?: throw IllegalArgumentException("这条快照已损坏，无法恢复")
        val (newId, uid) = restoreRowFromSnapshot(
            s, "identities", identEl, "这个身份已经恢复过，不用再恢复",
        )
        restoreLinksFromSnapshot(s, payload["links"] as? JsonArray, false, newId, uid)
        return newId
    }

    /** 彻底删除回收站条目；传 null 则清空。回收站不参与同步，所以不动 revision。 */
    fun purgeTrash(trashId: Long? = null): Int = synchronized(ioLock) {
        val s = requireSession()
        var count = 0
        withWriteTransaction(s) {
            count = if (trashId == null) {
                s.execute("DELETE FROM trash")
            } else {
                s.execute("DELETE FROM trash WHERE id=?", listOf(trashId))
            }
        }
        count
    }

    fun link(accountId: Long, identityId: Long, relation: String = "bound") = synchronized(ioLock) {
        val s = requireSession()
        withWriteTransaction(s) {
            val c = s.execute(
                "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                listOf(accountId, identityId, relation.ifEmpty { "bound" }),
            )
            if (c > 0) bumpRevisionCon(s)
        }
    }

    fun unlink(accountId: Long, identityId: Long) = synchronized(ioLock) {
        val s = requireSession()
        withWriteTransaction(s) {
            val c = s.execute(
                "DELETE FROM links WHERE account_id=? AND identity_id=?",
                listOf(accountId, identityId),
            )
            if (c > 0) bumpRevisionCon(s)
        }
    }

    fun createCategory(name: String, allowExisting: Boolean = false): String = synchronized(ioLock) {
        val clean = name.trim()
        if (clean.isEmpty()) throw IllegalArgumentException("分组名称不能为空")
        if (clean.length > 60) throw IllegalArgumentException("分组名称不能超过 60 个字")
        if (clean == "未分类") throw IllegalArgumentException("「未分类」为系统默认分组名称")
        val s = requireSession()
        val now = nowIso()
        withWriteTransaction(s) {
            materializeCategoriesCon(s, now)
            val exists = s.queryOne("SELECT 1 FROM categories WHERE name=?", listOf(clean)) != null
            if (exists) {
                if (!allowExisting) throw IllegalArgumentException("该分组已存在")
            } else {
                ensureCategoryExistsCon(s, clean, now)
                bumpRevisionCon(s)
            }
        }
        clean
    }

    fun renameCategory(oldName: String, newName: String): Int = synchronized(ioLock) {
        val oldClean = oldName.trim()
        val newClean = newName.trim()
        if (newClean.isEmpty()) throw IllegalArgumentException("新分组名称不能为空")
        if (newClean.length > 60) throw IllegalArgumentException("分组名称不能超过 60 个字")
        if (newClean == "未分类") throw IllegalArgumentException("「未分类」为系统默认分组名称")
        val s = requireSession()
        val now = nowIso()
        var updatedAcc = 0
        withWriteTransaction(s) {
            materializeCategoriesCon(s, now)
            if (oldClean.isEmpty() || oldClean == "未分类") {
                val cnt = s.execute(
                    "UPDATE accounts SET category=?, updated_at=? " +
                        "WHERE category IS NULL OR TRIM(category)='' OR TRIM(category)='未分类'",
                    listOf(newClean, now),
                )
                val created = ensureCategoryExistsCon(s, newClean, now)
                if (cnt > 0 || created) bumpRevisionCon(s)
                updatedAcc = cnt
                return@withWriteTransaction
            }
            if (oldClean == newClean) {
                updatedAcc = 0
                return@withWriteTransaction
            }
            val oldInCat = s.queryOne("SELECT 1 FROM categories WHERE name=?", listOf(oldClean)) != null
            val oldInAcc = s.queryOne("SELECT 1 FROM accounts WHERE category=?", listOf(oldClean)) != null
            if (!oldInCat && !oldInAcc) throw NoSuchElementException("原分组不存在")

            val targetExists = s.queryOne("SELECT 1 FROM categories WHERE name=?", listOf(newClean)) != null
            if (targetExists) {
                s.execute("DELETE FROM categories WHERE name=?", listOf(oldClean))
                val rows = s.query("SELECT name FROM categories ORDER BY sort_order ASC, rowid ASC")
                rows.forEachIndexed { idx, r ->
                    s.execute("UPDATE categories SET sort_order=? WHERE name=?", listOf(idx, r.getString("name")))
                }
            } else if (oldInCat) {
                s.execute("UPDATE categories SET name=?, updated_at=? WHERE name=?", listOf(newClean, now, oldClean))
            } else {
                ensureCategoryExistsCon(s, newClean, now)
            }
            updatedAcc = s.execute(
                "UPDATE accounts SET category=?, updated_at=? WHERE category=?",
                listOf(newClean, now, oldClean),
            )
            bumpRevisionCon(s)
        }
        updatedAcc
    }

    /**
     * 安全铁律：删除分组只移除分组名并把组内账号归回「未分类」（category=''），绝不删除任何账号。
     */
    fun deleteCategory(name: String): Int = synchronized(ioLock) {
        val clean = name.trim()
        if (clean.isEmpty() || clean == "未分类") {
            throw IllegalArgumentException("「未分类」是默认兜底分组，不能删除")
        }
        val s = requireSession()
        val now = nowIso()
        var moved = 0
        withWriteTransaction(s) {
            materializeCategoriesCon(s, now)
            val catUid = s.queryOne("SELECT uid FROM categories WHERE name=?", listOf(clean))
                ?.getStringOrNull("uid")
            val delCnt = s.execute("DELETE FROM categories WHERE name=?", listOf(clean))
            moved = s.execute("UPDATE accounts SET category='', updated_at=? WHERE category=?", listOf(now, clean))
            if (delCnt == 0 && moved == 0) {
                throw NoSuchElementException("分组不存在")
            }
            if (delCnt > 0) writeTombstone(s, "category", catUid)
            val rows = s.query("SELECT name FROM categories ORDER BY sort_order ASC, rowid ASC")
            rows.forEachIndexed { idx, r ->
                s.execute("UPDATE categories SET sort_order=? WHERE name=?", listOf(idx, r.getString("name")))
            }
            bumpRevisionCon(s)
        }
        moved
    }

    fun reorderCategories(order: List<String>, uncategorizedIndex: Int? = null): List<String> = synchronized(ioLock) {
        val cleaned = ArrayList<String>()
        val seen = HashSet<String>()
        for (raw in order) {
            val c = normalizeCategoryInput(raw)
            if (c.isEmpty() || c in seen) continue
            if (c.length > 60) throw IllegalArgumentException("分组名称不能超过 60 个字")
            seen.add(c)
            cleaned.add(c)
        }
        val newUncatStr = uncategorizedIndex?.coerceAtLeast(0)?.toString()

        val s = requireSession()
        val now = nowIso()
        var resultOrder: List<String> = emptyList()
        withWriteTransaction(s) {
            materializeCategoriesCon(s, now)
            val curNames = s.query("SELECT name FROM categories ORDER BY sort_order ASC, rowid ASC")
                .map { it.getString("name") }
            val curSet = curNames.toSet()
            val curUncat = getMeta(s, "cat_uncat_index")
            val finalOrder = ArrayList(cleaned)
            for (cName in curNames) {
                if (cName !in seen) finalOrder.add(cName)
            }
            val effUncat = newUncatStr ?: curUncat
            if (finalOrder != curNames || effUncat != curUncat) {
                finalOrder.forEachIndexed { idx, cname ->
                    if (cname in curSet) {
                        s.execute(
                            "UPDATE categories SET sort_order=?, updated_at=? WHERE name=?",
                            listOf(idx, now, cname),
                        )
                    } else {
                        s.execute(
                            "INSERT INTO categories(name, sort_order, created_at, updated_at) VALUES(?,?,?,?)",
                            listOf(cname, idx, now, now),
                        )
                    }
                }
                if (effUncat != null) {
                    setMeta(s, "cat_uncat_index", effUncat)
                }
                bumpRevisionCon(s)
            }
            resultOrder = finalOrder
        }
        resultOrder
    }

    fun batchSetCategory(accountIds: List<Long>, category: String?): Int = synchronized(ioLock) {
        val ids = accountIds.filter { it > 0L }.distinct()
        if (ids.isEmpty()) throw IllegalArgumentException("请先选择至少一个账号")
        val rawCat = category?.trim().orEmpty()
        if (rawCat.length > 60) throw IllegalArgumentException("分组名称不能超过 60 个字")
        val cat = normalizeCategoryInput(rawCat)

        val s = requireSession()
        val now = nowIso()
        var updated = 0
        withWriteTransaction(s) {
            val placeholders = ids.joinToString(",") { "?" }
            val matchedCnt = s.queryOne(
                "SELECT COUNT(*) AS c FROM accounts WHERE id IN ($placeholders)",
                ids,
            )?.getInt("c") ?: 0
            if (matchedCnt == 0) throw NoSuchElementException("未找到所选账号")
            materializeCategoriesCon(s, now)
            val catCreated = if (cat.isNotEmpty()) ensureCategoryExistsCon(s, cat, now) else false
            val args = ArrayList<Any?>().apply {
                add(cat)
                add(now)
                addAll(ids)
                add(cat)
            }
            updated = s.execute(
                "UPDATE accounts SET category=?, updated_at=? WHERE id IN ($placeholders) AND COALESCE(category, '') != ?",
                args,
            )
            if (updated > 0 || catCreated) {
                bumpRevisionCon(s)
            }
        }
        updated
    }

    fun revealPassword(accountId: Long): String? = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val row = s.queryOne("SELECT password_enc FROM accounts WHERE id=?", listOf(accountId)) ?: return@synchronized null
        VaultCrypto.decryptField(k, row.getStringOrNull("password_enc"))
    }

    /** 批量读取全部含密码账号的明文（供在线泄露检测单次加锁完成，避免 N+1 SQL 查询）。 */
    fun batchRevealPasswords(accountIds: Set<Long>): Pair<List<Pair<Long, String>>, List<Long>> = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val rows = s.query("SELECT id, password_enc FROM accounts WHERE password_enc IS NOT NULL AND password_enc != ''")
        val ok = ArrayList<Pair<Long, String>>(rows.size)
        val bad = ArrayList<Long>()
        val foundIds = HashSet<Long>(rows.size)
        for (r in rows) {
            val id = r.getLong("id")
            if (accountIds.isNotEmpty() && id !in accountIds) continue
            foundIds.add(id)
            val pw = try {
                VaultCrypto.decryptField(k, r.getStringOrNull("password_enc"))
            } catch (_: Exception) {
                null
            }
            when {
                pw == null -> bad.add(id)
                pw.isNotEmpty() -> ok.add(id to pw)
            }
        }
        for (id in accountIds) {
            if (id !in foundIds) bad.add(id)
        }
        ok to bad
    }

    fun revealTotpSecret(accountId: Long): String? = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val row = s.queryOne("SELECT totp_enc FROM accounts WHERE id=?", listOf(accountId)) ?: return@synchronized null
        val enc = row.getStringOrNull("totp_enc")
        if (enc.isNullOrEmpty()) "" else VaultCrypto.decryptField(k, enc)
    }

    data class CachedTotpSource(
        val id: Long,
        val platform: String,
        val username: String,
        val url: String,
        val category: String,
        val pinned: Boolean,
        val meta: com.pwgraph.android.core.model.TotpMeta? = null,
        val error: String? = null,
    )

    fun loadTotpSources(): List<CachedTotpSource> = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val rows = s.query(
            "SELECT id, platform, username, url, category, totp_enc, COALESCE(pinned, 0) AS pinned " +
                "FROM accounts WHERE totp_enc IS NOT NULL AND totp_enc != '' " +
                "ORDER BY COALESCE(pinned, 0) DESC, platform COLLATE NOCASE",
        )
        rows.map { r ->
            val id = r.getLong("id")
            val platform = r.getString("platform")
            val username = r.getStringOrNull("username").orEmpty()
            val url = r.getStringOrNull("url").orEmpty()
            val category = r.getStringOrNull("category").orEmpty()
            val pinned = r.getInt("pinned") != 0
            try {
                val secret = VaultCrypto.decryptField(k, r.getStringOrNull("totp_enc"))
                val meta = TotpEngine.parseTotpSecret(secret)
                CachedTotpSource(id, platform, username, url, category, pinned, meta = meta)
            } catch (_: Exception) {
                CachedTotpSource(id, platform, username, url, category, pinned, error = "密钥无法解析")
            }
        }
    }

    fun listTotp(nowSeconds: Double = System.currentTimeMillis() / 1000.0): List<StoredTotpAccount> =
        loadTotpSources().map { src ->
            val meta = src.meta
            if (meta == null) {
                StoredTotpAccount(
                    id = src.id,
                    platform = src.platform,
                    username = src.username,
                    url = src.url,
                    category = src.category,
                    pinned = src.pinned,
                    error = src.error ?: "密钥无法解析",
                )
            } else {
                val res = TotpEngine.generateTotpFromMeta(meta, nowSeconds)
                StoredTotpAccount(
                    id = src.id,
                    platform = src.platform,
                    username = src.username,
                    url = src.url,
                    category = src.category,
                    pinned = src.pinned,
                    code = res.code,
                    remaining = res.remaining,
                    period = res.period,
                    digits = res.digits,
                    algorithm = res.algorithm,
                    issuer = meta.issuer,
                    label = meta.label,
                )
            }
        }

    fun getCustomFields(accountId: Long): List<CustomFieldItem>? = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val row = s.queryOne("SELECT custom_fields_enc FROM accounts WHERE id=?", listOf(accountId))
            ?: return@synchronized null
        val enc = row.getStringOrNull("custom_fields_enc")
        val (normal, _) = splitCustomFieldsEnc(k, enc, ignoreErrors = false)
        normal
    }

    /** 读取指定账号的 2FA 备用验证码列表；账号不存在返回 null。 */
    fun getRecoveryCodes(accountId: Long): List<String>? = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val row = s.queryOne("SELECT custom_fields_enc FROM accounts WHERE id=?", listOf(accountId))
            ?: return@synchronized null
        val enc = row.getStringOrNull("custom_fields_enc")
        val (_, recovery) = splitCustomFieldsEnc(k, enc, ignoreErrors = false)
        recovery
    }

    /** 更新账号的备用验证码列表（保留原有普通自定义字段，密文写回并推进修订号）。 */
    fun saveRecoveryCodes(accountId: Long, codes: List<String>): List<String> = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val cleaned = RecoveryCodes.normalizeList(codes)
        val now = nowIso()
        withWriteTransaction(s) {
            val row = s.queryOne("SELECT id, custom_fields_enc FROM accounts WHERE id=?", listOf(accountId))
                ?: throw NoSuchElementException("账号不存在")
            val (normal, _) = splitCustomFieldsEnc(k, row.getStringOrNull("custom_fields_enc"), ignoreErrors = true)
            val cfEnc = packCustomFieldsEnc(k, normal, cleaned)
            s.execute(
                "UPDATE accounts SET custom_fields_enc=?, updated_at=? WHERE id=?",
                listOf(cfEnc, now, accountId),
            )
            bumpRevisionCon(s)
        }
        cleaned
    }

    fun getHistory(accountId: Long): List<PasswordHistoryItem>? = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        s.queryOne("SELECT 1 FROM accounts WHERE id=?", listOf(accountId)) ?: return@synchronized null
        val rows = s.query(
            "SELECT id, password_enc, changed_at FROM password_history WHERE account_id=? ORDER BY id DESC",
            listOf(accountId),
        )
        rows.map { r ->
            val plain = try {
                VaultCrypto.decryptField(k, r.getStringOrNull("password_enc"))
            } catch (_: Exception) {
                ""
            }
            val entry = RecoveryCodes.decodeHistoryEntry(plain)
            PasswordHistoryItem(
                id = r.getLong("id"),
                password = entry.value,
                changedAt = r.getString("changed_at"),
                kind = entry.kind,
                value = entry.value,
                label = entry.label,
            )
        }
    }

    fun deleteHistory(historyId: Long? = null, accountId: Long? = null) = synchronized(ioLock) {
        val s = requireSession()
        withWriteTransaction(s) {
            val cnt = when {
                historyId != null -> s.execute("DELETE FROM password_history WHERE id=?", listOf(historyId))
                accountId != null -> s.execute("DELETE FROM password_history WHERE account_id=?", listOf(accountId))
                else -> 0
            }
            if (cnt > 0) bumpRevisionCon(s)
        }
    }

    // ---------- 自定义字段与备用验证码共用列（custom_fields_enc）的拆包 / 打包 ----------

    /**
     * 将 accounts.custom_fields_enc 拆分为 (普通自定义字段列表, 备用验证码列表)。
     * 保留名条目里的 value 是 JSON 字符串数组，绝不外泄成普通字段。
     */
    private fun splitCustomFieldsEnc(
        key: ByteArray,
        cfEnc: String?,
        ignoreErrors: Boolean = false,
    ): Pair<List<CustomFieldItem>, List<String>> {
        if (cfEnc.isNullOrEmpty()) return emptyList<CustomFieldItem>() to emptyList()
        val plain = try {
            VaultCrypto.decryptField(key, cfEnc)
        } catch (e: Exception) {
            if (ignoreErrors) return emptyList<CustomFieldItem>() to emptyList()
            throw e
        }
        val arr = try {
            json.parseToJsonElement(plain) as? JsonArray
        } catch (e: Exception) {
            if (ignoreErrors) return emptyList<CustomFieldItem>() to emptyList()
            throw e
        } ?: return emptyList<CustomFieldItem>() to emptyList()

        val normal = ArrayList<CustomFieldItem>()
        var recovery: List<String> = emptyList()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val lbl = obj.str("label")
            if (lbl == RECOVERY_CODES_FIELD_LABEL) {
                val raw = obj.rawStr("value").ifEmpty { "[]" }
                val codes = try {
                    (json.parseToJsonElement(raw) as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.content }
                        ?: emptyList()
                } catch (_: Exception) {
                    emptyList()
                }
                recovery = RecoveryCodes.normalizeList(codes)
            } else {
                normal.add(
                    CustomFieldItem(
                        label = lbl,
                        value = obj.rawStr("value"),
                        secret = (obj["secret"] as? JsonPrimitive)?.booleanOrNull == true,
                    ),
                )
            }
        }
        return normal to recovery
    }

    /** 将普通自定义字段与备用验证码打包加密回 custom_fields_enc 单个 JSON 数组列；全空则写 null。 */
    private fun packCustomFieldsEnc(
        key: ByteArray,
        normalFields: List<CustomFieldItem>,
        recoveryCodes: List<String>,
    ): String? {
        val items = ArrayList<CustomFieldItem>(normalFields.size + 1)
        for (f in normalFields) {
            if (f.label.trim() == RECOVERY_CODES_FIELD_LABEL) continue
            items.add(f)
        }
        val cleanedRc = RecoveryCodes.normalizeList(recoveryCodes)
        if (cleanedRc.isNotEmpty()) {
            items.add(
                CustomFieldItem(
                    label = RECOVERY_CODES_FIELD_LABEL,
                    value = cfJson.encodeToString(cleanedRc),
                    secret = true,
                ),
            )
        }
        if (items.isEmpty()) return null
        return VaultCrypto.encryptField(key, cfJson.encodeToString(items))
    }

    /**
     * 专用「更新凭据」入口：支持更新账号密码 / 换绑邮箱 / 换绑手机号，
     * 并按勾选决定是否归档旧值到账号历史（与桌面端 update_account_credential 同口径）。
     */
    fun updateAccountCredential(req: CredentialUpdateRequest): CredentialUpdateResult = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val kind = req.kind.trim().lowercase()
        if (kind !in setOf("password", "email", "phone")) {
            throw IllegalArgumentException("不支持的更新类型（仅支持 password / email / phone）")
        }
        val today = todayIso()
        val now = nowIso()
        var archived = false
        var newIid: Long? = null

        withWriteTransaction(s) {
            val acc = s.queryOne(
                "SELECT id, platform, username, password_enc FROM accounts WHERE id=?",
                listOf(req.accountId),
            ) ?: throw NoSuchElementException("账号不存在")

            if (kind == "password") {
                val newPw = req.newPassword
                if (newPw.isEmpty()) throw IllegalArgumentException("新密码不能为空")
                val oldEnc = acc.getStringOrNull("password_enc")
                if (!oldEnc.isNullOrEmpty()) {
                    val same = try {
                        VaultCrypto.decryptField(k, oldEnc) == newPw
                    } catch (_: Exception) {
                        false
                    }
                    if (same) throw IllegalArgumentException("新密码与当前密码一致")
                }
                if (req.saveOldToHistory && !oldEnc.isNullOrEmpty()) {
                    recordPasswordHistory(s, req.accountId, oldEnc)
                    archived = true
                }
                s.execute(
                    "UPDATE accounts SET password_enc=?, updated_at=? WHERE id=?",
                    listOf(VaultCrypto.encryptField(k, newPw), now, req.accountId),
                )
                bumpRevisionCon(s)
                return@withWriteTransaction
            }

            // kind in ("email", "phone")
            val rawNewIid = req.newIdentityId
            if (rawNewIid != null && rawNewIid > 0L) {
                val target = s.queryOne("SELECT id, kind, value FROM identities WHERE id=?", listOf(rawNewIid))
                    ?: throw NoSuchElementException("目标邮箱/手机号不存在")
                if (target.getString("kind") != kind) throw IllegalArgumentException("目标身份类型不匹配")
                newIid = target.getLong("id")
            } else {
                val newVal = req.newValue.trim()
                if (newVal.isEmpty()) throw IllegalArgumentException("新的邮箱或手机号不能为空")
                val exist = s.queryOne(
                    "SELECT id FROM identities WHERE kind=? AND lower(value)=lower(?)",
                    listOf(kind, newVal),
                )
                newIid = exist?.getLong("id") ?: s.insert(
                    "INSERT INTO identities(kind,value,label,ownership,created_at,updated_at) " +
                        "VALUES(?,?,?,?,?,?)",
                    listOf(
                        kind,
                        newVal,
                        req.newLabel.trim(),
                        req.newOwnership.trim().let { if (it in setOf("self", "other")) it else "self" },
                        today,
                        now,
                    ),
                )
            }

            val oldIid = req.oldIdentityId
            if (oldIid != null && oldIid > 0L) {
                if (oldIid == newIid) throw IllegalArgumentException("新绑定与当前绑定一致，无需更新")
                s.queryOne(
                    "SELECT 1 FROM links WHERE account_id=? AND identity_id=?",
                    listOf(req.accountId, oldIid),
                ) ?: throw NoSuchElementException("原绑定关系不存在")
                val oldIdent = s.queryOne(
                    "SELECT id, kind, value, label FROM identities WHERE id=?",
                    listOf(oldIid),
                )
                val oldValue = oldIdent?.getStringOrNull("value").orEmpty()
                if (req.saveOldToHistory && oldValue.trim().isNotEmpty()) {
                    val envPlain = RecoveryCodes.encodeHistoryEntry(
                        oldIdent?.getStringOrNull("kind").orEmpty().ifEmpty { kind },
                        oldValue,
                        oldIdent?.getStringOrNull("label").orEmpty(),
                    )
                    recordPasswordHistory(s, req.accountId, VaultCrypto.encryptField(k, envPlain))
                    archived = true
                }
                // 仅解除该账号与旧身份的绑定，不删 identities 表本身（其他账号可能仍在用）
                s.execute(
                    "DELETE FROM links WHERE account_id=? AND identity_id=?",
                    listOf(req.accountId, oldIid),
                )
            }

            s.execute(
                "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                listOf(req.accountId, newIid, "bound"),
            )
            s.execute("UPDATE accounts SET updated_at=? WHERE id=?", listOf(now, req.accountId))
            bumpRevisionCon(s)
        }
        CredentialUpdateResult(
            accountId = req.accountId,
            kind = kind,
            archivedOld = archived,
            newIdentityId = newIid,
        )
    }

    fun buildGraphAndAudit(today: LocalDate = LocalDate.now()): VaultSnapshot = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()

        val accRows = s.query(
            "SELECT a.id, a.platform, a.username, a.url, a.category, a.note, a.created_at, a.updated_at, " +
                "COALESCE(a.pinned, 0) AS pinned, a.password_enc, a.custom_fields_enc, " +
                "(a.totp_enc IS NOT NULL AND a.totp_enc != '') AS has_totp, " +
                "COALESCE(phc.history_count, 0) AS history_count " +
                "FROM accounts a " +
                "LEFT JOIN (SELECT account_id, COUNT(*) AS history_count FROM password_history GROUP BY account_id) phc " +
                "ON phc.account_id = a.id " +
                "ORDER BY COALESCE(a.pinned, 0) DESC, a.platform COLLATE NOCASE",
        )
        val identities = s.query("SELECT * FROM identities ORDER BY kind, value").map { r ->
            IdentityItem(
                id = r.getLong("id"),
                kind = r.getString("kind"),
                value = r.getString("value"),
                label = r.getStringOrNull("label").orEmpty(),
                ownership = r.getString("ownership"),
                ownerNote = r.getStringOrNull("owner_note").orEmpty(),
                note = r.getStringOrNull("note").orEmpty(),
                createdAt = r.getStringOrNull("created_at").orEmpty(),
                updatedAt = r.getStringOrNull("updated_at").orEmpty(),
            )
        }
        val links = s.query("SELECT account_id, identity_id, relation FROM links").map { r ->
            LinkItem(
                accountId = r.getLong("account_id"),
                identityId = r.getLong("identity_id"),
                relation = r.getString("relation"),
            )
        }
        val (orderedCategories, uncatIndex) = readOrderedCategoriesCon(s)
        val pmCfg = normalizePrivacyMaskConfig(getMeta(s, "privacy_mask_config"), strict = false)

        val identityMap = identities.associateBy { it.id }
        val linksByAcc = linkedMapOf<Long, MutableList<Long>>()
        val linkedIdentIds = HashSet<Long>()
        for (l in links) {
            linksByAcc.getOrPut(l.accountId) { ArrayList() }.add(l.identityId)
            linkedIdentIds.add(l.identityId)
        }

        val hashGroups = linkedMapOf<String, MutableList<Long>>()
        val accounts = ArrayList<AccountSummary>(accRows.size)
        val evalCache = linkedMapOf<Long, com.pwgraph.android.core.model.PasswordEvaluation>()
        val evalByHash = HashMap<String, com.pwgraph.android.core.model.PasswordEvaluation>()
        val emptyEval = PasswordTools.evaluatePassword("")

        for (r in accRows) {
            val id = r.getLong("id")
            val pwEnc = r.getStringOrNull("password_enc")
            val hasPw = !pwEnc.isNullOrEmpty()
            val (normalCf, rc) = splitCustomFieldsEnc(k, r.getStringOrNull("custom_fields_enc"), ignoreErrors = true)
            val summary = AccountSummary(
                id = id,
                platform = r.getString("platform"),
                username = r.getStringOrNull("username").orEmpty(),
                url = r.getStringOrNull("url").orEmpty(),
                category = r.getStringOrNull("category").orEmpty(),
                note = r.getStringOrNull("note").orEmpty(),
                createdAt = r.getStringOrNull("created_at").orEmpty(),
                updatedAt = r.getStringOrNull("updated_at").orEmpty(),
                pinned = r.getInt("pinned") != 0,
                hasPassword = hasPw,
                hasTotp = r.getInt("has_totp") != 0,
                hasCustomFields = normalCf.isNotEmpty(),
                historyCount = r.getInt("history_count"),
                hasRecoveryCodes = rc.isNotEmpty(),
                recoveryCodesCount = rc.size,
            )
            accounts.add(summary)

            if (hasPw) {
                val plain = try {
                    VaultCrypto.decryptField(k, pwEnc)
                } catch (_: Exception) {
                    ""
                }
                if (plain.isNotEmpty()) {
                    val digest = VaultCrypto.sha256Hex(plain)
                    hashGroups.getOrPut(digest) { ArrayList() }.add(id)
                    evalCache[id] = evalByHash.getOrPut(digest) { PasswordTools.evaluatePassword(plain) }
                } else {
                    evalCache[id] = emptyEval
                }
            } else {
                evalCache[id] = emptyEval
            }
        }

        val sortedReuseEntries = hashGroups.entries
            .filter { it.value.size >= 2 }
            .sortedWith(compareByDescending<Map.Entry<String, MutableList<Long>>> { it.value.size }.thenBy { it.value.first() })

        val reusedGroups = ArrayList<ReusedGroup>(sortedReuseEntries.size)
        val reusedMap = linkedMapOf<Long, Int>()
        sortedReuseEntries.forEachIndexed { index, entry ->
            val gid = index + 1
            val aids = entry.value.toList()
            reusedGroups.add(ReusedGroup(groupId = gid, accountIds = aids, count = aids.size))
            for (aid in aids) {
                reusedMap[aid] = aids.size
            }
        }

        val accountHealth = linkedMapOf<Long, AccountHealthItem>()
        var weakAccounts = 0
        var missingPwAccounts = 0
        var unlinkedAccounts = 0
        var otherIdentityAccounts = 0
        var totpAccounts = 0
        var pinnedAccounts = 0

        for (a in accounts) {
            val ev = evalCache[a.id]!!
            val issues = ArrayList<String>()
            if (!a.hasPassword || ev.level == "missing") {
                issues.add("missing_pw")
                missingPwAccounts++
            } else if (ev.score <= 2) {
                issues.add("weak")
                weakAccounts++
            }

            val reusedCnt = reusedMap[a.id] ?: 0
            if (reusedCnt >= 2) issues.add("reused")

            val boundIds = linksByAcc[a.id].orEmpty()
            if (boundIds.isEmpty()) {
                issues.add("no_identity")
                unlinkedAccounts++
            } else if (boundIds.any { identityMap[it]?.ownership == "other" }) {
                issues.add("other_identity")
                otherIdentityAccounts++
            }

            val dateStr = (a.updatedAt.ifEmpty { a.createdAt }).take(10)
            if (dateStr.length == 10 && a.hasPassword) {
                try {
                    val dt = LocalDate.parse(dateStr)
                    if (ChronoUnit.DAYS.between(dt, today) > 365L) {
                        issues.add("stale")
                    }
                } catch (_: Exception) {
                }
            }

            if (a.hasTotp) totpAccounts++
            if (a.pinned) pinnedAccounts++

            accountHealth[a.id] = AccountHealthItem(
                score = ev.score,
                level = ev.level,
                strengthIssues = ev.issues,
                issues = issues,
                reusedCount = reusedCnt,
            )
        }

        val total = accounts.size
        val reusedAccounts = reusedMap.size
        val healthScore = if (total == 0) {
            100
        } else {
            val penalty = (reusedAccounts.toDouble() / total) * 42.0 +
                (weakAccounts.toDouble() / total) * 28.0 +
                (missingPwAccounts.toDouble() / total) * 24.0 +
                (unlinkedAccounts.toDouble() / total) * 6.0
            val bonus = (totpAccounts.toDouble() / total) * 8.0
            (100.0 - penalty + bonus).roundToInt().coerceIn(0, 100)
        }

        val idleIdentities = identities.count { it.id !in linkedIdentIds }

        return@synchronized VaultSnapshot(
            accounts = accounts,
            identities = identities,
            links = links,
            categories = orderedCategories,
            uncategorizedIndex = uncatIndex,
            privacyMaskConfig = pmCfg,
            audit = AuditReport(
                summary = AuditSummary(
                    healthScore = healthScore,
                    totalAccounts = total,
                    totalIdentities = identities.size,
                    totalLinks = links.size,
                    reusedAccounts = reusedAccounts,
                    reusedGroupsCount = reusedGroups.size,
                    weakAccounts = weakAccounts,
                    missingPwAccounts = missingPwAccounts,
                    unlinkedAccounts = unlinkedAccounts,
                    otherIdentityAccounts = otherIdentityAccounts,
                    totpAccounts = totpAccounts,
                    pinnedAccounts = pinnedAccounts,
                    idleIdentities = idleIdentities,
                ),
                reusedGroups = reusedGroups,
                accountHealth = accountHealth,
            ),
        )
    }

    fun exportPlainJson(): String = synchronized(ioLock) {
        val s = requireSession()
        val k = requireKey()
        val accRows = s.query("SELECT * FROM accounts ORDER BY id")
        val idRows = s.query("SELECT * FROM identities ORDER BY id")
        val lnkRows = s.query("SELECT * FROM links")
        val (orderedCategories, _) = readOrderedCategoriesCon(s)
        val pmCfg = normalizePrivacyMaskConfig(getMeta(s, "privacy_mask_config"), strict = false)

        val root = buildJsonObject {
            put("version", 2)
            put("exported_at", nowIso())
            put(
                "accounts",
                buildJsonArray {
                    for (r in accRows) {
                        val pw = VaultCrypto.decryptField(k, r.getStringOrNull("password_enc"))
                        val totpEnc = r.getStringOrNull("totp_enc")
                        val totpSecret = if (!totpEnc.isNullOrEmpty()) VaultCrypto.decryptField(k, totpEnc) else ""
                        // 普通自定义字段与 2FA 备用验证码分列导出：保留名条目绝不外泄到 custom_fields
                        val (normalCf, rcCodes) = splitCustomFieldsEnc(
                            k,
                            r.getStringOrNull("custom_fields_enc"),
                            ignoreErrors = true,
                        )
                        val cfElement: JsonElement = buildJsonArray {
                            for (f in normalCf) {
                                add(
                                    buildJsonObject {
                                        put("label", f.label)
                                        put("value", f.value)
                                        put("secret", f.secret)
                                    },
                                )
                            }
                        }
                        add(
                            buildJsonObject {
                                put("id", r.getLong("id"))
                                put("platform", r.getString("platform"))
                                put("username", r.getStringOrNull("username").orEmpty())
                                put("url", r.getStringOrNull("url").orEmpty())
                                put("category", r.getStringOrNull("category").orEmpty())
                                put("note", r.getStringOrNull("note").orEmpty())
                                put("pinned", r.getInt("pinned"))
                                put("created_at", r.getStringOrNull("created_at").orEmpty())
                                put("updated_at", r.getStringOrNull("updated_at").orEmpty())
                                put("password", pw)
                                put("totp_secret", totpSecret)
                                put("custom_fields", cfElement)
                                put("recovery_codes", buildJsonArray { rcCodes.forEach { add(JsonPrimitive(it)) } })
                            },
                        )
                    }
                },
            )
            put(
                "identities",
                buildJsonArray {
                    for (r in idRows) {
                        add(
                            buildJsonObject {
                                put("id", r.getLong("id"))
                                put("kind", r.getString("kind"))
                                put("value", r.getString("value"))
                                put("label", r.getStringOrNull("label").orEmpty())
                                put("ownership", r.getString("ownership"))
                                put("owner_note", r.getStringOrNull("owner_note").orEmpty())
                                put("note", r.getStringOrNull("note").orEmpty())
                                put("created_at", r.getStringOrNull("created_at").orEmpty())
                                put("updated_at", r.getStringOrNull("updated_at").orEmpty())
                            },
                        )
                    }
                },
            )
            put(
                "links",
                buildJsonArray {
                    for (r in lnkRows) {
                        add(
                            buildJsonObject {
                                put("account_id", r.getLong("account_id"))
                                put("identity_id", r.getLong("identity_id"))
                                put("relation", r.getString("relation"))
                            },
                        )
                    }
                },
            )
            put("categories", buildJsonArray { orderedCategories.forEach { add(JsonPrimitive(it)) } })
            put("privacy_mask_config", privacyMaskConfigJson(pmCfg))
        }
        Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), root)
    }

    fun importPlainJson(rawJson: String, mode: String = "merge"): PlainImportStats = synchronized(ioLock) {
        val obj = try {
            json.parseToJsonElement(rawJson).jsonObject
        } catch (e: Exception) {
            throw IllegalArgumentException("导入文件不是有效 JSON", e)
        }
        val rawAccounts = obj["accounts"] as? JsonArray
            ?: throw IllegalArgumentException("导入文件缺少 accounts 数组")
        val rawIdentities = obj["identities"] as? JsonArray ?: JsonArray(emptyList())
        val rawLinks = obj["links"] as? JsonArray ?: JsonArray(emptyList())
        val rawCategories = obj["categories"] as? JsonArray ?: JsonArray(emptyList())
        val rawPmCfg = obj["privacy_mask_config"] as? JsonObject

        val s = requireSession()
        val k = requireKey()
        val today = todayIso()
        val now = nowIso()

        var addedIdentities = 0
        var addedAccounts = 0
        var skippedAccounts = 0
        var addedLinks = 0
        var addedCategories = 0
        var importedPm = false

        val oldIdToNewIdent = HashMap<Long, Long>()
        val oldIdToNewAcc = HashMap<Long, Long>()

        withWriteTransaction(s) {
            materializeCategoriesCon(s, now)
            if (rawPmCfg != null && getMeta(s, "privacy_mask_config").isNullOrEmpty()) {
                val normPm = normalizePrivacyMaskConfig(rawPmCfg.toString(), strict = false)
                setMeta(s, "privacy_mask_config", encodePrivacyMaskConfig(normPm))
                importedPm = true
            }
            for (el in rawCategories) {
                val cName = normalizeCategoryInput(el.jsonPrimitive.content)
                if (cName.isNotEmpty() && cName.length <= 60) {
                    if (ensureCategoryExistsCon(s, cName, now)) addedCategories++
                }
            }

            val existingIdents = HashMap<Pair<String, String>, Long>()
            for (r in s.query("SELECT id, kind, value FROM identities")) {
                existingIdents[r.getString("kind") to r.getString("value").trim().lowercase()] = r.getLong("id")
            }

            for (el in rawIdentities) {
                val ident = el as? JsonObject ?: continue
                val kind = ident.str("kind").ifEmpty { "email" }
                val value = ident.str("value")
                if (value.isEmpty()) continue
                val keyPair = kind to value.lowercase()
                val newIid = existingIdents[keyPair] ?: run {
                    val inserted = s.insert(
                        "INSERT INTO identities(kind,value,label,ownership,owner_note,note,created_at,updated_at) " +
                            "VALUES(?,?,?,?,?,?,?,?)",
                        listOf(
                            kind,
                            value,
                            ident.str("label"),
                            ident.str("ownership").ifEmpty { "self" },
                            ident.str("owner_note"),
                            ident.str("note"),
                            ident.str("created_at").ifEmpty { today },
                            ident.str("updated_at").ifEmpty { now },
                        ),
                    )
                    existingIdents[keyPair] = inserted
                    addedIdentities++
                    inserted
                }
                val oldId = ident["id"]?.jsonPrimitive?.longOrNull
                if (oldId != null) oldIdToNewIdent[oldId] = newIid
            }

            val existingAccs = HashMap<Pair<String, String>, Long>()
            for (r in s.query("SELECT id, platform, username FROM accounts")) {
                val p = r.getString("platform").trim().lowercase()
                val u = r.getStringOrNull("username").orEmpty().trim().lowercase()
                existingAccs[p to u] = r.getLong("id")
            }

            for (el in rawAccounts) {
                val acc = el as? JsonObject ?: continue
                val platform = acc.str("platform")
                if (platform.isEmpty()) continue
                val username = acc.str("username")
                val pair = platform.lowercase() to username.lowercase()
                val oldId = acc["id"]?.jsonPrimitive?.longOrNull
                if (mode == "merge" && existingAccs.containsKey(pair)) {
                    if (oldId != null) oldIdToNewAcc[oldId] = existingAccs[pair]!!
                    skippedAccounts++
                    continue
                }

                val pwPlain = acc.rawStr("password")
                val totpPlain = acc.str("totp_secret")
                val totpEnc = if (totpPlain.isNotEmpty()) {
                    try {
                        TotpEngine.parseTotpSecret(totpPlain)
                        VaultCrypto.encryptField(k, totpPlain)
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
                val cfArr = acc["custom_fields"] as? JsonArray
                val normalCf = ArrayList<CustomFieldItem>()
                val rcExtra = ArrayList<String>()
                if (cfArr != null) {
                    for (item in cfArr) {
                        val obj = item as? JsonObject ?: continue
                        val lbl = obj.str("label")
                        if (lbl == RECOVERY_CODES_FIELD_LABEL) {
                            // 兼容旧导出：备用码可能混在 custom_fields 的保留名条目里
                            val raw = obj.rawStr("value").ifEmpty { "[]" }
                            try {
                                val arr = json.parseToJsonElement(raw) as? JsonArray
                                arr?.forEach { el ->
                                    (el as? JsonPrimitive)?.content?.let { rcExtra.add(it) }
                                }
                            } catch (_: Exception) {
                            }
                        } else {
                            normalCf.add(
                                CustomFieldItem(
                                    label = lbl,
                                    value = obj.rawStr("value"),
                                    secret = (obj["secret"] as? JsonPrimitive)?.booleanOrNull == true,
                                ),
                            )
                        }
                    }
                }
                val rcFromCol = (acc["recovery_codes"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }
                    ?: emptyList()
                val cfEnc = packCustomFieldsEnc(
                    k,
                    normalCf,
                    RecoveryCodes.normalizeList(rcFromCol + rcExtra),
                )
                val accCat = normalizeCategoryInput(acc.str("category"))
                if (accCat.isNotEmpty() && accCat.length <= 60) {
                    if (ensureCategoryExistsCon(s, accCat, now)) addedCategories++
                }
                val pinnedInt = if ((acc["pinned"]?.jsonPrimitive?.intOrNull ?: 0) != 0 ||
                    (acc["pinned"]?.jsonPrimitive?.booleanOrNull == true)
                ) {
                    1
                } else {
                    0
                }

                val newAid = s.insert(
                    "INSERT INTO accounts(platform,username,password_enc,url,category,note,pinned,totp_enc,custom_fields_enc,created_at,updated_at) " +
                        "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    listOf(
                        platform,
                        username,
                        if (pwPlain.isNotEmpty()) VaultCrypto.encryptField(k, pwPlain) else null,
                        acc.str("url"),
                        accCat,
                        acc.str("note"),
                        pinnedInt,
                        totpEnc,
                        cfEnc,
                        acc.str("created_at").ifEmpty { today },
                        acc.str("updated_at").ifEmpty { now },
                    ),
                )
                existingAccs[pair] = newAid
                addedAccounts++
                if (oldId != null) oldIdToNewAcc[oldId] = newAid
            }

            for (el in rawLinks) {
                val lnk = el as? JsonObject ?: continue
                val oldAid = lnk["account_id"]?.jsonPrimitive?.longOrNull ?: continue
                val oldIid = lnk["identity_id"]?.jsonPrimitive?.longOrNull ?: continue
                val newAid = oldIdToNewAcc[oldAid] ?: continue
                val newIid = oldIdToNewIdent[oldIid] ?: continue
                val rel = lnk.str("relation").ifEmpty { "bound" }
                addedLinks += s.execute(
                    "INSERT OR IGNORE INTO links(account_id,identity_id,relation) VALUES(?,?,?)",
                    listOf(newAid, newIid, rel),
                )
            }

            if (addedAccounts > 0 || addedIdentities > 0 || addedLinks > 0 || addedCategories > 0 || importedPm) {
                bumpRevisionCon(s)
            }
        }

        PlainImportStats(
            addedAccounts = addedAccounts,
            skippedAccounts = skippedAccounts,
            addedIdentities = addedIdentities,
            addedLinks = addedLinks,
            addedCategories = addedCategories,
        )
    }

    // ---------- 内部事务与存储细节 ----------

    private fun requireSession(): SqlSession = memSession ?: throw IllegalStateException("密码库已锁定")

    private fun requireKey(): ByteArray = keyBytes ?: throw IllegalStateException("密码库已锁定")

    private inline fun withWriteTransaction(session: SqlSession, block: () -> Unit) {
        val before = session.totalChanges()
        session.beginTransaction()
        try {
            block()
            session.setTransactionSuccessful()
        } finally {
            session.endTransaction()
        }
        if (session.totalChanges() != before) {
            flushLocked()
        }
    }

    private fun flushLocked() {
        val s = memSession ?: return
        val k = keyBytes ?: return
        // 写盘前兜底补齐跨端标识：任何插入路径（新建、导入、同步落地）都不会遗漏
        s.beginTransaction()
        try {
            ensureSyncIdentity(s)
            s.setTransactionSuccessful()
        } finally {
            s.endTransaction()
        }
        s.execute("DELETE FROM meta WHERE key IN ('hint', 'hint_positions')")
        val extractedHeader = extractHeaderMeta(s)
        val sqliteBytes = s.serializeBytes()
        val blob = VaultCrypto.buildPwv1Bytes(extractedHeader, sqliteBytes, k)
        atomicWriteBytes(blob)
        headerMeta = extractedHeader.toMutableMap()
    }

    private fun extractHeaderMeta(session: SqlSession): Map<String, String> {
        val rows = session.query("SELECT key, value FROM meta")
        val out = linkedMapOf<String, String>()
        for (r in rows) {
            val k = r.getString("key")
            val v = r.getStringOrNull("value")
            if (v != null && k in VaultCrypto.PUBLIC_HEADER_META_KEYS) {
                // 明文头里的清单只留 pub/wrap/created_at：备注名是「U 盘藏在哪」这类物理情报，
                // 锁定态不该看得见。加密区那份完整条目原样保留，不在这里改。
                if (k == "kf_entries") {
                    val projected = KeyfileCrypto.projectEntries(v)
                    if (projected != "[]") out[k] = projected
                } else {
                    out[k] = v
                }
            }
        }
        return out
    }

    /**
     * 解锁后的救援密钥自愈，返回是否需要刷盘。
     *
     * 判过期不能只看盐值：密封盒的 AAD 同时绑了 salt 与 check，只要 check 变了（例如某条路径
     * 改了 KDF 参数、或恢复时被重写），密封盒就已经解不开。所以 salt 与 check 任一不同、
     * 或清单里有条目被解析丢弃（说明数据已损坏），都要重封。
     * 另一件事是明文头对齐：旧端不认识 kf_entries，可能整键抹掉，标脏让调用方刷盘写回。
     * diskHeader 必须是刚从盘上读到的头，拿内存里的比是发现不了「盘上已缺字段」的。
     */
    private fun healKfLocked(diskHeader: Map<String, String>?): Boolean {
        val s = memSession ?: return false
        val key = keyBytes ?: return false
        val raw = getMeta(s, "kf_entries")
        var entries: List<KfEntry> = KeyfileCrypto.parseEntries(raw)
        if (entries.isEmpty()) return false
        val salt = getMeta(s, "salt").orEmpty()
        val check = getMeta(s, "check").orEmpty()
        val sealedSalt = getMeta(s, "kf_sealed_salt").orEmpty()
        val sealedCheck = getMeta(s, "kf_sealed_check").orEmpty()
        // 条目被解析丢弃（wrap 截断、重复公钥）时 parse 会少算：拿原始条数对照一下
        val stale = sealedSalt != salt || sealedCheck != check ||
            KeyfileCrypto.rawEntryCount(raw) != entries.size
        var dirty = false
        if (stale) {
            val resealed = ArrayList<KfEntry>(entries.size)
            for (entry in entries) {
                val pub = try {
                    Base64.getDecoder().decode(entry.pub)
                } catch (_: Exception) {
                    continue
                }
                val box = try {
                    KeyfileCrypto.sealMasterKey(key, pub, salt, check)
                } catch (_: Exception) {
                    continue
                }
                resealed.add(entry.copy(wrap = Base64.getEncoder().encodeToString(box)))
            }
            // 一条都封不上说明库本身有问题，不拿空表覆盖（宁可留着旧盒子等人工处理）
            if (resealed.isEmpty()) return false
            entries = resealed
            // 这里只改内存、不自己刷盘：调用方拿到 dirty 后会统一 flush 一次，
            // 避免在「重封完成」与「头也对齐」之间多写一个中间态。
            s.beginTransaction()
            try {
                setMeta(s, "kf_entries", KeyfileCrypto.serializeEntries(entries))
                setMeta(s, "kf_sealed_salt", salt)
                setMeta(s, "kf_sealed_check", check)
                s.setTransactionSuccessful()
            } finally {
                s.endTransaction()
            }
            dirty = true
        }
        // 语义级比较（逐项比 pub/wrap/created_at），不比原始字符串：
        // 另一端可能把 "/" 转义成 "\/"，字符串一比就会每轮同步都误判「头落后」而重写整库。
        val diskEntries = KeyfileCrypto.parseEntries((diskHeader ?: emptyMap())["kf_entries"].orEmpty())
        if (!KeyfileCrypto.headerProjectionEquals(entries, diskEntries)) {
            dirty = true
        }
        return dirty
    }

    private fun mountPwv1Con(session: SqlSession, rawHeader: Map<String, String>): Map<String, String> {
        // 加密区里的 kf_entries 带备注名，比明文头的投影更全：先留住再覆写，否则挂载一次就丢备注
        val memKf = session.queryOne("SELECT value FROM meta WHERE key='kf_entries'")
            ?.getStringOrNull("value").orEmpty()
        session.beginTransaction()
        try {
            for ((mk, mv) in rawHeader) {
                if (mk !in VaultCrypto.PUBLIC_HEADER_META_KEYS && mk !in VaultCrypto.DEPRECATED_META_KEYS) {
                    session.execute("INSERT OR IGNORE INTO meta(key, value) VALUES(?,?)", listOf(mk, mv))
                }
            }
            val wipeKeys = (VaultCrypto.PUBLIC_HEADER_META_KEYS + VaultCrypto.DEPRECATED_META_KEYS).toList()
            val placeholders = wipeKeys.joinToString(",") { "?" }
            session.execute("DELETE FROM meta WHERE key IN ($placeholders)", wipeKeys)
            val publicHeader = linkedMapOf<String, String>()
            for ((mk, mv) in rawHeader) {
                if (mk in VaultCrypto.PUBLIC_HEADER_META_KEYS) {
                    publicHeader[mk] = mv
                    session.execute("INSERT OR REPLACE INTO meta(key, value) VALUES(?,?)", listOf(mk, mv))
                }
            }
            if (memKf.isNotBlank() && KeyfileCrypto.parseEntries(memKf).isNotEmpty()) {
                // 以加密区为准：头里的投影只是兜底（旧端可能把整个键抹了）
                session.execute(
                    "INSERT OR REPLACE INTO meta(key, value) VALUES('kf_entries', ?)",
                    listOf(memKf),
                )
                publicHeader["kf_entries"] = KeyfileCrypto.projectEntries(memKf)
            }
            session.setTransactionSuccessful()
            return publicHeader
        } finally {
            session.endTransaction()
        }
    }

    private fun verifyPwv1Roundtrip(
        blob: ByteArray,
        key: ByteArray,
        expectedAccounts: Int,
        expectedIdentities: Int,
    ) {
        val parts = VaultCrypto.parsePwv1Bytes(blob)
        val sqliteBytes = VaultCrypto.decryptPwv1Payload(key, parts.nonce, parts.ciphertext)
        sqlEngine.openFromBytes(sqliteBytes).use { check ->
            val gotAcc = check.queryOne("SELECT COUNT(*) AS c FROM accounts")?.getInt("c") ?: -1
            val gotId = check.queryOne("SELECT COUNT(*) AS c FROM identities")?.getInt("c") ?: -1
            if (gotAcc != expectedAccounts || gotId != expectedIdentities) {
                throw IllegalStateException("迁移自检未通过，已中止覆盖原库")
            }
        }
    }

    private fun ensureSchema(session: SqlSession) {
        session.exec(
            """
            CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT);
            CREATE TABLE IF NOT EXISTS identities(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              kind TEXT NOT NULL DEFAULT 'email',
              value TEXT NOT NULL,
              label TEXT,
              ownership TEXT NOT NULL DEFAULT 'self',
              owner_note TEXT,
              note TEXT
            );
            CREATE TABLE IF NOT EXISTS accounts(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              platform TEXT NOT NULL,
              username TEXT,
              password_enc TEXT,
              url TEXT,
              category TEXT,
              note TEXT
            );
            CREATE TABLE IF NOT EXISTS links(
              account_id INTEGER NOT NULL,
              identity_id INTEGER NOT NULL,
              relation TEXT NOT NULL DEFAULT 'bound',
              PRIMARY KEY(account_id, identity_id)
            );
            CREATE TABLE IF NOT EXISTS password_history(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              account_id INTEGER NOT NULL,
              password_enc TEXT NOT NULL,
              changed_at TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS categories(
              name TEXT PRIMARY KEY,
              sort_order INTEGER NOT NULL DEFAULT 0,
              created_at TEXT,
              updated_at TEXT
            );
            CREATE TABLE IF NOT EXISTS trash(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              entity TEXT NOT NULL,
              entity_uid TEXT,
              label TEXT,
              payload TEXT NOT NULL,
              deleted_at TEXT NOT NULL
            );
            -- 附件表：手机端不做附件界面，但必须认得它——换主密码时要重封里面的密文，
            -- 否则手机改一次密码，电脑上的附件就全打不开了。
            CREATE TABLE IF NOT EXISTS attachments(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              account_id INTEGER NOT NULL,
              account_uid TEXT,
              name TEXT NOT NULL,
              mime TEXT,
              size INTEGER NOT NULL DEFAULT 0,
              data_enc BLOB NOT NULL,
              created_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_attach_acc ON attachments(account_id);
            CREATE INDEX IF NOT EXISTS idx_pw_hist_acc ON password_history(account_id, id DESC);
            CREATE INDEX IF NOT EXISTS idx_links_acc ON links(account_id);
            CREATE INDEX IF NOT EXISTS idx_links_ident ON links(identity_id);
            """.trimIndent(),
        )
        val schemaMigrations = listOf(
            "accounts" to listOf(
                "created_at" to "TEXT",
                "updated_at" to "TEXT",
                "pinned" to "INTEGER NOT NULL DEFAULT 0",
                "totp_enc" to "TEXT",
                "custom_fields_enc" to "TEXT",
            ),
            "identities" to listOf("created_at" to "TEXT", "updated_at" to "TEXT"),
        )
        for ((table, cols) in schemaMigrations) {
            val existing = session.query("PRAGMA table_info($table)").map { it.getString("name") }.toSet()
            for ((col, def) in cols) {
                if (col !in existing) {
                    session.exec("ALTER TABLE $table ADD COLUMN $col $def")
                }
            }
        }
        ensureSyncIdentity(session)
    }

    /**
     * 把库补齐到「能参与跨端同步」的形态：稳定 uid、跨端外键、墓碑表、库级身份。
     *
     * 设计取舍：
     * - 挂在每次写盘前（flushLocked）而不是逐个 INSERT 改，任何写入路径（新建/导入/同步落地）
     *   都不会漏出无 uid 的行；迁移与重跑都幂等。
     * - uid 用 SecureRandom 逐行生成，不用 SQL 的 randomblob——安卓 JVM 单测与真机行为必须一致。
     * - 只补不改：已有 uid 一律保留。
     * - 不把 device_id 写进 meta：整库下发会把手机的身份覆盖成电脑的。
     */
    private fun ensureSyncIdentity(session: SqlSession): Boolean {
        var changed = false
        if (!syncIdentityEnsured) {
            for (table in listOf("accounts", "identities", "links", "categories")) {
                val cols = session.query("PRAGMA table_info($table)").map { it.getString("name") }.toSet()
                if ("uid" !in cols) {
                    session.exec("ALTER TABLE $table ADD COLUMN uid TEXT")
                    changed = true
                }
                if ("device_id" !in cols) {
                    session.exec("ALTER TABLE $table ADD COLUMN device_id TEXT")
                    changed = true
                }
                if (table == "links" && "updated_at" !in cols) {
                    session.exec("ALTER TABLE links ADD COLUMN updated_at TEXT")
                    changed = true
                }
            }
            val phCols = session.query("PRAGMA table_info(password_history)").map { it.getString("name") }.toSet()
            if ("uid" !in phCols) {
                session.exec("ALTER TABLE password_history ADD COLUMN uid TEXT")
                changed = true
            }
            if ("account_uid" !in phCols) {
                session.exec("ALTER TABLE password_history ADD COLUMN account_uid TEXT")
                changed = true
            }
            val linkCols = session.query("PRAGMA table_info(links)").map { it.getString("name") }.toSet()
            for (col in listOf("account_uid", "identity_uid")) {
                if (col !in linkCols) {
                    session.exec("ALTER TABLE links ADD COLUMN $col TEXT")
                    changed = true
                }
            }

            session.exec(
                """
                CREATE TABLE IF NOT EXISTS tombstones(
                  entity_type TEXT NOT NULL,
                  entity_uid TEXT NOT NULL,
                  deleted_by TEXT,
                  deleted_rev INTEGER NOT NULL DEFAULT 0,
                  acked_sync_id TEXT,
                  acked_at TEXT,
                  PRIMARY KEY(entity_type, entity_uid)
                );
                """.trimIndent(),
            )
            for (table in listOf("accounts", "identities", "links", "categories", "password_history")) {
                session.exec("CREATE UNIQUE INDEX IF NOT EXISTS idx_${table}_uid ON $table(uid)")
            }
            if (getMeta(session, "vault_id").isNullOrBlank()) {
                setMeta(session, "vault_id", SyncProtocol.newUid())
                changed = true
            }
            if (getMeta(session, "key_epoch").isNullOrBlank()) {
                setMeta(session, "key_epoch", "1")
                changed = true
            }
            if (getMeta(session, "key_id").isNullOrBlank()) {
                setMeta(session, "key_id", SyncProtocol.newUid())
                changed = true
            }
            syncIdentityEnsured = true
        }

        for (table in listOf("accounts", "identities", "links", "categories", "password_history")) {
            val rows = session.query("SELECT rowid AS rid FROM $table WHERE uid IS NULL OR uid = ''")
            for (r in rows) {
                session.execute(
                    "UPDATE $table SET uid=? WHERE rowid=?",
                    listOf(SyncProtocol.newUid(), r.getLong("rid")),
                )
                changed = true
            }
        }

        // 跨端外键：整数 id 各端自增、含义不同，一律只认父表的 uid
        for ((child, col, parent, fk) in listOf(
            listOf("links", "account_uid", "accounts", "account_id"),
            listOf("links", "identity_uid", "identities", "identity_id"),
            listOf("password_history", "account_uid", "accounts", "account_id"),
        )) {
            val c = session.execute(
                "UPDATE $child SET $col = (SELECT uid FROM $parent WHERE $parent.id = $child.$fk) " +
                    "WHERE ($col IS NULL OR $col = '') " +
                    "AND EXISTS (SELECT 1 FROM $parent WHERE $parent.id = $child.$fk)",
            )
            if (c > 0) changed = true
        }

        return changed
    }

    /** 删除即写墓碑：记录「哪台设备、哪一版删的」，供下一轮同步传播删除用。 */
    private fun writeTombstone(session: SqlSession, entityType: String, entityUid: String?) {
        if (entityUid.isNullOrEmpty()) return
        val rev = getMeta(session, "vault_rev")?.toIntOrNull() ?: 0
        session.execute(
            "INSERT OR REPLACE INTO tombstones(entity_type, entity_uid, deleted_by, deleted_rev, " +
                "acked_sync_id, acked_at) VALUES(?,?,?,?,NULL,NULL)",
            listOf(entityType, entityUid, deviceIdProvider(), rev),
        )
    }

    private fun recordPasswordHistory(session: SqlSession, accountId: Long, oldEnc: String?) {
        // 只追加、不截断：同步层按「账号 uid + 明文」只增求并集，库内硬删会让两端摘要不一致
        if (oldEnc.isNullOrEmpty()) return
        session.execute(
            "INSERT INTO password_history(account_id, password_enc, changed_at) VALUES(?,?,?)",
            listOf(accountId, oldEnc, nowIso()),
        )
    }

    private fun bumpRevisionCon(session: SqlSession) {
        val rev = getMeta(session, "vault_rev")?.toIntOrNull() ?: 0
        val histRaw = getMeta(session, "vault_edit_history") ?: "[]"
        val hist = try {
            Json.parseToJsonElement(histRaw).jsonArray
                .mapNotNull { it.jsonPrimitive.content.takeIf { s -> s.isNotEmpty() } }
        } catch (_: Exception) {
            emptyList()
        }
        val editId = VaultCrypto.randomHex(6)
        val nextHist = hist.takeLast(49) + editId
        setMeta(session, "vault_rev", (rev + 1).toString())
        setMeta(session, "vault_updated_at", utcNowIso())
        setMeta(session, "vault_edit_id", editId)
        setMeta(
            session,
            "vault_edit_history",
            buildJsonArray { nextHist.forEach { add(JsonPrimitive(it)) } }.toString(),
        )
    }

    private fun materializeCategoriesCon(session: SqlSession, now: String) {
        val existing = session.query("SELECT name FROM categories").map { it.getString("name") }.toSet()
        val rows = session.query(
            "SELECT TRIM(category) AS cat, COUNT(*) AS cnt " +
                "FROM accounts " +
                "WHERE category IS NOT NULL AND TRIM(category) != '' AND TRIM(category) != '未分类' " +
                "GROUP BY TRIM(category) " +
                "ORDER BY cnt DESC, cat COLLATE NOCASE ASC",
        )
        val missing = rows.map { it.getString("cat") }.filter { it !in existing }
        if (missing.isEmpty()) return
        val maxOrder = session.queryOne("SELECT COALESCE(MAX(sort_order), -1) AS m FROM categories")?.getInt("m") ?: -1
        var nextOrder = maxOrder + 1
        for (cat in missing) {
            session.execute(
                "INSERT OR IGNORE INTO categories(name, sort_order, created_at, updated_at) VALUES(?,?,?,?)",
                listOf(cat, nextOrder, now, now),
            )
            nextOrder++
        }
    }

    private fun ensureCategoryExistsCon(session: SqlSession, name: String, now: String): Boolean {
        val clean = normalizeCategoryInput(name)
        if (clean.isEmpty()) return false
        if (session.queryOne("SELECT 1 FROM categories WHERE name=?", listOf(clean)) != null) return false
        val maxOrder = session.queryOne("SELECT COALESCE(MAX(sort_order), -1) AS m FROM categories")?.getInt("m") ?: -1
        session.execute(
            "INSERT INTO categories(name, sort_order, created_at, updated_at) VALUES(?,?,?,?)",
            listOf(clean, maxOrder + 1, now, now),
        )
        return true
    }

    private fun readOrderedCategoriesCon(session: SqlSession): Pair<List<String>, Int?> {
        val hasTbl = session.queryOne(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='categories'",
        ) != null
        val saved = if (hasTbl) {
            session.query("SELECT name FROM categories ORDER BY sort_order ASC, rowid ASC")
                .map { it.getString("name") }
                .filter { it.isNotEmpty() && it != "未分类" }
        } else {
            emptyList()
        }
        val savedSet = saved.toSet()
        val accRows = session.query(
            "SELECT TRIM(category) AS cat, COUNT(*) AS cnt " +
                "FROM accounts " +
                "WHERE category IS NOT NULL AND TRIM(category) != '' AND TRIM(category) != '未分类' " +
                "GROUP BY TRIM(category)",
        )
        val extra = accRows
            .map { it.getString("cat") to it.getInt("cnt") }
            .filter { it.first !in savedSet }
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase() })
            .map { it.first }
        val ordered = saved + extra
        val uncatRaw = getMeta(session, "cat_uncat_index")?.trim()
        val uncatIdx = uncatRaw?.toIntOrNull()?.takeIf { it >= 0 }
        return ordered to uncatIdx
    }

    private fun privacyMaskConfigJson(cfg: PrivacyMaskConfig): JsonObject = buildJsonObject {
        put("default_on", cfg.defaultOn)
        put(
            "fields",
            buildJsonObject {
                put("username", cfg.fields.username)
                put("identities", cfg.fields.identities)
                put("url", cfg.fields.url)
                put("platform", cfg.fields.platform)
                put("category", cfg.fields.category)
            },
        )
    }

    private fun encodePrivacyMaskConfig(cfg: PrivacyMaskConfig): String =
        privacyMaskConfigJson(cfg).toString()

    private fun atomicWriteBytes(blob: ByteArray) {
        val parent = dbFile.absoluteFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmpFile = File(parent, "${dbFile.name}.${VaultCrypto.randomHex(6)}.swap")
        try {
            java.io.FileOutputStream(tmpFile).use { fos ->
                fos.write(blob)
                fos.flush()
                fos.fd.sync()
            }
            replaceWithRetry(tmpFile, dbFile)
        } finally {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
    }

    private fun replaceWithRetry(src: File, dst: File) {
        for (attempt in 0 until 5) {
            if (src.renameTo(dst)) return
            if (attempt < 4) Thread.sleep(50)
        }
        src.copyTo(dst, overwrite = true)
        src.delete()
    }

    private fun secureUnlink(file: File) {
        if (!file.isFile) return
        try {
            val len = file.length().coerceAtMost(4L * 1024L * 1024L).toInt()
            if (len > 0) {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(0)
                    raf.write(ByteArray(len))
                    raf.fd.sync()
                }
            }
            file.delete()
        } catch (_: Exception) {
        }
    }

    private fun nowIso(): String = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))
    private fun todayIso(): String = LocalDate.now().toString()
    private fun utcNowIso(): String = Instant.now().atOffset(ZoneOffset.UTC)
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'"))

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.content != "null" }?.content?.trim().orEmpty()

    private fun JsonObject.rawStr(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.content != "null" }?.content.orEmpty()
}
