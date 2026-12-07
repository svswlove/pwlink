// 职责：基于 Android Keystore 硬件安全模块实现本机生物识别（BiometricPrompt）与硬件绑定独立短 PIN 快捷解锁。
// 设计初心：手机快捷解锁凭据仅存本机 noBackupFilesDir 并绑定硬件不可导出密钥，绝不写入或篡改共享 PWV1 容器中的 Windows 端 qsalt/wrap/qenv 字段。
// 数据源与口径：按当前库 salt+check 指纹隔离保存，支持手机与电脑端长期并行各自独立快捷解锁。
// 上下游调用关系：被 PwGraphViewModel、GateScreen 与 ToolsAndSettingsScreen 调用。

package com.pwgraph.android.platform

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.pwgraph.android.core.crypto.VaultCrypto
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
private data class QuickUnlockRecord(
    val vaultFingerprint: String,
    val bioCipherB64: String? = null,
    val bioIvB64: String? = null,
    val pinOuterCipherB64: String? = null,
    val pinOuterIvB64: String? = null,
    val pinSaltB64: String? = null,
    /** 首次绑定的时间与最近一次用主密码验证的时间（毫秒）。 */
    val enrolledAt: Long = 0L,
    val lastVerifiedAt: Long = 0L,
)

@Serializable
private data class QuickUnlockStore(
    val records: Map<String, QuickUnlockRecord> = emptyMap(),
)

data class QuickUnlockCapabilities(
    val biometricHardwareAvailable: Boolean,
    val biometricEnrolledForVault: Boolean,
    val pinEnrolledForVault: Boolean,
    /** 超过 7 天没用主密码验过：快捷解锁一律让位，必须手输一次主密码。 */
    val biometricNeedsReverify: Boolean = false,
)

class KeystoreQuickUnlock(private val context: Context) {
    private val storeFile = File(context.noBackupFilesDir, "keystore_quick_unlock.json")
    private val storeLock = Any()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val BIO_ALIAS_PREFIX = "pwgraph_bio_"
        private const val PIN_ALIAS_PREFIX = "pwgraph_pin_"
        private const val PIN_SCRYPT_N = 16384
        /** 连续 7 天没有用主密码验证过，就强制回退手输一次。 */
        internal const val MAX_VERIFY_AGE_MS = 7L * 24 * 60 * 60 * 1000

