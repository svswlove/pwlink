// 职责：管理 pwgraph Android 应用全量状态机，包括门禁解锁、内存态待确认速记、空闲与切后台锁屏、隐私遮罩、多选批量改分组、图谱状态、2FA 定时刷新、安全剪贴板倒计时与 SAF 同步。
// 设计初心：将密码学解锁生命周期与所有敏感操作收口在单一 ViewModel，确保锁库或超时立即清零内存密钥、明文快照与剪贴板。
// 数据源与口径：下游驱动 VaultRepository、KeystoreQuickUnlock、ColdBackupStore、SyncClient 与 SecureClipboardController。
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
import com.pwgraph.android.core.breach.BreachBucket
import com.pwgraph.android.core.breach.addFailed
import com.pwgraph.android.core.breach.absorbBucket
import com.pwgraph.android.core.breach.BREACH_CONCURRENCY
import com.pwgraph.android.core.breach.BREACH_STATUS_CANCELLED
import com.pwgraph.android.core.breach.BREACH_STATUS_DONE
import com.pwgraph.android.core.breach.BREACH_STATUS_RUNNING
import com.pwgraph.android.core.breach.BreachHit
import com.pwgraph.android.core.breach.BreachScanState
import com.pwgraph.android.core.breach.buildBuckets
import com.pwgraph.android.core.breach.groupPasswords
import com.pwgraph.android.core.breach.queryHibpPrefix
import com.pwgraph.android.core.crypto.AuthRateLimiter
import com.pwgraph.android.core.crypto.KeyChangeRules
import com.pwgraph.android.core.crypto.KfEntry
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
import com.pwgraph.android.core.model.TrashItem
import com.pwgraph.android.core.model.TotpCodeResult
import com.pwgraph.android.core.sync.AndroidSyncState
import com.pwgraph.android.core.model.VaultPublicStatus
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.core.storage.CorruptedVaultRowsException
import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.platform.AndroidSqliteEngine
import com.pwgraph.android.platform.KeystoreQuickUnlock
import com.pwgraph.android.platform.QuickUnlockCapabilities
import com.pwgraph.android.platform.ColdBackupStore
import com.pwgraph.android.platform.MdnsDiscovery
import com.pwgraph.android.core.sync.QrPayload
import com.pwgraph.android.core.sync.SyncCallbacks
import com.pwgraph.android.core.sync.SyncClient
import com.pwgraph.android.core.sync.SyncRemoteException
import com.pwgraph.android.core.sync.SyncEndpoint
import com.pwgraph.android.core.sync.SyncResult
import com.pwgraph.android.platform.SecureClipboardController
import com.pwgraph.android.platform.SyncHistoryEntry
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random

enum class AppTab(val label: String) {
    VAULT("密码库"),
    TOTP("2FA"),
    GRAPH("图谱"),
    IDENTITIES("身份簿"),
    WATCHTOWER("体检"),
}

enum class SecondaryRoute {
    NONE,
    SYNC,
    SETTINGS,
    TRASH,
    GENERATOR,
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

class PwGraphViewModel(application: Application) : AndroidViewModel(application) {
    // 切后台宽限期：足够完成「复制 → 切到另一个应用粘贴 → 切回」的往返，超时立即锁库
    private val BACKGROUND_LOCK_GRACE_MS = 60_000L
    private val prefs = application.getSharedPreferences("pwgraph_ui_prefs", Context.MODE_PRIVATE)
    private val sqlEngine = AndroidSqliteEngine(application)
    val coldBackup = ColdBackupStore(application, sqlEngine)
    private val repo = VaultRepository(coldBackup.getVaultFile(), sqlEngine)
    val syncState = AndroidSyncState(java.io.File(application.filesDir, "sync_state"))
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

    /** 正在展示敏感内容（密码明文、新主密码输入、6 位核对码）的界面计数。
     *  只要大于 0，主 Activity 就强制开 FLAG_SECURE，不受「防截屏」总开关影响。 */
    var sensitiveSurfaceCount by mutableStateOf(0)
        private set

    fun beginSensitiveSurface() {
        sensitiveSurfaceCount += 1
    }

    fun endSensitiveSurface() {
        if (sensitiveSurfaceCount > 0) sensitiveSurfaceCount -= 1
    }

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

    /** 泄露体检的内存态：锁库即整体丢弃，连「上次检测时间」都不留。 */
    var breachState by mutableStateOf(BreachScanState())
        private set
    private var breachJob: Job? = null

    /** 回收站列表（只在本机，不参与同步）。 */
    var trashItems by mutableStateOf<List<TrashItem>>(emptyList())
        private set

    var activeTab by mutableStateOf(AppTab.VAULT)
    // 记录跨 Tab 跳转栈（例如从账号列表/安全体检/身份簿进入关系图谱），按系统返回优先退回上一页，不直接退出应用
    private val tabBackStack = mutableStateListOf<AppTab>()
    val canGoBackTab: Boolean get() = tabBackStack.isNotEmpty() || activeTab != AppTab.VAULT

    fun navigateToTab(target: AppTab) {
        if (target == activeTab) return
        tabBackStack.removeAll { it == target }
        if (tabBackStack.lastOrNull() != activeTab) {
            tabBackStack.add(activeTab)
            while (tabBackStack.size > 10) {
                tabBackStack.removeAt(0)
            }
        }
        activeTab = target
        if (target == AppTab.TOTP) {
            refreshTotpLive()
        }
    }

    fun selectBottomTab(target: AppTab) {
        if (target == activeTab) return
        if (target == AppTab.VAULT) {
            tabBackStack.clear()
            activeTab = AppTab.VAULT
        } else {
            navigateToTab(target)
        }
    }

    fun popTabBack(): Boolean {
        if (tabBackStack.isNotEmpty()) {
            activeTab = tabBackStack.removeAt(tabBackStack.lastIndex)
            if (activeTab == AppTab.TOTP) {
                refreshTotpLive()
            }
            return true
        }
        if (activeTab != AppTab.VAULT) {
            activeTab = AppTab.VAULT
            return true
        }
        return false
    }

    // 独立全屏二级路由及返回栈
    var secondaryRoute by mutableStateOf(SecondaryRoute.NONE)
        private set
    private val secondaryBackStack = mutableStateListOf<SecondaryRoute>()

    private fun pushSecondaryRoute(target: SecondaryRoute) {
        if (target == SecondaryRoute.NONE) {
            closeAllSecondaryRoutes()
            return
        }
        if (secondaryRoute == target) return
        if (secondaryRoute != SecondaryRoute.NONE) {
            secondaryBackStack.removeAll { it == target }
            secondaryBackStack.add(secondaryRoute)
        }
        secondaryRoute = target
    }

    fun openSync() {
        refreshSyncInfo()
        pushSecondaryRoute(SecondaryRoute.SYNC)
    }

    fun openSettings() {
        refreshSyncInfo()
        refreshTrash()
        refreshSyncHistory()
        pushSecondaryRoute(SecondaryRoute.SETTINGS)
    }

    fun openTrash() {
        refreshTrash()
        pushSecondaryRoute(SecondaryRoute.TRASH)
    }

