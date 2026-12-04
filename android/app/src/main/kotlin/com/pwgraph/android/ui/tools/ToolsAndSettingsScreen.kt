// 职责：实现「工具与设置」综合工作台，包含离线 2FA 验证器（我的 2FA 一屏倒计时 + 免入库临时验码与相机/相册扫码）、高强度密码生成器、局域网同步入口与冷备导出导入、Android Keystore 生物识别/PIN 绑定、防截屏开关。
// 设计初心：把手机高频工具与跨端同步护栏统一放在指尖可达处，确保同步前必做新鲜度校验与冲突保护。
// 数据源与口径：2FA 与密码生成调用本地 TotpEngine / PasswordTools；同步状态来自 PwGraphViewModel.lanSync；冷备读写走 ColdBackupStore。
// 上下游调用关系：作为主 Tab TOOLS 在 PwGraphApp 中展示。

package com.pwgraph.android.ui.tools

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.pwgraph.android.BuildConfig
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.update.UpdateResult
import com.pwgraph.android.core.update.fetchLatestRelease
import com.pwgraph.android.platform.QrCodeScanner
import com.pwgraph.android.ui.AppTab
import com.pwgraph.android.ui.common.QrCameraDialog
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.theme.ColoredPasswordText
import com.pwgraph.android.ui.vault.AccountDetailBottomSheet
import com.pwgraph.android.ui.vault.AccountEditorDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 密钥文件生成时间与当前主钥匙出生时间（都是毫秒字符串）转本地日期；没有时间戳的老库返回 null。 */
private fun keyfileDateLabel(raw: String?): String? {
    val ms = raw?.trim()?.toLongOrNull() ?: return null
    return try {
        Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()
            .format(DateTimeFormatter.ofPattern("MM-dd-yy"))
    } catch (_: Exception) {
        null
    }
}

/** 密钥文件已落后于当前世代时的告警：两边的日期都要落到句子里，用户才知道该拿哪一把。 */
private fun keyfileStaleLabel(keyfileMs: String?, keyMs: String?): String {
    val kf = keyfileDateLabel(keyfileMs) ?: "（旧版生成，未记录时间）"
    val key = keyfileDateLabel(keyMs) ?: "（旧版生成，未记录时间）"
    return "⚠ 这把密钥是 $kf 生成的，库的主钥匙已经在 $key 换过一代——它打不开现在的库，" +
        "只能开那一代之前的旧备份。要保底请重新生成一份（旧的别删，留着开旧备份）。"
}

