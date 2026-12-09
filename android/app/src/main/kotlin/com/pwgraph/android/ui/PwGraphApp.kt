// 职责：构建 pwgraph 根 Compose 应用壳体，统筹未解锁门禁与已解锁 5 栏主界面、统一顶栏 PwTopBar、独立全屏二级路由（Sync / SettingsCenter / Trash / Generator）、全局唯一 AccountSheetHost、后台防窥遮罩、速记人工确认弹窗与安全剪贴板倒计时浮条。
// 设计初心：把全局安全护栏与导航动画节奏收口到统一根容器中，彻底消除各 Tab 重复挂载弹窗与工具/设置套娃的问题。
// 数据源与口径：状态全部来源于 PwGraphViewModel。
// 上下游调用关系：由 MainActivity 挂载；向下分发 VAULT / TOTP / GRAPH / IDENTITIES / WATCHTOWER 五个一级业务页及二级全屏路由。

package com.pwgraph.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.ui.audit.WatchtowerScreen
import com.pwgraph.android.ui.common.AccountSheetHost
import com.pwgraph.android.ui.common.PwStatusChip
import com.pwgraph.android.ui.common.PwTopBar
import com.pwgraph.android.ui.gate.GateScreen
import com.pwgraph.android.ui.graph.GraphScreen
import com.pwgraph.android.ui.identity.IdentitiesScreen
import com.pwgraph.android.ui.settings.PasswordGeneratorScreen
import com.pwgraph.android.ui.settings.SettingsCenterScreen
import com.pwgraph.android.ui.settings.TrashScreen
import com.pwgraph.android.ui.sync.SyncScreen
import com.pwgraph.android.ui.theme.PwGraphTheme
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.pressScale
import com.pwgraph.android.ui.totp.TotpScreen
import com.pwgraph.android.ui.vault.PrivacyMaskConfigSheet
import com.pwgraph.android.ui.vault.VaultScreen

private enum class RootStage {
    GATE,
    WORKSPACE,
    SECONDARY,
}

