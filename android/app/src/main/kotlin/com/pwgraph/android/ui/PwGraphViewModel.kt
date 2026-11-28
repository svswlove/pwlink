// 职责：管理 pwgraph Android 应用全量状态机，包括门禁解锁、内存态待确认速记、空闲与切后台锁屏、隐私遮罩、多选批量改分组、图谱状态、2FA 定时刷新、安全剪贴板倒计时与 SAF 同步。
// 设计初心：将密码学解锁生命周期与所有敏感操作收口在单一 ViewModel，确保锁库或超时立即清零内存密钥、明文快照与剪贴板。
// 数据源与口径：下游驱动 VaultRepository、KeystoreQuickUnlock、SafSyncManager 与 SecureClipboardController。
// 上下游调用关系：由 MainActivity 注入并驱动 PwGraphApp 全部 Compose 页面。

package com.pwgraph.android.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pwgraph.android.core.crypto.AuthRateLimiter
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.crypto.VaultCrypto
import com.pwgraph.android.core.graph.GraphFilter
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.CustomFieldItem
import com.pwgraph.android.core.model.IdentityDraft
import com.pwgraph.android.core.model.IdentityItem
import com.pwgraph.android.core.model.PasswordHistoryItem
import com.pwgraph.android.core.model.PendingQuickAddItem
import com.pwgraph.android.core.model.PlainImportStats
import com.pwgraph.android.core.model.PrivacyMaskConfig
import com.pwgraph.android.core.model.StoredTotpAccount
import com.pwgraph.android.core.model.SyncRelation
import com.pwgraph.android.core.model.SyncStatusInfo
import com.pwgraph.android.core.model.TotpCodeResult
import com.pwgraph.android.core.model.VaultPublicStatus
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.platform.AndroidSqliteEngine
import com.pwgraph.android.platform.KeystoreQuickUnlock
import com.pwgraph.android.platform.QuickUnlockCapabilities
import com.pwgraph.android.platform.SafSyncManager
import com.pwgraph.android.platform.SecureClipboardController
import com.pwgraph.android.platform.SyncConflictException
import com.pwgraph.android.platform.SyncHistoryEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate

enum class AppTab(val label: String) {
    VAULT("密码库"),
    GRAPH("关系图谱"),
    IDENTITIES("身份簿"),
    WATCHTOWER("安全体检"),
    TOOLS("工具与设置"),
}

enum class VaultLayoutMode(val label: String) {
    LIST("列表"),
    MATRIX("卡片矩阵"),
}

enum class VaultSortMode(val label: String) {
    PLATFORM("按平台"),
    UPDATED("按修改时间"),
    RECENT("按创建时间"),
}

enum class IdentityFilterMode(val label: String) {
    ALL("全部"),
    EMAIL("邮箱"),
    PHONE("手机"),
    OTHER("他人号"),
    IDLE("闲置"),
}

enum class StepUpAction {
    EXPORT_PLAIN_JSON,
    CREATE_KEYFILE,
}

data class PendingStepUpRequest(
    val action: StepUpAction,
    val title: String,
    val description: String,
)

class PwGraphViewModel(application: Application) : AndroidViewModel(application) {
    // 切后台宽限期：足够完成「复制 → 切到另一个应用粘贴 → 切回」的往返，超时立即锁库
    private val BACKGROUND_LOCK_GRACE_MS = 60_000L
    private val prefs = application.getSharedPreferences("pwgraph_ui_prefs", Context.MODE_PRIVATE)
    private val sqlEngine = AndroidSqliteEngine(application)
    val safSync = SafSyncManager(application, sqlEngine)
    private val repo = VaultRepository(safSync.getVaultFile(), sqlEngine)
    val quickUnlock = KeystoreQuickUnlock(application)
    private val clipboard = SecureClipboardController(application)
    private val rateLimiter = AuthRateLimiter()