@Composable
fun ToolsAndSettingsScreen(
    vm: PwGraphViewModel,
    onOpenAccountDetail: (Long) -> Unit,
) {
    var subTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("2FA 验证器", "密码生成", "同步与冷备", "安全设置")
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
                editingAcc = detailAcc
                showEditor2 = true
            },
            onLocateInGraph = {
                detailAccountId = null
                vm.jumpToAccountInGraph(detailAcc.id)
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
        QrCameraDialog(
            title = "离线扫描 2FA 二维码",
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
                showCameraScanner = false
                vm.evaluateTotpPreview(raw)
                vm.showToast("已离线扫码解析 2FA")
            },
            onDismiss = { showCameraScanner = false },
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
                        Button(onClick = { vm.copySensitiveText("生成密码", generated, ttlSeconds = 0) }, modifier = Modifier.weight(1f)) {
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
    var confirmImport by remember { mutableStateOf(false) }
    var pendingImportUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var showTrash by remember { mutableStateOf(false) }
    var confirmPurgeAll by remember { mutableStateOf(false) }

    val exportDbLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri != null) vm.exportColdBackupToUri(uri)
    }
    val importDbLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pendingImportUri = uri
            confirmImport = true
        }
    }

    LaunchedEffect(Unit) {
        vm.refreshSyncInfo()
        vm.refreshTrash()
    }

    LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("电脑 ↔ 手机 局域网同步", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        if (!vm.lanSync.paired) "还没配对电脑：扫码一次即可，之后同一 Wi-Fi 下自动找。"
                        else "已配对 · 上次地址 ${vm.lanSync.endpoint.ifEmpty { "未知" }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "双端都解锁才允许同步；每条改动都会在电脑上做三方合并，冲突留给人在电脑上裁决。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "同步范围：账号、身份、关联与分类。附件和回收站不参与同步，只存在各自的库文件里——手机上删的账号不会出现在电脑的回收站，反过来也一样。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { vm.showSyncScreen = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (vm.lanSync.paired) "打开同步" else "扫码配对电脑") }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "回收站 (${vm.trashItems.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            vm.refreshTrash()
                            showTrash = true
                        }) { Text("打开") }
                    }
                    Text(
                        "删除的账号与身份会在这里留一份快照，可恢复；最多留最近 200 条。回收站不参与同步，只在本机。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("冷备导出 / 导入（手动，单文件）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "导出的是加密库本体一个文件，不含配对密钥、证书私钥与同步游标——拷到网盘或 U 盘都只是密文。" +
                            "导入会先留一份本机快照，替换后自动清空同步基线，下次连电脑做一次全量对照。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                vm.suppressShieldForPicker()
                                exportDbLauncher.launch("pwlink-vault-${LocalDate.now()}.db")
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("导出加密库") }
                        OutlinedButton(
                            onClick = {
                                vm.suppressShieldForPicker()
                                importDbLauncher.launch(arrayOf("application/octet-stream", "*/*"))
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("导入加密库") }
                    }
                }
            }
        }

        // 本机滚动历史快照（最多 5 份）
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("本机回滚快照 (${vm.syncHistory.size}/5)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    if (vm.syncHistory.isEmpty()) {
                        Text(
                            "同步落盘、冷备导入与快照回滚前都会自动在本机留一份快照，最多 5 份。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        vm.syncHistory.forEach { entry ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(entry.fileName, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                    Text(
                                        "${entry.modifiedAt} · ${entry.sizeBytes / 1024} KB",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(onClick = { vm.rollbackHistorySnapshot(entry.file) }) { Text("回滚") }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showTrash) {
        AlertDialog(
            onDismissRequest = { showTrash = false },
            title = { Text("回收站 (${vm.trashItems.size})") },
            text = {
                if (vm.trashItems.isEmpty()) {
                    Text("回收站是空的。删掉的账号与身份会在这里留一份，可以恢复。", style = MaterialTheme.typography.bodySmall)
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(vm.trashItems, key = { it.id }) { item ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "${if (item.entity == "account") "账号" else "身份"}：${item.label.ifEmpty { "未命名" }}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        item.deletedAt.replace('T', ' ').take(16),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(onClick = { vm.restoreTrashItem(item.id) }) { Text("恢复") }
                                TextButton(onClick = { vm.purgeTrashItem(item.id) }) {
                                    Text("彻底删", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (vm.trashItems.isNotEmpty()) {
                    TextButton(onClick = { confirmPurgeAll = true }) {
                        Text("清空回收站", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            dismissButton = { TextButton(onClick = { showTrash = false }) { Text("关闭") } },
        )
    }

    if (confirmPurgeAll) {
        AlertDialog(
            onDismissRequest = { confirmPurgeAll = false },
            title = { Text("清空回收站？") },
            text = { Text("这些条目会彻底消失，无法再恢复。") },
            confirmButton = {
                Button(
                    onClick = {
                        confirmPurgeAll = false
                        showTrash = false
                        vm.purgeTrashItem(null)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("确定清空") }
            },
            dismissButton = { TextButton(onClick = { confirmPurgeAll = false }) { Text("取消") } },
        )
    }

    if (confirmImport) {
        AlertDialog(
            onDismissRequest = { confirmImport = false; pendingImportUri = null },
            title = { Text("用这份文件替换本机密码库？") },
            text = {
                Text(
                    "替换后本机会锁定，需要用这份库的主密码解锁。本机当前库存会先留一份快照（可在「本机回滚快照」里找回）。" +
                        "配对关系保留，但同步基线会清空，下次连电脑做全量对照。",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val uri = pendingImportUri
                        confirmImport = false
                        pendingImportUri = null
                        if (uri != null) vm.importColdBackup(uri)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("替换并锁定") }
            },
            dismissButton = { TextButton(onClick = { confirmImport = false; pendingImportUri = null }) { Text("取消") } },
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
    // 关于卡片：检查更新是手动动作，结果只留在这个页面，不落库、不自动跑
    var checking by remember { mutableStateOf(false) }
    var updateResult by remember { mutableStateOf<UpdateResult?>(null) }
    val scope = rememberCoroutineScope()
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

        // 旧版（对称包裹）密钥文件卡片：没有就整块不显示，避免与下面新版清单的「未登记」重复叙事
        if (vm.vaultPreferences["has_keyfile"] == "1") {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("旧版 U 盘救援密钥", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        val keyfileStale = vm.vaultPreferences["keyfile_stale"] == "1"
                        if (keyfileStale) {
                            Text(
                                keyfileStaleLabel(
                                    vm.vaultPreferences["keyfile_created_at"],
                                    vm.vaultPreferences["key_created_at"],
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            Text(
                                "✅ 救援密钥已存在，生成时间 " +
                                    (keyfileDateLabel(vm.vaultPreferences["keyfile_created_at"])
                                        ?: "（旧版生成，未记录时间）") +
                                    "（当前主密码的钥匙时间 " +
                                    (keyfileDateLabel(vm.vaultPreferences["key_created_at"])
                                        ?: "（旧版生成，未记录时间）") + "）",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                "密钥文件里包的是它生成时那把钥匙，之后换过钥匙它就只对旧备份有效。" +
                                    "生成与停用请在电脑端操作。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "救援密钥（新版 X25519）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    if (vm.kfEntries.isEmpty()) {
                        Text(
                            "未登记任何救援密钥。新版密钥不再绑主钥匙世代：换过主密码也照常能开库。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        for (entry in vm.kfEntries) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    entry.label.ifBlank { "未命名密钥" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    keyfileDateLabel(entry.createdAt) ?: "未记录时间",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    // 常驻一行：手机端只读，增删统一回电脑端（那里才方便选保存位置、核对 U 盘）
                    Text(
                        "新增或移除请在电脑端操作后同步",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("主密码与锁库", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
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

        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("关于", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("当前版本")
                            Text(
                                "v${BuildConfig.VERSION_NAME}（构建 ${BuildConfig.VERSION_CODE}）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(onClick = {
                            if (checking) return@Button
                            checking = true
                            updateResult = null
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    fetchLatestRelease(BuildConfig.VERSION_NAME)
                                }
                                updateResult = res
                                checking = false
                            }
                        }, enabled = !checking) {
                            Text(if (checking) "检查中…" else "检查更新")
                        }
                    }
                    val r = updateResult
                    if (r != null) {
                        when {
                            r.error.isNotEmpty() -> Text(
                                r.error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            r.hasUpdate -> {
                                Text(
                                    "发现新版本 v${r.latest}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                if (r.url.isNotEmpty()) {
                                    OutlinedButton(
                                        onClick = {
                                            try {
                                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.url)))
                                            } catch (_: Exception) {
                                                vm.showToast("没有可用的浏览器", isError = true)
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text("打开发布页（自己下载安装）") }
                                }
                            }
                            else -> Text(
                                "已是最新版本（v${r.current}）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        "检查更新只向 GitHub 查一个版本号，不上传任何库内数据；本软件不会自动下载或安装更新，" +
                            "看到新版本由你自己去发布页下载。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
