// 职责：实现「工具与设置」综合工作台，包含离线 2FA 验证器（我的 2FA 一屏倒计时 + 免入库临时验码与相机/相册扫码）、高强度密码生成器、SAF 物理离线跨端同步与滚动快照回滚、Android Keystore 生物识别/PIN 绑定、防截屏开关及加密导入导出。
// 设计初心：把手机高频工具与跨端同步护栏统一放在指尖可达处，确保同步前必做新鲜度校验与冲突保护。
// 数据源与口径：2FA 与密码生成调用本地 TotpEngine / PasswordTools；同步调用 SafSyncManager；高危操作强制二次验密。
// 上下游调用关系：作为主 Tab TOOLS 在 PwGraphApp 中展示。

package com.pwgraph.android.ui.tools

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.SyncRelation
import com.pwgraph.android.platform.QrCodeScanner
import com.pwgraph.android.platform.SyncConflictException
import com.pwgraph.android.ui.AppTab
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.theme.ColoredPasswordText
import com.pwgraph.android.ui.vault.AccountDetailBottomSheet
import com.pwgraph.android.ui.vault.AccountEditorDialog
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.concurrent.Executors

@Composable
fun ToolsAndSettingsScreen(
    vm: PwGraphViewModel,
    onOpenAccountDetail: (Long) -> Unit,
) {
    var subTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("2FA 验证器", "密码生成", "同步与备份", "安全设置")
    // 工具页内直接弹账号详情，不跳首页
    var detailAccountId by remember { mutableStateOf<Long?>(null) }
    var editingAcc by remember { mutableStateOf<com.pwgraph.android.core.model.AccountSummary?>(null) }
    var showEditor2 by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = subTab) {
            tabs.forEachIndexed { idx, title ->
                Tab(
                    selected = subTab == idx,
                    onClick = {
                        vm.touchActivity()
                        subTab = idx
                    },
                    text = { Text(title, maxLines = 1) },
                )
            }
        }
        when (subTab) {
            0 -> TotpVerifierTab(vm, { aid -> detailAccountId = aid })
            1 -> PasswordGeneratorTab(vm)
            2 -> SyncAndBackupTab(vm)
            else -> SecuritySettingsTab(vm)
        }
    }

    val snap = vm.snapshot
    val detailAcc = detailAccountId?.let { id -> snap?.accounts?.find { it.id == id } }
    if (detailAcc != null && snap != null) {
        AccountDetailBottomSheet(
            account = detailAcc,
            snap = snap,
            vm = vm,
            onDismiss = { detailAccountId = null },
            onEdit = {
                detailAccountId = null
                editingAcc = detailAcc
                showEditor2 = true
            },
            onLocateInGraph = {
                vm.graphSelectedNodeId = "a${detailAcc.id}"
                vm.activeTab = AppTab.GRAPH
                detailAccountId = null
            },
            onOpenOtherAccount = { target -> detailAccountId = target },
            onDelete = {
                detailAccountId = null
                vm.deleteAccount(detailAcc.id)
            },
        )
    }

    if (showEditor2 && editingAcc != null && snap != null) {
        AccountEditorDialog(
            editing = editingAcc,
            defaultCategory = editingAcc?.category.orEmpty(),
            snap = snap,
            vm = vm,
            onDismiss = { showEditor2 = false },
            onSaved = { newId ->
                showEditor2 = false
                detailAccountId = newId
            },
        )
    }
}