    fun openGenerator() {
        pushSecondaryRoute(SecondaryRoute.GENERATOR)
    }

    fun popSecondaryRoute(): Boolean {
        if (secondaryRoute == SecondaryRoute.NONE) return false
        secondaryRoute = if (secondaryBackStack.isNotEmpty()) {
            secondaryBackStack.removeAt(secondaryBackStack.lastIndex)
        } else {
            SecondaryRoute.NONE
        }
        return true
    }

    fun closeAllSecondaryRoutes() {
        secondaryBackStack.clear()
        secondaryRoute = SecondaryRoute.NONE
    }

    var showPrivacyConfigSheet by mutableStateOf(false)
    var vaultDrawerRequestToken by mutableIntStateOf(0)
        private set

    fun requestOpenVaultDrawer() {
        vaultDrawerRequestToken += 1
    }

    var graphLocateToken by mutableIntStateOf(0)
        private set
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
    private var cachedTotpSources: List<VaultRepository.CachedTotpSource> = emptyList()
    var totpSubTab by mutableIntStateOf(0)
    var totpShowCodes by mutableStateOf(false)
    var totpRevealedIds by mutableStateOf(emptySet<Long>())
        private set
    var totpPreviewSecret by mutableStateOf("")
    private var totpPreviewMeta: com.pwgraph.android.core.model.TotpMeta? = null
    var totpPreviewResult by mutableStateOf<TotpCodeResult?>(null)
        private set
    var totpPreviewIssuer by mutableStateOf("")
        private set
    var totpPreviewLabel by mutableStateOf("")
        private set
    var totpPreviewError by mutableStateOf<String?>(null)
        private set

    // 本机滚动快照（冷备导入与回滚）
    var syncHistory by mutableStateOf<List<SyncHistoryEntry>>(emptyList())
        private set
    var autoLockMinutes by mutableIntStateOf(VaultRepository.DEFAULT_AUTO_LOCK_MINUTES)
        private set
    var vaultPreferences by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    /** 已登记的救援密钥（含备注名）：只给设置页只读展示，锁定后立刻清掉。 */
    var kfEntries by mutableStateOf<List<KfEntry>>(emptyList())
        private set

    // 免解锁内存速记暂存区
    val pendingQueue = mutableStateListOf<PendingQuickAddItem>()
    private var pendingSeq = 0L
    var showPendingReviewDialog by mutableStateOf(false)

    // 高危二次验密请求

    // 剪贴板倒计时与提示消息
    var clipboardRemainingSec by mutableIntStateOf(0)
        private set
    var gateError by mutableStateOf<String?>(null)

    private var lastActiveAtMs by mutableLongStateOf(SystemClock.elapsedRealtime())
    private var backgroundedAtMs by mutableLongStateOf(0L)
    private var unlockGeneration = 0L

    init {
        viewModelScope.launch { refreshPublicStatusAsync() }
        startTimers()
    }

    private fun startTimers() {
        viewModelScope.launch {
            while (true) {
                delay(1000L)
                // 1. 剪贴板到期清理
                val rem = clipboard.remainingSeconds()
                if (rem == 0 && clipboardRemainingSec > 0) {
                    clipboard.clearIfMatched()
                }
                clipboardRemainingSec = rem

                // 2. 空闲自动锁屏（单调时钟，防修改系统时间绕过）
                if (isUnlocked && autoLockMinutes > 0) {
                    val idleMs = SystemClock.elapsedRealtime() - lastActiveAtMs
                    if (idleMs >= autoLockMinutes * 60_000L) {
                        lockVault("长时间未操作，已自动锁定")
                    }
                }

                // 3. 切后台超过 60 秒自动锁屏保护
                if (isUnlocked && isAppInBackground && backgroundedAtMs > 0L) {
                    val bgMs = SystemClock.elapsedRealtime() - backgroundedAtMs
                    if (bgMs >= BACKGROUND_LOCK_GRACE_MS) {
                        lockVault("应用已在后台挂起，已自动锁定")
                    }
                }

                // 4. 验证器仅在前台且处于 2FA 一级页时刷新倒计时
                if (isUnlocked && !isAppInBackground && activeTab == AppTab.TOTP && secondaryRoute == SecondaryRoute.NONE) {
                    refreshTotpLive()
                }
            }
        }
    }

    fun touchActivity() {
        lastActiveAtMs = SystemClock.elapsedRealtime()
    }

    fun onAppForeground() {
        // 后台冻结会让计时协程停摆，回前台时必须先算一次「到底在后台待了多久」，
        // 否则清掉时间戳就等于把后台解锁状态永久放行。
        val backgroundMs = if (backgroundedAtMs > 0L) SystemClock.elapsedRealtime() - backgroundedAtMs else 0L
        isAppInBackground = false
        backgroundedAtMs = 0L
        suppressShieldOnce = false
        clipboard.retryPendingClearIfNeeded()
        if (isUnlocked && backgroundMs >= BACKGROUND_LOCK_GRACE_MS) {
            lockVault("应用在后台停留超过 ${BACKGROUND_LOCK_GRACE_MS / 1000} 秒，已自动锁定")
            return
        }
        if (isUnlocked && activeTab == AppTab.TOTP && secondaryRoute == SecondaryRoute.NONE) {
            refreshTotpLive()
        }
    }

    fun onWindowFocused() {
        clipboard.retryPendingClearIfNeeded()
    }

    fun onAppBackground() {
        isAppInBackground = true
        backgroundedAtMs = SystemClock.elapsedRealtime()
    }

    fun suppressShieldForPicker() {
        suppressShieldOnce = true
    }

    fun showToast(msg: String, isError: Boolean = false) {
        showBubble(msg, isError)
    }