    // 主题默认跟随系统；用户手动改过一次才记住自己的选择。
    var darkTheme by mutableStateOf(
        prefs.getBoolean(
            "dark_theme",
            (application.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES,
        )
    )
        private set
    var flagSecureEnabled by mutableStateOf(prefs.getBoolean("flag_secure", true))
        private set
    var blurShieldEnabled by mutableStateOf(prefs.getBoolean("blur_shield", true))
        private set
    var isAppInBackground by mutableStateOf(false)
        private set
    var suppressShieldOnce by mutableStateOf(false)
        private set

    var isUnlocked by mutableStateOf(false)
        private set
    var isBusy by mutableStateOf(false)
        private set
    var busyMessage by mutableStateOf("")
        private set

    var publicStatus by mutableStateOf(
        VaultPublicStatus(
            exists = false, initialized = false, isPwv1 = false,
            hasQuick = false, hasKeyfile = false, pwMode = "single", pwGroups = 4,
            name = "", hintText = "", bootLock = false, salt = "", check = "",
            kdfN = VaultCrypto.SCRYPT_N_STRONG,
        ),
    )
        private set
    var quickCaps by mutableStateOf(QuickUnlockCapabilities(false, false, false))
        private set
    var snapshot by mutableStateOf<VaultSnapshot?>(null)
        private set

    var activeTab by mutableStateOf(AppTab.VAULT)
    var vaultLayoutMode by mutableStateOf(
        if (prefs.getString("vault_layout", "list") == "matrix") VaultLayoutMode.MATRIX else VaultLayoutMode.LIST,
    )
        private set
    var vaultSortMode by mutableStateOf(VaultSortMode.PLATFORM)
    var searchQuery by mutableStateOf("")
    var categoryFilter by mutableStateOf("") // ""=全部, "__uncat__"=未分类, 其余为分组名
    var onlyPinnedFilter by mutableStateOf(false)
    var onlyIssuesFilter by mutableStateOf(false)

    var privacyMask by mutableStateOf(true)
        private set
    var revealedAccountIds by mutableStateOf(emptySet<Long>())
        private set
    var revealedIdentityIds by mutableStateOf(emptySet<Long>())
        private set

    // 触屏多选批量改分组
    var selectedAccountIds by mutableStateOf(emptySet<Long>())
        private set

    // 关系图谱状态
    var graphHops by mutableIntStateOf(2)
    var graphFilter by mutableStateOf(GraphFilter.ALL)
    var graphFocusNodeId by mutableStateOf<String?>(null)
    var graphSelectedNodeId by mutableStateOf<String?>(null)

    // 身份簿筛选
    var identityFilter by mutableStateOf(IdentityFilterMode.ALL)

    // 2FA 验证器实时态
    var totpAccounts by mutableStateOf<List<StoredTotpAccount>>(emptyList())
        private set
    var totpShowCodes by mutableStateOf(false)
    var totpRevealedIds by mutableStateOf(emptySet<Long>())
        private set
    var totpPreviewSecret by mutableStateOf("")
    var totpPreviewResult by mutableStateOf<TotpCodeResult?>(null)
        private set
    var totpPreviewIssuer by mutableStateOf("")
        private set
    var totpPreviewLabel by mutableStateOf("")
        private set
    var totpPreviewError by mutableStateOf<String?>(null)
        private set

    // 跨端手动同步状态
    var syncStatus by mutableStateOf<SyncStatusInfo?>(null)
        private set
    var syncHistory by mutableStateOf<List<SyncHistoryEntry>>(emptyList())
        private set
    var autoLockMinutes by mutableIntStateOf(VaultRepository.DEFAULT_AUTO_LOCK_MINUTES)
        private set
    var vaultPreferences by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    // 免解锁内存速记暂存区
    val pendingQueue = mutableStateListOf<PendingQuickAddItem>()
    private var pendingSeq = 0L
    var showPendingReviewDialog by mutableStateOf(false)

    // 高危二次验密请求
    var stepUpRequest by mutableStateOf<PendingStepUpRequest?>(null)
    var pendingExportCallback: ((String) -> Unit)? = null
    var pendingKeyfileCallback: ((String) -> Unit)? = null

    // 剪贴板倒计时与提示消息
    var clipboardRemainingSec by mutableIntStateOf(0)
        private set
    var toastMessage by mutableStateOf<String?>(null)
        private set
    var toastIsError by mutableStateOf(false)
        private set
    var gateError by mutableStateOf<String?>(null)

    private var lastActiveAtMs by mutableLongStateOf(System.currentTimeMillis())
    private var backgroundedAtMs by mutableLongStateOf(0L)

    init {
        refreshPublicStatus()
        startTimers()
    }

    private fun startTimers() {
        viewModelScope.launch {
            while (true) {
                delay(1000L)
                // 1. 剪贴板 30s 到期清理
                val rem = clipboard.remainingSeconds()
                if (rem == 0 && clipboardRemainingSec > 0) {
                    clipboard.clearIfMatched()
                }
                clipboardRemainingSec = rem

                // 2. 空闲自动锁屏
                if (isUnlocked && autoLockMinutes > 0) {
                    val idleMs = System.currentTimeMillis() - lastActiveAtMs
                    if (idleMs >= autoLockMinutes * 60_000L) {
                        lockVault("长时间未操作，已自动锁定")
                    }
                }

                // 3. 切后台超过 60 秒自动锁屏保护
                if (isUnlocked && isAppInBackground && backgroundedAtMs > 0L) {
                    val bgMs = System.currentTimeMillis() - backgroundedAtMs
                    if (bgMs >= BACKGROUND_LOCK_GRACE_MS) {
                        lockVault("应用已在后台挂起，已自动锁定")
                    }
                }

                // 4. 验证器仅在前台且处于 TOOLS 页时刷新倒计时
                if (isUnlocked && !isAppInBackground && activeTab == AppTab.TOOLS) {
                    refreshTotpLive()
                }
            }
        }
    }

    fun touchActivity() {
        lastActiveAtMs = System.currentTimeMillis()
    }

    fun onAppForeground() {
        // 后台冻结会让计时协程停摆，回前台时必须先算一次「到底在后台待了多久」，
        // 否则清掉时间戳就等于把后台解锁状态永久放行。
        val backgroundMs = if (backgroundedAtMs > 0L) System.currentTimeMillis() - backgroundedAtMs else 0L
        isAppInBackground = false
        backgroundedAtMs = 0L
        suppressShieldOnce = false
        if (isUnlocked && backgroundMs >= BACKGROUND_LOCK_GRACE_MS) {
            lockVault("应用在后台停留超过 ${BACKGROUND_LOCK_GRACE_MS / 1000} 秒，已自动锁定")
            return
        }
        if (isUnlocked && activeTab == AppTab.TOOLS) {
            refreshTotpLive()
        }
    }

    fun onAppBackground() {
        isAppInBackground = true
        backgroundedAtMs = System.currentTimeMillis()
    }

    fun suppressShieldForPicker() {
        suppressShieldOnce = true
    }

    fun clearToast() {
        toastMessage = null
    }

    fun showToast(msg: String, isError: Boolean = false) {
        showBubble(msg, isError)
    }

    /** 系统级浮层提示：深色半透明小气泡，浮在应用之上，不占版面、不拦操作，1 秒后收起。 */
    private fun showBubble(message: String, isError: Boolean = false) {
        val ctx = getApplication<android.app.Application>()
        val dp = ctx.resources.displayMetrics.density
        val bg = if (isError) android.graphics.Color.argb(120, 140, 30, 30)
        else android.graphics.Color.argb(110, 18, 20, 26)
        val tv = android.widget.TextView(ctx).apply {
            setText(message)
            setTextColor(android.graphics.Color.argb(220, 255, 255, 255))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding((14 * dp).toInt(), (9 * dp).toInt(), (14 * dp).toInt(), (9 * dp).toInt())
            setBackground(android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 20 * dp
                setColor(bg)
            })
        }
        val toast = android.widget.Toast(ctx)
        toast.view = tv
        toast.duration = android.widget.Toast.LENGTH_SHORT
        toast.show()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ toast.cancel() }, 1000L)
    }

    fun toggleDarkTheme() {
        darkTheme = !darkTheme
        prefs.edit().putBoolean("dark_theme", darkTheme).apply()
    }

    fun setFlagSecure(enabled: Boolean) {
        flagSecureEnabled = enabled
        prefs.edit().putBoolean("flag_secure", enabled).apply()
    }

    fun setBlurShield(enabled: Boolean) {
        blurShieldEnabled = enabled
        prefs.edit().putBoolean("blur_shield", enabled).apply()
    }

    fun setVaultLayout(mode: VaultLayoutMode) {
        vaultLayoutMode = mode
        prefs.edit().putString("vault_layout", if (mode == VaultLayoutMode.MATRIX) "matrix" else "list").apply()
    }

    fun togglePrivacyMask() {
        privacyMask = !privacyMask
        revealedAccountIds = emptySet()
        revealedIdentityIds = emptySet()
    }

    fun toggleRevealAccount(accountId: Long) {
        revealedAccountIds = if (accountId in revealedAccountIds) {
            revealedAccountIds - accountId
        } else {
            revealedAccountIds + accountId
        }
    }

    fun toggleRevealIdentity(identityId: Long) {
        revealedIdentityIds = if (identityId in revealedIdentityIds) {
            revealedIdentityIds - identityId
        } else {
            revealedIdentityIds + identityId
        }
    }

    fun toggleAccountSelection(accountId: Long) {
        selectedAccountIds = if (accountId in selectedAccountIds) {
            selectedAccountIds - accountId
        } else {
            selectedAccountIds + accountId
        }
    }

    fun clearSelection() {
        selectedAccountIds = emptySet()
    }

    fun selectAllVisible(ids: List<Long>) {
        selectedAccountIds = ids.toSet()
    }

    fun refreshPublicStatus() {
        try {
            val st = repo.readPublicStatus()
            publicStatus = st
            val fp = quickUnlock.vaultFingerprint(st.salt, st.check)
            quickCaps = quickUnlock.getCapabilities(fp)
        } catch (e: Exception) {
            gateError = e.message ?: "无法读取密码库状态"
        }
    }

    fun currentVaultFingerprint(): String =
        quickUnlock.vaultFingerprint(publicStatus.salt, publicStatus.check)

    fun initNewVault(
        masterPassword: String,
        devicePin: String,
        name: String,
        hintText: String,
        pwMode: String,
        pwGroups: Int,
    ) {
        gateError = null
        runBusy("正在初始化加密库...") {
            var key: ByteArray? = null
            try {
                val derived = withContext(Dispatchers.Default) {
                    repo.initNewVault(
                        masterPassword = masterPassword,
                        name = name,
                        hintText = hintText,
                        pwMode = pwMode,
                        pwGroups = pwGroups,
                    )
                }
                key = derived
                refreshPublicStatus()
                val fp = currentVaultFingerprint()
                if (devicePin.trim().length >= 4 && fp.isNotEmpty()) {
                    quickUnlock.enrollDevicePin(fp, devicePin, derived)
                }
                onUnlockedSuccess(isFreshUnlock = true)
            } catch (e: Exception) {
                // 建库失败留在登录页提示，不让异常冒到主线程把应用打掉
                gateError = e.message?.takeIf { it.isNotBlank() } ?: "初始化加密库失败，请重试"
            } finally {
                key?.fill(0)
            }
        }
    }

    fun unlockWithMaster(password: String) {
        val wait = rateLimiter.check()
        if (wait > 0) {
            gateError = "尝试次数过多，请 $wait 秒后再试"
            return
        }
        gateError = null
        runBusy("正在派生主密钥解锁...") {
            try {
                val key = withContext(Dispatchers.Default) {
                    repo.unlockWithMasterPassword(password)
                }
                key.fill(0)
                rateLimiter.recordSuccess()
                onUnlockedSuccess(isFreshUnlock = true)
            } catch (e: SecurityException) {
                val cd = rateLimiter.recordFailure()
                gateError = if (cd > 0) "主密码不对，请 $cd 秒后再试" else "主密码不对"
            } catch (e: Exception) {
                gateError = e.message ?: "解锁失败"
            }
        }
    }

    fun unlockWithDevicePin(pin: String) {
        val wait = rateLimiter.check()
        if (wait > 0) {
            gateError = "尝试次数过多，请 $wait 秒后再试"
            return
        }
        gateError = null
        val fp = currentVaultFingerprint()
        runBusy("正在验证手机 PIN...") {
            try {
                val mk = withContext(Dispatchers.Default) {
                    quickUnlock.unlockWithDevicePin(fp, pin)
                }
                try {
                    if (VaultCrypto.decryptField(mk, publicStatus.check) != "vault-ok") {
                        throw SecurityException("PIN 解密校验失败")
                    }
                    withContext(Dispatchers.IO) { repo.openVault(mk) }
                    rateLimiter.recordSuccess()
                    onUnlockedSuccess(isFreshUnlock = true)
                } finally {
                    mk.fill(0)
                }
            } catch (e: Exception) {
                val cd = rateLimiter.recordFailure()
                gateError = if (cd > 0) "PIN 不对，请 $cd 秒后再试" else (e.message ?: "PIN 不对")
            }
        }
    }

    fun unlockWithBiometric(activity: FragmentActivity) {
        val fp = currentVaultFingerprint()
        gateError = null
        quickUnlock.unlockWithBiometric(activity, fp) { result ->
            result.onSuccess { mk ->
                runBusy("正在解锁密码库...") {
                    try {
                        if (VaultCrypto.decryptField(mk, publicStatus.check) != "vault-ok") {
                            throw SecurityException("生物识别密钥与当前库不匹配")
                        }
                        withContext(Dispatchers.IO) { repo.openVault(mk) }
                        rateLimiter.recordSuccess()
                        onUnlockedSuccess(isFreshUnlock = true)
                    } catch (e: Exception) {
                        gateError = e.message ?: "生物识别解锁失败"
                    } finally {
                        mk.fill(0)
                    }
                }
            }.onFailure { err ->
                gateError = err.message ?: "生物识别已取消"
            }
        }
    }

    fun unlockWithKeyfileUri(uri: Uri) {
        gateError = null
        runBusy("正在读取救援密钥...") {
            try {
                val kfB64 = withContext(Dispatchers.IO) { safSync.readTextFromUri(uri).trim() }
                val mk = withContext(Dispatchers.Default) { repo.unlockWithKeyfile(kfB64) }
                mk.fill(0)
                rateLimiter.recordSuccess()
                onUnlockedSuccess(isFreshUnlock = true)
            } catch (e: Exception) {
                rateLimiter.recordFailure()
                gateError = e.message ?: "救援密钥无效"
            }
        }
    }

    fun resetMasterByKeyfileUri(uri: Uri, newMaster: String, newDevicePin: String) {
        gateError = null
        runBusy("正在重加密密码库...") {
            try {
                val kfB64 = withContext(Dispatchers.IO) { safSync.readTextFromUri(uri).trim() }
                val oldFp = currentVaultFingerprint()
                withContext(Dispatchers.Default) {
                    repo.resetMasterByKeyfile(kfB64, newMaster)
                }
                if (oldFp.isNotEmpty()) quickUnlock.clearVaultBindings(oldFp)
                refreshPublicStatus()
                val newFp = currentVaultFingerprint()
                val curKey = repo.currentKeyCopy()
                if (curKey != null) {
                    try {
                        if (newDevicePin.trim().length >= 4 && newFp.isNotEmpty()) {
                            quickUnlock.enrollDevicePin(newFp, newDevicePin, curKey)
                        }
                    } finally {
                        curKey.fill(0)
                    }
                }
                onUnlockedSuccess(isFreshUnlock = true)
                showToast("主密码已重设并全库重加密")
            } catch (e: Exception) {
                gateError = e.message ?: "救援密钥重设失败"
            }
        }
    }

    fun importDbFileFromGate(uri: Uri) {
        gateError = null
        runBusy("正在导入加密库...") {
            try {
                withContext(Dispatchers.IO) {
                    repo.closeVault()
                    safSync.importEncryptedDbFromUri(uri)
                }
                refreshPublicStatus()
                showToast("已导入加密库，请使用该库的主密码解锁一次")
            } catch (e: Exception) {
                gateError = e.message ?: "导入加密库失败"
            }
        }
    }

    fun addPendingQuickItem(
        platform: String,
        username: String,
        password: String,
        url: String,
        phone: String,
        email: String,
        note: String,
    ) {
        val cleanPlat = platform.trim()
        if (cleanPlat.isEmpty()) {
            gateError = "平台名不能为空"
            return
        }
        if (pendingQueue.size >= 100) {
            gateError = "内存暂存区已满（100 条），请先解锁入库"
            return
        }
        pendingSeq += 1
        pendingQueue.add(
            PendingQuickAddItem(
                pid = pendingSeq,
                platform = cleanPlat.take(200),
                username = username.trim().take(500),
                password = password.take(2000),
                url = url.trim().take(1000),
                phone = phone.trim().take(100),
                email = email.trim().take(300),
                note = note.trim().take(2000),
                category = "",
                createdAt = LocalDate.now().toString(),
            ),
        )
        showToast("已暂存到内存，解锁后需人工勾选确认入库")
    }

    fun commitSelectedPending(pids: Set<Long>) {
        val picked = pendingQueue.filter { it.pid in pids }
        if (picked.isEmpty()) return
        touchActivity()
        runBusy("正在加密入库...") {
            val count = withContext(Dispatchers.IO) { repo.commitPending(picked) }
            pendingQueue.removeAll { it.pid in pids }
            showPendingReviewDialog = pendingQueue.isNotEmpty()
            reloadAllUnlockedData()
            showToast("已加密写入 $count 条账号")
        }
    }

    fun discardPending(pids: Set<Long>? = null) {
        if (pids == null) pendingQueue.clear()
        else pendingQueue.removeAll { it.pid in pids }
        showPendingReviewDialog = pendingQueue.isNotEmpty()
    }

    fun lockVault(reason: String? = null) {
        repo.closeVault()
        clipboard.clearIfMatched()
        clipboardRemainingSec = 0
        isUnlocked = false
        snapshot = null
        totpAccounts = emptyList()
        totpPreviewSecret = ""
        totpPreviewResult = null
        totpRevealedIds = emptySet()
        totpShowCodes = false
        selectedAccountIds = emptySet()
        revealedAccountIds = emptySet()
        revealedIdentityIds = emptySet()
        syncStatus = null
        stepUpRequest = null
        pendingExportCallback = null
        pendingKeyfileCallback = null
        refreshPublicStatus()
        if (!reason.isNullOrEmpty()) {
            showToast(reason)
        }
    }

    private suspend fun onUnlockedSuccess(isFreshUnlock: Boolean) {
        isUnlocked = true
        touchActivity()
        refreshPublicStatus()
        reloadAllUnlockedData()
        if (isFreshUnlock) {
            privacyMask = snapshot?.privacyMaskConfig?.defaultOn ?: true
            revealedAccountIds = emptySet()
            revealedIdentityIds = emptySet()
        }
        if (pendingQueue.isNotEmpty()) {
            showPendingReviewDialog = true
        }
        refreshSyncStatusSilent()
    }

    private suspend fun reloadAllUnlockedData() {
        val snap = withContext(Dispatchers.Default) { repo.buildGraphAndAudit() }
        val prefsMap = withContext(Dispatchers.IO) { repo.getPreferences() }
        val autoMins = withContext(Dispatchers.IO) { repo.getAutoLockMinutes() }
        snapshot = snap
        vaultPreferences = prefsMap
        autoLockMinutes = autoMins
        refreshTotpLive()
    }

    fun refreshTotpLive() {
        if (!isUnlocked) return
        viewModelScope.launch {
            try {
                val list = withContext(Dispatchers.Default) { repo.listTotp() }
                totpAccounts = list
                if (totpPreviewSecret.isNotBlank()) {
                    evaluateTotpPreview(totpPreviewSecret)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun evaluateTotpPreview(raw: String) {
        totpPreviewSecret = raw
        if (raw.isBlank()) {
            totpPreviewResult = null
            totpPreviewIssuer = ""
            totpPreviewLabel = ""
            totpPreviewError = null
            return
        }
        try {
            val meta = TotpEngine.parseTotpSecret(raw)
            val code = TotpEngine.generateTotp(raw)
            totpPreviewResult = code
            totpPreviewIssuer = meta.issuer
            totpPreviewLabel = meta.label
            totpPreviewError = null
        } catch (e: Exception) {
            totpPreviewResult = null
            totpPreviewError = e.message ?: "密钥无效"
        }
    }

    fun toggleTotpReveal(accountId: Long) {
        totpRevealedIds = if (accountId in totpRevealedIds) {
            totpRevealedIds - accountId
        } else {
            totpRevealedIds + accountId
        }
    }

    fun copySensitiveText(label: String, text: String, ttlSeconds: Int = 60) {
        touchActivity()
        if (text.isEmpty()) {
            showToast("内容为空", isError = true)
            return
        }
        val ttl = clipboard.copySensitive(label, text, ttlSeconds)
        clipboardRemainingSec = ttl
        showBubble("已复制$label，$ttl 秒后自动清除")
    }

    fun clearClipboardNow() {
        clipboard.clearIfMatched()
        clipboardRemainingSec = 0
        showToast("已清空剪贴板")
    }

    // ---------- 账号、身份、分组 CRUD ----------

    fun saveAccount(draft: AccountDraft, onDone: (Long) -> Unit = {}) {
        touchActivity()
        runBusy("正在加密保存...") {
            try {
                val aid = withContext(Dispatchers.IO) { repo.saveAccount(draft) }
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                showToast("账号已保存")
                onDone(aid)
            } catch (e: Exception) {
                showToast(e.message ?: "保存失败", isError = true)
            }
        }
    }

    fun deleteAccount(accountId: Long, onDone: () -> Unit = {}) {
        touchActivity()
        runBusy("正在彻底删除...") {
            withContext(Dispatchers.IO) { repo.deleteAccount(accountId) }
            selectedAccountIds = selectedAccountIds - accountId
            reloadAllUnlockedData()
            refreshSyncStatusSilent()
            showToast("账号已安全擦除")
            onDone()
        }
    }

    fun togglePinAccount(accountId: Long, pinned: Boolean) {
        touchActivity()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.pinAccount(accountId, pinned) }
            reloadAllUnlockedData()
            refreshSyncStatusSilent()
        }
    }

    suspend fun loadAccountDetails(accountId: Long): AccountFullDetail = withContext(Dispatchers.IO) {
        val pw = repo.revealPassword(accountId).orEmpty()
        val totp = repo.revealTotpSecret(accountId).orEmpty()
        val cf = repo.getCustomFields(accountId).orEmpty()
        val hist = repo.getHistory(accountId).orEmpty()
        val eval = PasswordTools.evaluatePassword(pw)
        AccountFullDetail(pw, totp, cf, hist, eval)
    }

    fun deleteHistoryEntry(historyId: Long, onDone: () -> Unit = {}) {
        touchActivity()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.deleteHistory(historyId = historyId) }
            reloadAllUnlockedData()
            onDone()
        }
    }

    fun saveIdentity(draft: IdentityDraft, onDone: (Long) -> Unit = {}) {
        touchActivity()
        runBusy("正在保存身份...") {
            try {
                val iid = withContext(Dispatchers.IO) { repo.saveIdentity(draft) }
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                showToast("身份已保存")
                onDone(iid)
            } catch (e: Exception) {
                showToast(e.message ?: "保存身份失败", isError = true)
            }
        }
    }

    fun deleteIdentity(identityId: Long, onDone: () -> Unit = {}) {
        touchActivity()
        runBusy("正在删除身份...") {
            withContext(Dispatchers.IO) { repo.deleteIdentity(identityId) }
            reloadAllUnlockedData()
            refreshSyncStatusSilent()
            showToast("身份已删除")
            onDone()
        }
    }

    fun linkAccountIdentity(accountId: Long, identityId: Long) {
        touchActivity()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.link(accountId, identityId) }
            reloadAllUnlockedData()
            refreshSyncStatusSilent()
        }
    }

    fun unlinkAccountIdentity(accountId: Long, identityId: Long) {
        touchActivity()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.unlink(accountId, identityId) }
            reloadAllUnlockedData()
            refreshSyncStatusSilent()
        }
    }

    fun createCategory(name: String) {
        touchActivity()
        viewModelScope.launch {
            try {
                val clean = withContext(Dispatchers.IO) { repo.createCategory(name) }
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                showToast("已新建分组「$clean」")
            } catch (e: Exception) {
                showToast(e.message ?: "新建分组失败", isError = true)
            }
        }
    }

    fun renameCategory(oldName: String, newName: String) {
        touchActivity()
        viewModelScope.launch {
            try {
                val updated = withContext(Dispatchers.IO) { repo.renameCategory(oldName, newName) }
                if (categoryFilter == oldName) categoryFilter = newName.trim()
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                showToast("分组已改名（同步 $updated 个账号）")
            } catch (e: Exception) {
                showToast(e.message ?: "重命名失败", isError = true)
            }
        }
    }

    fun deleteCategorySafe(name: String) {
        touchActivity()
        viewModelScope.launch {
            try {
                val moved = withContext(Dispatchers.IO) { repo.deleteCategory(name) }
                if (categoryFilter == name) categoryFilter = ""
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                showToast("已移除分组「$name」，$moved 个账号已归回「未分类」")
            } catch (e: Exception) {
                showToast(e.message ?: "删除分组失败", isError = true)
            }
        }
    }

    fun reorderCategories(order: List<String>, uncategorizedIndex: Int? = null) {
        touchActivity()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { repo.reorderCategories(order, uncategorizedIndex) }
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
            } catch (e: Exception) {
                showToast(e.message ?: "保存排序失败", isError = true)
            }
        }
    }

    fun batchMoveSelectedToCategory(category: String) {
        val ids = selectedAccountIds.toList()
        if (ids.isEmpty()) return
        touchActivity()
        viewModelScope.launch {
            try {
                val cnt = withContext(Dispatchers.IO) { repo.batchSetCategory(ids, category) }
                selectedAccountIds = emptySet()
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                val targetName = category.trim().ifEmpty { "未分类" }
                showToast("已将 $cnt 个账号移至「$targetName」")
            } catch (e: Exception) {
                showToast(e.message ?: "批量移动失败", isError = true)
            }
        }
    }

    // ---------- 偏好、隐私、Keystore 快捷解锁 ----------

    fun updatePreferences(
        name: String? = null,
        autoLockMinutes: Int? = null,
        hintText: String? = null,
        privacyMaskConfig: PrivacyMaskConfig? = null,
    ) {
        touchActivity()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    repo.updatePreferences(
                        name = name,
                        autoLockMinutes = autoLockMinutes,
                        hintText = hintText,
                        privacyMaskConfig = privacyMaskConfig,
                    )
                }
                refreshPublicStatus()
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                showToast("设置已加密保存")
            } catch (e: Exception) {
                showToast(e.message ?: "保存设置失败", isError = true)
            }
        }
    }

    fun enrollDevicePin(pin: String) {
        touchActivity()
        val key = repo.currentKeyCopy() ?: return
        val fp = currentVaultFingerprint()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    quickUnlock.enrollDevicePin(fp, pin, key)
                }
                refreshPublicStatus()
                showToast("已启用手机端独立 PIN 解锁")
            } catch (e: Exception) {
                showToast(e.message ?: "设置手机 PIN 失败", isError = true)
            } finally {
                key.fill(0)
            }
        }
    }

    fun disableDevicePin() {
        touchActivity()
        quickUnlock.disableDevicePin(currentVaultFingerprint())
        refreshPublicStatus()
        showToast("已关闭手机端独立 PIN")
    }

    fun enrollBiometric(activity: FragmentActivity) {
        touchActivity()
        val key = repo.currentKeyCopy() ?: return
        val fp = currentVaultFingerprint()
        quickUnlock.enrollBiometric(activity, fp, key) { res ->
            key.fill(0)
            res.onSuccess {
                refreshPublicStatus()
                showToast("已启用生物识别快捷解锁")
            }.onFailure { err ->
                showToast(err.message ?: "启用生物识别失败", isError = true)
            }
        }
    }

    fun disableBiometric() {
        touchActivity()
        quickUnlock.disableBiometric(currentVaultFingerprint())
        refreshPublicStatus()
        showToast("已关闭生物识别解锁")
    }

    fun changeMasterPassword(
        oldPassword: String,
        newPassword: String,
        hintText: String?,
        pwMode: String?,
        pwGroups: Int?,
    ) {
        touchActivity()
        runBusy("正在全库原子重加密...") {
            try {
                val oldFp = currentVaultFingerprint()
                val changed = withContext(Dispatchers.Default) {
                    repo.changeMasterPassword(oldPassword, newPassword, hintText, pwMode, pwGroups)
                }
                if (oldFp.isNotEmpty()) quickUnlock.clearVaultBindings(oldFp)
                refreshPublicStatus()
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                showToast("主密码已更新，重加密 $changed 条密码（手机快捷解锁需重新绑定）")
            } catch (e: Exception) {
                showToast(e.message ?: "修改主密码失败", isError = true)
            }
        }
    }

    // ---------- 高危二次验密（导出明文 JSON / 生成救援密钥） ----------

    fun requestExportPlainJson(onReady: (String) -> Unit) {
        touchActivity()
        pendingExportCallback = onReady
        stepUpRequest = PendingStepUpRequest(
            action = StepUpAction.EXPORT_PLAIN_JSON,
            title = "导出明文 JSON 备份（二次验密）",
            description = "明文 JSON 包含所有账号密码与 2FA 密钥，请再次验证主密码或手机端 PIN。",
        )
    }

    fun requestCreateKeyfile(onReady: (String) -> Unit) {
        touchActivity()
        pendingKeyfileCallback = onReady
        stepUpRequest = PendingStepUpRequest(
            action = StepUpAction.CREATE_KEYFILE,
            title = "生成救援密钥（二次验密）",
            description = "救援密钥可直接解锁或重设主密码，请再次验证主密码或手机端 PIN。",
        )
    }

    fun submitStepUpVerification(passwordOrPin: String) {
        val req = stepUpRequest ?: return
        val wait = rateLimiter.check()
        if (wait > 0) {
            showToast("尝试次数过多，请 $wait 秒后再试", isError = true)
            return
        }
        val curKey = repo.currentKeyCopy() ?: return
        runBusy("正在二次验密...") {
            try {
                val verified = withContext(Dispatchers.Default) {
                    var ok = false
                    val fp = currentVaultFingerprint()
                    if (quickCaps.pinEnrolledForVault) {
                        try {
                            val mk = quickUnlock.unlockWithDevicePin(fp, passwordOrPin)
                            ok = VaultCrypto.constantTimeEquals(mk, curKey)
                            mk.fill(0)
                        } catch (_: Exception) {
                        }
                    }
                    if (!ok) {
                        val header = mapOf(
                            "salt" to publicStatus.salt,
                            "check" to publicStatus.check,
                            "kdf_n" to publicStatus.kdfN.toString(),
                        )
                        val mk = VaultCrypto.verifyMasterPasswordForHeader(header, passwordOrPin)
                        if (mk != null) {
                            ok = VaultCrypto.constantTimeEquals(mk, curKey)
                            mk.fill(0)
                        }
                    }
                    ok
                }
                if (!verified) {
                    val cd = rateLimiter.recordFailure()
                    showToast(if (cd > 0) "验证失败，请 $cd 秒后再试" else "主密码或手机 PIN 不正确", isError = true)
                    return@runBusy
                }
                rateLimiter.recordSuccess()
                touchActivity()
                stepUpRequest = null
                when (req.action) {
                    StepUpAction.EXPORT_PLAIN_JSON -> {
                        val jsonText = withContext(Dispatchers.IO) { repo.exportPlainJson() }
                        val cb = pendingExportCallback
                        pendingExportCallback = null
                        cb?.invoke(jsonText)
                    }
                    StepUpAction.CREATE_KEYFILE -> {
                        val kf = withContext(Dispatchers.IO) { repo.createAndSaveKeyfile() }
                        refreshPublicStatus()
                        reloadAllUnlockedData()
                        val cb = pendingKeyfileCallback
                        pendingKeyfileCallback = null
                        cb?.invoke(kf)
                    }
                }
            } finally {
                curKey.fill(0)
            }
        }
    }

    fun verifyStepUpWithBiometric(activity: FragmentActivity) {
        val req = stepUpRequest ?: return
        val curKey = repo.currentKeyCopy() ?: return
        val fp = currentVaultFingerprint()
        quickUnlock.unlockWithBiometric(activity, fp) { res ->
            res.onSuccess { mk ->
                val match = VaultCrypto.constantTimeEquals(mk, curKey)
                mk.fill(0)
                curKey.fill(0)
                if (!match) {
                    showToast("生物识别密钥与当前库不匹配", isError = true)
                    return@onSuccess
                }
                rateLimiter.recordSuccess()
                touchActivity()
                stepUpRequest = null
                runBusy("正在执行操作...") {
                    when (req.action) {
                        StepUpAction.EXPORT_PLAIN_JSON -> {
                            val jsonText = withContext(Dispatchers.IO) { repo.exportPlainJson() }
                            val cb = pendingExportCallback
                            pendingExportCallback = null
                            cb?.invoke(jsonText)
                        }
                        StepUpAction.CREATE_KEYFILE -> {
                            val kf = withContext(Dispatchers.IO) { repo.createAndSaveKeyfile() }
                            refreshPublicStatus()
                            reloadAllUnlockedData()
                            val cb = pendingKeyfileCallback
                            pendingKeyfileCallback = null
                            cb?.invoke(kf)
                        }
                    }
                }
            }.onFailure { err ->
                curKey.fill(0)
                showToast(err.message ?: "生物识别验证失败", isError = true)
            }
        }
    }

    fun disableKeyfile() {
        touchActivity()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.disableKeyfile() }
            refreshPublicStatus()
            reloadAllUnlockedData()
            showToast("已停用当前救援密钥")
        }
    }

    fun importPlainJsonFromUri(uri: Uri) {
        touchActivity()
        runBusy("正在合并导入 JSON...") {
            try {
                val stats: PlainImportStats = withContext(Dispatchers.IO) {
                    val raw = safSync.readTextFromUri(uri)
                    repo.importPlainJson(raw, mode = "merge")
                }
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                showToast("导入完成：新增 ${stats.addedAccounts} 个账号，跳过 ${stats.skippedAccounts} 个重复账号")
            } catch (e: Exception) {
                showToast(e.message ?: "导入 JSON 失败", isError = true)
            }
        }
    }

    fun writeTextToSafUri(uri: Uri, text: String, label: String) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { safSync.writeTextToUri(uri, text) }
                showToast("已保存 $label")
            } catch (e: Exception) {
                showToast(e.message ?: "保存失败", isError = true)
            }
        }
    }

    fun writeEncryptedBackupToSafUri(uri: Uri) {
        touchActivity()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val bytes = repo.backupPwv1Bytes()
                    safSync.writeBytesToUri(uri, bytes)
                }
                showToast("已导出加密库备份 (.db)")
            } catch (e: Exception) {
                showToast(e.message ?: "导出加密备份失败", isError = true)
            }
        }
    }

    // ---------- SAF 手动跨端同步 ----------

    fun bindSyncFile(uri: Uri) {
        touchActivity()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { safSync.bindSyncFileUri(uri) }
                refreshSyncStatusSilent()
                showToast("已绑定同步文件")
            } catch (e: Exception) {
                showToast(e.message ?: "绑定失败", isError = true)
            }
        }
    }

    fun bindSyncDirectory(treeUri: Uri) {
        touchActivity()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { safSync.bindSyncDirectoryUri(treeUri) }
                refreshSyncStatusSilent()
                showToast("已绑定同步目录（pwgraph-sync.db）")
            } catch (e: Exception) {
                showToast(e.message ?: "绑定目录失败", isError = true)
            }
        }
    }

    fun clearSyncBinding() {
        safSync.clearSyncTarget()
        syncStatus = SyncStatusInfo("", "", SyncRelation.UNCONFIGURED, false, null, null)
        showToast("已解除同步绑定")
    }

    fun refreshSyncStatus() {
        touchActivity()
        viewModelScope.launch {
            refreshSyncStatusSilent()
            showToast("已刷新同步新鲜度")
        }
    }

    private suspend fun refreshSyncStatusSilent() {
        val key = repo.currentKeyCopy() ?: return
        try {
            val st = withContext(Dispatchers.IO) { safSync.checkSyncStatus(repo, key) }
            val hist = withContext(Dispatchers.IO) { safSync.listHistorySnapshots() }
            syncStatus = st
            syncHistory = hist
        } finally {
            key.fill(0)
        }
    }

    fun pushToSync(force: Boolean = false, onConflict: (SyncConflictException) -> Unit = {}) {
        touchActivity()
        val key = repo.currentKeyCopy() ?: return
        runBusy("正在推送到同步文件...") {
            try {
                val st = withContext(Dispatchers.IO) { safSync.pushToSyncTarget(repo, key, force = force) }
                syncStatus = st
                syncHistory = withContext(Dispatchers.IO) { safSync.listHistorySnapshots() }
                showToast(if (st.relation == SyncRelation.IN_SYNC) "同步推送成功（两端已对齐）" else "推送完成")
            } catch (conflict: SyncConflictException) {
                syncStatus = conflict.status
                onConflict(conflict)
            } catch (e: Exception) {
                showToast(e.message ?: "推送失败", isError = true)
            } finally {
                key.fill(0)
            }
        }
    }

    fun pullFromSync(
        cloudPassword: String? = null,
        force: Boolean = false,
        onConflict: (SyncConflictException) -> Unit = {},
    ) {
        touchActivity()
        val key = repo.currentKeyCopy() ?: return
        runBusy("正在从同步文件拉取恢复...") {
            try {
                val (st, newKey) = withContext(Dispatchers.IO) {
                    safSync.pullFromSyncTarget(repo, key, cloudPassword = cloudPassword, force = force)
                }
                newKey.fill(0)
                syncStatus = st
                refreshPublicStatus()
                reloadAllUnlockedData()
                syncHistory = withContext(Dispatchers.IO) { safSync.listHistorySnapshots() }
                showToast("已从同步文件拉取最新库")
            } catch (conflict: SyncConflictException) {
                syncStatus = conflict.status
                onConflict(conflict)
            } catch (e: Exception) {
                showToast(e.message ?: "拉取恢复失败", isError = true)
            } finally {
                key.fill(0)
            }
        }
    }

    fun rollbackHistorySnapshot(file: File) {
        touchActivity()
        val key = repo.currentKeyCopy() ?: return
        runBusy("正在从快照恢复...") {
            try {
                val newKey = withContext(Dispatchers.IO) { safSync.restoreHistorySnapshot(repo, key, file) }
                newKey.fill(0)
                refreshPublicStatus()
                reloadAllUnlockedData()
                refreshSyncStatusSilent()
                showToast("已回滚到历史快照 ${file.name}")
            } catch (e: Exception) {
                showToast(e.message ?: "快照恢复失败", isError = true)
            } finally {
                key.fill(0)
            }
        }
    }

    fun jumpToAccountInGraph(accountId: Long) {
        graphFilter = GraphFilter.ALL
        graphFocusNodeId = null
        graphSelectedNodeId = "a$accountId"
        activeTab = AppTab.GRAPH
    }

    fun jumpToIdentityInGraph(identityId: Long) {
        val snap = snapshot ?: return
        val (identToAcc, _) = VaultRepository.computeMergedEmailMap(snap.accounts, snap.identities)
        val mergedAcc = identToAcc[identityId]
        graphFilter = GraphFilter.ALL
        graphFocusNodeId = null
        graphSelectedNodeId = if (mergedAcc != null) "a$mergedAcc" else "i$identityId"
        activeTab = AppTab.GRAPH
    }

    private fun runBusy(message: String, block: suspend () -> Unit) {
        if (isBusy) return
        isBusy = true
        busyMessage = message
        viewModelScope.launch {
            try {
                block()
            } finally {
                isBusy = false
                busyMessage = ""
            }
        }
    }

    override fun onCleared() {
        repo.closeVault()
        clipboard.clearIfMatched()
        super.onCleared()
    }
}

data class AccountFullDetail(
    val password: String,
    val totpSecret: String,
    val customFields: List<CustomFieldItem>,
    val history: List<PasswordHistoryItem>,
    val eval: com.pwgraph.android.core.model.PasswordEvaluation,
)
