// 职责：实现手机触屏重塑版密码库主视图容器（分组侧边抽屉、顶部显性控制栏、列表/矩阵动画切换、FAB ↔ 多选批量改分组栏动画切换、分组长按管理调度）。
// 设计初心：将旧版 2,818 行巨石文件拆分瘦身，仅保留容器编排与筛选索引，详细弹窗/卡片/编辑器全部模块化下沉。
// 数据源与口径：直接消费 PwGraphViewModel.snapshot 与筛选状态；删组绝不删号。
// 上下游调用关系：由 PwGraphApp 根容器渲染，详情/编辑宿主由 PwGraphApp 全局统一承接。

package com.pwgraph.android.ui.vault

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.VaultLayoutMode
import com.pwgraph.android.ui.VaultSortMode
import com.pwgraph.android.ui.common.ConfirmAlertDialog
import com.pwgraph.android.ui.common.PwEmptyState
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.categoryAccentColor
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(
    vm: PwGraphViewModel,
    onOpenAccountDetail: (Long) -> Unit,
    onOpenNewAccount: (String) -> Unit,
) {
    val snap = vm.snapshot ?: return
    val haptic = LocalHapticFeedback.current
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    var showCategoryManagerSheet by remember { mutableStateOf(false) }
    var sheetCategoryAction by remember { mutableStateOf<String?>(null) }
    var showCreateCatDialog by remember { mutableStateOf(false) }
    var renamingCatTarget by remember { mutableStateOf<String?>(null) }
    var deletingCatTarget by remember { mutableStateOf<String?>(null) }
    var showBatchMoveSheet by remember { mutableStateOf(false) }

    // 顶栏分组胶囊点击请求打开抽屉（记住初始 token，避免切换 Tab 重建时误自动弹开）
    var handledDrawerToken by remember { androidx.compose.runtime.mutableIntStateOf(vm.vaultDrawerRequestToken) }
    LaunchedEffect(vm.vaultDrawerRequestToken) {
        if (vm.vaultDrawerRequestToken > handledDrawerToken) {
            handledDrawerToken = vm.vaultDrawerRequestToken
            drawerState.open()
        }
    }

    // 多选或抽屉展开时拦截系统返回
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }
    BackHandler(enabled = vm.selectedAccountIds.isNotEmpty() && !drawerState.isOpen) {
        vm.clearSelection()
    }

    val linksByAcc = remember(snap.links) {
        snap.links.groupBy { it.accountId }.mapValues { (_, list) -> list.map { it.identityId } }
    }
    val identMap = remember(snap.identities) { snap.identities.associateBy { it.id } }
    val boundIdentsByAcc = remember(linksByAcc, identMap) {
        linksByAcc.mapValues { (_, ids) -> ids.mapNotNull { identMap[it] } }
    }
    val categoryCounts = remember(snap.accounts) {
        val map = HashMap<String, Int>()
        var pinned = 0
        var uncat = 0
        for (a in snap.accounts) {
            if (a.pinned) pinned++
            if (a.category.isBlank()) uncat++ else map[a.category] = (map[a.category] ?: 0) + 1
        }
        Triple(map, uncat, pinned)
    }
    val issueCount = remember(snap.accounts, snap.audit) {
        snap.accounts.count { a ->
            val h = snap.audit.accountHealth[a.id]
            h != null && h.issues.isNotEmpty()
        }
    }
    val searchHaystackById = remember(snap.accounts, linksByAcc, identMap) {
        snap.accounts.associate { a ->
            val idTexts = linksByAcc[a.id].orEmpty().mapNotNull { identMap[it]?.value }.joinToString(" ")
            a.id to "${a.platform} ${a.username} ${a.url} ${a.category} ${a.note} $idTexts".lowercase()
        }
    }

    val filteredAccounts = remember(
        snap.accounts,
        searchHaystackById,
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
            if (q.isNotEmpty() && q !in searchHaystackById[a.id].orEmpty()) {
                return@filter false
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
        val slots = snap.categories.toMutableList()
        val hasUncat = snap.accounts.any { it.category.isBlank() }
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
            ModalDrawerSheet(
                modifier = Modifier.width(284.dp),
                drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                VaultCategoryDrawer(
                    categories = orderedDisplayCategories,
                    totalCount = snap.accounts.size,
                    pinnedCount = categoryCounts.third,
                    uncatCount = categoryCounts.second,
                    categoryCounts = categoryCounts.first,
                    categoryFilter = vm.categoryFilter,
                    onlyPinned = vm.onlyPinnedFilter,
                    layoutIsList = vm.vaultLayoutMode == VaultLayoutMode.LIST,
                    onSelectCategory = { key ->
                        vm.categoryFilter = key
                        scope.launch { drawerState.close() }
                    },
                    onTogglePinned = { vm.onlyPinnedFilter = !vm.onlyPinnedFilter },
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
                VaultTopControls(
                    vm = vm,
                    issueCount = issueCount,
                    onOpenPrivacyConfig = { vm.showPrivacyConfigSheet = true },
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                if (filteredAccounts.isEmpty()) {
                    val hasFilters = vm.searchQuery.isNotBlank() ||
                        vm.categoryFilter.isNotEmpty() ||
                        vm.onlyPinnedFilter ||
                        vm.onlyIssuesFilter
                    PwEmptyState(
                        icon = Icons.Rounded.VpnKey,
                        title = if (hasFilters) "没有匹配的账号" else "密码库还是空的",
                        subtitle = if (hasFilters) {
                            "试试清除关键词或调整分组与状态筛选"
                        } else {
                            "点击右下角 + 添加第一条账号，或通过顶栏同步电脑端密码库"
                        },
                        actionLabel = if (hasFilters) "清除筛选" else "新建账号",
                        onAction = {
                            if (hasFilters) {
                                vm.searchQuery = ""
                                vm.categoryFilter = ""
                                vm.onlyPinnedFilter = false
                                vm.onlyIssuesFilter = false
                            } else {
                                onOpenNewAccount("")
                            }
                        },
                    )
                } else {
                    AnimatedContent(
                        targetState = vm.vaultLayoutMode,
                        transitionSpec = {
                            (fadeIn(tween(220)) + scaleIn(initialScale = 0.985f)) togetherWith
                                (fadeOut(tween(150)) + scaleOut(targetScale = 0.985f))
                        },
                        modifier = Modifier.weight(1f),
                        label = "vault_layout_mode",
                    ) { mode ->
                        if (mode == VaultLayoutMode.LIST) {
                            LazyColumn(
                                contentPadding = PaddingValues(
                                    start = PwSpacing.md,
                                    end = PwSpacing.md,
                                    top = PwSpacing.sm,
                                    bottom = if (vm.selectedAccountIds.isNotEmpty()) 96.dp else 88.dp,
                                ),
                                verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
                            ) {
                                items(filteredAccounts, key = { it.id }) { acc ->
                                    val boundIdents = boundIdentsByAcc[acc.id].orEmpty()
                                    AccountRowCard(
                                        account = acc,
                                        boundIdents = boundIdents,
                                        snap = snap,
                                        globalPrivacyMask = vm.privacyMask,
                                        privacyMask = vm.privacyMask && acc.id !in vm.revealedAccountIds,
                                        isRevealedSingle = acc.id in vm.revealedAccountIds,
                                        selected = acc.id in vm.selectedAccountIds,
                                        inSelectionMode = vm.selectedAccountIds.isNotEmpty(),
                                        modifier = Modifier.animateItem(placementSpec = PwMotion.itemPlacementSpring()),
                                        onToggleSingleReveal = { vm.toggleRevealAccount(acc.id) },
                                        onClick = {
                                            if (vm.selectedAccountIds.isNotEmpty()) {
                                                vm.toggleAccountSelection(acc.id)
                                            } else {
                                                onOpenAccountDetail(acc.id)
                                            }
                                        },
                                        onLongClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            vm.toggleAccountSelection(acc.id)
                                        },
                                        onTogglePin = { vm.togglePinAccount(acc.id, !acc.pinned) },
                                        onQuickCopyPassword = { vm.quickCopyAccountPassword(acc.id, acc.platform) },
                                        onQuickCopyTotp = { vm.quickCopyAccountTotp(acc.id, acc.platform) },
                                    )
                                }
                            }
                        } else {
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
                                        onOpenAccountDetail(acc.id)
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
                }
            }

            // FAB ↔ 底部多选批量改分组栏动画切换
            AnimatedContent(
                targetState = vm.selectedAccountIds.isEmpty(),
                transitionSpec = {
                    (fadeIn(tween(200)) + slideInVertically { it / 3 }) togetherWith
                        (fadeOut(tween(150)) + slideOutVertically { it / 3 })
                },
                modifier = Modifier.align(Alignment.BottomCenter),
                label = "vault_bottom_action",
            ) { emptySelection ->
                if (emptySelection) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(PwSpacing.lg),
                        contentAlignment = Alignment.BottomEnd,
                    ) {
                        FloatingActionButton(
                            onClick = {
                                val defCat = if (vm.categoryFilter != "__uncat__") vm.categoryFilter else ""
                                onOpenNewAccount(defCat)
                            },
                            shape = RoundedCornerShape(PwRadius.lg),
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = "新建账号")
                        }
                    }
                } else {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shadowElevation = 10.dp,
                        shape = RoundedCornerShape(PwRadius.pill),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(PwSpacing.md),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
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
                            Button(
                                onClick = { showBatchMoveSheet = true },
                                shape = RoundedCornerShape(PwRadius.pill),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.DriveFileMove, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("批量改分组")
                            }
                            IconButton(onClick = { vm.clearSelection() }) {
                                Icon(Icons.Rounded.Close, contentDescription = "取消多选")
                            }
                        }
                    }
                }
            }
        }
    }

    // 长按分组弹出的手机端 Bottom Sheet
    if (sheetCategoryAction != null) {
        val targetCat = sheetCategoryAction!!
        ModalBottomSheet(onDismissRequest = { sheetCategoryAction = null }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PwSpacing.xl, vertical = PwSpacing.md),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("分组操作：$targetCat", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                TextButton(
                    onClick = {
                        sheetCategoryAction = null
                        onOpenNewAccount(targetCat)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.Add, null)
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
                    Icon(Icons.Rounded.Edit, null)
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
                    Icon(Icons.Rounded.Delete, null)
                    Spacer(Modifier.width(8.dp))
                    Text("删除分组（仅移回未分类，绝不删账号）", modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.size(PwSpacing.lg))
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
        ConfirmAlertDialog(
            title = "确认移除分组「$target」？",
            message = "安全铁律：删除分组绝不会删除该组内的任何账号，原组内账号将自动归回「未分类」。",
            confirmText = "确认移除分组",
            onDismiss = { deletingCatTarget = null },
            onConfirm = {
                deletingCatTarget = null
                vm.deleteCategorySafe(target)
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
}

@Composable
private fun VaultCategoryDrawer(
    categories: List<String>,
    totalCount: Int,
    pinnedCount: Int,
    uncatCount: Int,
    categoryCounts: Map<String, Int>,
    categoryFilter: String,
    onlyPinned: Boolean,
    layoutIsList: Boolean,
    onSelectCategory: (String) -> Unit,
    onTogglePinned: () -> Unit,
    onToggleLayout: () -> Unit,
    onAddCategory: () -> Unit,
    onManageCategories: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxHeight().padding(vertical = 8.dp)) {
        Text(
            text = "分组与筛选",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
        )
        DrawerEntry(label = "全部账号", count = totalCount, selected = categoryFilter == "", accent = null) {
            onSelectCategory("")
        }
        DrawerEntry(
            label = "只看置顶",
            count = pinnedCount,
            selected = onlyPinned,
            accent = null,
            trailingIcon = {
                Icon(
                    imageVector = if (onlyPinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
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
                val count = if (isUncat) uncatCount else (categoryCounts[catKey] ?: 0)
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
            label = if (layoutIsList) "切换为卡片矩阵" else "切换为列表视图",
            count = null,
            selected = false,
            accent = null,
            leadingIcon = {
                Icon(
                    imageVector = if (layoutIsList) Icons.Rounded.GridView else Icons.AutoMirrored.Rounded.ViewList,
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
            leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, null, Modifier.size(18.dp)) },
            onClick = onAddCategory,
        )
        DrawerEntry(
            label = "管理分组与排序",
            count = null,
            selected = false,
            accent = null,
            leadingIcon = { Icon(Icons.Rounded.Folder, null, Modifier.size(18.dp)) },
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
            .clip(RoundedCornerShape(PwRadius.pill))
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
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
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (count != null) {
            Text(
                text = "$count",
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        trailingIcon?.invoke()
    }
}