    /** 系统级浮层提示：深色半透明小气泡，浮在应用之上，不占版面、不拦操作，1 秒后收起。 */
    private fun showBubble(message: String, isError: Boolean = false) {
        val ctx = getApplication<android.app.Application>()
        if (isAppInBackground) {
            runCatching { android.widget.Toast.makeText(ctx, message, android.widget.Toast.LENGTH_SHORT).show() }
            return
        }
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
        @Suppress("DEPRECATION")
        toast.view = tv
        toast.duration = android.widget.Toast.LENGTH_SHORT
        toast.show()
        viewModelScope.launch {
            delay(1000L)
            runCatching { toast.cancel() }
        }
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

    private suspend fun refreshPublicStatusAsync() {
        try {
            val (st, caps) = withContext(Dispatchers.IO) {
                val s = repo.readPublicStatus()
                val fp = quickUnlock.vaultFingerprint(s.salt, s.check)
                s to quickUnlock.getCapabilities(fp)
            }
            publicStatus = st
            quickCaps = caps
        } catch (e: Exception) {
            gateError = e.message ?: "无法读取密码库状态"
        }
    }

    fun currentVaultFingerprint(): String =
        quickUnlock.vaultFingerprint(publicStatus.salt, publicStatus.check)

    private fun runRateLimitedUnlock(
        busyMsg: String,
        securityErrorFallback: String,
        block: suspend () -> Unit,
    ) {
        val wait = rateLimiter.check()
        if (wait > 0) {
            gateError = "尝试次数过多，请 $wait 秒后再试"
            return
        }
        gateError = null
        val gen = unlockGeneration
        runBusy(busyMsg) {
            try {
                block()
                if (gen != unlockGeneration) {
                    // 锁库在后台异步解锁中途触发：立即再关一次，绝不放行
                    withContext(Dispatchers.IO) { repo.closeVault() }
                    return@runBusy
                }
            } catch (e: SecurityException) {
                val cd = rateLimiter.recordFailure()
                val msg = e.message ?: securityErrorFallback
                gateError = if (cd > 0) "$msg，请 $cd 秒后再试" else msg
            } catch (e: Exception) {
                gateError = e.message ?: "解锁失败"
            }
        }
    }

    fun initNewVault(
        masterPassword: String,
        devicePin: String,
        name: String,
        hintText: String,
        pwMode: String,
        pwGroups: Int,
    ) {
        gateError = null
        val gen = unlockGeneration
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
                if (gen != unlockGeneration) {
                    withContext(Dispatchers.IO) { repo.closeVault() }
                    return@runBusy
                }
                refreshPublicStatusAsync()
                val fp = currentVaultFingerprint()
                if (devicePin.trim().length >= 4 && fp.isNotEmpty()) {
                    withContext(Dispatchers.Default) { quickUnlock.enrollDevicePin(fp, devicePin, derived) }
                }
                onUnlockedSuccess(isFreshUnlock = true, expectedGen = gen)
            } catch (e: Exception) {
                // 建库失败留在登录页提示，不让异常冒到主线程把应用打掉
                gateError = e.message?.takeIf { it.isNotBlank() } ?: "初始化加密库失败，请重试"
            } finally {
                key?.fill(0)
            }
        }
    }

    fun unlockWithMaster(password: String) {
        val gen = unlockGeneration
        runRateLimitedUnlock("正在派生主密钥解锁...", "主密码不对") {
            val key = withContext(Dispatchers.Default) {
                repo.unlockWithMasterPassword(password)
            }
            key.fill(0)
            if (gen != unlockGeneration) return@runRateLimitedUnlock
            rateLimiter.recordSuccess()
            // 主密码验过一次：7 天计时重新起算，快捷解锁重新可用
            withContext(Dispatchers.IO) { quickUnlock.markVerified(currentVaultFingerprint()) }
            refreshPublicStatusAsync()
            onUnlockedSuccess(isFreshUnlock = true, expectedGen = gen)
        }
    }

    fun unlockWithDevicePin(pin: String) {
        val fp = currentVaultFingerprint()
        val gen = unlockGeneration
        runRateLimitedUnlock("正在验证手机 PIN...", "PIN 不对") {
            val mk = withContext(Dispatchers.Default) {
                quickUnlock.unlockWithDevicePin(fp, pin)
            }
            try {
                if (VaultCrypto.decryptField(mk, publicStatus.check) != "vault-ok") {
                    throw SecurityException("PIN 解密校验失败")
                }
                if (gen != unlockGeneration) return@runRateLimitedUnlock
                withContext(Dispatchers.IO) { repo.openVault(mk) }
                rateLimiter.recordSuccess()
                // 注意：PIN 解锁不刷新 7 天主密码强制复验计时，避免长期只用短 PIN 绕过主密码记忆核验
                refreshPublicStatusAsync()
                onUnlockedSuccess(isFreshUnlock = true, expectedGen = gen)
            } finally {
                mk.fill(0)
            }
        }
    }

    /**
     * 用 .key 文件解锁。新版文件是 "pwlink-kf-v2:" + X25519 私钥，旧版是裸 Base64 对称钥匙；
     * 两种都交给仓储层解析，界面只管把文件内容读出来。
     */
    fun unlockWithKeyfileUri(uri: Uri) {
        val gen = unlockGeneration
        runRateLimitedUnlock("正在验证救援密钥...", "救援密钥不对") {
            // 流式读上限 4096 字节：选错大文件时直接拦截，避免 OOM
            val bytes = withContext(Dispatchers.IO) { coldBackup.readBytesFromUri(uri, maxBytes = 4096) }
            try {
                val text = String(bytes, Charsets.UTF_8)
                val key = withContext(Dispatchers.Default) { repo.unlockWithKeyfile(text) }
                key.fill(0)
                if (gen != unlockGeneration) return@runRateLimitedUnlock
                rateLimiter.recordSuccess()
                // 密钥验过一次：7 天计时重新起算，快捷解锁重新可用
                withContext(Dispatchers.IO) { quickUnlock.markVerified(currentVaultFingerprint()) }
                refreshPublicStatusAsync()
                onUnlockedSuccess(isFreshUnlock = true, expectedGen = gen)
            } finally {
                // 文件内容含私钥：读完立即抹掉字节；文本只在局部作用域，不存字段、不进日志
                bytes.fill(0)
            }
        }
    }