@Composable
private fun TotpVerifierTab(
    vm: PwGraphViewModel,
    onOpenAccountDetail: (Long) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showCameraScanner by remember { mutableStateOf(false) }
    var showSavePreviewDialog by remember { mutableStateOf(false) }

    val qrImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val text = QrCodeScanner.decodeFromImageUri(context, uri)
                if (text != null) {
                    vm.evaluateTotpPreview(text)
                    vm.showToast("已离线识别二维码")
                } else {
                    vm.showToast("未识别到有效二维码", isError = true)
                }
            }
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) showCameraScanner = true
        else vm.showToast("未授予相机权限，可改用相册选图识别", isError = true)
    }

    LazyColumn(
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 免入库临时验码
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("免入库临时验码（不写磁盘，关页即焚）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = vm.totpPreviewSecret,
                        onValueChange = { vm.evaluateTotpPreview(it) },
                        label = { Text("粘贴 Base32 密钥或 otpauth://totp/... 链接") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                    showCameraScanner = true
                                } else {
                                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Default.CameraAlt, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("相机扫码")
                        }
                        OutlinedButton(
                            onClick = {
                                vm.suppressShieldForPicker()
                                qrImageLauncher.launch("image/*")
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Default.QrCodeScanner, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("相册选码")
                        }
                    }

                    if (!vm.totpPreviewError.isNullOrEmpty()) {
                        Text(vm.totpPreviewError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    vm.totpPreviewResult?.let { res ->
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    val metaTitle = listOf(vm.totpPreviewIssuer, vm.totpPreviewLabel).filter { it.isNotEmpty() }.joinToString(" · ")
                                    if (metaTitle.isNotEmpty()) Text(metaTitle, style = MaterialTheme.typography.labelSmall)
                                    Text(res.code, style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                                    Text("${res.algorithm} · ${res.digits} 位 · 剩余 ${res.remaining}s", style = MaterialTheme.typography.labelSmall)
                                }
                                IconButton(onClick = { vm.copySensitiveText("临时 2FA 验证码", res.code) }) {
                                    Icon(Icons.Default.ContentCopy, null)
                                }
                                Button(onClick = { showSavePreviewDialog = true }) {
                                    Text("存入库")
                                }
                            }
                        }
                    }
                }
            }
        }

        // 我的 2FA 一屏倒计时
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("我的 2FA (${vm.totpAccounts.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.totpShowCodes = !vm.totpShowCodes }) {
                    Text(if (vm.totpShowCodes) "全部遮蔽" else "显示验证码")
                }
            }
        }

        if (vm.totpAccounts.isEmpty()) {
            item {
                Text("暂无已存 2FA 密钥的账号", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            items(vm.totpAccounts.size) { idx ->
                val item = vm.totpAccounts[idx]
                val revealed = vm.totpShowCodes || item.id in vm.totpRevealedIds
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenAccountDetail(item.id) },
                ) {
                    Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.platform, fontWeight = FontWeight.Bold)
                            if (item.username.isNotBlank()) {
                                Text(item.username, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (item.error != null) {
                                Text(item.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            } else {
                                Text("剩余 ${item.remaining}s / ${item.period}s", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (item.error == null) {
                            Text(
                                text = if (revealed) item.code else "•".repeat(item.digits),
                                style = MaterialTheme.typography.headlineSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                            )
                            IconButton(onClick = { vm.toggleTotpReveal(item.id) }) {
                                Icon(if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility, null)
                            }
                            IconButton(onClick = { vm.copySensitiveText("${item.platform} 2FA", item.code) }) {
                                Icon(Icons.Default.ContentCopy, null)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCameraScanner) {
        OfflineCameraQrDialog(
            onDismiss = { showCameraScanner = false },
            onScanned = { raw ->
                showCameraScanner = false
                vm.evaluateTotpPreview(raw)
                vm.showToast("已离线扫码解析 2FA")
            },
        )
    }

    if (showSavePreviewDialog) {
        var plat by remember { mutableStateOf(vm.totpPreviewIssuer.ifEmpty { vm.totpPreviewLabel }) }
        var user by remember { mutableStateOf(vm.totpPreviewLabel) }
        AlertDialog(
            onDismissRequest = { showSavePreviewDialog = false },
            title = { Text("存入密码本") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(plat, { plat = it }, label = { Text("平台名 *") }, singleLine = true)
                    OutlinedTextField(user, { user = it }, label = { Text("账号名") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val secretToSave = vm.totpPreviewSecret
                        showSavePreviewDialog = false
                        vm.saveAccount(
                            AccountDraft(
                                platform = plat,
                                username = user,
                                totpSecret = secretToSave,
                                totpSupplied = true,
                            ),
                        )
                    },
                    enabled = plat.trim().isNotEmpty(),
                ) { Text("加密保存") }
            },
            dismissButton = { TextButton(onClick = { showSavePreviewDialog = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun OfflineCameraQrDialog(
    onDismiss: () -> Unit,
    onScanned: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    var handled by remember { mutableStateOf(false) }
    var camError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose { executor.shutdown() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("离线扫描 2FA 二维码") },
        text = {
            Box(modifier = Modifier.fillMaxWidth().height(280.dp).clip(RoundedCornerShape(12.dp))) {
                AndroidView(
                    factory = { ctx ->
                        val previewView = PreviewView(ctx)
                        val future = ProcessCameraProvider.getInstance(ctx)
                        future.addListener({
                            try {
                                val provider = future.get()
                                val preview = Preview.Builder().build().also {
                                    it.setSurfaceProvider(previewView.surfaceProvider)
                                }
                                val analysis = ImageAnalysis.Builder()
                                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                    .build()
                                analysis.setAnalyzer(executor) { imageProxy ->
                                    if (!handled) {
                                        val text = QrCodeScanner.decodeCameraImageProxy(imageProxy)
                                        if (!text.isNullOrBlank()) {
                                            try {
                                                TotpEngine.parseTotpSecret(text)
                                                handled = true
                                                ContextCompat.getMainExecutor(ctx).execute { onScanned(text) }
                                            } catch (_: Exception) {
                                            }
                                        }
                                    }
                                    imageProxy.close()
                                }
                                provider.unbindAll()
                                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                            } catch (_: Exception) {
                                // 无后置相机 / 相机被占用 / 初始化失败：提示改用其他方式，不让主线程崩
                                camError = "相机不可用（这台设备可能没有后置摄像头），请改用「粘贴密钥或链接」导入"
                            }
                        }, ContextCompat.getMainExecutor(ctx))
                        previewView
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                camError?.let { msg ->
                    Box(
                        modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(msg, color = Color.White, modifier = Modifier.padding(24.dp))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun PasswordGeneratorTab(vm: PwGraphViewModel) {
    var mode by remember { mutableStateOf("random") }
    var length by remember { mutableFloatStateOf(16f) }
    var segments by remember { mutableFloatStateOf(4f) }
    var upper by remember { mutableStateOf(true) }
    var lower by remember { mutableStateOf(true) }
    var digits by remember { mutableStateOf(true) }
    var symbols by remember { mutableStateOf(true) }
    var excludeAmbiguous by remember { mutableStateOf(true) }
    var generated by remember {
        mutableStateOf(PasswordTools.generatePassword(length = 16, excludeAmbiguous = true))
    }

    fun regenerate() {
        generated = PasswordTools.generatePassword(
            length = length.toInt(),
            upper = upper,
            lower = lower,
            digits = digits,
            symbols = symbols,
            excludeAmbiguous = excludeAmbiguous,
            mode = mode,
            segments = segments.toInt(),
        )
    }

    val eval = remember(generated) { PasswordTools.evaluatePassword(generated) }

    LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("密码生成结果（数字/符号/字母三色区分）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(modifier = Modifier.padding(14.dp)) {
                            ColoredPasswordText(
                                password = generated,
                                style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
                                darkTheme = vm.darkTheme,
                            )
                        }
                    }
                    Text("强度：${eval.score}/4（${eval.entropy} bits）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = { regenerate() }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.Refresh, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("重新生成")
                        }
                        Button(onClick = { vm.copySensitiveText("生成密码", generated) }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.ContentCopy, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("安全复制")
                        }
                    }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = mode == "random", onClick = { mode = "random"; regenerate() }, label = { Text("随机高熵字符") })
                        FilterChip(selected = mode == "segments", onClick = { mode = "segments"; regenerate() }, label = { Text("易读分段口令") })
                    }
                    Text("总长度：${length.toInt()} 位")
                    Slider(value = length, onValueChange = { length = it; regenerate() }, valueRange = 8f..48f)
                    if (mode == "segments") {
                        Text("分段数：${segments.toInt()} 组")
                        Slider(value = segments, onValueChange = { segments = it; regenerate() }, valueRange = 3f..8f)
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(upper, { upper = it; regenerate() }); Text("大写")
                            Checkbox(lower, { lower = it; regenerate() }); Text("小写")
                            Checkbox(digits, { digits = it; regenerate() }); Text("数字")
                            Checkbox(symbols, { symbols = it; regenerate() }); Text("符号")
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(excludeAmbiguous, { excludeAmbiguous = it; regenerate() })
                        Text("排除易混淆字符（0 O 1 l I）")
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncAndBackupTab(vm: PwGraphViewModel) {
    val st = vm.syncStatus
    var conflictDialog by remember { mutableStateOf<SyncConflictException?>(null) }
    var conflictMode by remember { mutableStateOf("") } // "push" | "pull"
    var cloudPwDialog by remember { mutableStateOf(false) }
    var cloudPwInput by remember { mutableStateOf("") }
    var pendingPlainJson by remember { mutableStateOf<String?>(null) }

    val pickSyncDirLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.bindSyncDirectory(uri)
    }
    val pickSyncFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.bindSyncFile(uri)
    }
    val exportDbLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) vm.writeEncryptedBackupToSafUri(uri)
    }
    val exportJsonLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val txt = pendingPlainJson
        pendingPlainJson = null
        if (uri != null && txt != null) vm.writeTextToSafUri(uri, txt, "明文 JSON 备份")
    }
    val importJsonLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importPlainJsonFromUri(uri)
    }

    LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("物理离线 SAF 跨端同步（与 Windows 版共用 pwgraph-sync.db）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        if (st?.targetLabel.isNullOrEmpty()) "未绑定同步目录或文件（可选手机本地或网盘客户端同步文件夹）"
                        else "当前同步目标：${st!!.targetLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (st != null && st.relation != SyncRelation.UNCONFIGURED) {
                        val relLabel = when (st.relation) {
                            SyncRelation.IN_SYNC -> "✓ 本机与同步文件已对齐"
                            SyncRelation.LOCAL_NEWER -> "⬆ 本机有新改动，待推送覆盖"
                            SyncRelation.CLOUD_NEWER -> "⬇ 同步文件版本更新，可拉取恢复"
                            SyncRelation.DIVERGED -> "⚠ 两端各有独立改动（分叉冲突）"
                            SyncRelation.CLOUD_MISSING -> "同步文件尚未创建"
                            SyncRelation.CLOUD_DIFFERENT_KEY -> "远端文件使用了不同的主密码"
                            SyncRelation.CLOUD_CORRUPTED -> "远端文件损坏或未同步完成"
                            SyncRelation.UNCONFIGURED -> ""
                        }
                        Surface(
                            color = if (st.relation == SyncRelation.IN_SYNC) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(relLabel, fontWeight = FontWeight.SemiBold)
                                st.local?.let { l ->
                                    Text("本机：rev=${l.rev} · ${l.accounts}账号/${l.identities}身份 · ${l.updatedAt}", style = MaterialTheme.typography.labelSmall)
                                }
                                st.cloud?.let { c ->
                                    Text("远端：rev=${c.rev} · ${c.accounts}账号/${c.identities}身份 · ${c.updatedAt}", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = {
                            vm.suppressShieldForPicker()
                            pickSyncDirLauncher.launch(null)
                        }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.FolderOpen, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("选同步目录")
                        }
                        OutlinedButton(onClick = {
                            vm.suppressShieldForPicker()
                            pickSyncFileLauncher.launch(arrayOf("*/*"))
                        }, modifier = Modifier.weight(1f)) {
                            Text("直接选 .db 文件")
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = { vm.refreshSyncStatus() }, modifier = Modifier.weight(1f)) {
                            Text("检查新鲜度")
                        }
                        Button(onClick = {
                            vm.pushToSync(force = false) { ex ->
                                conflictMode = "push"
                                conflictDialog = ex
                            }
                        }, modifier = Modifier.weight(1f)) {
                            Text("推送覆盖")
                        }
                        Button(onClick = {
                            vm.pullFromSync(force = false) { ex ->
                                conflictMode = "pull"
                                conflictDialog = ex
                            }
                        }, modifier = Modifier.weight(1f)) {
                            Text("拉取恢复")
                        }
                    }
                    if (!st?.targetUri.isNullOrEmpty()) {
                        TextButton(onClick = { vm.clearSyncBinding() }) { Text("解除同步绑定") }
                    }
                }
            }
        }

        // 本机滚动历史快照（最多 5 份）
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("本机回滚历史快照 (${vm.syncHistory.size}/5)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    if (vm.syncHistory.isEmpty()) {
                        Text("推送或拉取覆盖前会自动在私有目录保存最多 5 份快照", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        vm.syncHistory.forEach { entry ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(entry.fileName, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                    Text("${entry.modifiedAt} · ${entry.sizeBytes / 1024} KB", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = { vm.rollbackHistorySnapshot(entry.file) }) { Text("回滚") }
                            }
                        }
                    }
                }
            }
        }

        // 导入与导出
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("导入与导出", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Button(
                        onClick = {
                            vm.suppressShieldForPicker()
                            exportDbLauncher.launch("pwgraph-vault-${LocalDate.now()}.db")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("导出加密库快照 (.db)") }
                    OutlinedButton(
                        onClick = {
                            vm.requestExportPlainJson { jsonText ->
                                pendingPlainJson = jsonText
                                vm.suppressShieldForPicker()
                                exportJsonLauncher.launch("pwgraph-plain-${LocalDate.now()}.json")
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("导出明文 JSON（需二次验密）") }
                    OutlinedButton(
                        onClick = {
                            vm.suppressShieldForPicker()
                            importJsonLauncher.launch(arrayOf("application/json", "*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("合并导入 JSON 备份") }
                }
            }
        }
    }

    if (conflictDialog != null) {
        val ex = conflictDialog!!
        AlertDialog(
            onDismissRequest = { conflictDialog = null },
            title = { Text("同步版本冲突确认") },
            text = {
                Text(
                    when (ex.relation) {
                        SyncRelation.CLOUD_NEWER -> "同步文件比本机更新，直接推送会覆盖远端新改动。确认强制覆盖吗？"
                        SyncRelation.LOCAL_NEWER -> "本机比同步文件更新，直接拉取会丢失本机新改动。确认强制恢复吗？"
                        SyncRelation.CLOUD_DIFFERENT_KEY -> "远端同步文件使用了不同的主密码，请确认覆盖或输入远端主密码拉取。"
                        else -> "本机与远端各自有独立修改（分叉），强制操作前本机已自动保留回滚快照。"
                    },
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val mode = conflictMode
                        conflictDialog = null
                        if (mode == "push") vm.pushToSync(force = true)
                        else vm.pullFromSync(force = true)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("强制执行") }
            },
            dismissButton = {
                Row {
                    if (ex.relation == SyncRelation.CLOUD_DIFFERENT_KEY && conflictMode == "pull") {
                        TextButton(onClick = {
                            conflictDialog = null
                            cloudPwDialog = true
                        }) { Text("输远端主密码") }
                    }
                    TextButton(onClick = { conflictDialog = null }) { Text("取消") }
                }
            },
        )
    }

    if (cloudPwDialog) {
        AlertDialog(
            onDismissRequest = { cloudPwDialog = false },
            title = { Text("输入同步文件主密码") },
            text = {
                OutlinedTextField(
                    value = cloudPwInput,
                    onValueChange = { cloudPwInput = it },
                    label = { Text("远端主密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
            },
            confirmButton = {
                Button(onClick = {
                    val pw = cloudPwInput
                    cloudPwInput = ""
                    cloudPwDialog = false
                    vm.pullFromSync(cloudPassword = pw, force = true)
                }) { Text("验证并恢复") }
            },
            dismissButton = { TextButton(onClick = { cloudPwDialog = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun SecuritySettingsTab(vm: PwGraphViewModel) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val caps = vm.quickCaps
    val status = vm.publicStatus

    var showPinDialog by remember { mutableStateOf(false) }
    var showChangeMasterDialog by remember { mutableStateOf(false) }
    var generatedKeyfileContent by remember { mutableStateOf<String?>(null) }

    val saveKeyfileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val txt = generatedKeyfileContent
        generatedKeyfileContent = null
        if (uri != null && txt != null) {
            vm.writeTextToSafUri(uri, txt, "pwgraph.key 救援密钥")
        }
    }

    LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("手机本机快捷解锁（Android Keystore 硬件绑定，不破坏电脑端简易密码）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("指纹 / 面容生物识别解锁")
                            Text(
                                if (!caps.biometricHardwareAvailable) "当前设备未检测到可用强生物识别"
                                else if (caps.biometricEnrolledForVault) "已绑定硬件芯片" else "未启用",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = caps.biometricEnrolledForVault,
                            enabled = caps.biometricHardwareAvailable,
                            onCheckedChange = { wantOn ->
                                if (wantOn && activity != null) vm.enrollBiometric(activity)
                                else vm.disableBiometric()
                            },
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("手机端独立短 PIN（≥4 位）")
                            Text(if (caps.pinEnrolledForVault) "已启用硬件绑定 PIN" else "未设置", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (caps.pinEnrolledForVault) {
                            TextButton(onClick = { vm.disableDevicePin() }) { Text("停用") }
                        }
                        Button(onClick = { showPinDialog = true }) {
                            Text(if (caps.pinEnrolledForVault) "重设 PIN" else "设置 PIN")
                        }
                    }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("隐私防窥与自动锁屏", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("防截屏与多任务后台防窥（FLAG_SECURE）")
                            Text("开启时阻止系统截屏/录屏及最近任务卡片抓拍明文", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = vm.flagSecureEnabled, onCheckedChange = { vm.setFlagSecure(it) })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("切后台全屏毛玻璃遮罩")
                            Text("应用切至后台立即遮挡画面，超时 60 秒自动清钥锁屏", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = vm.blurShieldEnabled, onCheckedChange = { vm.setBlurShield(it) })
                    }
                    Text("空闲自动锁定：${if (vm.autoLockMinutes == 0) "不自动锁" else "${vm.autoLockMinutes} 分钟"}", style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(5, 15, 30, 60, 0).forEach { m ->
                            FilterChip(
                                selected = vm.autoLockMinutes == m,
                                onClick = { vm.updatePreferences(autoLockMinutes = m) },
                                label = { Text(if (m == 0) "关闭" else "${m}m") },
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("主密码与救援密钥（.key）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Button(
                        onClick = {
                            vm.requestCreateKeyfile { kfContent ->
                                generatedKeyfileContent = kfContent
                                vm.suppressShieldForPicker()
                                saveKeyfileLauncher.launch("pwgraph.key")
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("生成并保存救援密钥 pwgraph.key（二次验密）") }
                    if (status.hasKeyfile) {
                        OutlinedButton(onClick = { vm.disableKeyfile() }, modifier = Modifier.fillMaxWidth()) {
                            Text("停用当前救援密钥")
                        }
                    }
                    OutlinedButton(onClick = { showChangeMasterDialog = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("修改主密码（全库原子重加密）")
                    }
                    Button(
                        onClick = { vm.lockVault("已手动锁定密码本") },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Lock, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("立即锁库并清零内存密钥")
                    }
                }
            }
        }
    }

    if (showPinDialog) {
        var pin by remember { mutableStateOf("") }
        var pin2 by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPinDialog = false },
            title = { Text("设置手机端独立快捷 PIN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("仅绑定本机 Android Keystore，不会改动电脑端简易密码。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(pin, { pin = it }, label = { Text("PIN（≥4 位）") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(pin2, { pin2 = it }, label = { Text("核对 PIN") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), visualTransformation = PasswordVisualTransformation())
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (pin.trim() == pin2.trim() && pin.trim().length >= 4) {
                            showPinDialog = false
                            vm.enrollDevicePin(pin.trim())
                        } else {
                            vm.showToast("两次 PIN 不一致或不足 4 位", isError = true)
                        }
                    },
                ) { Text("保存 PIN") }
            },
            dismissButton = { TextButton(onClick = { showPinDialog = false }) { Text("取消") } },
        )
    }

    if (showChangeMasterDialog) {
        var oldPw by remember { mutableStateOf("") }
        var newPw by remember { mutableStateOf("") }
        var newPw2 by remember { mutableStateOf("") }
        var hint by remember { mutableStateOf(vm.publicStatus.hintText) }
        AlertDialog(
            onDismissRequest = { showChangeMasterDialog = false },
            title = { Text("修改主密码（原子重加密）") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("注意：修改主密码会更换底层主密钥，电脑端旧简易密码与手机端快捷解锁需在解锁后重新绑定。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    OutlinedTextField(oldPw, { oldPw = it }, label = { Text("当前主密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(newPw, { newPw = it }, label = { Text("新主密码（≥8 位）") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(newPw2, { newPw2 = it }, label = { Text("核对新主密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(hint, { hint = it.take(200) }, label = { Text("公开提示词（可选）") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(onClick = {
                    if (newPw.trim().length < 8 || newPw.trim() != newPw2.trim()) {
                        vm.showToast("新主密码至少 8 位且两次需一致", isError = true)
                    } else {
                        showChangeMasterDialog = false
                        vm.changeMasterPassword(oldPw, newPw.trim(), hint, null, null)
                    }
                }) { Text("确认重加密") }
            },
            dismissButton = { TextButton(onClick = { showChangeMasterDialog = false }) { Text("取消") } },
        )
    }
}