        /** 验证时效判定（纯函数，便于单元测试）：从未验过也算过期。 */
        internal fun isVerifyStale(lastVerifiedAt: Long, nowMs: Long): Boolean =
            lastVerifiedAt <= 0L || (nowMs - lastVerifiedAt) > MAX_VERIFY_AGE_MS
    }

    fun vaultFingerprint(salt: String, check: String): String {
        if (salt.isEmpty() || check.isEmpty()) return ""
        return VaultCrypto.sha256Hex("$salt:$check").take(24)
    }

    fun getCapabilities(vaultFp: String): QuickUnlockCapabilities {
        val bm = BiometricManager.from(context)
        val canAuth = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        val hwOk = canAuth == BiometricManager.BIOMETRIC_SUCCESS
        val rec = loadStore().records[vaultFp]
        val bioReady = hwOk && !rec?.bioCipherB64.isNullOrEmpty() && !rec?.bioIvB64.isNullOrEmpty() &&
            hasKeystoreKey(BIO_ALIAS_PREFIX + vaultFp)
        val pinReady = !rec?.pinOuterCipherB64.isNullOrEmpty() && !rec?.pinOuterIvB64.isNullOrEmpty() &&
            !rec?.pinSaltB64.isNullOrEmpty() && hasKeystoreKey(PIN_ALIAS_PREFIX + vaultFp)
        val lastVerified = rec?.lastVerifiedAt ?: 0L
        val stale = isVerifyStale(lastVerified, System.currentTimeMillis())
        return QuickUnlockCapabilities(
            biometricHardwareAvailable = hwOk,
            biometricEnrolledForVault = bioReady && !stale,
            pinEnrolledForVault = pinReady && !stale,
            biometricNeedsReverify = (bioReady || pinReady) && stale,
        )
    }

    /** 检查当前库是否存在任何本机快捷绑定（忽略 7 天过期状态，供换钥匙失效判定用）。 */
    fun hasAnyEnrollment(vaultFp: String): Boolean {
        if (vaultFp.isEmpty()) return false
        val rec = loadStore().records[vaultFp] ?: return false
        val bioPresent = !rec.bioCipherB64.isNullOrEmpty() && !rec.bioIvB64.isNullOrEmpty() &&
            hasKeystoreKey(BIO_ALIAS_PREFIX + vaultFp)
        val pinPresent = !rec.pinOuterCipherB64.isNullOrEmpty() && !rec.pinOuterIvB64.isNullOrEmpty() &&
            !rec.pinSaltB64.isNullOrEmpty() && hasKeystoreKey(PIN_ALIAS_PREFIX + vaultFp)
        return bioPresent || pinPresent
    }

    fun enrollBiometric(
        activity: FragmentActivity,
        vaultFp: String,
        masterKey: ByteArray,
        onResult: (Result<Unit>) -> Unit,
    ) {
        if (vaultFp.isEmpty()) {
            onResult(Result.failure(IllegalStateException("库指纹为空")))
            return
        }
        try {
            val alias = BIO_ALIAS_PREFIX + vaultFp
            val secretKey = generateBiometricKey(alias)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val executor = ContextCompat.getMainExecutor(activity)
            val prompt = BiometricPrompt(
                activity,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        try {
                            val authedCipher = result.cryptoObject?.cipher
                                ?: throw IllegalStateException("未返回硬件加密上下文")
                            val enc = authedCipher.doFinal(masterKey)
                            val ivB64 = Base64.getEncoder().encodeToString(authedCipher.iv)
                            val ctB64 = Base64.getEncoder().encodeToString(enc)
                            val now = System.currentTimeMillis()
                            updateRecord(vaultFp) { cur ->
                                (cur ?: QuickUnlockRecord(vaultFp)).copy(
                                    bioCipherB64 = ctB64,
                                    bioIvB64 = ivB64,
                                    enrolledAt = if ((cur?.enrolledAt ?: 0L) > 0L) cur!!.enrolledAt else now,
                                    lastVerifiedAt = now,
                                )
                            }
                            onResult(Result.success(Unit))
                        } catch (e: Exception) {
                            onResult(Result.failure(e))
                        }
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        onResult(Result.failure(IllegalStateException(errString.toString())))
                    }

                    override fun onAuthenticationFailed() {
                        // 系统弹窗自带重试提示
                    }
                },
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("启用生物识别快捷解锁")
                .setSubtitle("验证指纹或面容以将主密钥安全绑定到本机硬件芯片")
                .setNegativeButtonText("取消")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build()
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
        } catch (e: Exception) {
            onResult(Result.failure(e))
        }
    }

    fun unlockWithBiometric(
        activity: FragmentActivity,
        vaultFp: String,
        onResult: (Result<ByteArray>) -> Unit,
    ) {
        val rec = loadStore().records[vaultFp]
        if (rec?.bioCipherB64.isNullOrEmpty() || rec?.bioIvB64.isNullOrEmpty()) {
            onResult(Result.failure(IllegalStateException("尚未为当前库开启生物识别")))
            return
        }
        if (isVerifyStale(rec!!.lastVerifiedAt, System.currentTimeMillis())) {
            onResult(Result.failure(IllegalStateException("已超过 7 天未用主密码验证，请先手输一次主密码")))
            return
        }
        try {
            val alias = BIO_ALIAS_PREFIX + vaultFp
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val secretKey = ks.getKey(alias, null) as? SecretKey
                ?: run {
                    disableBiometric(vaultFp)
                    throw IllegalStateException("本机生物识别密钥已失效，请用主密码解锁后重新绑定")
                }
            val iv = Base64.getDecoder().decode(rec.bioIvB64)
            val ct = Base64.getDecoder().decode(rec.bioCipherB64)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            try {
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            } catch (e: KeyPermanentlyInvalidatedException) {
                disableBiometric(vaultFp)
                throw IllegalStateException("系统指纹或面容已变更，旧绑定已自动清除，请用主密码解锁后重新开启", e)
            }

            val executor = ContextCompat.getMainExecutor(activity)
            val prompt = BiometricPrompt(
                activity,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        try {
                            val authedCipher = result.cryptoObject?.cipher
                                ?: throw IllegalStateException("未返回硬件解密上下文")
                            val mk = authedCipher.doFinal(ct)
                            if (mk.size != VaultCrypto.KEY_LEN) {
                                throw IllegalStateException("硬件解出的密钥长度无效")
                            }
                            onResult(Result.success(mk))
                        } catch (e: Exception) {
                            onResult(Result.failure(e))
                        }
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        onResult(Result.failure(IllegalStateException(errString.toString())))
                    }

                    override fun onAuthenticationFailed() {
                    }
                },
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("指纹 / 面容解锁密码本")
                .setSubtitle("仅使用本机 Keystore 硬件解封")
                .setNegativeButtonText("改用密码")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .build()
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
        } catch (e: Exception) {
            onResult(Result.failure(e))
        }
    }

    /** 成功用主密码（或 PIN）验证一次：刷新计时，7 天规则从这一刻重新起算。 */
    fun markVerified(vaultFp: String) {
        if (vaultFp.isEmpty()) return
        val now = System.currentTimeMillis()
        updateRecord(vaultFp) { cur ->
            (cur ?: QuickUnlockRecord(vaultFp)).copy(
                enrolledAt = if ((cur?.enrolledAt ?: 0L) > 0L) cur!!.enrolledAt else now,
                lastVerifiedAt = now,
            )
        }
    }

    fun disableBiometric(vaultFp: String) {
        deleteKeystoreKey(BIO_ALIAS_PREFIX + vaultFp)
        updateRecord(vaultFp) { cur ->
            cur?.copy(bioCipherB64 = null, bioIvB64 = null)
        }
    }

    fun enrollDevicePin(vaultFp: String, pin: String, masterKey: ByteArray) {
        val cleanPin = VaultCrypto.normalizePassword(pin.trim())
        if (cleanPin.length < 4) throw IllegalArgumentException("手机端 PIN 至少 4 位")
        val pinSaltB64 = Base64.getEncoder().encodeToString(VaultCrypto.randomBytes(16))
        val pinDerived = VaultCrypto.deriveKey(cleanPin, pinSaltB64, PIN_SCRYPT_N)
        try {
            val innerEnc = VaultCrypto.encryptField(
                pinDerived,
                Base64.getEncoder().encodeToString(masterKey),
            ) ?: throw IllegalStateException("PIN 包装失败")
            val hwKey = getOrCreatePinHardwareKey(PIN_ALIAS_PREFIX + vaultFp)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, hwKey)
            val outerBytes = cipher.doFinal(innerEnc.toByteArray(Charsets.UTF_8))
            val outerB64 = Base64.getEncoder().encodeToString(outerBytes)
            val ivB64 = Base64.getEncoder().encodeToString(cipher.iv)
            updateRecord(vaultFp) { cur ->
                (cur ?: QuickUnlockRecord(vaultFp)).copy(
                    pinOuterCipherB64 = outerB64,
                    pinOuterIvB64 = ivB64,
                    pinSaltB64 = pinSaltB64,
                )
            }
        } finally {
            pinDerived.fill(0)
        }
    }

    fun unlockWithDevicePin(vaultFp: String, pin: String): ByteArray {
        val rec = loadStore().records[vaultFp]
        if (rec?.pinOuterCipherB64.isNullOrEmpty() || rec?.pinOuterIvB64.isNullOrEmpty() || rec?.pinSaltB64.isNullOrEmpty()) {
            throw IllegalStateException("尚未设置手机端快捷 PIN")
        }
        if (isVerifyStale(rec!!.lastVerifiedAt, System.currentTimeMillis())) {
            throw SecurityException("已超过 7 天未用主密码验证，请先手输一次主密码")
        }
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val hwKey = ks.getKey(PIN_ALIAS_PREFIX + vaultFp, null) as? SecretKey
            ?: throw IllegalStateException("手机硬件 PIN 密钥已失效，请用主密码解锁")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = Base64.getDecoder().decode(rec.pinOuterIvB64)
        cipher.init(Cipher.DECRYPT_MODE, hwKey, GCMParameterSpec(128, iv))
        val innerEnc = String(
            cipher.doFinal(Base64.getDecoder().decode(rec.pinOuterCipherB64)),
            Charsets.UTF_8,
        )

        for (cand in VaultCrypto.unlockCandidates(pin)) {
            val pinKey = VaultCrypto.deriveKey(cand, rec.pinSaltB64!!, PIN_SCRYPT_N)
            try {
                val mkB64 = VaultCrypto.decryptField(pinKey, innerEnc)
                val mk = Base64.getDecoder().decode(mkB64)
                if (mk.size == VaultCrypto.KEY_LEN) return mk
                mk.fill(0)
            } catch (_: Exception) {
            } finally {
                pinKey.fill(0)
            }
        }
        throw SecurityException("手机端 PIN 不正确")
    }

    fun disableDevicePin(vaultFp: String) {
        deleteKeystoreKey(PIN_ALIAS_PREFIX + vaultFp)
        updateRecord(vaultFp) { cur ->
            cur?.copy(pinOuterCipherB64 = null, pinOuterIvB64 = null, pinSaltB64 = null)
        }
    }

    fun clearVaultBindings(vaultFp: String) {
        deleteKeystoreKey(BIO_ALIAS_PREFIX + vaultFp)
        deleteKeystoreKey(PIN_ALIAS_PREFIX + vaultFp)
        val store = loadStore()
        val next = store.records.toMutableMap()
        next.remove(vaultFp)
        saveStore(QuickUnlockStore(next))
    }

    private fun generateBiometricKey(alias: String): SecretKey {
        deleteKeystoreKey(alias)
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    private fun getOrCreatePinHardwareKey(alias: String): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    private fun hasKeystoreKey(alias: String): Boolean = try {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        ks.containsAlias(alias)
    } catch (_: Exception) {
        false
    }

    private fun deleteKeystoreKey(alias: String) {
        try {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        } catch (_: Exception) {
        }
    }

    private fun loadStore(): QuickUnlockStore = synchronized(storeLock) {
        if (!storeFile.isFile) return QuickUnlockStore()
        return try {
            json.decodeFromString<QuickUnlockStore>(storeFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            QuickUnlockStore()
        }
    }

    private fun saveStore(store: QuickUnlockStore) = synchronized(storeLock) {
        val parent = storeFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent ?: storeFile.absoluteFile.parentFile, "${storeFile.name}.tmp")
        try {
            java.io.FileOutputStream(tmp).use { fos ->
                fos.write(json.encodeToString(store).toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(storeFile)) {
                tmp.copyTo(storeFile, overwrite = true)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun updateRecord(vaultFp: String, transform: (QuickUnlockRecord?) -> QuickUnlockRecord?) = synchronized(storeLock) {
        val store = loadStore()
        val next = store.records.toMutableMap()
        val updated = transform(next[vaultFp])
        if (updated == null) next.remove(vaultFp) else next[vaultFp] = updated
        saveStore(QuickUnlockStore(next))
    }
}