    fun unlockWithBiometric(activity: FragmentActivity) {
        val fp = currentVaultFingerprint()
        val gen = unlockGeneration
        gateError = null
        quickUnlock.unlockWithBiometric(activity, fp) { result ->
            result.onSuccess { mk ->
                runBusy("正在解锁密码库...") {
                    try {
                        if (gen != unlockGeneration) return@runBusy
                        val checkOk = try {
                            VaultCrypto.decryptField(mk, publicStatus.check) == "vault-ok"
                        } catch (_: Exception) {
                            false
                        }
                        if (!checkOk) {
                            // 指纹验过了却解不开：同步/冷备很可能把库换成了新钥匙，Keystore 里还是旧那把。
                            // 不清掉绑定就会陷入「验指纹 → 失败 → 再验」的死循环，所以这里主动解绑。
                            withContext(Dispatchers.IO) { quickUnlock.clearVaultBindings(fp) }
                            gateError = "密码库已更换钥匙，请用主密码解锁后重新开启指纹"
                            refreshPublicStatusAsync()
                            return@runBusy
                        }
                        withContext(Dispatchers.IO) { repo.openVault(mk) }
                        if (gen != unlockGeneration) {
                            withContext(Dispatchers.IO) { repo.closeVault() }
                            return@runBusy
                        }
                        rateLimiter.recordSuccess()
                        onUnlockedSuccess(isFreshUnlock = true, expectedGen = gen)
                    } catch (e: Exception) {
                        gateError = e.message ?: "生物识别解锁失败"
                    } finally {
                        mk.fill(0)
                    }
                }
            }.onFailure { err ->
                gateError = err.message ?: "生物识别已取消"
                viewModelScope.launch { refreshPublicStatusAsync() }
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

    /**
     * 启动一轮在线泄露检测（只支持用户手动触发）。
     *
     * 只发每个密码的 SHA-1 前 5 位，不发账号、网址、明文；结果只活在内存，锁库即清。
     * 三堆分开计数：命中 / 未发现 / 没检测成——最后一堆单独报，不并进「安全」。
     */
    fun startBreachScan() {
        val snap = snapshot ?: return
        if (breachState.status == BREACH_STATUS_RUNNING) return
        val accounts = snap.accounts.filter { it.hasPassword }
        if (accounts.isEmpty()) {
            showToast("库里没有设置密码的账号，无需检测", isError = true)
            return
        }
        // 先通知上一轮停止，再换新 Job：旧协程即便还卡在网络上，写结果前会核对 scanId，写不进新状态。
        breachJob?.cancel()
        val scanId = UUID.randomUUID().toString().replace("-", "").take(16)
        breachState = BreachScanState(scanId = scanId, status = BREACH_STATUS_RUNNING, total = accounts.size)
        breachJob = viewModelScope.launch {
            try {
                // 解密失败的账号也算「没查成」，不能 mapNotNull 一滤了之——
                // 否则它们既不算命中也不算失败，界面上会凭空少几个人。
                val (pairs, failedIds) = withContext(Dispatchers.IO) {
                    repo.batchRevealPasswords(accounts.map { it.id }.toSet())
                }
                withContext(Dispatchers.Main.immediate) {
                    if (breachState.scanId != scanId) return@withContext
                    breachState = breachState.addFailed(failedIds)
                }
                if (pairs.isEmpty()) {
                    withContext(Dispatchers.Main.immediate) {
                        if (breachState.scanId == scanId) {
                            breachState = breachState.copy(status = BREACH_STATUS_DONE)
                        }
                    }
                    return@launch
                }
                val buckets = buildBuckets(groupPasswords(pairs))
                withContext(Dispatchers.Main.immediate) {
                    if (breachState.scanId == scanId) {
                        breachState = breachState.copy(total = pairs.size, totalGroups = buckets.size)
                    }
                }
                val sem = Semaphore(BREACH_CONCURRENCY)
                coroutineScope {
                    buckets.map { bucket ->
                        async(Dispatchers.IO) {
                            sem.acquire()
                            val found = try {
                                // 抖动：把并发请求的到达时间打散，不用整齐的流量特征
                                delay(Random.nextLong(80L, 220L))
                                queryHibpPrefix(bucket.prefix)
                            } finally {
                                sem.release()
                            }
                            // 状态一律回主线程改：Compose 的 mutableState 本来就该在主线程写，
                            // 而且主线程写 + scanId 守卫才是取消与重开之间唯一干净的串行点。
                            withContext(Dispatchers.Main.immediate) {
                                if (breachState.scanId != scanId) return@withContext
                                breachState = absorbBucket(breachState, bucket, found)
                            }
                        }
                    }.awaitAll()
                }
                withContext(Dispatchers.Main.immediate) {
                    if (breachState.scanId == scanId && breachState.status == BREACH_STATUS_RUNNING) {
                        breachState = breachState.copy(status = BREACH_STATUS_DONE)
                    }
                }
            } catch (e: CancellationException) {
                // 不在这里改状态：状态只由 cancelBreachScan 写。
                // 否则上一轮晚到的取消回调会把刚开的新一轮打成「已取消」。
                throw e
            } catch (e: Exception) {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (breachState.scanId == scanId) {
                        breachState = breachState.copy(status = BREACH_STATUS_CANCELLED)
                    }
                }
                showToast("检测中断：${e.message ?: "未知原因"}", isError = true)
            }
        }
    }

    /** 停止扫描，已查完的结果留在界面上（不抹成什么都没发生）。 */
    fun cancelBreachScan() {
        if (breachState.status != BREACH_STATUS_RUNNING) return
        breachJob?.cancel()
        breachState = breachState.copy(status = BREACH_STATUS_CANCELLED)
    }

    fun lockVault(reason: String? = null) {
        // 泄露体检结果随锁库一起丢掉：不留缓存、不留时间戳、不留任何「查过」的痕迹
        unlockGeneration += 1L
        breachJob?.cancel()
        breachJob = null
        breachState = BreachScanState()
        trashItems = emptyList()
        cachedTotpSources = emptyList()
        totpPreviewMeta = null
        clipboard.clearIfMatched()
        clipboardRemainingSec = 0
        isUnlocked = false
        secondaryBackStack.clear()
        secondaryRoute = SecondaryRoute.NONE
        showPrivacyConfigSheet = false
        tabBackStack.clear()
        snapshot = null
        kfEntries = emptyList()
        totpAccounts = emptyList()
        totpPreviewSecret = ""
        totpPreviewResult = null
        totpRevealedIds = emptySet()
        totpShowCodes = false
        selectedAccountIds = emptySet()
        revealedAccountIds = emptySet()
        revealedIdentityIds = emptySet()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.closeVault() }
            refreshPublicStatusAsync()
        }
        if (!reason.isNullOrEmpty()) {
            showToast(reason)
        }
    }

    private suspend fun onUnlockedSuccess(isFreshUnlock: Boolean, expectedGen: Long = unlockGeneration) {
        if (expectedGen != unlockGeneration) return
        isUnlocked = true
        touchActivity()
        refreshPublicStatusAsync()
        reloadAllUnlockedData()
        if (expectedGen != unlockGeneration) return
        if (isFreshUnlock) {
            privacyMask = snapshot?.privacyMaskConfig?.defaultOn ?: true
            revealedAccountIds = emptySet()
            revealedIdentityIds = emptySet()
        }
        if (pendingQueue.isNotEmpty()) {
            showPendingReviewDialog = true
        }
        refreshSyncHistory()
    }

    private suspend fun reloadAllUnlockedData() {
        val gen = unlockGeneration
        val snap = withContext(Dispatchers.Default) { repo.buildGraphAndAudit() }
        val prefsMap = withContext(Dispatchers.IO) { repo.getPreferences() }
        val kfList = withContext(Dispatchers.IO) { repo.listKfEntries() }
        val autoMins = withContext(Dispatchers.IO) { repo.getAutoLockMinutes() }
        val totpSources = withContext(Dispatchers.Default) { repo.loadTotpSources() }
        if (gen != unlockGeneration || !isUnlocked) return
        snapshot = snap
        vaultPreferences = prefsMap
        kfEntries = kfList
        autoLockMinutes = autoMins
        cachedTotpSources = totpSources
        refreshTotpLive()
    }

    fun refreshTotpLive() {
        if (!isUnlocked) return
        val now = System.currentTimeMillis() / 1000.0
        totpAccounts = cachedTotpSources.map { src ->
            val meta = src.meta
            if (meta == null) {
                StoredTotpAccount(
                    id = src.id, platform = src.platform, username = src.username,
                    url = src.url, category = src.category, pinned = src.pinned,
                    error = src.error ?: "密钥无法解析",
                )
            } else {
                val res = TotpEngine.generateTotpFromMeta(meta, now)
                StoredTotpAccount(
                    id = src.id, platform = src.platform, username = src.username,
                    url = src.url, category = src.category, pinned = src.pinned,
                    code = res.code, remaining = res.remaining, period = res.period,
                    digits = res.digits, algorithm = res.algorithm,
                    issuer = meta.issuer, label = meta.label,
                )
            }
        }
        val previewMeta = totpPreviewMeta
        if (previewMeta != null && totpPreviewSecret.isNotBlank()) {
            totpPreviewResult = TotpEngine.generateTotpFromMeta(previewMeta, now)
        }
    }

