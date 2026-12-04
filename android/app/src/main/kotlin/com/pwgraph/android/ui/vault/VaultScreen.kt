// 职责：实现手机触屏重塑版密码库主视图，包含列表/分组卡片簇矩阵切换、默认毛玻璃隐私小眼睛遮罩（支持单条点亮与全局自定义字段）、长按多选+底部浮动批量改分组栏、长按分组管理 Bottom Sheet、分组排序持久化、以及完整账号详情与增改表单（含 15 条历史密码、TOTP 与自定义字段）。
// 设计初心：严禁生搬桌面端右键与 Ctrl 键鼠交互，所有管理与批量操作均围绕手机长按手势与底部操作面板重塑，并严格遵守删组绝不删号铁律。
// 数据源与口径：直接读写 PwGraphViewModel 提供的 VaultSnapshot 与底层解密详情方法。
// 上下游调用关系：作为主 Tab VAULT 在 PwGraphApp 内展示，并支持从安全体检/身份簿/关系图谱跳转定位到账号详情。

package com.pwgraph.android.ui.vault

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileMove
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.crypto.RecoveryCodes
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.CredentialUpdateRequest
import com.pwgraph.android.core.model.CustomFieldItem
import com.pwgraph.android.core.model.IdentityItem
import com.pwgraph.android.core.model.NewIdentityInput
import com.pwgraph.android.core.model.PrivacyMaskConfig
import com.pwgraph.android.core.model.PrivacyMaskFields
import com.pwgraph.android.core.model.TotpCodeResult
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.core.storage.VaultRepository
import com.pwgraph.android.platform.QrCodeScanner
import com.pwgraph.android.ui.common.QrCameraDialog
import com.pwgraph.android.ui.AccountFullDetail
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.VaultLayoutMode
import com.pwgraph.android.ui.VaultSortMode
import com.pwgraph.android.ui.theme.ColoredPasswordText
import com.pwgraph.android.ui.theme.MaskedSensitiveText
import com.pwgraph.android.ui.theme.avatarColor
import com.pwgraph.android.ui.theme.avatarShortText
import com.pwgraph.android.ui.theme.categoryAccentColor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
    fun VaultScreen(
    vm: PwGraphViewModel,
    initialDetailAccountId: Long? = null,
    onConsumeInitialAccount: () -> Unit = {},
    initialEditAccountId: Long? = null,
    onConsumeInitialEditAccount: () -> Unit = {},
    onBackToOrigin: (() -> Unit)? = null,
) {
    val snap = vm.snapshot ?: return
    val haptic = LocalHapticFeedback.current
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    var detailAccountId by remember { mutableStateOf<Long?>(null) }
    var editingAccount by remember { mutableStateOf<AccountSummary?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var editorDefaultCat by remember { mutableStateOf("") }

    var showPrivacyConfigSheet by remember { mutableStateOf(false) }
    var showCategoryManagerSheet by remember { mutableStateOf(false) }
    var sheetCategoryAction by remember { mutableStateOf<String?>(null) }
    var showCreateCatDialog by remember { mutableStateOf(false) }
    var renamingCatTarget by remember { mutableStateOf<String?>(null) }
    var deletingCatTarget by remember { mutableStateOf<String?>(null) }
    var showBatchMoveSheet by remember { mutableStateOf(false) }
    var searchExpanded by remember { mutableStateOf(false) }
    val searchFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    BackHandler(enabled = searchExpanded) {
        vm.searchQuery = ""
        searchExpanded = false
    }
    LaunchedEffect(searchExpanded) {
        if (searchExpanded) {
            delay(120)
            searchFocus.requestFocus()
            keyboard?.show()
        }
    }

    LaunchedEffect(initialDetailAccountId) {
        if (initialDetailAccountId != null) {
            detailAccountId = initialDetailAccountId
            onConsumeInitialAccount()
        }
    }

    LaunchedEffect(initialEditAccountId) {
        if (initialEditAccountId != null) {
            editingAccount = snap.accounts.find { it.id == initialEditAccountId }
            if (editingAccount != null) showEditor = true
            onConsumeInitialEditAccount()
        }
    }

    val linksByAcc = remember(snap.links) {
        snap.links.groupBy { it.accountId }.mapValues { (_, list) -> list.map { it.identityId } }
    }
    val identMap = remember(snap.identities) { snap.identities.associateBy { it.id } }

    val filteredAccounts = remember(
        snap.accounts,
        vm.searchQuery,
        vm.categoryFilter,
        vm.onlyPinnedFilter,
        vm.onlyIssuesFilter,
        vm.vaultSortMode,
        snap.audit,
    ) {
        val q = vm.searchQuery.trim().lowercase()
        val list = snap.accounts.filter { a ->
            if (vm.onlyPinnedFilter && !a.pinned) return@filter false
            if (vm.onlyIssuesFilter) {
                val h = snap.audit.accountHealth[a.id]
                if (h == null || h.issues.isEmpty()) return@filter false
            }
            when (vm.categoryFilter) {
                "" -> {}
                "__uncat__" -> if (a.category.isNotBlank()) return@filter false
                else -> if (a.category != vm.categoryFilter) return@filter false
            }
            if (q.isNotEmpty()) {
                val idTexts = linksByAcc[a.id].orEmpty().mapNotNull { identMap[it]?.value }.joinToString(" ")
                val hay = "${a.platform} ${a.username} ${a.url} ${a.category} ${a.note} $idTexts".lowercase()
                if (q !in hay) return@filter false
            }
            true
        }
        when (vm.vaultSortMode) {
            VaultSortMode.PLATFORM -> list.sortedWith(
                compareByDescending<AccountSummary> { it.pinned }.thenBy { it.platform.lowercase() },
            )
            VaultSortMode.UPDATED -> list.sortedWith(
                compareByDescending<AccountSummary> { it.pinned }
                    .thenByDescending { it.updatedAt.ifEmpty { it.createdAt } },
            )
            VaultSortMode.RECENT -> list.sortedWith(
                compareByDescending<AccountSummary> { it.pinned }.thenByDescending { it.id },
            )
        }
    }

    val orderedDisplayCategories = remember(snap.categories, snap.uncategorizedIndex, snap.accounts) {
        val cats = snap.categories.toMutableList()
        val hasUncat = snap.accounts.any { it.category.isBlank() }
        val slots = cats.toMutableList()
        if (hasUncat || snap.uncategorizedIndex != null) {
            val idx = (snap.uncategorizedIndex ?: slots.size).coerceIn(0, slots.size)
            slots.add(idx, "__uncat__")
        }
        slots
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = true,
        drawerContent = {
            ModalDrawerSheet(modifier = Modifier.width(280.dp)) {
                VaultCategoryDrawer(
                    categories = orderedDisplayCategories,
                    accounts = snap.accounts,
                    categoryFilter = vm.categoryFilter,
                    onlyPinned = vm.onlyPinnedFilter,
                    onSelectCategory = { key ->
                        vm.categoryFilter = key
                        scope.launch { drawerState.close() }
                    },
                    onTogglePinned = { vm.onlyPinnedFilter = !vm.onlyPinnedFilter },
                    layoutIsList = vm.vaultLayoutMode == VaultLayoutMode.LIST,
                    onToggleLayout = {
                        val next = if (vm.vaultLayoutMode == VaultLayoutMode.LIST) {
                            VaultLayoutMode.MATRIX
                        } else {
                            VaultLayoutMode.LIST
                        }
                        vm.setVaultLayout(next)
                        scope.launch { drawerState.close() }
                    },
                    onAddCategory = {
                        showCreateCatDialog = true
                        scope.launch { drawerState.close() }
                    },
                    onManageCategories = {
                        showCategoryManagerSheet = true
                        scope.launch { drawerState.close() }
                    },
                )
            }
        },
    ) {
    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 顶部搜索与功能控制区
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (searchExpanded) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedTextField(
                            value = vm.searchQuery,
                            onValueChange = {
                                vm.touchActivity()
                                vm.searchQuery = it
                            },
                            placeholder = { Text("搜索平台 / 账号 / 备注") },
                            leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f).height(48.dp).focusRequester(searchFocus),
                        )
                        IconButton(onClick = {
                            vm.searchQuery = ""
                            searchExpanded = false
                        }) {
                            Icon(Icons.Default.Close, contentDescription = "关闭搜索")
                        }
                    }
                }

                // 单行四控件：抽屉入口 + 收藏 / 排序 / 视图切换（分类与管理全部收进左侧抽屉）
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    // 搜索：平时只是一个按钮，点开才展开输入框
                    IconButton(onClick = { searchExpanded = true }) {
                        Icon(Icons.Default.Search, contentDescription = "搜索")
                    }
                    val curLabel = when (vm.categoryFilter) {
                        "" -> "全部"
                        "__uncat__" -> "未分类"
                        else -> vm.categoryFilter
                    }
                    val curCount = when (vm.categoryFilter) {
                        "" -> snap.accounts.size
                        "__uncat__" -> snap.accounts.count { it.category.isBlank() }
                        else -> snap.accounts.count { it.category == vm.categoryFilter }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { scope.launch { drawerState.open() } },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Menu, contentDescription = "打开分组抽屉", modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = curLabel,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "($curCount)",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconButton(onClick = { vm.onlyPinnedFilter = !vm.onlyPinnedFilter }) {
                        Icon(
                            imageVector = if (vm.onlyPinnedFilter) Icons.Default.Star else Icons.Default.StarBorder,
                            contentDescription = "只看置顶",
                            tint = if (vm.onlyPinnedFilter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // 排序：单胶囊双向切换（点一下切到另一种），省下横向空间给分组名
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                vm.vaultSortMode = if (vm.vaultSortMode == VaultSortMode.PLATFORM) {
                                    VaultSortMode.UPDATED
                                } else {
                                    VaultSortMode.PLATFORM
                                }
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Sort, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = if (vm.vaultSortMode == VaultSortMode.PLATFORM) "平台" else "时间",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    // 隐私：短按切换遮罩，长按进自定义遮蔽字段
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(if (vm.privacyMask) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                            .combinedClickable(
                                onClick = { vm.togglePrivacyMask() },
                                onLongClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    showPrivacyConfigSheet = true
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (vm.privacyMask) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = "隐私遮罩（长按设置）",
                            tint = if (vm.privacyMask) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            HorizontalDivider()

            if (filteredAccounts.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("暂无匹配账号", style = MaterialTheme.typography.titleMedium)
                        Text("点击右下角 + 添加账号，或调整搜索与分组筛选", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else if (vm.vaultLayoutMode == VaultLayoutMode.LIST) {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = 12.dp,
                        end = 12.dp,
                        top = 10.dp,
                        bottom = if (vm.selectedAccountIds.isNotEmpty()) 96.dp else 84.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filteredAccounts, key = { it.id }) { acc ->
                        val boundIdents = linksByAcc[acc.id].orEmpty().mapNotNull { identMap[it] }
                        AccountRowCard(
                            account = acc,
                            boundIdents = boundIdents,
                            snap = snap,
                            privacyMask = vm.privacyMask && acc.id !in vm.revealedAccountIds,
                            isRevealedSingle = acc.id in vm.revealedAccountIds,
                            selected = acc.id in vm.selectedAccountIds,
                            inSelectionMode = vm.selectedAccountIds.isNotEmpty(),
                            onToggleSingleReveal = { vm.toggleRevealAccount(acc.id) },
                            onClick = {
                                if (vm.selectedAccountIds.isNotEmpty()) {
                                    vm.toggleAccountSelection(acc.id)
                                } else {
                                    detailAccountId = acc.id
                                }
                            },
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                vm.toggleAccountSelection(acc.id)
                            },
                            onTogglePin = { vm.togglePinAccount(acc.id, !acc.pinned) },
                        )
                    }
                }
            } else {
                // 分组卡片簇矩阵视图
                MatrixClustersView(
                    accounts = filteredAccounts,
                    orderedCategories = orderedDisplayCategories,
                    snap = snap,
                    linksByAcc = linksByAcc,
                    identMap = identMap,
                    vm = vm,
                    onClickAccount = { acc ->
                        if (vm.selectedAccountIds.isNotEmpty()) {
                            vm.toggleAccountSelection(acc.id)
                        } else {
                            detailAccountId = acc.id
                        }
                    },
                    onLongClickAccount = { acc ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        vm.toggleAccountSelection(acc.id)
                    },
                    onLongClickCategory = { cat ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        sheetCategoryAction = cat
                    },
                )
            }
        }

        // 右下角新建账号 FAB（多选模式下隐藏，让位给批量操作栏）
        if (vm.selectedAccountIds.isEmpty()) {
            FloatingActionButton(
                onClick = {
                    editingAccount = null
                    editorDefaultCat = if (vm.categoryFilter != "__uncat__") vm.categoryFilter else ""
                    showEditor = true
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            ) {
                Icon(Icons.Default.Add, contentDescription = "新建账号")
            }
        } else {
            // 底部浮动多选批量改分组栏
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shadowElevation = 8.dp,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(12.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "已选 ${vm.selectedAccountIds.size} 项",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    TextButton(onClick = { vm.selectAllVisible(filteredAccounts.map { it.id }) }) {
                        Text("全选")
                    }
                    Spacer(Modifier.weight(1f))
                    Button(onClick = { showBatchMoveSheet = true }) {
                        Icon(Icons.Default.DriveFileMove, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("批量改分组")
                    }
                    IconButton(onClick = { vm.clearSelection() }) {
                        Icon(Icons.Default.Close, contentDescription = "取消多选")
                    }
                }
            }
        }
    }
    }

    // 账号详情 Bottom Sheet
    val curDetailAcc = detailAccountId?.let { id -> snap.accounts.find { it.id == id } }
    if (curDetailAcc != null) {
        AccountDetailBottomSheet(
            account = curDetailAcc,
            snap = snap,
            vm = vm,
            onDismiss = { detailAccountId = null },
            onEdit = {
                editingAccount = curDetailAcc
                showEditor = true
            },
            onLocateInGraph = {
                detailAccountId = null
                vm.jumpToAccountInGraph(curDetailAcc.id)
            },
            onOpenOtherAccount = { targetId -> detailAccountId = targetId },
            onDelete = {
                detailAccountId = null
                vm.deleteAccount(curDetailAcc.id)
            },
            onBackToOrigin = onBackToOrigin?.let { back ->
                {
                    detailAccountId = null
                    back()
                }
            },
        )
    }

    // 新建 / 编辑账号弹窗
    if (showEditor) {
        AccountEditorDialog(
            editing = editingAccount,
            defaultCategory = editorDefaultCat,
            snap = snap,
            vm = vm,
            onDismiss = { showEditor = false },
            onSaved = { newId ->
                showEditor = false
                detailAccountId = newId
            },
        )
    }

    // 长按分组弹出的手机端 Bottom Sheet（替代桌面右键菜单）
    if (sheetCategoryAction != null) {
        val targetCat = sheetCategoryAction!!
        ModalBottomSheet(onDismissRequest = { sheetCategoryAction = null }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("分组操作：$targetCat", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                TextButton(
                    onClick = {
                        sheetCategoryAction = null
                        editingAccount = null
                        editorDefaultCat = targetCat
                        showEditor = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Add, null)
                    Spacer(Modifier.width(8.dp))
                    Text("在此分组下新建账号", modifier = Modifier.weight(1f))
                }
                TextButton(
                    onClick = {
                        sheetCategoryAction = null
                        renamingCatTarget = targetCat
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Edit, null)
                    Spacer(Modifier.width(8.dp))
                    Text("重命名分组", modifier = Modifier.weight(1f))
                }
                TextButton(
                    onClick = {
                        sheetCategoryAction = null
                        deletingCatTarget = targetCat
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Delete, null)
                    Spacer(Modifier.width(8.dp))
                    Text("删除分组（仅移回未分类，绝不删账号）", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (showCategoryManagerSheet) {
        CategoryManagerBottomSheet(
            snap = snap,
            orderedSlots = orderedDisplayCategories,
            onDismiss = { showCategoryManagerSheet = false },
            onCreateCategory = { showCreateCatDialog = true },
            onRenameCategory = { renamingCatTarget = it },
            onDeleteCategory = { deletingCatTarget = it },
            onSaveOrder = { order, uncatIdx -> vm.reorderCategories(order, uncatIdx) },
        )
    }

    if (showCreateCatDialog) {
        CategoryNameDialog(
            title = "新建分组（可建空分组）",
            initialName = "",
            onDismiss = { showCreateCatDialog = false },
            onConfirm = { name ->
                showCreateCatDialog = false
                vm.createCategory(name)
            },
        )
    }

    if (renamingCatTarget != null) {
        val oldName = renamingCatTarget!!
        CategoryNameDialog(
            title = "重命名分组「$oldName」",
            initialName = oldName,
            onDismiss = { renamingCatTarget = null },
            onConfirm = { newName ->
                renamingCatTarget = null
                vm.renameCategory(oldName, newName)
            },
        )
    }

    if (deletingCatTarget != null) {
        val target = deletingCatTarget!!
        AlertDialog(
            onDismissRequest = { deletingCatTarget = null },
            title = { Text("确认移除分组「$target」？") },
            text = {
                Text("安全铁律：删除分组绝不会删除该组内的任何账号，原组内账号将自动归回「未分类」。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        deletingCatTarget = null
                        vm.deleteCategorySafe(target)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("确认移除分组")
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingCatTarget = null }) { Text("取消") }
            },
        )
    }

    if (showBatchMoveSheet) {
        BatchMoveCategorySheet(
            categories = snap.categories,
            selectedCount = vm.selectedAccountIds.size,
            onDismiss = { showBatchMoveSheet = false },
            onSelectCategory = { cat ->
                showBatchMoveSheet = false
                vm.batchMoveSelectedToCategory(cat)
            },
        )
    }

    if (showPrivacyConfigSheet) {
        PrivacyMaskConfigSheet(
            current = snap.privacyMaskConfig,
            onDismiss = { showPrivacyConfigSheet = false },
            onSave = { cfg ->
                showPrivacyConfigSheet = false
                vm.updatePreferences(privacyMaskConfig = cfg)
            },
        )
    }
}

// 左侧抽屉：分组全集 + 计数，底部固定「添加分组 / 管理分组」，不再往顶部堆横向芯片
@Composable
private fun VaultCategoryDrawer(
    categories: List<String>,
    accounts: List<AccountSummary>,
    categoryFilter: String,
    onlyPinned: Boolean,
    layoutIsList: Boolean,
    onSelectCategory: (String) -> Unit,
    onTogglePinned: () -> Unit,
    onToggleLayout: () -> Unit,
    onAddCategory: () -> Unit,
    onManageCategories: () -> Unit,
) {
    val pinnedCount = accounts.count { it.pinned }
    Column(modifier = Modifier.fillMaxHeight().padding(vertical = 8.dp)) {
        Text(
            text = "分组",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
        )
        DrawerEntry(label = "全部", count = accounts.size, selected = categoryFilter == "", accent = null) {
            onSelectCategory("")
        }
        DrawerEntry(
            label = "只看置顶",
            count = pinnedCount,
            selected = onlyPinned,
            accent = null,
            trailingIcon = {
                Icon(
                    imageVector = if (onlyPinned) Icons.Default.Star else Icons.Default.StarBorder,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            },
            onClick = onTogglePinned,
        )
        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(categories, key = { it }) { catKey ->
                val isUncat = catKey == "__uncat__"
                val label = if (isUncat) "未分类" else catKey
                val count = if (isUncat) {
                    accounts.count { it.category.isBlank() }
                } else {
                    accounts.count { it.category == catKey }
                }
                DrawerEntry(
                    label = label,
                    count = count,
                    selected = categoryFilter == catKey,
                    accent = if (isUncat) null else categoryAccentColor(catKey),
                ) {
                    onSelectCategory(catKey)
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
        DrawerEntry(
            label = if (layoutIsList) "切换为卡片视图" else "切换为列表视图",
            count = null,
            selected = false,
            accent = null,
            leadingIcon = {
                Icon(
                    imageVector = if (layoutIsList) Icons.Default.GridView else Icons.Default.ViewList,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            },
            onClick = onToggleLayout,
        )
        DrawerEntry(
            label = "添加分组",
            count = null,
            selected = false,
            accent = null,
            leadingIcon = { Icon(Icons.Default.CreateNewFolder, null, Modifier.size(18.dp)) },
            onClick = onAddCategory,
        )
        DrawerEntry(
            label = "管理分组",
            count = null,
            selected = false,
            accent = null,
            leadingIcon = { Icon(Icons.Default.Folder, null, Modifier.size(18.dp)) },
            onClick = onManageCategories,
        )
    }
}

@Composable
private fun DrawerEntry(
    label: String,
    count: Int?,
    selected: Boolean,
    accent: Color?,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when {
            leadingIcon != null -> leadingIcon()
            accent != null -> Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
            else -> Spacer(Modifier.width(8.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (count != null) {
            Text(
                text = "$count",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        trailingIcon?.invoke()
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun AccountRowCard(
    account: AccountSummary,
    boundIdents: List<IdentityItem>,
    snap: VaultSnapshot,
    privacyMask: Boolean,
    isRevealedSingle: Boolean,
    selected: Boolean,
    inSelectionMode: Boolean,
    onToggleSingleReveal: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onTogglePin: () -> Unit,
) {
    val fields = snap.privacyMaskConfig.fields
    val maskPlat = privacyMask && fields.platform
    val maskUser = privacyMask && fields.username
    val maskIdent = privacyMask && fields.identities
    val maskCat = privacyMask && fields.category

    val health = snap.audit.accountHealth[account.id]
    val hasRisk = health != null && health.issues.any { it in setOf("reused", "weak", "missing_pw") }

    val displayPlatform = if (maskPlat) "账号 #${account.id}" else account.platform
    val catColor = categoryAccentColor(account.category)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .then(
                if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(14.dp))
                else Modifier,
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (inSelectionMode) {
                Checkbox(checked = selected, onCheckedChange = { onClick() })
                Spacer(Modifier.width(4.dp))
            }
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (maskPlat) MaterialTheme.colorScheme.surfaceVariant else avatarColor(account.platform)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (maskPlat) "••" else avatarShortText(account.platform),
                    color = if (maskPlat) MaterialTheme.colorScheme.onSurfaceVariant else Color.White,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = displayPlatform,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (account.category.isNotBlank()) {
                        Surface(
                            color = catColor.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(6.dp),
                        ) {
                            Text(
                                text = if (maskCat) "••" else account.category,
                                style = MaterialTheme.typography.labelSmall,
                                color = catColor,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (account.hasTotp) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(6.dp),
                        ) {
                            Text(
                                text = "2FA",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                    if (account.recoveryCodesCount > 0) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = RoundedCornerShape(6.dp),
                        ) {
                            Text(
                                text = "备用码 ${account.recoveryCodesCount}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                    if (hasRisk) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = "存在密码风险",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }

                if (account.username.isNotBlank()) {
                    MaskedSensitiveText(
                        text = account.username,
                        masked = maskUser,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (boundIdents.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        boundIdents.take(3).forEach { ident ->
                            val isOther = ident.ownership == "other"
                            val txt = if (maskIdent) {
                                if (ident.kind == "phone") "手机•••" else "邮箱•••"
                            } else {
                                ident.label.ifEmpty { ident.value }
                            }
                            Surface(
                                color = if (isOther) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(6.dp),
                            ) {
                                Text(
                                    text = txt,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isOther) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }

            Column(horizontalAlignment = Alignment.End) {
                IconButton(onClick = onTogglePin, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = if (account.pinned) Icons.Default.Star else Icons.Default.StarBorder,
                        contentDescription = "置顶",
                        tint = if (account.pinned) Color(0xFFF59E0B) else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(onClick = onToggleSingleReveal, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = if (isRevealedSingle) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                        contentDescription = "单条临时点亮",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MatrixClustersView(
    accounts: List<AccountSummary>,
    orderedCategories: List<String>,
    snap: VaultSnapshot,
    linksByAcc: Map<Long, List<Long>>,
    identMap: Map<Long, IdentityItem>,
    vm: PwGraphViewModel,
    onClickAccount: (AccountSummary) -> Unit,
    onLongClickAccount: (AccountSummary) -> Unit,
    onLongClickCategory: (String) -> Unit,
) {
    val total = accounts.size.coerceAtLeast(1)
    val grouped = remember(accounts) {
        accounts.groupBy { it.category.ifBlank { "__uncat__" } }
    }
    val clusterOrder = remember(orderedCategories, grouped) {
        val list = orderedCategories.filter { grouped.containsKey(it) }.toMutableList()
        grouped.keys.forEach { if (it !in list) list.add(it) }
        list
    }

    LazyColumn(
        contentPadding = PaddingValues(
            start = 12.dp,
            end = 12.dp,
            top = 10.dp,
            bottom = if (vm.selectedAccountIds.isNotEmpty()) 96.dp else 84.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(clusterOrder, key = { it }) { catKey ->
            val items = grouped[catKey].orEmpty()
            val isUncat = catKey == "__uncat__"
            val title = if (isUncat) "未分类" else catKey
            val pct = ((items.size * 100f) / total).toInt()
            val accent = if (isUncat) Color(0xFF64748B) else categoryAccentColor(catKey)
            val maskCat = vm.privacyMask && snap.privacyMaskConfig.fields.category

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .combinedClickable(
                                onClick = { vm.categoryFilter = if (vm.categoryFilter == catKey) "" else catKey },
                                onLongClick = { if (!isUncat) onLongClickCategory(catKey) },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(accent))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (maskCat && !isUncat) "分组" else title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("${items.size} 条 · $pct%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.weight(1f))
                        if (!isUncat) {
                            Text("长按管理", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    LinearProgressIndicator(
                        progress = { (items.size.toFloat() / total).coerceIn(0.05f, 1f) },
                        color = accent,
                        trackColor = accent.copy(alpha = 0.15f),
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                    )
                    items.forEach { acc ->
                        val bound = linksByAcc[acc.id].orEmpty().mapNotNull { identMap[it] }
                        AccountRowCard(
                            account = acc,
                            boundIdents = bound,
                            snap = snap,
                            privacyMask = vm.privacyMask && acc.id !in vm.revealedAccountIds,
                            isRevealedSingle = acc.id in vm.revealedAccountIds,
                            selected = acc.id in vm.selectedAccountIds,
                            inSelectionMode = vm.selectedAccountIds.isNotEmpty(),
                            onToggleSingleReveal = { vm.toggleRevealAccount(acc.id) },
                            onClick = { onClickAccount(acc) },
                            onLongClick = { onLongClickAccount(acc) },
                            onTogglePin = { vm.togglePinAccount(acc.id, !acc.pinned) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AccountDetailBottomSheet(
    account: AccountSummary,
    snap: VaultSnapshot,
    vm: PwGraphViewModel,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onLocateInGraph: () -> Unit,
    onOpenOtherAccount: (Long) -> Unit,
    onDelete: () -> Unit,
    onBackToOrigin: (() -> Unit)? = null,
) {
    var detail by remember(account.id) { mutableStateOf<AccountFullDetail?>(null) }
    var showPassword by remember(account.id) { mutableStateOf(false) }
    var showTotpCode by remember(account.id) { mutableStateOf(false) }
    var totpResult by remember(account.id) { mutableStateOf<TotpCodeResult?>(null) }
    var showHistory by remember(account.id) { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var moreMenuOpen by remember { mutableStateOf(false) }
    // 详情页数据重载信号：改密/换绑/备用码增删后 +1，触发下方的 LaunchedEffect 重新解密拉取
    var detailReloadSeq by remember(account.id) { mutableIntStateOf(0) }
    var showAllRecoveryCodes by remember(account.id) { mutableStateOf(false) }
    // 备用码默认只露一条：十几条全部铺开会把详情页下半截占满，真要用时再展开
    var rcListExpanded by remember(account.id) { mutableStateOf(false) }
    var confirmDelRecoveryCode by remember(account.id) { mutableStateOf<String?>(null) }
    var updateCredInitialKind by remember(account.id) { mutableStateOf<String?>(null) }
    var showRecoveryCodesDialog by remember(account.id) { mutableStateOf(false) }

    LaunchedEffect(
        account.id,
        account.updatedAt,
        account.historyCount,
        account.recoveryCodesCount,
        detailReloadSeq,
    ) {
        detail = vm.loadAccountDetails(account.id)
    }

    // 备用码单条删除需要二次确认：第一次点亮红色按钮，3 秒内不再点就自动复位
    LaunchedEffect(confirmDelRecoveryCode) {
        if (confirmDelRecoveryCode != null) {
            delay(3000L)
            confirmDelRecoveryCode = null
        }
    }

    LaunchedEffect(detail?.totpSecret) {
        val sec = detail?.totpSecret.orEmpty()
        if (sec.isEmpty()) return@LaunchedEffect
        while (true) {
            totpResult = try {
                TotpEngine.generateTotp(sec)
            } catch (_: Exception) {
                null
            }
            delay(1000L)
        }
    }

    val boundIdentities = remember(snap.links, snap.identities, account.id) {
        val ids = snap.links.filter { it.accountId == account.id }.map { it.identityId }.toSet()
        snap.identities.filter { it.id in ids }
    }

    // 原生邮箱主账号合一：展示使用此邮箱绑定的全部下游平台
    val (_, accToIdent) = remember(snap.accounts, snap.identities) {
        VaultRepository.computeMergedEmailMap(snap.accounts, snap.identities)
    }
    val mirroredIdent = accToIdent[account.id]
    val downstreamAccounts = remember(mirroredIdent, snap.links, snap.accounts) {
        if (mirroredIdent == null) emptyList()
        else {
            val downIds = snap.links.filter { it.identityId == mirroredIdent.id }.map { it.accountId }.toSet()
            snap.accounts.filter { it.id in downIds && it.id != account.id }
        }
    }

    val health = snap.audit.accountHealth[account.id]

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (onBackToOrigin != null) {
                TextButton(onClick = onBackToOrigin, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Icon(Icons.Default.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("返回上一页")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(avatarColor(account.platform)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(avatarShortText(account.platform), color = Color.White, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(account.platform, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    if (account.category.isNotBlank()) {
                        Text(account.category, style = MaterialTheme.typography.labelMedium, color = categoryAccentColor(account.category))
                    }
                }
                IconButton(onClick = onLocateInGraph) {
                    Icon(Icons.Default.Hub, contentDescription = "在关系图谱中定位")
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "编辑")
                }
                // 删除放迁到右上角菜单：要三步才能触达（菜单 → 删除 → 确认），不会因惯性误点
                Box {
                    IconButton(onClick = { moreMenuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                    }
                    DropdownMenu(expanded = moreMenuOpen, onDismissRequest = { moreMenuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("删除这个账号…", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                moreMenuOpen = false
                                confirmDelete = true
                            },
                        )
                    }
                }
            }

            if (health != null && health.issues.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val tags = health.issues.map {
                        when (it) {
                            "reused" -> "⚠ 与其他 ${health.reusedCount - 1} 个账号共用密码"
                            "weak" -> "弱密码"
                            "missing_pw" -> "未设置密码"
                            "no_identity" -> "孤岛账号（未绑手机/邮箱）"
                            "other_identity" -> "绑定他人手机/邮箱"
                            "stale" -> "超过 365 天未改密"
                            else -> it
                        }
                    }
                    Text(
                        text = tags.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            if (account.username.isNotBlank()) {
                DetailCopyRow(
                    label = "账号 / 用户名",
                    value = account.username,
                    onCopy = { vm.copySensitiveText("账号名", account.username) },
                )
            }

            // 密码行（字母/数字/符号彩色高亮 + 30s 安全剪贴板）
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("密码", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        detail?.eval?.let { ev ->
                            if (ev.score > 0) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "强度 ${ev.score}/4 (${ev.entropy} bits)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (ev.score <= 2) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = { updateCredInitialKind = "password" },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) {
                            Text("更新", style = MaterialTheme.typography.labelMedium)
                        }
                        IconButton(onClick = { showPassword = !showPassword }, modifier = Modifier.size(32.dp)) {
                            Icon(if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility, null, Modifier.size(18.dp))
                        }
                        IconButton(
                            onClick = { vm.copySensitiveText("密码", detail?.password.orEmpty()) },
                            enabled = !detail?.password.isNullOrEmpty(),
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp))
                        }
                    }
                    val pw = detail?.password.orEmpty()
                    if (pw.isEmpty()) {
                        Text("未设置密码", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (showPassword) {
                        ColoredPasswordText(password = pw, darkTheme = vm.darkTheme)
                    } else {
                        Text("••••••••••••", fontFamily = FontFamily.Monospace)
                    }
                }
            }

            // 2FA 实时验证码
            if (totpResult != null) {
                val res = totpResult!!
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("2FA 动态口令（剩余 ${res.remaining}s）", style = MaterialTheme.typography.labelMedium)
                            Text(
                                text = if (showTotpCode) res.code else "•".repeat(res.digits),
                                style = MaterialTheme.typography.headlineSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        IconButton(onClick = { showTotpCode = !showTotpCode }) {
                            Icon(if (showTotpCode) Icons.Default.VisibilityOff else Icons.Default.Visibility, null)
                        }
                        IconButton(onClick = { vm.copySensitiveText("2FA 验证码", res.code) }) {
                            Icon(Icons.Default.ContentCopy, null)
                        }
                    }
                }
            }

            // 2FA 备用验证码（无 TOTP 也展示：有些平台只发一次性备用码，不给绑定密钥）
            val rcList = detail?.recoveryCodes.orEmpty()
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (rcList.isEmpty()) "备用验证码" else "备用验证码 (${rcList.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (rcList.isNotEmpty()) {
                            TextButton(
                                onClick = { showAllRecoveryCodes = !showAllRecoveryCodes },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    if (showAllRecoveryCodes) "隐藏全部" else "显示全部",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        TextButton(
                            onClick = { showRecoveryCodesDialog = true },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) {
                            Text("+ 导入/管理", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (rcList.isEmpty()) {
                        Text(
                            text = "粘贴平台给的一次性备用验证码，自动拆分为单条，用完可一键删除",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        val shownCodes = if (showAllRecoveryCodes || rcListExpanded) rcList else rcList.take(1)
                        shownCodes.forEach { code ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (showAllRecoveryCodes) code else "•".repeat(code.length.coerceAtMost(16)),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = { vm.copySensitiveText("备用验证码", code) },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Default.ContentCopy,
                                        contentDescription = "复制",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                val confirming = confirmDelRecoveryCode == code
                                TextButton(
                                    onClick = {
                                        if (confirming) {
                                            confirmDelRecoveryCode = null
                                            vm.saveRecoveryCodes(
                                                account.id,
                                                rcList - code,
                                                "已删除该条备用验证码",
                                            ) { detailReloadSeq++ }
                                        } else {
                                            confirmDelRecoveryCode = code
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                ) {
                                    Text(
                                        text = if (confirming) "确认删" else "删除",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (confirming) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                        if (rcList.size > 1) {
                            TextButton(
                                onClick = { rcListExpanded = !rcListExpanded },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.align(Alignment.CenterHorizontally),
                            ) {
                                Text(
                                    if (rcListExpanded) "收起列表" else "展开全部 ${rcList.size} 条",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }

            // 自定义字段
            val customFields = detail?.customFields.orEmpty()
            if (customFields.isNotEmpty()) {
                Text("自定义字段", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                customFields.forEach { cf ->
                    var revealed by remember(cf.label, cf.value) { mutableStateOf(!cf.secret) }
                    DetailCopyRow(
                        label = cf.label,
                        value = if (revealed) cf.value else "••••••••",
                        onCopy = { vm.copySensitiveText(cf.label, cf.value) },
                        extraAction = if (cf.secret) {
                            {
                                IconButton(onClick = { revealed = !revealed }, modifier = Modifier.size(32.dp)) {
                                    Icon(if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility, null, Modifier.size(18.dp))
                                }
                            }
                        } else null,
                    )
                }
            }

            // 绑定的身份（手机/邮箱）：标题恒显示，空态也给「更新/换绑」入口
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "绑定的手机 / 邮箱 (${boundIdentities.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        updateCredInitialKind = when {
                            boundIdentities.any { it.kind == "email" } -> "email"
                            boundIdentities.any { it.kind == "phone" } -> "phone"
                            else -> "email"
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text("更新/换绑", style = MaterialTheme.typography.labelMedium)
                }
            }
            if (boundIdentities.isEmpty()) {
                Text(
                    text = "暂未绑定邮箱或手机号",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            boundIdentities.forEach { ident ->
                val isOther = ident.ownership == "other"
                Surface(
                    color = if (isOther) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onDismiss()
                            vm.jumpToIdentityInGraph(ident.id)
                        },
                ) {
                    Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${if (ident.kind == "phone") "手机" else "邮箱"}：${ident.value}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        if (isOther) {
                            Text("他人:${ident.ownerNote.ifEmpty { "代绑" }}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }

            // 原生邮箱主账号：显示下游绑定平台列表
            if (downstreamAccounts.isNotEmpty()) {
                Text(
                    "使用此邮箱绑定的全部下游平台 (${downstreamAccounts.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                downstreamAccounts.forEach { da ->
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenOtherAccount(da.id) },
                    ) {
                        Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(da.platform, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text(da.username, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            if (account.url.isNotBlank()) {
                DetailCopyRow(
                    label = "网址",
                    value = account.url,
                    onCopy = { vm.copySensitiveText("网址", account.url) },
                )
            }
            if (account.note.isNotBlank()) {
                Text("备注：${account.note}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // 账号历史记录（密码 / 邮箱 / 手机三色标签，单条可复制可删除）
            val hist = detail?.history.orEmpty()
            if (hist.isNotEmpty()) {
                OutlinedButton(
                    onClick = { showHistory = !showHistory },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (showHistory) "收起账号历史记录 (${hist.size})" else "查看账号历史记录 (${hist.size})")
                }
                if (showHistory) {
                    hist.forEach { item ->
                        val kindLabel = when (item.kind) {
                            "email" -> "邮箱"
                            "phone" -> "手机"
                            else -> "密码"
                        }
                        val kindColor = when (item.kind) {
                            "email" -> MaterialTheme.colorScheme.primary
                            "phone" -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    color = kindColor.copy(alpha = 0.14f),
                                    shape = RoundedCornerShape(6.dp),
                                ) {
                                    Text(
                                        text = kindLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = kindColor,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.value,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = if (item.kind == "password") FontFamily.Monospace else null,
                                    )
                                    val meta = buildString {
                                        if (item.label.isNotBlank()) append("原标签：${item.label} · ")
                                        append("更换于 ${item.changedAt}")
                                    }
                                    Text(
                                        text = meta,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(
                                    onClick = { vm.copySensitiveText("历史$kindLabel", item.value) },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Default.ContentCopy,
                                        contentDescription = "复制",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        vm.deleteHistoryEntry(item.id) { detailReloadSeq++ }
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "删除该条历史",
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Text(
                "附件只在电脑端保存，手机上不显示，也不随同步走（详见「同步与备份」里的同步范围说明）。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(20.dp))
        }
    }

    val credKind = updateCredInitialKind
    if (credKind != null) {
        UpdateCredentialDialog(
            account = account,
            detail = detail,
            boundIdentities = boundIdentities,
            snap = snap,
            vm = vm,
            initialKind = credKind,
            onDismiss = { updateCredInitialKind = null },
            onDone = {
                updateCredInitialKind = null
                detailReloadSeq++
            },
        )
    }

    if (showRecoveryCodesDialog) {
        RecoveryCodesDialog(
            account = account,
            existingCodes = detail?.recoveryCodes.orEmpty(),
            vm = vm,
            onDismiss = { showRecoveryCodesDialog = false },
            onSaved = {
                showRecoveryCodesDialog = false
                detailReloadSeq++
            },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("彻底删除「${account.platform}」？") },
            text = {
                Text(
                    "删除后将从加密库中永久抹除该账号、历史密码与关联关系，无法撤销。\n\n" +
                        "附件不进回收站，会跟账号一起删掉；回收站里只留账号本身，不包含附件。",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        onDelete()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("确认删除") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun DetailCopyRow(
    label: String,
    value: String,
    onCopy: () -> Unit,
    extraAction: (@Composable () -> Unit)? = null,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = MaterialTheme.typography.bodyMedium)
            }
            extraAction?.invoke()
            IconButton(onClick = onCopy, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.ContentCopy, contentDescription = "复制", modifier = Modifier.size(18.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UpdateCredentialDialog(
    account: AccountSummary,
    detail: AccountFullDetail?,
    boundIdentities: List<IdentityItem>,
    snap: VaultSnapshot,
    vm: PwGraphViewModel,
    initialKind: String,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val currentPw = detail?.password.orEmpty()

    var kind by remember(initialKind) {
        mutableStateOf(
            when (initialKind) {
                "email" -> "email"
                "phone" -> "phone"
                else -> "password"
            },
        )
    }

    var newPw by remember { mutableStateOf("") }
    var showNewPw by remember { mutableStateOf(false) }
    var showCurPw by remember { mutableStateOf(false) }
    var saveOldPw by remember { mutableStateOf(true) }
    var showGenPanel by remember { mutableStateOf(false) }
    var genLength by remember { mutableFloatStateOf(18f) }
    var genSegments by remember { mutableStateOf(false) }

    val boundSameKind = boundIdentities.filter { it.kind == kind }
    var oldIid by remember(kind, boundIdentities) { mutableStateOf(boundSameKind.firstOrNull()?.id) }
    var newValue by remember(kind) { mutableStateOf("") }
    var newLabel by remember(kind) { mutableStateOf("") }
    var saveOldIdent by remember(kind) { mutableStateOf(true) }

    val newPwEval = remember(newPw) { PasswordTools.evaluatePassword(newPw) }
    val boundIds = boundIdentities.map { it.id }.toSet()
    val pickable = snap.identities.filter { it.kind == kind && it.id !in boundIds }
    val canSubmit = if (kind == "password") newPw.isNotEmpty() else newValue.trim().isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (kind == "password") "更新「${account.platform}」密码"
                else "换绑${if (kind == "phone") "手机号" else "邮箱"}",
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = kind == "password",
                        onClick = { kind = "password" },
                        label = { Text("更新密码") },
                    )
                    FilterChip(
                        selected = kind == "email",
                        onClick = { kind = "email" },
                        label = { Text("更换邮箱") },
                    )
                    FilterChip(
                        selected = kind == "phone",
                        onClick = { kind = "phone" },
                        label = { Text("更换手机") },
                    )
                }
                HorizontalDivider()

                if (kind == "password") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "当前密码",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = when {
                                currentPw.isEmpty() -> "未设置"
                                showCurPw -> currentPw
                                else -> "••••••••"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        IconButton(
                            onClick = { showCurPw = !showCurPw },
                            enabled = currentPw.isNotEmpty(),
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                if (showCurPw) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = "显示/隐藏当前密码",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    OutlinedTextField(
                        value = newPw,
                        onValueChange = { newPw = it },
                        label = { Text("新密码（强度 ${newPwEval.score}/4）") },
                        singleLine = true,
                        visualTransformation = if (showNewPw) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showNewPw = !showNewPw }) {
                                Icon(
                                    if (showNewPw) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = "显示/隐藏新密码",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(onClick = { showGenPanel = !showGenPanel }) {
                        Icon(Icons.Default.Key, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("强密码生成器")
                    }
                    if (showGenPanel) {
                        Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(10.dp)) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("长度：${genLength.toInt()} 位", style = MaterialTheme.typography.labelSmall)
                                Slider(value = genLength, onValueChange = { genLength = it }, valueRange = 8f..32f)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = genSegments, onCheckedChange = { genSegments = it })
                                    Text("易读分段口令", style = MaterialTheme.typography.bodySmall)
                                    Spacer(Modifier.weight(1f))
                                    Button(
                                        onClick = {
                                            newPw = PasswordTools.generatePassword(
                                                length = genLength.toInt(),
                                                mode = if (genSegments) "segments" else "random",
                                                excludeAmbiguous = true,
                                            )
                                            showNewPw = true
                                        },
                                    ) { Text("生成填入") }
                                }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = saveOldPw && currentPw.isNotEmpty(),
                            onCheckedChange = { saveOldPw = it },
                            enabled = currentPw.isNotEmpty(),
                        )
                        Text("将旧密码存入账号历史", style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    Text(
                        text = "原绑定（可选替换）",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = oldIid == null,
                            onClick = { oldIid = null },
                            label = { Text("不替换，仅新增") },
                        )
                        boundSameKind.forEach { ident ->
                            FilterChip(
                                selected = oldIid == ident.id,
                                onClick = { oldIid = ident.id },
                                label = { Text(ident.label.ifEmpty { ident.value }) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = newValue,
                        onValueChange = { newValue = it },
                        label = { Text(if (kind == "phone") "新的手机号" else "新的邮箱") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (pickable.isNotEmpty()) {
                        Text(
                            text = "或选择已有身份",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            pickable.take(12).forEach { ident ->
                                AssistChip(
                                    onClick = {
                                        newValue = ident.value
                                        if (newLabel.isBlank()) newLabel = ident.label
                                    },
                                    label = { Text(ident.label.ifEmpty { ident.value }) },
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = newLabel,
                        onValueChange = { newLabel = it },
                        label = { Text("标签（可选，便于在身份簿里辨认）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = saveOldIdent && oldIid != null,
                            onCheckedChange = { saveOldIdent = it },
                            enabled = oldIid != null,
                        )
                        Text(
                            text = if (kind == "phone") "将旧手机号存入账号历史" else "将旧邮箱存入账号历史",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val req = if (kind == "password") {
                        CredentialUpdateRequest(
                            accountId = account.id,
                            kind = "password",
                            newPassword = newPw,
                            saveOldToHistory = saveOldPw && currentPw.isNotEmpty(),
                        )
                    } else {
                        CredentialUpdateRequest(
                            accountId = account.id,
                            kind = kind,
                            oldIdentityId = oldIid,
                            newValue = newValue.trim(),
                            newLabel = newLabel.trim(),
                            saveOldToHistory = saveOldIdent && oldIid != null,
                        )
                    }
                    vm.updateAccountCredential(req) { onDone() }
                },
                enabled = canSubmit,
            ) { Text("确认更新") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecoveryCodesDialog(
    account: AccountSummary,
    existingCodes: List<String>,
    vm: PwGraphViewModel,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    var raw by remember { mutableStateOf("") }
    var chunkChoice by remember { mutableIntStateOf(0) }
    var customLen by remember { mutableStateOf("") }
    var appendMode by remember(existingCodes) { mutableStateOf(existingCodes.isNotEmpty()) }
    var excludedCodes by remember { mutableStateOf(emptySet<String>()) }

    val customParsed = customLen.toIntOrNull()
    val effectiveChunk = if (customParsed != null && customParsed in 4..32) customParsed else chunkChoice
    val parsed = remember(raw, effectiveChunk) { RecoveryCodes.parse(raw, effectiveChunk) }
    val preview = parsed.codes.filter { it !in excludedCodes }
    val finalCodes = if (appendMode) RecoveryCodes.normalizeList(existingCodes + preview) else preview

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("备用验证码「${account.platform}」") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "把平台给的备用码整段粘贴进来，会自动拆成一条一条；粘连在一起也会按位宽切开。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = raw,
                    onValueChange = {
                        raw = it
                        excludedCodes = emptySet()
                    },
                    label = { Text("粘贴备用验证码") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 90.dp),
                )
                Text("切分方式", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = customParsed == null && chunkChoice == 0,
                        onClick = {
                            chunkChoice = 0
                            customLen = ""
                        },
                        label = { Text("自动识别") },
                    )
                    listOf(6, 8, 10).forEach { n ->
                        FilterChip(
                            selected = customParsed == null && chunkChoice == n,
                            onClick = {
                                chunkChoice = n
                                customLen = ""
                            },
                            label = { Text("$n 位") },
                        )
                    }
                }
                OutlinedTextField(
                    value = customLen,
                    onValueChange = { s -> customLen = s.filter { it.isDigit() }.take(2) },
                    label = { Text("自定义位宽（4–32，留空则用上面的选择）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                val hint = buildString {
                    append("识别到 ${preview.size} 条")
                    if (parsed.autoChunk > 0) append("（自动按 ${parsed.autoChunk} 位切分）")
                    if (raw.isNotBlank() && preview.isEmpty()) append(" · 未识别到有效验证码")
                }
                Text(
                    text = hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (raw.isNotBlank() && preview.isEmpty()) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                if (preview.isNotEmpty()) {
                    Text("预览（点 × 剔除误识别）", style = MaterialTheme.typography.labelMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        preview.forEach { code ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(6.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(start = 8.dp),
                                ) {
                                    Text(
                                        text = code,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                    IconButton(
                                        onClick = { excludedCodes = excludedCodes + code },
                                        modifier = Modifier.size(26.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = "剔除该条",
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (existingCodes.isNotEmpty()) {
                    Text("已有 ${existingCodes.size} 条", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = appendMode,
                            onClick = { appendMode = true },
                            label = { Text("追加合并") },
                        )
                        FilterChip(
                            selected = !appendMode,
                            onClick = { appendMode = false },
                            label = { Text("替换原有") },
                        )
                    }
                }
                if (finalCodes.isNotEmpty()) {
                    Text(
                        text = "保存后共 ${finalCodes.size} 条",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    vm.saveRecoveryCodes(
                        accountId = account.id,
                        codes = finalCodes,
                        toastMsg = "已保存 ${finalCodes.size} 条备用验证码",
                    ) { onSaved() }
                },
                enabled = finalCodes.isNotEmpty() || existingCodes.isNotEmpty(),
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AccountEditorDialog(
    editing: AccountSummary?,
    defaultCategory: String,
    snap: VaultSnapshot,
    vm: PwGraphViewModel,
    onDismiss: () -> Unit,
    onSaved: (Long) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var platform by remember(editing) { mutableStateOf(editing?.platform.orEmpty()) }
    var username by remember(editing) { mutableStateOf(editing?.username.orEmpty()) }
    var password by remember(editing) { mutableStateOf("") }
    var passwordLoaded by remember(editing) { mutableStateOf(editing == null) }
    var clearPassword by remember { mutableStateOf(false) }
    var url by remember(editing) { mutableStateOf(editing?.url.orEmpty()) }
    var category by remember(editing) { mutableStateOf(editing?.category ?: defaultCategory) }
    var note by remember(editing) { mutableStateOf(editing?.note.orEmpty()) }
    var pinned by remember(editing) { mutableStateOf(editing?.pinned ?: false) }
    var totpSecret by remember(editing) { mutableStateOf("") }
    var totpLoaded by remember(editing) { mutableStateOf(editing == null) }
    val customFields = remember { mutableStateListOf<CustomFieldItem>() }
    val selectedIdentityIds = remember(editing) {
        val ids = if (editing != null) {
            snap.links.filter { it.accountId == editing.id }.map { it.identityId }
        } else emptyList()
        mutableStateListOf<Long>().apply { addAll(ids) }
    }
    var quickPhone by remember { mutableStateOf("") }
    var quickEmail by remember { mutableStateOf("") }
    var quickOtherOwnership by remember { mutableStateOf(false) }

    // 旧密码是否入历史 + 备用验证码内联编辑（rcTouched 为 false 时不动库里原有备用码）
    var recordPasswordHistory by remember { mutableStateOf(true) }
    var loadedRcList by remember(editing) { mutableStateOf<List<String>>(emptyList()) }
    var rcRawInput by remember(editing) { mutableStateOf("") }
    var rcChunkChoice by remember(editing) { mutableIntStateOf(0) }
    var rcTouched by remember(editing) { mutableStateOf(false) }
    var showRcSection by remember { mutableStateOf(false) }

    var showPwGenPanel by remember { mutableStateOf(false) }
    var showQrCamera by remember { mutableStateOf(false) }
    var genLength by remember { mutableFloatStateOf(16f) }
    var genSegments by remember { mutableStateOf(false) }

    val qrPhotoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val decoded = QrCodeScanner.decodeFromImageUri(context, uri)
                if (decoded != null) {
                    try {
                        TotpEngine.parseTotpSecret(decoded)
                        totpSecret = decoded
                        totpLoaded = true
                        vm.showToast("已识别 2FA 二维码")
                    } catch (e: Exception) {
                        vm.showToast(e.message ?: "二维码不是有效 2FA 密钥", isError = true)
                    }
                } else {
                    vm.showToast("未在图片中识别到二维码", isError = true)
                }
            }
        }
    }

    LaunchedEffect(editing?.id) {
        if (editing != null) {
            val d = vm.loadAccountDetails(editing.id)
            password = d.password
            passwordLoaded = true
            totpSecret = d.totpSecret
            totpLoaded = true
            customFields.clear()
            customFields.addAll(d.customFields)
            loadedRcList = d.recoveryCodes
            rcRawInput = if (d.recoveryCodes.isEmpty()) "" else d.recoveryCodes.joinToString("\n")
        }
    }

    val pwEval = remember(password) { PasswordTools.evaluatePassword(password) }
    val parsedRc = remember(rcRawInput, rcChunkChoice) { RecoveryCodes.parse(rcRawInput, rcChunkChoice) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editing == null) "新建账号" else "编辑「${editing.platform}」") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(platform, { platform = it }, label = { Text("平台名 *") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(username, { username = it }, label = { Text("账号 / 用户名") }, singleLine = true, modifier = Modifier.fillMaxWidth())

                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        clearPassword = false
                    },
                    label = { Text(if (passwordLoaded) "密码（强度 ${pwEval.score}/4）" else "正在解密密码...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { showPwGenPanel = !showPwGenPanel }) {
                        Icon(Icons.Default.Key, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("强密码生成器")
                    }
                    if (editing != null && editing.hasPassword) {
                        TextButton(onClick = {
                            password = ""
                            clearPassword = true
                        }) { Text("清空密码") }
                    }
                }
                if (showPwGenPanel) {
                    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(10.dp)) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("长度：${genLength.toInt()} 位", style = MaterialTheme.typography.labelSmall)
                            Slider(value = genLength, onValueChange = { genLength = it }, valueRange = 8f..32f)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = genSegments, onCheckedChange = { genSegments = it })
                                Text("易读分段口令", style = MaterialTheme.typography.bodySmall)
                                Spacer(Modifier.weight(1f))
                                Button(onClick = {
                                    password = PasswordTools.generatePassword(
                                        length = genLength.toInt(),
                                        mode = if (genSegments) "segments" else "random",
                                        excludeAmbiguous = true,
                                    )
                                    clearPassword = false
                                }) { Text("生成填入") }
                            }
                        }
                    }
                }

                if (editing != null && editing.hasPassword) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = recordPasswordHistory,
                            onCheckedChange = { recordPasswordHistory = it },
                        )
                        Text("修改密码时将旧密码存入账号历史", style = MaterialTheme.typography.bodySmall)
                    }
                }

                OutlinedTextField(category, { category = it }, label = { Text("所属分组（留空为未分类）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (snap.categories.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        snap.categories.take(8).forEach { cat ->
                            FilterChip(
                                selected = category == cat,
                                onClick = { category = if (category == cat) "" else cat },
                                label = { Text(cat) },
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = totpSecret,
                    onValueChange = {
                        totpSecret = it
                        totpLoaded = true
                    },
                    label = { Text("2FA 密钥（Base32 或 otpauth://）") },
                    trailingIcon = {
                        // 相机扫码与相册选图各给一个入口：默认手边就是码，扫一扫最快；相册留给屏幕截图
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { showQrCamera = true }) {
                                Icon(Icons.Default.CameraAlt, contentDescription = "打开相机扫 2FA 二维码")
                            }
                            IconButton(onClick = {
                                vm.suppressShieldForPicker()
                                qrPhotoLauncher.launch("image/*")
                            }) {
                                Icon(Icons.Default.QrCodeScanner, contentDescription = "从图片识别 2FA 二维码")
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (loadedRcList.isEmpty()) {
                            "2FA 备用验证码"
                        } else {
                            "2FA 备用验证码 (${loadedRcList.size})"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { showRcSection = !showRcSection }) {
                        Text(if (showRcSection) "收起" else "编辑")
                    }
                }
                if (showRcSection) {
                    OutlinedTextField(
                        value = rcRawInput,
                        onValueChange = {
                            rcRawInput = it
                            rcTouched = true
                        },
                        label = { Text("粘贴备用验证码（每行一条，或整段粘连）") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 90.dp),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = rcChunkChoice == 0,
                            onClick = {
                                rcChunkChoice = 0
                                rcTouched = true
                            },
                            label = { Text("自动") },
                        )
                        listOf(6, 8, 10).forEach { n ->
                            FilterChip(
                                selected = rcChunkChoice == n,
                                onClick = {
                                    rcChunkChoice = n
                                    rcTouched = true
                                },
                                label = { Text("$n 位") },
                            )
                        }
                    }
                    Text(
                        text = "将保存 ${parsedRc.codes.size} 条" +
                            if (parsedRc.autoChunk > 0) "（自动按 ${parsedRc.autoChunk} 位切分）" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                OutlinedTextField(url, { url = it }, label = { Text("网址 URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(note, { note = it }, label = { Text("备注") }, modifier = Modifier.fillMaxWidth())

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = pinned, onCheckedChange = { pinned = it })
                    Text("置顶收藏", style = MaterialTheme.typography.bodyMedium)
                }

                HorizontalDivider()
                Text("绑定已有身份（点击多选）", style = MaterialTheme.typography.labelLarge)
                if (snap.identities.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        snap.identities.forEach { ident ->
                            val isSel = ident.id in selectedIdentityIds
                            FilterChip(
                                selected = isSel,
                                onClick = {
                                    if (isSel) selectedIdentityIds.remove(ident.id)
                                    else selectedIdentityIds.add(ident.id)
                                },
                                label = { Text(ident.label.ifEmpty { ident.value }) },
                            )
                        }
                    }
                }
                OutlinedTextField(quickPhone, { quickPhone = it }, label = { Text("顺手新建并绑定手机号") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(quickEmail, { quickEmail = it }, label = { Text("顺手新建并绑定邮箱") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (quickPhone.isNotBlank() || quickEmail.isNotBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = quickOtherOwnership, onCheckedChange = { quickOtherOwnership = it })
                        Text("新建身份标为「他人代绑」", style = MaterialTheme.typography.bodySmall)
                    }
                }

                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("自定义字段 (${customFields.size})", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = { customFields.add(CustomFieldItem("", "", false)) }) {
                        Text("+ 添加字段")
                    }
                }
                customFields.forEachIndexed { idx, cf ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = cf.label,
                            onValueChange = { customFields[idx] = cf.copy(label = it) },
                            label = { Text("名称") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = cf.value,
                            onValueChange = { customFields[idx] = cf.copy(value = it) },
                            label = { Text("值") },
                            singleLine = true,
                            modifier = Modifier.weight(1.3f),
                        )
                        IconButton(onClick = { customFields.removeAt(idx) }) {
                            Icon(Icons.Default.Delete, null, Modifier.size(18.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val newIdents = ArrayList<NewIdentityInput>()
                    val ownership = if (quickOtherOwnership) "other" else "self"
                    if (quickPhone.trim().isNotEmpty()) newIdents.add(NewIdentityInput("phone", quickPhone.trim(), ownership))
                    if (quickEmail.trim().isNotEmpty()) newIdents.add(NewIdentityInput("email", quickEmail.trim(), ownership))
                    vm.saveAccount(
                        AccountDraft(
                            id = editing?.id,
                            platform = platform,
                            username = username,
                            password = if (clearPassword) null else password,
                            clearPassword = clearPassword,
                            url = url,
                            category = category,
                            note = note,
                            pinned = pinned,
                            totpSecret = if (totpLoaded) totpSecret else null,
                            totpSupplied = totpLoaded,
                            customFields = customFields.toList(),
                            customFieldsSupplied = true,
                            identityIds = selectedIdentityIds.toList(),
                            newIdentities = newIdents,
                            recordPasswordHistory = recordPasswordHistory,
                            recoveryCodes = if (rcTouched) parsedRc.codes else null,
                            recoveryCodesSupplied = rcTouched,
                        ),
                        onDone = onSaved,
                    )
                },
                enabled = platform.trim().isNotEmpty(),
            ) { Text("加密保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )

    if (showQrCamera) {
        QrCameraDialog(
            title = "扫描 2FA 二维码",
            validate = { raw ->
                try {
                    TotpEngine.parseTotpSecret(raw)
                    true
                } catch (_: Exception) {
                    false
                }
            },
            invalidHint = "这不是有效的 2FA 二维码",
            onScanned = { raw ->
                showQrCamera = false
                totpSecret = raw
                totpLoaded = true
                vm.showToast("已识别 2FA 二维码")
            },
            onDismiss = { showQrCamera = false },
            fallbackHint = "相机不可用（这台设备可能没有后置摄像头），请改用旁边的相册图标或手动输入",
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CategoryManagerBottomSheet(
    snap: VaultSnapshot,
    orderedSlots: List<String>,
    onDismiss: () -> Unit,
    onCreateCategory: () -> Unit,
    onRenameCategory: (String) -> Unit,
    onDeleteCategory: (String) -> Unit,
    onSaveOrder: (List<String>, Int?) -> Unit,
) {
    val slots = remember(orderedSlots) { mutableStateListOf<String>().apply { addAll(orderedSlots) } }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val rowHeightPx = with(LocalDensity.current) { 52.dp.toPx() }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("分组管理与排序", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onCreateCategory) { Text("+ 新建分组") }
            }
            Text("长按任意一行上下拖动即可换位；含「未分类」锚点；删除分组绝不删除任何账号。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            slots.forEachIndexed { idx, key ->
                val isUncat = key == "__uncat__"
                val label = if (isUncat) "未分类（系统兜底）" else key
                val dragging = draggingKey == key
                Surface(
                    color = if (dragging) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    shadowElevation = if (dragging) 8.dp else 0.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer { translationY = if (dragging) dragOffset else 0f },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(key, slots.size) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        draggingKey = key
                                        dragOffset = 0f
                                    },
                                    onDragEnd = {
                                        draggingKey = null
                                        dragOffset = 0f
                                    },
                                    onDragCancel = {
                                        draggingKey = null
                                        dragOffset = 0f
                                    },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragOffset += amount.y
                                        val cur = slots.indexOf(key)
                                        if (cur >= 0) {
                                            if (dragOffset > rowHeightPx * 0.6f && cur < slots.lastIndex) {
                                                val item = slots.removeAt(cur)
                                                slots.add(cur + 1, item)
                                                dragOffset -= rowHeightPx
                                            } else if (dragOffset < -rowHeightPx * 0.6f && cur > 0) {
                                                val item = slots.removeAt(cur)
                                                slots.add(cur - 1, item)
                                                dragOffset += rowHeightPx
                                            }
                                        }
                                    },
                                )
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("≡", fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(10.dp))
                        Text(label, modifier = Modifier.weight(1f), fontWeight = if (isUncat) FontWeight.Normal else FontWeight.Medium)
                        if (!isUncat) {
                            IconButton(onClick = { onRenameCategory(key) }) {
                                Icon(Icons.Default.Edit, null, Modifier.size(18.dp))
                            }
                            IconButton(onClick = { onDeleteCategory(key) }) {
                                Icon(Icons.Default.Delete, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            Button(
                onClick = {
                    val uncatIdx = slots.indexOf("__uncat__").takeIf { it >= 0 }
                    val named = slots.filter { it != "__uncat__" }
                    onSaveOrder(named, uncatIdx)
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("保存分组顺序") }
            Spacer(Modifier.height(16.dp))
        }
            }
        }
    }
}

@Composable
private fun CategoryNameDialog(
    title: String,
    initialName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(60) },
                label = { Text("分组名称（≤60 字）") },
                singleLine = true,
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name.trim()) },
                enabled = name.trim().isNotEmpty() && name.trim() != "未分类",
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BatchMoveCategorySheet(
    categories: List<String>,
    selectedCount: Int,
    onDismiss: () -> Unit,
    onSelectCategory: (String) -> Unit,
) {
    var customCat by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("批量调整 $selectedCount 个账号的分组", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = customCat,
                    onValueChange = { customCat = it },
                    label = { Text("输入新分组名并移入") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { onSelectCategory(customCat.trim()) },
                    enabled = customCat.trim().isNotEmpty(),
                ) { Text("移入") }
            }
            OutlinedButton(onClick = { onSelectCategory("") }, modifier = Modifier.fillMaxWidth()) {
                Text("归回「未分类」")
            }
            categories.forEach { cat ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectCategory(cat) },
                ) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(categoryAccentColor(cat)))
                        Spacer(Modifier.width(10.dp))
                        Text(cat, fontWeight = FontWeight.Medium)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PrivacyMaskConfigSheet(
    current: PrivacyMaskConfig,
    onDismiss: () -> Unit,
    onSave: (PrivacyMaskConfig) -> Unit,
) {
    var defaultOn by remember(current) { mutableStateOf(current.defaultOn) }
    var username by remember(current) { mutableStateOf(current.fields.username) }
    var identities by remember(current) { mutableStateOf(current.fields.identities) }
    var url by remember(current) { mutableStateOf(current.fields.url) }
    var platform by remember(current) { mutableStateOf(current.fields.platform) }
    var category by remember(current) { mutableStateOf(current.fields.category) }

    val anySelected = username || identities || url || platform || category

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("隐私小眼睛毛玻璃遮罩配置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("解锁后默认开启遮罩", modifier = Modifier.weight(1f))
                Switch(checked = defaultOn, onCheckedChange = { defaultOn = it })
            }
            HorizontalDivider()
            MaskFieldCheckRow("账号 / 用户名", username) { username = it }
            MaskFieldCheckRow("绑定手机 / 邮箱", identities) { identities = it }
            MaskFieldCheckRow("网址域名", url) { url = it }
            MaskFieldCheckRow("平台名与图标（默认不遮蔽）", platform) { platform = it }
            MaskFieldCheckRow("分类名称（默认不遮蔽）", category) { category = it }

            Button(
                onClick = {
                    onSave(
                        PrivacyMaskConfig(
                            defaultOn = defaultOn,
                            fields = PrivacyMaskFields(username, identities, url, platform, category),
                        ),
                    )
                },
                enabled = anySelected,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (anySelected) "加密保存配置" else "请至少勾选一项")
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun MaskFieldCheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}