@Composable
fun PwGraphApp(vm: PwGraphViewModel) {
    // 全局唯一账号详情/编辑宿主状态（跨所有 5 个 Tab 原地弹出，不再强切回 VAULT）
    var detailAccountId by remember { mutableStateOf<Long?>(null) }
    var editingAccount by remember { mutableStateOf<AccountSummary?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var editorDefaultCat by remember { mutableStateOf("") }

    val openAccountDetail: (Long) -> Unit = { aid ->
        vm.touchActivity()
        detailAccountId = aid
    }
    val openAccountEditById: (Long) -> Unit = { aid ->
        vm.touchActivity()
        val acc = vm.snapshot?.accounts?.find { it.id == aid }
        if (acc != null) {
            editingAccount = acc
            editorDefaultCat = acc.category
            showEditor = true
        }
    }
    val openNewAccount: (String) -> Unit = { cat ->
        vm.touchActivity()
        editingAccount = null
        editorDefaultCat = cat
        showEditor = true
    }

    val stage = when {
        !vm.isUnlocked -> RootStage.GATE
        vm.secondaryRoute != SecondaryRoute.NONE -> RootStage.SECONDARY
        else -> RootStage.WORKSPACE
    }

    PwGraphTheme(darkTheme = vm.darkTheme) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .pointerInput(vm.isUnlocked) {
                    if (!vm.isUnlocked) return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            awaitPointerEvent()
                            vm.touchActivity()
                        }
                    }
                },
        ) {
            AnimatedContent(
                targetState = stage,
                transitionSpec = {
                    when {
                        initialState == RootStage.GATE && targetState != RootStage.GATE ->
                            PwMotion.gateWorkspaceTransition(unlocking = true)
                        targetState == RootStage.GATE && initialState != RootStage.GATE ->
                            PwMotion.gateWorkspaceTransition(unlocking = false)
                        targetState == RootStage.SECONDARY ->
                            PwMotion.routeTransition(entering = true)
                        else ->
                            PwMotion.routeTransition(entering = false)
                    }
                },
                label = "root_stage_transition",
            ) { currentStage ->
                when (currentStage) {
                    RootStage.GATE -> {
                        Surface(color = MaterialTheme.colorScheme.background) {
                            GateScreen(vm)
                        }
                    }

                    RootStage.SECONDARY -> {
                        Surface(color = MaterialTheme.colorScheme.background) {
                            AnimatedContent(
                                targetState = vm.secondaryRoute,
                                transitionSpec = {
                                    PwMotion.routeTransition(
                                        entering = targetState != SecondaryRoute.SETTINGS,
                                    )
                                },
                                label = "secondary_route_transition",
                            ) { route ->
                                when (route) {
                                    SecondaryRoute.SYNC -> SyncScreen(vm) { vm.popSecondaryRoute() }
                                    SecondaryRoute.SETTINGS -> SettingsCenterScreen(vm) { vm.popSecondaryRoute() }
                                    SecondaryRoute.TRASH -> TrashScreen(vm) { vm.popSecondaryRoute() }
                                    SecondaryRoute.GENERATOR -> PasswordGeneratorScreen(vm) { vm.popSecondaryRoute() }
                                    SecondaryRoute.NONE -> Box(Modifier.fillMaxSize())
                                }
                            }
                        }
                    }

                    RootStage.WORKSPACE -> {
                        BackHandler(enabled = vm.canGoBackTab) {
                            vm.touchActivity()
                            vm.popTabBack()
                        }

                        Scaffold(
                            containerColor = MaterialTheme.colorScheme.background,
                            topBar = {
                                GlobalWorkspaceTopBar(vm)
                            },
                            bottomBar = {
                                GlobalBottomNavBar(vm)
                            },
                        ) { innerPadding ->
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(innerPadding),
                            ) {
                                AnimatedVisibility(
                                    visible = vm.clipboardRemainingSec > 0,
                                    enter = PwMotion.expandVerticallySmooth(),
                                    exit = PwMotion.shrinkVerticallySmooth(),
                                ) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = RoundedCornerShape(PwRadius.pill),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = PwSpacing.md, vertical = PwSpacing.xs),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = "安全剪贴板：${vm.clipboardRemainingSec}s 后按摘要自动清空",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(onClick = { vm.clearClipboardNow() }) {
                                                Text("立即清空")
                                            }
                                        }
                                    }
                                }

                                Box(modifier = Modifier.weight(1f)) {
                                    if (vm.activeTab == AppTab.GRAPH) {
                                        GraphScreen(
                                            vm = vm,
                                            onOpenAccountDetail = openAccountDetail,
                                        )
                                    } else {
                                        AnimatedContent(
                                            targetState = vm.activeTab,
                                            transitionSpec = {
                                                PwMotion.tabTransition(
                                                    forward = targetState.ordinal >= initialState.ordinal,
                                                )
                                            },
                                            label = "main_tab_content",
                                        ) { tab ->
                                            when (tab) {
                                                AppTab.VAULT -> VaultScreen(
                                                    vm = vm,
                                                    onOpenAccountDetail = openAccountDetail,
                                                    onOpenNewAccount = openNewAccount,
                                                )
                                                AppTab.TOTP -> TotpScreen(
                                                    vm = vm,
                                                    onOpenAccountDetail = openAccountDetail,
                                                )
                                                AppTab.IDENTITIES -> IdentitiesScreen(
                                                    vm = vm,
                                                    onOpenAccountDetail = openAccountDetail,
                                                )
                                                AppTab.WATCHTOWER -> WatchtowerScreen(
                                                    vm = vm,
                                                    onOpenAccountEdit = openAccountEditById,
                                                    onOpenAccountDetail = openAccountDetail,
                                                )
                                                AppTab.GRAPH -> Unit
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 全局唯一账号详情与编辑器宿主（已解锁且不在纯门禁态时挂载）
            val snap = vm.snapshot
            if (vm.isUnlocked && snap != null) {
                AccountSheetHost(
                    snap = snap,
                    vm = vm,
                    detailAccountId = detailAccountId,
                    onDetailAccountIdChange = { detailAccountId = it },
                    editingAccount = editingAccount,
                    showEditor = showEditor,
                    defaultCategory = editorDefaultCat,
                    onOpenEditor = { acc ->
                        editingAccount = acc
                        editorDefaultCat = acc?.category ?: ""
                        showEditor = true
                    },
                    onDismissEditor = { showEditor = false },
                )

                if (vm.showPrivacyConfigSheet) {
                    PrivacyMaskConfigSheet(
                        current = snap.privacyMaskConfig,
                        onDismiss = { vm.showPrivacyConfigSheet = false },
                        onSave = { cfg ->
                            vm.showPrivacyConfigSheet = false
                            vm.updatePreferences(privacyMaskConfig = cfg)
                        },
                    )
                }
            } else {
                // 锁定后立即清理本地弹窗状态
                if (detailAccountId != null) detailAccountId = null
                if (showEditor) showEditor = false
                if (editingAccount != null) editingAccount = null
            }

            // 待确认免解锁速记弹窗（人工闸门）
            if (vm.isUnlocked && vm.showPendingReviewDialog && vm.pendingQueue.isNotEmpty()) {
                PendingReviewDialog(vm)
            }

            // 切后台隐私防窥遮罩（平滑淡入淡出）
            AnimatedVisibility(
                visible = vm.isUnlocked && vm.blurShieldEnabled && vm.isAppInBackground && !vm.suppressShieldOnce,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(180)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.98f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(RoundedCornerShape(PwRadius.xl))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                modifier = Modifier.size(34.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            "隐私防窥保护中",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GlobalWorkspaceTopBar(vm: PwGraphViewModel) {
    val snap = vm.snapshot
    val syncRunning = vm.lanSync.running
    val syncSpinAngle = if (syncRunning) {
        val inf = rememberInfiniteTransition(label = "sync_icon_spin")
        val a by inf.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(1100, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "sync_spin_angle",
        )
        a
    } else {
        0f
    }

    PwTopBar(
        titleContent = {
            AnimatedContent(
                targetState = vm.activeTab,
                transitionSpec = {
                    fadeIn(tween(180)) togetherWith fadeOut(tween(120))
                },
                label = "topbar_title_content",
            ) { tab ->
                when (tab) {
                    AppTab.VAULT -> {
                        val curLabel = when (vm.categoryFilter) {
                            "" -> "全部分组"
                            "__uncat__" -> "未分类"
                            else -> vm.categoryFilter
                        }
                        val curCount = when (vm.categoryFilter) {
                            "" -> snap?.accounts?.size ?: 0
                            "__uncat__" -> snap?.accounts?.count { it.category.isBlank() } ?: 0
                            else -> snap?.accounts?.count { it.category == vm.categoryFilter } ?: 0
                        }
                        val pillInteraction = remember { MutableInteractionSource() }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = RoundedCornerShape(PwRadius.pill),
                            modifier = Modifier
                                .pressScale(pillInteraction, pressedScale = 0.96f)
                                .clip(RoundedCornerShape(PwRadius.pill))
                                .clickable(
                                    interactionSource = pillInteraction,
                                    indication = LocalIndication.current,
                                ) {
                                    vm.touchActivity()
                                    vm.requestOpenVaultDrawer()
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Menu,
                                    contentDescription = "打开分组抽屉",
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = curLabel,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Text(
                                    text = "($curCount)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    AppTab.TOTP -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("2FA 验证器", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        PwStatusChip(text = "${vm.totpAccounts.size}")
                    }

                    AppTab.GRAPH -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("关系图谱", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        PwStatusChip(text = "${snap?.accounts?.size ?: 0}+${snap?.identities?.size ?: 0}")
                    }

                    AppTab.IDENTITIES -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("身份簿", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        PwStatusChip(text = "${snap?.identities?.size ?: 0}")
                    }

                    AppTab.WATCHTOWER -> {
                        val score = snap?.audit?.summary?.healthScore ?: 100
                        val scoreColor = when {
                            score >= 80 -> Color(0xFF16A34A)
                            score >= 60 -> Color(0xFFD97706)
                            else -> Color(0xFFDC2626)
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("安全体检", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            PwStatusChip(
                                text = "$score 分",
                                containerColor = scoreColor.copy(alpha = 0.14f),
                                contentColor = scoreColor,
                            )
                        }
                    }
                }
            }
        },
        actions = {
            // 1) 局域网同步（已配对绿点 / 运行中旋转）
            IconButton(onClick = {
                vm.touchActivity()
                vm.openSync()
            }) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = "局域网同步",
                        tint = if (vm.lanSync.paired || syncRunning) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.graphicsLayer { rotationZ = syncSpinAngle },
                    )
                    if (vm.lanSync.paired) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.secondary),
                        )
                    }
                }
            }
            // 2) 一键锁库（1 步可达）
            IconButton(onClick = { vm.lockVault("已手动锁定密码本") }) {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = "立即锁库",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 3) 设置与数据中心
            IconButton(onClick = {
                vm.touchActivity()
                vm.openSettings()
            }) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = "设置与数据中心",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

@Composable
private fun GlobalBottomNavBar(vm: PwGraphViewModel) {
    val reusedWarnCount = vm.snapshot?.audit?.summary?.reusedAccounts ?: 0
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 2.dp,
    ) {
        NavigationBar(
            containerColor = Color.Transparent,
            tonalElevation = 0.dp,
        ) {
            AppTab.entries.forEach { tab ->
                val selected = vm.activeTab == tab
                val icon = when (tab) {
                    AppTab.VAULT -> Icons.Rounded.VpnKey
                    AppTab.TOTP -> Icons.Rounded.Schedule
                    AppTab.GRAPH -> Icons.Rounded.Hub
                    AppTab.IDENTITIES -> Icons.Rounded.People
                    AppTab.WATCHTOWER -> Icons.Rounded.Shield
                }
                val iconScale by animateFloatAsState(
                    targetValue = if (selected) 1.08f else 1f,
                    animationSpec = PwMotion.expressiveSpring(),
                    label = "nav_icon_scale_${tab.name}",
                )
                NavigationBarItem(
                    selected = selected,
                    onClick = {
                        vm.touchActivity()
                        vm.selectBottomTab(tab)
                    },
                    icon = {
                        val iconModifier = Modifier.graphicsLayer {
                            scaleX = iconScale
                            scaleY = iconScale
                        }
                        if (tab == AppTab.WATCHTOWER && reusedWarnCount > 0) {
                            BadgedBox(badge = { Badge { Text("$reusedWarnCount") } }) {
                                Icon(icon, contentDescription = tab.label, modifier = iconModifier)
                            }
                        } else {
                            Icon(icon, contentDescription = tab.label, modifier = iconModifier)
                        }
                    },
                    label = {
                        Text(
                            text = tab.label,
                            maxLines = 1,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        )
                    },
                    alwaysShowLabel = true,
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = MaterialTheme.colorScheme.primary,
                        selectedTextColor = MaterialTheme.colorScheme.primary,
                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                )
            }
        }
    }
}

@Composable
private fun PendingReviewDialog(vm: PwGraphViewModel) {
    val checkedIds = remember(vm.pendingQueue.size) {
        mutableStateListOf<Long>().apply { addAll(vm.pendingQueue.map { it.pid }) }
    }

    AlertDialog(
        onDismissRequest = { vm.showPendingReviewDialog = false },
        title = { Text("有 ${vm.pendingQueue.size} 条待确认速记账号") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("请逐条勾选确认后才会使用主密钥加密写入密码库：", style = MaterialTheme.typography.bodySmall)
                vm.pendingQueue.forEach { item ->
                    val checked = item.pid in checkedIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (checked) checkedIds.remove(item.pid) else checkedIds.add(item.pid)
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked, onCheckedChange = {
                            if (checked) checkedIds.remove(item.pid) else checkedIds.add(item.pid)
                        })
                        Column {
                            Text(item.platform, fontWeight = FontWeight.SemiBold)
                            if (item.username.isNotBlank()) {
                                Text(item.username, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { vm.commitSelectedPending(checkedIds.toSet()) },
                enabled = checkedIds.isNotEmpty(),
            ) { Text("加密入库选中") }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = { vm.discardPending(null) },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("全部丢弃") }
                TextButton(onClick = { vm.showPendingReviewDialog = false }) { Text("稍后") }
            }
        },
    )
}