    fun evaluateTotpPreview(raw: String) {
        totpPreviewSecret = raw
        if (raw.isBlank()) {
            totpPreviewMeta = null
            totpPreviewResult = null
            totpPreviewIssuer = ""
            totpPreviewLabel = ""
            totpPreviewError = null
            return
        }
        try {
            val meta = TotpEngine.parseTotpSecret(raw)
            totpPreviewMeta = meta
            totpPreviewResult = TotpEngine.generateTotpFromMeta(meta)
            totpPreviewIssuer = meta.issuer
            totpPreviewLabel = meta.label
            totpPreviewError = null
        } catch (e: Exception) {
            totpPreviewMeta = null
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
        showBubble(if (ttl > 0) "已复制$label，$ttl 秒后自动清除" else "已复制$label（不自动清除）")
    }

    fun clearClipboardNow() {
        clipboard.clearIfMatched()
        clipboardRemainingSec = 0
        showToast("已清空剪贴板")
    }

    fun quickCopyAccountPassword(accountId: Long, platform: String) {
        touchActivity()
        viewModelScope.launch {
            val pw = withContext(Dispatchers.IO) {
                runCatching { repo.revealPassword(accountId) }.getOrNull().orEmpty()
            }
            if (pw.isEmpty()) {
                showToast("该账号未设置密码", isError = true)
            } else {
                copySensitiveText("$platform 密码", pw)
            }
        }
    }

    fun quickCopyAccountTotp(accountId: Long, platform: String) {
        touchActivity()
        viewModelScope.launch {
            val code = withContext(Dispatchers.IO) {
                val cached = cachedTotpSources.find { it.id == accountId }?.meta
                if (cached != null) {
                    TotpEngine.generateTotpFromMeta(cached).code
                } else {
                    val sec = repo.revealTotpSecret(accountId).orEmpty()
                    if (sec.isBlank()) "" else runCatching { TotpEngine.generateTotp(sec).code }.getOrDefault("")
                }
            }
            if (code.isEmpty()) {
                showToast("该账号暂无可用 2FA 密钥", isError = true)
            } else {
                copySensitiveText("$platform 2FA", code)
            }
        }
    }

    // ---------- 账号、身份、分组 CRUD ----------

    private fun <T> launchRepoMutation(
        busyMsg: String? = null,
        errorFallback: String = "操作失败",
        refreshStatus: Boolean = false,
        work: () -> T,
        onSuccess: (T) -> Unit = {},
    ) {
        touchActivity()
        val runner: (suspend () -> Unit) -> Unit = if (busyMsg != null) {
            { block -> runBusy(busyMsg, block) }
        } else {
            { block -> viewModelScope.launch { block() } }
        }
        runner {
            try {
                val res = withContext(Dispatchers.IO) { work() }
                if (refreshStatus) refreshPublicStatusAsync()
                reloadAllUnlockedData()
                onSuccess(res)
            } catch (e: Exception) {
                showToast(e.message ?: errorFallback, isError = true)
            }
        }
    }

    fun saveAccount(draft: AccountDraft, onDone: (Long) -> Unit = {}) {
        launchRepoMutation(busyMsg = "正在加密保存...", errorFallback = "保存失败", work = { repo.saveAccount(draft) }) { aid ->
            showToast("账号已保存")
            onDone(aid)
        }
    }

    fun deleteAccount(accountId: Long, onDone: () -> Unit = {}) {
        launchRepoMutation(busyMsg = "正在彻底删除...", errorFallback = "删除失败", work = { repo.deleteAccount(accountId) }) {
            selectedAccountIds = selectedAccountIds - accountId
            showToast("账号已安全擦除")
            onDone()
        }
    }

    fun togglePinAccount(accountId: Long, pinned: Boolean) {
        launchRepoMutation(work = { repo.pinAccount(accountId, pinned) })
    }

    // ---------- 回收站 ----------

    fun refreshTrash() {
        viewModelScope.launch {
            trashItems = withContext(Dispatchers.IO) {
                runCatching { repo.listTrash() }.getOrDefault(emptyList())
            }
        }
    }

    /** 把回收站里的一条恢复成正式条目（同步语义不变：它会在下一次同步时作为新条目推出去）。 */
    fun restoreTrashItem(id: Long) {
        launchRepoMutation(
            errorFallback = "恢复失败",
            work = {
                val newId = repo.restoreTrash(id)
                if (newId <= 0L) throw IllegalStateException("恢复失败，库未改动")
                newId
            },
        ) {
            refreshTrash()
            showToast("已恢复")
        }
    }

    /** 彻底删除；传 null 清空整个回收站。 */
    fun purgeTrashItem(id: Long?) {
        touchActivity()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { repo.purgeTrash(id) }
                refreshTrash()
                showToast(if (id == null) "回收站已清空" else "已彻底删除")
            } catch (e: Exception) {
                showToast(e.message ?: "删除失败", isError = true)
            }
        }
    }

    suspend fun loadAccountDetails(accountId: Long): AccountFullDetail = withContext(Dispatchers.IO) {
        val pw = repo.revealPassword(accountId).orEmpty()
        val totp = repo.revealTotpSecret(accountId).orEmpty()
        val cf = repo.getCustomFields(accountId).orEmpty()
        val rc = repo.getRecoveryCodes(accountId).orEmpty()
        val hist = repo.getHistory(accountId).orEmpty()
        val eval = PasswordTools.evaluatePassword(pw)
        AccountFullDetail(pw, totp, cf, hist, eval, rc)
    }

    /** 更新密码 / 换绑邮箱 / 换绑手机；按请求里的开关决定是否把旧值写进账号历史。 */
    fun updateAccountCredential(
        req: com.pwgraph.android.core.model.CredentialUpdateRequest,
        onDone: (com.pwgraph.android.core.model.CredentialUpdateResult) -> Unit = {},
    ) {
        launchRepoMutation(
            busyMsg = "正在更新凭据...",
            errorFallback = "更新失败",
            work = { repo.updateAccountCredential(req) },
        ) { res ->
            val label = when (res.kind) {
                "password" -> "密码"
                "email" -> "邮箱"
                else -> "手机号"
            }
            showToast(
                if (res.archivedOld) "$label 已更新，旧值已存入账号历史"
                else "$label 已更新",
            )
            onDone(res)
        }
    }

    /** 覆盖保存某账号的 2FA 备用验证码列表（普通自定义字段原样保留）。 */
    fun saveRecoveryCodes(
        accountId: Long,
        codes: List<String>,
        toastMsg: String = "备用验证码已更新",
        onDone: (List<String>) -> Unit = {},
    ) {
        launchRepoMutation(
            errorFallback = "备用验证码保存失败",
            work = { repo.saveRecoveryCodes(accountId, codes) },
        ) { saved ->
            if (toastMsg.isNotEmpty()) showToast(toastMsg)
            onDone(saved)
        }
    }

    fun deleteHistoryEntry(historyId: Long, onDone: () -> Unit = {}) {
        launchRepoMutation(work = { repo.deleteHistory(historyId = historyId) }) { onDone() }
    }

    fun saveIdentity(draft: IdentityDraft, onDone: (Long) -> Unit = {}) {
        launchRepoMutation(busyMsg = "正在保存身份...", errorFallback = "保存身份失败", work = { repo.saveIdentity(draft) }) { iid ->
            showToast("身份已保存")
            onDone(iid)
        }
    }

    fun deleteIdentity(identityId: Long, onDone: () -> Unit = {}) {
        launchRepoMutation(busyMsg = "正在删除身份...", errorFallback = "删除身份失败", work = { repo.deleteIdentity(identityId) }) {
            showToast("身份已删除")
            onDone()
        }
    }

    fun linkAccountIdentity(accountId: Long, identityId: Long) {
        launchRepoMutation(work = { repo.link(accountId, identityId) })
    }

    fun unlinkAccountIdentity(accountId: Long, identityId: Long) {
        launchRepoMutation(work = { repo.unlink(accountId, identityId) })
    }

    fun createCategory(name: String) {
        launchRepoMutation(errorFallback = "新建分组失败", work = { repo.createCategory(name) }) { clean ->
            showToast("已新建分组「$clean」")
        }
    }

    fun renameCategory(oldName: String, newName: String) {
        launchRepoMutation(
            errorFallback = "重命名失败",
            work = { repo.renameCategory(oldName, newName) },
        ) { updated ->
            if (categoryFilter == oldName) categoryFilter = newName.trim()
            showToast("分组已改名（同步 $updated 个账号）")
        }
    }

    fun deleteCategorySafe(name: String) {
        launchRepoMutation(
            errorFallback = "删除分组失败",
            work = { repo.deleteCategory(name) },
        ) { moved ->
            if (categoryFilter == name) categoryFilter = ""
            showToast("已移除分组「$name」，$moved 个账号已归回「未分类」")
        }
    }

    fun reorderCategories(order: List<String>, uncategorizedIndex: Int? = null) {
        launchRepoMutation(errorFallback = "保存排序失败", work = { repo.reorderCategories(order, uncategorizedIndex) })
    }

    fun batchMoveSelectedToCategory(category: String) {
        val ids = selectedAccountIds.toList()
        if (ids.isEmpty()) return
        launchRepoMutation(errorFallback = "批量移动失败", work = { repo.batchSetCategory(ids, category) }) { cnt ->
            selectedAccountIds = emptySet()
            val targetName = category.trim().ifEmpty { "未分类" }
            showToast("已将 $cnt 个账号移至「$targetName」")
        }
    }

    // ---------- 偏好、隐私、Keystore 快捷解锁 ----------

    fun updatePreferences(
        name: String? = null,
        autoLockMinutes: Int? = null,
        hintText: String? = null,
        privacyMaskConfig: PrivacyMaskConfig? = null,
    ) {
        launchRepoMutation(
            errorFallback = "保存设置失败",
            refreshStatus = true,
            work = {
                repo.updatePreferences(
                    name = name,
                    autoLockMinutes = autoLockMinutes,
                    hintText = hintText,
                    privacyMaskConfig = privacyMaskConfig,
                )
            },
        ) {
            showToast("设置已加密保存")
        }
    }

    fun enrollDevicePin(pin: String) {
        touchActivity()
        val key = repo.currentKeyCopy() ?: return
        val fp = currentVaultFingerprint()
        val gen = unlockGeneration
        viewModelScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    if (gen != unlockGeneration || !isUnlocked) return@withContext
                    quickUnlock.enrollDevicePin(fp, pin, key)
                }
                if (gen == unlockGeneration && isUnlocked) {
                    refreshPublicStatusAsync()
                    showToast("已启用手机端独立 PIN 解锁")
                }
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
        viewModelScope.launch { refreshPublicStatusAsync() }
        showToast("已关闭手机端独立 PIN")
    }

    fun enrollBiometric(activity: FragmentActivity) {
        touchActivity()
        val key = repo.currentKeyCopy() ?: return
        val fp = currentVaultFingerprint()
        val gen = unlockGeneration
        quickUnlock.enrollBiometric(activity, fp, key) { res ->
            key.fill(0)
            res.onSuccess {
                if (gen == unlockGeneration && isUnlocked) {
                    viewModelScope.launch { refreshPublicStatusAsync() }
                    showToast("已启用生物识别快捷解锁")
                }
            }.onFailure { err ->
                showToast(err.message ?: "启用生物识别失败", isError = true)
            }
        }
    }

    fun disableBiometric() {
        touchActivity()
        quickUnlock.disableBiometric(currentVaultFingerprint())
        viewModelScope.launch { refreshPublicStatusAsync() }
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
                var pairKeyBroken = false
                val changed = withContext(Dispatchers.Default) {
                    // 回调在「新库已落盘」之后跑：本机改密会把配对密钥的旧封装一起废掉，
                    // 必须用新主钥匙重封，否则下次同步直接报「本机配对密钥解不开」。
                    repo.changeMasterPassword(oldPassword, newPassword, hintText, pwMode, pwGroups) { oldKey, newKey ->
                        val ok = syncState.rewrapPairKeyAfterRekey(oldKey, newKey)
                        if (!ok) pairKeyBroken = true
                        ok
                    }
                }
                if (oldFp.isNotEmpty()) withContext(Dispatchers.IO) { quickUnlock.clearVaultBindings(oldFp) }
                refreshPublicStatusAsync()
                reloadAllUnlockedData()
                if (pairKeyBroken) {
                    showToast("主密码已更新，但同步配对已失效，下次同步需重新扫码", isError = true)
                } else {
                    showToast("主密码已更新，重加密 $changed 条密码（手机快捷解锁需重新绑定）")
                }
            } catch (e: CorruptedVaultRowsException) {
                // 坏数据清单在手机上只能看到前几条；清理入口在电脑端，这里引导过去
                val where = e.rows.take(3).joinToString("、") { (t, id, _) -> "$t#$id" }
                showToast("有 ${e.rows.size} 条数据已损坏（$where），本次改密已取消，库没动。请到电脑端处理后再改。", isError = true)
            } catch (e: Exception) {
                showToast(e.message ?: "修改主密码失败", isError = true)
            }
        }
    }

    // ---------- 冷备导出／导入（单文件，物理隔离库外端侧状态） ----------

    fun exportColdBackupToUri(uri: Uri) {
        touchActivity()
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    coldBackup.writeBytesToUri(uri, coldBackup.exportEncryptedBytes(repo))
                }
                showToast("已导出加密库（只含库本体，不含配对凭据）")
            } catch (e: Exception) {
                showToast(e.message ?: "导出失败", isError = true)
            }
        }
    }

    /** 冷备导入：留快照 → 换库 → 清基线 → 标冷备恢复；配对关系不动，下次同步走全量对照。 */
    fun importColdBackup(uri: Uri) {
        touchActivity()
        runBusy("正在导入加密库...") {
            try {
                // 导入会把整库换成另一个 salt：旧指纹/PIN 绑定随之作废，先记下身份再比
                val before = repo.currentKeyIdentity()
                val fpBefore = currentVaultFingerprint()
                val enrolledBefore = withContext(Dispatchers.IO) { quickUnlock.hasAnyEnrollment(fpBefore) }
                val res = withContext(Dispatchers.IO) {
                    coldBackup.importFromUri(uri, repo, syncState)
                }
                refreshSyncHistory()
                lockVault("已导入加密库，请用这份库的主密码解锁一次")
                val after = withContext(Dispatchers.IO) { repo.currentKeyIdentity() }
                val invalidated = KeyChangeRules.biometricBindingInvalidated(
                    before.first, before.second, after.first, after.second, enrolledBefore)
                if (invalidated) {
                    withContext(Dispatchers.IO) { quickUnlock.clearVaultBindings(fpBefore) }
                    refreshPublicStatusAsync()
                }
                showToast(
                    "导入完成（${res.bytes / 1024} KB）" +
                        if (invalidated) "；密码库已更换钥匙，旧指纹/PIN 已失效，请用主密码解锁后重新开启"
                        else "，已保留一份导入前快照"
                )
            } catch (e: Exception) {
                gateError = e.message ?: "导入加密库失败"
                showToast(e.message ?: "导入加密库失败", isError = true)
            }
        }
    }

    private fun refreshSyncHistory() {
        viewModelScope.launch {
            syncHistory = withContext(Dispatchers.IO) { coldBackup.listHistorySnapshots() }
        }
    }

    fun rollbackHistorySnapshot(file: File) {
        touchActivity()
        val key = repo.currentKeyCopy() ?: return
        runBusy("正在从快照恢复...") {
            try {
                val before = repo.currentKeyIdentity()
                val fpBefore = currentVaultFingerprint()
                val enrolledBefore = withContext(Dispatchers.IO) { quickUnlock.hasAnyEnrollment(fpBefore) }
                val newKey = withContext(Dispatchers.IO) { coldBackup.restoreHistorySnapshot(repo, key, file) }
                // 回滚可能把库换回旧一代钥匙：配对密钥得用恢复后的钥匙重封，
                // 否则旧封装解不开，下次同步只能重扫。
                var pairKeyBroken = false
                try {
                    if (!newKey.contentEquals(key) &&
                        !syncState.rewrapPairKeyAfterRekey(key, newKey)) {
                        pairKeyBroken = true
                    }
                } finally {
                    newKey.fill(0)
                }
                refreshPublicStatusAsync()
                reloadAllUnlockedData()
                refreshSyncHistory()
                val after = withContext(Dispatchers.IO) { repo.currentKeyIdentity() }
                val invalidated = KeyChangeRules.biometricBindingInvalidated(
                    before.first, before.second, after.first, after.second, enrolledBefore)
                if (invalidated) {
                    withContext(Dispatchers.IO) { quickUnlock.clearVaultBindings(fpBefore) }
                    refreshPublicStatusAsync()
                }
                val suffix = buildString {
                    if (invalidated) append("；密码库已更换钥匙，旧指纹/PIN 已失效，请用主密码解锁后重新开启")
                    if (pairKeyBroken) append("；同步配对已失效，下次同步需重新扫码")
                }
                showToast(
                    "已回滚到历史快照 ${file.name}$suffix",
                    isError = invalidated || pairKeyBroken,
                )
            } catch (e: Exception) {
                showToast(e.message ?: "快照恢复失败", isError = true)
            } finally {
                key.fill(0)
            }
        }
    }

    // ---------- 局域网同步（M5-C 界面层） ----------

    private val syncClient = SyncClient(
        repo, syncState, coldBackup.getVaultFile(),
        java.io.File(application.filesDir, "sync_snapshots"),
        // 核心层不碰 Keystore：只问一句「本机现在有没有指纹/PIN 绑定」，决定要不要标失效
        biometricEnrolledProvider = {
            quickUnlock.hasAnyEnrollment(currentVaultFingerprint())
        },
    )
    val mdns = MdnsDiscovery(application)

    /** 跨世代要密码时，同步线程在这里等；界面提交或取消后放行。 */
    private val syncPasswordQueue = java.util.concurrent.ArrayBlockingQueue<String?>(1)

    var lanSync by mutableStateOf(LanSyncUiState())
        private set
    var syncPasswordPrompt by mutableStateOf<LanSyncPasswordPrompt?>(null)
        private set

    /** 同步页是否打开（兼容属性，映射到 secondaryRoute == SecondaryRoute.SYNC）。 */
    var showSyncScreen: Boolean
        get() = secondaryRoute == SecondaryRoute.SYNC
        set(value) {
            if (value) openSync() else if (secondaryRoute == SecondaryRoute.SYNC) popSecondaryRoute()
        }

    private fun onMain(block: () -> Unit) {
        viewModelScope.launch(Dispatchers.Main.immediate) { block() }
    }

    private val syncCallbacks = object : SyncCallbacks {
        override fun onSasGenerated(sasCode: String, pcDeviceSummary: String) {
            onMain { lanSync = lanSync.copy(sas = sasCode, pcSummary = pcDeviceSummary) }
        }

        override fun onStageChanged(stage: String, detail: String) {
            onMain { lanSync = lanSync.copy(stage = stage, stageDetail = detail) }
        }

        override fun onRequireNewMasterPassword(headerParams: Map<String, String>): String? {
            onMain {
                syncPasswordPrompt = LanSyncPasswordPrompt(
                    salt = headerParams["salt"] ?: "",
                    kdfN = headerParams["kdf_n"] ?: "",
                )
            }
            val pw = syncPasswordQueue.poll(10, java.util.concurrent.TimeUnit.MINUTES)
            onMain { syncPasswordPrompt = null }
            return pw
        }
    }

    /** 界面要能说清失败原因：异常消息为空时补上类型名，别让用户看到一片空白。 */
    private fun describeError(e: Throwable, fallback: String): String {
        val detail = when (e) {
            is SyncRemoteException -> "${e.code}: ${e.message ?: ""}"
            else -> e.message ?: ""
        }.takeIf { it.isNotBlank() }
        if (detail != null) return detail
        // 消息为空时把整条异常链摊开：宁可在界面上丑一行，也不能让用户看着「没成功」干瞪眼
        val chain = generateSequence(e) { it.cause }
            .take(3)
            .joinToString(" <- ") { "${it.javaClass.simpleName}(${it.message ?: ""})" }
        return "$fallback：$chain"
    }

    /** 读一次已配对信息与上次同步落点（页面进入时调用）。 */
    fun refreshSyncInfo() {
        val st = syncState.loadState()
        lanSync = lanSync.copy(
            paired = syncState.peerCertSha256() != null,
            peerDeviceId = syncState.peerDeviceId(),
            endpoint = if (st.lastIp.isEmpty()) "" else "${st.lastIp}:${st.lastPort}",
            coldRestorePending = st.coldRestorePending,
        )
    }

    /** 扫到的二维码文本交给这里：先解析，再走配对。 */
    fun pairWithQrText(text: String) {
        if (!isUnlocked) {
            showToast("先解锁密码库再配对", isError = true)
            return
        }
        val qr = try {
            QrPayload.parse(text)
        } catch (e: Exception) {
            showToast(e.message ?: "二维码内容不是配对码", isError = true)
            return
        }
        // 已经配对过：这张码只当「电脑现在的地址」用，不能凭它改配对关系
        val paired = syncState.peerCertSha256()
        if (paired != null) {
            if (paired != qr.pcCertSha256) {
                showToast("这张码不是已配对的那台电脑", isError = true)
                return
            }
            val host = qr.ips.firstOrNull() ?: ""
            if (host.isEmpty()) {
                showToast("二维码里没有可用地址", isError = true)
                return
            }
            startLanSync(host = host, port = qr.port, useMdns = false)
            return
        }
        if (lanSync.running) return
        lanSync = lanSync.copy(running = true, stage = "pairing", stageDetail = "正在向电脑申请配对",
            sas = "", error = null)
        syncPasswordQueue.clear()
        viewModelScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { syncClient.pair(qr, syncCallbacks) }
                lanSync = lanSync.copy(running = false, stage = "paired",
                    stageDetail = "配对完成，接着做第一次同步", sas = res.sas)
                refreshSyncInfo()
                // 配对完成立刻衔接首次同步：手机空库会被电脑主库接管
                startLanSyncInternal()
            } catch (e: Exception) {
                lanSync = lanSync.copy(running = false, stage = "error",
                    error = describeError(e, "配对失败"))
            }
        }
    }

    private suspend fun handleSyncSuccess(fpBefore: String, res: SyncResult) {
        lanSync = lanSync.copy(
            running = false,
            stage = "done",
            stageDetail = if (res.route == "in_sync") "两端已经一致" else "同步完成",
            error = null,
        )
        refreshSyncInfo()
        refreshPublicStatusAsync()
        reloadAllUnlockedData()
        refreshSyncHistory()
        if (res.biometricInvalidated) {
            withContext(Dispatchers.IO) { quickUnlock.clearVaultBindings(fpBefore) }
            refreshPublicStatusAsync()
            showToast("密码库已更换钥匙，旧指纹/PIN 已失效，请用主密码解锁后重新开启")
        }
    }

    /** 手动输地址 / USB 直连（127.0.0.1:47821）走这里。 */
    fun startLanSync(host: String = "", port: Int = 0, usbMode: Boolean = false,
                     useMdns: Boolean = true) {
        if (!isUnlocked) {
            showToast("先解锁密码库再同步", isError = true)
            return
        }
        if (lanSync.running) return
        lanSync = lanSync.copy(running = true, stage = "connecting", stageDetail = "准备连接",
            sas = "", error = null)
        syncPasswordQueue.clear()
        val fpBefore = currentVaultFingerprint()
        viewModelScope.launch {
            try {
                val extra = mutableListOf<SyncEndpoint>()
                if (host.isNotBlank() && port > 0) extra.add(SyncEndpoint(host.trim(), port))
                if (usbMode) extra.add(SyncEndpoint("127.0.0.1", 47821))
                if (useMdns && !usbMode) {
                    lanSync = lanSync.copy(stageDetail = "正在局域网里找电脑…")
                    val found = withContext(Dispatchers.IO) { mdns.discover() }
                    found.forEach { (h, p) -> extra.add(SyncEndpoint(h, p)) }
                    if (found.isEmpty()) {
                        lanSync = lanSync.copy(stageDetail = "局域网里没找到，改用记忆的地址")
                    }
                }
                val res = withContext(Dispatchers.IO) {
                    syncClient.sync(syncCallbacks, 180_000, extra)
                }
                handleSyncSuccess(fpBefore, res)
            } catch (e: Exception) {
                lanSync = lanSync.copy(running = false, stage = "error",
                    error = describeError(e, "同步失败"))
            }
        }
    }

    private fun startLanSyncInternal() {
        viewModelScope.launch {
            val fpBefore = currentVaultFingerprint()
            try {
                val res = withContext(Dispatchers.IO) { syncClient.sync(syncCallbacks, 180_000) }
                handleSyncSuccess(fpBefore, res)
            } catch (e: Exception) {
                lanSync = lanSync.copy(running = false, stage = "error",
                    error = describeError(e, "首次同步失败"))
            }
        }
    }

    /** 用户在跨世代弹框里输密码（null = 取消）。 */
    fun submitSyncPassword(password: String?) {
        syncPasswordQueue.offer(password)
    }

    fun cancelLanSync() {
        syncClient.cancel()
        syncPasswordQueue.offer(null)
        lanSync = lanSync.copy(running = false, stage = "error", error = "已取消本次同步")
    }

    /** 解除配对：清掉对端证书与配对密钥，同步状态一并作废。 */
    fun unpair() {
        touchActivity()
        syncState.clearPeer()
        syncState.clearPairKey()
        syncState.saveState(syncState.loadState().copy(
            lastSyncId = "", lastSyncRev = 0, lastIp = "", lastPort = 0))
        refreshSyncInfo()
        lanSync = lanSync.copy(stage = "", stageDetail = "", error = null, sas = "")
        showToast("已解除配对")
    }

    fun jumpToAccountInGraph(accountId: Long) {
        closeAllSecondaryRoutes()
        graphFilter = GraphFilter.ALL
        graphFocusNodeId = null
        graphSelectedNodeId = "a$accountId"
        graphLocateToken += 1
        navigateToTab(AppTab.GRAPH)
    }

    fun jumpToIdentityInGraph(identityId: Long) {
        closeAllSecondaryRoutes()
        val snap = snapshot ?: return
        val (identToAcc, _) = VaultRepository.computeMergedEmailMap(snap.accounts, snap.identities)
        val mergedAcc = identToAcc[identityId]
        graphFilter = GraphFilter.ALL
        graphFocusNodeId = null
        graphSelectedNodeId = if (mergedAcc != null) "a$mergedAcc" else "i$identityId"
        graphLocateToken += 1
        navigateToTab(AppTab.GRAPH)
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

/** 局域网同步的界面状态：页面只读这一份，不在 Compose 里另外存一份。 */
data class LanSyncUiState(
    val running: Boolean = false,
    val stage: String = "",
    val stageDetail: String = "",
    val sas: String = "",
    val pcSummary: String = "",
    val error: String? = null,
    val paired: Boolean = false,
    val peerDeviceId: String = "",
    val endpoint: String = "",
    val coldRestorePending: Boolean = false,
)

/** 跨世代时向用户要电脑新主密码的提示（界面据此弹框）。 */
data class LanSyncPasswordPrompt(
    val salt: String = "",
    val kdfN: String = "",
)

data class AccountFullDetail(
    val password: String,
    val totpSecret: String,
    val customFields: List<CustomFieldItem>,
    val history: List<PasswordHistoryItem>,
    val eval: com.pwgraph.android.core.model.PasswordEvaluation,
    val recoveryCodes: List<String> = emptyList(),
)
