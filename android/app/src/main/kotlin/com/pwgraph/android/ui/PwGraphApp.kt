// 职责：构建 pwgraph 根 Compose 应用壳体，统筹未解锁门禁与已解锁五栏主界面、用户触摸活跃计时、后台毛玻璃防窥罩、待确认速记审核弹窗、高危二次验密弹窗与安全剪贴板倒计时浮条。
// 设计初心：把全局安全护栏（防窥、活跃续命、二次验密、剪贴板自动擦除提示）沉淀到统一根容器中，避免各子页面遗漏。
// 数据源与口径：状态全部来源于 PwGraphViewModel。
// 上下游调用关系：由 MainActivity 挂载；向下分发 VAULT / GRAPH / IDENTITIES / WATCHTOWER / TOOLS 五个业务页。

package com.pwgraph.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.pwgraph.android.ui.audit.WatchtowerScreen
import com.pwgraph.android.ui.gate.GateScreen
import com.pwgraph.android.ui.graph.GraphScreen
import com.pwgraph.android.ui.identity.IdentitiesScreen
import com.pwgraph.android.ui.theme.PwGraphTheme
import com.pwgraph.android.ui.tools.ToolsAndSettingsScreen
import com.pwgraph.android.ui.vault.VaultScreen
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PwGraphApp(vm: PwGraphViewModel) {
    var pendingDetailAccountId by remember { mutableStateOf<Long?>(null) }
    var pendingEditAccountId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(vm.toastMessage) {
        if (vm.toastMessage != null) {
            delay(2800L)
            vm.clearToast()
        }
    }

    PwGraphTheme(darkTheme = vm.darkTheme) {
        Box(
            modifier = Modifier
                .fillMaxSize()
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
            if (!vm.isUnlocked) {
                // Surface 会给子树提供 LocalContentColor；否则纯 Box 里的文字默认黑色，
                // 深色主题下黑字配深底就看不清（PWlink 标题就是这种情况）。
                Surface(color = MaterialTheme.colorScheme.background) {
                    GateScreen(vm)
                }
            } else {
                Scaffold(
                    topBar = {
                        // 窄屏手机上 Material3 默认 TopAppBar（64dp）太占地方，改用 48dp 紧凑标题栏
                        Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .statusBarsPadding()
                                    .height(48.dp)
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = vm.publicStatus.name.ifBlank { "PWlink" },
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f),
                                )
                                if (vm.syncStatus?.needsBackup == true) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.2f),
                                        shape = RoundedCornerShape(6.dp),
                                        modifier = Modifier.clickable { vm.activeTab = AppTab.TOOLS },
                                    ) {
                                        Text(
                                            "待同步",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.tertiary,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                    Spacer(Modifier.width(6.dp))
                                }
                                IconButton(onClick = { vm.toggleDarkTheme() }, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        if (vm.darkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                                        contentDescription = "切换主题",
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                IconButton(onClick = { vm.lockVault("已锁定") }, modifier = Modifier.size(36.dp)) {
                                    Icon(Icons.Default.Lock, contentDescription = "立即锁库", modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    },
                    bottomBar = {
                        NavigationBar {
                            val reusedWarnCount = vm.snapshot?.audit?.summary?.reusedAccounts ?: 0
                            AppTab.entries.forEach { tab ->
                                val icon = when (tab) {
                                    AppTab.VAULT -> Icons.Default.VpnKey
                                    AppTab.GRAPH -> Icons.Default.Hub
                                    AppTab.IDENTITIES -> Icons.Default.People
                                    AppTab.WATCHTOWER -> Icons.Default.Shield
                                    AppTab.TOOLS -> Icons.Default.Build
                                }
                                NavigationBarItem(
                                    selected = vm.activeTab == tab,
                                    onClick = {
                                        vm.touchActivity()
                                        vm.activeTab = tab
                                    },
                                    icon = {
                                        if (tab == AppTab.WATCHTOWER && reusedWarnCount > 0) {
                                            BadgedBox(badge = { Badge { Text("$reusedWarnCount") } }) {
                                                Icon(icon, contentDescription = tab.label)
                                            }
                                        } else {
                                            Icon(icon, contentDescription = tab.label)
                                        }
                                    },
                                    label = { Text(tab.label, maxLines = 1, style = MaterialTheme.typography.labelSmall) },
                                )
                            }
                        }
                    },
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                    ) {
                        if (vm.clipboardRemainingSec > 0) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "安全剪贴板：${vm.clipboardRemainingSec}s 后按摘要自动清空",
                                        style = MaterialTheme.typography.labelMedium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { vm.clearClipboardNow() }) {
                                        Text("立即清空")
                                    }
                                }
                            }
                        }

                        Box(modifier = Modifier.weight(1f)) {
                            when (vm.activeTab) {
                                AppTab.VAULT -> VaultScreen(
                                    vm = vm,
                                    initialDetailAccountId = pendingDetailAccountId,
                                    onConsumeInitialAccount = { pendingDetailAccountId = null },
                                    initialEditAccountId = pendingEditAccountId,
                                    onConsumeInitialEditAccount = { pendingEditAccountId = null },
                                )
                                AppTab.GRAPH -> GraphScreen(
                                    vm = vm,
                                    onOpenAccountDetail = { aid ->
                                        pendingDetailAccountId = aid
                                        vm.activeTab = AppTab.VAULT
                                    },
                                )
                                AppTab.IDENTITIES -> IdentitiesScreen(
                                    vm = vm,
                                    onOpenAccountDetail = { aid ->
                                        pendingDetailAccountId = aid
                                        vm.activeTab = AppTab.VAULT
                                    },
                                )
                                AppTab.WATCHTOWER -> WatchtowerScreen(
                                    vm = vm,
                                    onOpenAccountEdit = { aid ->
                                        pendingEditAccountId = aid
                                        vm.activeTab = AppTab.VAULT
                                    },
                                    onOpenAccountDetail = { aid ->
                                        pendingDetailAccountId = aid
                                        vm.activeTab = AppTab.VAULT
                                    },
                                )
                                AppTab.TOOLS -> ToolsAndSettingsScreen(
                                    vm = vm,
                                    onOpenAccountDetail = { aid ->
                                        pendingDetailAccountId = aid
                                        vm.activeTab = AppTab.VAULT
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // 待确认免解锁速记弹窗（人工闸门）
            if (vm.isUnlocked && vm.showPendingReviewDialog && vm.pendingQueue.isNotEmpty()) {
                PendingReviewDialog(vm)
            }

            // 高危二次验密弹窗
            if (vm.isUnlocked && vm.stepUpRequest != null) {
                StepUpAuthDialog(vm)
            }

            // 切后台隐私防窥遮罩
            if (vm.isUnlocked && vm.blurShieldEnabled && vm.isAppInBackground && !vm.suppressShieldOnce) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.98f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Default.Lock, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("隐私防窥保护中", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                }
            }

            // 全局 Toast 浮条
            vm.toastMessage?.let { msg ->
                Snackbar(
                    containerColor = if (vm.toastIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.inverseSurface,
                    contentColor = if (vm.toastIsError) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.inverseOnSurface,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 72.dp),
                ) {
                    Text(msg)
                }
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

@Composable
private fun StepUpAuthDialog(vm: PwGraphViewModel) {
    val req = vm.stepUpRequest ?: return
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    var pwOrPin by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { vm.stepUpRequest = null },
        title = { Text(req.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(req.description, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = pwOrPin,
                    onValueChange = { pwOrPin = it },
                    label = { Text("输入主密码或本机快捷 PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (vm.quickCaps.biometricEnrolledForVault && activity != null) {
                    OutlinedButton(
                        onClick = { vm.verifyStepUpWithBiometric(activity) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Fingerprint, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("使用指纹 / 面容二次验证")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { vm.submitStepUpVerification(pwOrPin) },
                enabled = pwOrPin.trim().isNotEmpty(),
            ) { Text("确认验证") }
        },
        dismissButton = {
            TextButton(onClick = { vm.stepUpRequest = null }) { Text("取消") }
        },
    )
}
