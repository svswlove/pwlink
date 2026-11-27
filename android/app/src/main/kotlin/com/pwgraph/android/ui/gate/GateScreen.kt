// 职责：实现移动端门禁与初始化页面，支持生物识别/手机独立 PIN 快捷解锁、完整主密码与 2~8 组助记词输入、导入已有加密库、.key 救援解锁与重设、以及免解锁内存速记。
// 设计初心：既让首次导入同步库的跨端用户一键导入并绑定手机指纹/PIN，又保留桌面端完整助记词与救援密钥能力。
// 数据源与口径：门禁状态与操作路由通过 PwGraphViewModel 驱动，速记条目仅暂存内存队列。
// 上下游调用关系：在未解锁态由 PwGraphApp 渲染；解锁成功后切换到主工作区。

package com.pwgraph.android.ui.gate

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pin
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.pwgraph.android.ui.PwGraphViewModel

@Composable
fun GateScreen(vm: PwGraphViewModel) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val status = vm.publicStatus
    val caps = vm.quickCaps

    var showQuickAddDialog by remember { mutableStateOf(false) }
    var showKeyfileResetDialog by remember { mutableStateOf(false) }
    var pendingResetKfUri by remember { mutableStateOf<Uri?>(null) }

    val importDbLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importDbFileFromGate(uri)
    }
    val unlockKeyfileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.unlockWithKeyfileUri(uri)
    }
    val resetKeyfileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pendingResetKfUri = uri
            showKeyfileResetDialog = true
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "物理零联网 · 零知识加密",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary,
                fontWeight = FontWeight.SemiBold,
            )
            IconButton(onClick = { vm.toggleDarkTheme() }) {
                Icon(
                    imageVector = if (vm.darkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                    contentDescription = "切换主题",
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(32.dp),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = status.name.ifBlank { "PWlink" },
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = if (status.initialized) "账号 × 手机 × 邮箱全景关系图谱" else "首次启用或导入已有加密库",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (vm.pendingQueue.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Surface(
                color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "⏳ 内存中有 ${vm.pendingQueue.size} 条待确认速记账号，解锁后需人工逐条勾选入库。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        if (!vm.gateError.isNullOrEmpty()) {
            Spacer(Modifier.height(12.dp))
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = vm.gateError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        if (!status.initialized) {
            InitVaultCard(
                vm = vm,
                onImportExisting = {
                    vm.suppressShieldForPicker()
                    importDbLauncher.launch(arrayOf("*/*"))
                },
            )
        } else {
            UnlockVaultCard(
                vm = vm,
                onBiometric = {
                    if (activity != null) vm.unlockWithBiometric(activity)
                },
                onUnlockKeyfile = {
                    vm.suppressShieldForPicker()
                    unlockKeyfileLauncher.launch(arrayOf("*/*"))
                },
                onResetByKeyfile = {
                    vm.suppressShieldForPicker()
                    resetKeyfileLauncher.launch(arrayOf("*/*"))
                },
                onSwitchVaultFile = {
                    vm.suppressShieldForPicker()
                    importDbLauncher.launch(arrayOf("*/*"))
                },
                onQuickAdd = { showQuickAddDialog = true },
            )
        }

        if (vm.isBusy) {
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(vm.busyMessage, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (showQuickAddDialog) {
        QuickAddPendingDialog(
            onDismiss = { showQuickAddDialog = false },
            onSubmit = { p, u, pw, url, phone, email, note ->
                vm.addPendingQuickItem(p, u, pw, url, phone, email, note)
                showQuickAddDialog = false
            },
        )
    }

    if (showKeyfileResetDialog && pendingResetKfUri != null) {
        KeyfileResetDialog(
            onDismiss = {
                showKeyfileResetDialog = false
                pendingResetKfUri = null
            },
            onConfirm = { newMaster, newPin ->
                val uri = pendingResetKfUri!!
                showKeyfileResetDialog = false
                pendingResetKfUri = null
                vm.resetMasterByKeyfileUri(uri, newMaster, newPin)
            },
        )
    }
}

@Composable
private fun InitVaultCard(
    vm: PwGraphViewModel,
    onImportExisting: () -> Unit,
) {
    var vaultName by remember { mutableStateOf("我的密码本") }
    var pwMode by remember { mutableStateOf("single") } // single | words
    var singleMaster by remember { mutableStateOf("") }
    var singleConfirm by remember { mutableStateOf("") }
    var wordCount by remember { mutableIntStateOf(4) }
    val wordParts = remember { mutableStateListOf("", "", "", "", "", "", "", "") }
    val wordConfirms = remember { mutableStateListOf("", "", "", "", "", "", "", "") }
    var devicePin by remember { mutableStateOf("") }
    var hintText by remember { mutableStateOf("") }
    var showPw by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            FilledTonalButton(
                onClick = onImportExisting,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.FileOpen, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("导入电脑端 vault.db / 同步文件")
            }

            Text("或在本机新建零知识加密库：", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

            OutlinedTextField(
                value = vaultName,
                onValueChange = { vaultName = it },
                label = { Text("密码本名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = pwMode == "single",
                    onClick = { pwMode = "single" },
                    label = { Text("完整主密码") },
                )
                FilterChip(
                    selected = pwMode == "words",
                    onClick = { pwMode = "words" },
                    label = { Text("2～8 组助记词拼接") },
                )
            }

            if (pwMode == "single") {
                OutlinedTextField(
                    value = singleMaster,
                    onValueChange = { singleMaster = it },
                    label = { Text("主密码（至少 8 位）") },
                    singleLine = true,
                    visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPw = !showPw }) {
                            Icon(if (showPw) Icons.Default.VisibilityOff else Icons.Default.Visibility, null)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = singleConfirm,
                    onValueChange = { singleConfirm = it },
                    label = { Text("再次核对主密码") },
                    singleLine = true,
                    visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("助记词组数：$wordCount 组", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { if (wordCount > 2) wordCount-- }) {
                        Icon(Icons.Default.Remove, contentDescription = "减少组数")
                    }
                    IconButton(onClick = { if (wordCount < 8) wordCount++ }) {
                        Icon(Icons.Default.Add, contentDescription = "增加组数")
                    }
                }
                val joinedLen = (0 until wordCount).sumOf { wordParts[it].trim().codePointCount(0, wordParts[it].trim().length) }
                Text(
                    text = "各组按顺序直接连接就是主密码（当前共 $joinedLen 位）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                for (i in 0 until wordCount) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = wordParts[i],
                            onValueChange = { wordParts[i] = it },
                            label = { Text("第 ${i + 1} 组") },
                            singleLine = true,
                            visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = wordConfirms[i],
                            onValueChange = { wordConfirms[i] = it },
                            label = { Text("核对") },
                            singleLine = true,
                            visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            OutlinedTextField(
                value = devicePin,
                onValueChange = { devicePin = it },
                label = { Text("本机快捷 PIN（可选，≥4 位，绑定手机 Keystore）") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = hintText,
                onValueChange = { hintText = it.take(200) },
                label = { Text("公开提示词（可选，显示在锁屏页，勿写密码）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = {
                    val master: String
                    if (pwMode == "single") {
                        if (singleMaster.trim() != singleConfirm.trim()) {
                            vm.gateError = "两次输入的主密码不一致"
                            return@Button
                        }
                        master = singleMaster.trim()
                    } else {
                        for (i in 0 until wordCount) {
                            val a = wordParts[i].trim()
                            val b = wordConfirms[i].trim()
                            if (a.isEmpty()) {
                                vm.gateError = "第 ${i + 1} 组助记词不能为空"
                                return@Button
                            }
                            if (a != b) {
                                vm.gateError = "第 ${i + 1} 组助记词两次输入不一致"
                                return@Button
                            }
                        }
                        master = (0 until wordCount).joinToString("") { wordParts[it].trim() }
                    }
                    if (master.length < 8) {
                        vm.gateError = "主密码至少需要 8 位"
                        return@Button
                    }
                    if (devicePin.trim().isNotEmpty() && devicePin.trim().length < 4) {
                        vm.gateError = "手机端快捷 PIN 至少需要 4 位"
                        return@Button
                    }
                    vm.initNewVault(
                        masterPassword = master,
                        devicePin = devicePin.trim(),
                        name = vaultName.trim(),
                        hintText = hintText.trim(),
                        pwMode = pwMode,
                        pwGroups = wordCount,
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("创建并加密初始化")
            }
        }
    }
}

@Composable
private fun UnlockVaultCard(
    vm: PwGraphViewModel,
    onBiometric: () -> Unit,
    onUnlockKeyfile: () -> Unit,
    onResetByKeyfile: () -> Unit,
    onSwitchVaultFile: () -> Unit,
    onQuickAdd: () -> Unit,
) {
    val status = vm.publicStatus
    val caps = vm.quickCaps
    var usePinMode by remember(caps.pinEnrolledForVault) { mutableStateOf(caps.pinEnrolledForVault) }
    var useWordsMode by remember(status.pwMode) { mutableStateOf(false) }
    var passwordInput by remember { mutableStateOf("") }
    var pinInput by remember { mutableStateOf("") }
    var showPw by remember { mutableStateOf(false) }
    val wordCount = status.pwGroups.coerceIn(2, 8)
    val wordInputs = remember(wordCount) { mutableStateListOf("", "", "", "", "", "", "", "") }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (status.hintText.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "提示：${status.hintText}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            if (caps.biometricEnrolledForVault) {
                Button(
                    onClick = onBiometric,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Fingerprint, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("指纹 / 面容一键解锁")
                }
            }

            if (caps.pinEnrolledForVault) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = usePinMode,
                        onClick = { usePinMode = true },
                        leadingIcon = { Icon(Icons.Default.Pin, null, Modifier.size(16.dp)) },
                        label = { Text("手机 PIN") },
                    )
                    FilterChip(
                        selected = !usePinMode,
                        onClick = { usePinMode = false },
                        leadingIcon = { Icon(Icons.Default.Key, null, Modifier.size(16.dp)) },
                        label = { Text("主密码") },
                    )
                }
            }

            if (usePinMode && caps.pinEnrolledForVault) {
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { pinInput = it },
                    label = { Text("输入本机快捷 PIN") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPw = !showPw }) {
                            Icon(if (showPw) Icons.Default.VisibilityOff else Icons.Default.Visibility, null)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { vm.unlockWithDevicePin(pinInput) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("PIN 解锁")
                }
            } else {
                if (status.pwMode == "words") {
                    TextButton(
                        onClick = { useWordsMode = !useWordsMode },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(if (useWordsMode) "切回单框输入完整主密码" else "按 $wordCount 组助记词输入")
                    }
                }
                if (useWordsMode && status.pwMode == "words") {
                    for (i in 0 until wordCount) {
                        OutlinedTextField(
                            value = wordInputs[i],
                            onValueChange = { wordInputs[i] = it },
                            label = { Text("第 ${i + 1} 组助记词") },
                            singleLine = true,
                            visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = { passwordInput = it },
                        label = { Text("输入主密码") },
                        singleLine = true,
                        visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showPw = !showPw }) {
                                Icon(if (showPw) Icons.Default.VisibilityOff else Icons.Default.Visibility, null)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Button(
                    onClick = {
                        val raw = if (useWordsMode && status.pwMode == "words") {
                            (0 until wordCount).joinToString("") { wordInputs[it].trim() }
                        } else {
                            passwordInput
                        }
                        vm.unlockWithMaster(raw)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("主密码解锁")
                }
            }

            // 安卓端刻意不提供 .key 救援/重设：密钥与库放在同一台手机里没有第二因素意义，
            // 救援统一走电脑端（桌面版仍保留完整 .key 能力）。
            if (false) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onUnlockKeyfile, modifier = Modifier.weight(1f)) {
                        Text(".key 救援解锁")
                    }
                    OutlinedButton(onClick = onResetByKeyfile, modifier = Modifier.weight(1f)) {
                        Text(".key 重设主密码")
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                FilledTonalButton(onClick = onQuickAdd, modifier = Modifier.weight(1f)) {
                    Text("免解锁速记一条")
                }
                TextButton(onClick = onSwitchVaultFile, modifier = Modifier.weight(1f)) {
                    Text("导入/切换库文件")
                }
            }
        }
    }
}

@Composable
private fun QuickAddPendingDialog(
    onDismiss: () -> Unit,
    onSubmit: (String, String, String, String, String, String, String) -> Unit,
) {
    var platform by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("免解锁速记一条（仅存内存）") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "速记数据仅暂存于内存，不写磁盘；解锁后需您亲自勾选确认才会加密写入数据库。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(platform, { platform = it }, label = { Text("平台名 *") }, singleLine = true)
                OutlinedTextField(username, { username = it }, label = { Text("账号 / 用户名") }, singleLine = true)
                OutlinedTextField(
                    password,
                    { password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(phone, { phone = it }, label = { Text("绑定手机号") }, singleLine = true)
                OutlinedTextField(email, { email = it }, label = { Text("绑定邮箱") }, singleLine = true)
                OutlinedTextField(url, { url = it }, label = { Text("网址") }, singleLine = true)
                OutlinedTextField(note, { note = it }, label = { Text("备注") })
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(platform, username, password, url, phone, email, note) },
                enabled = platform.trim().isNotEmpty(),
            ) {
                Text("暂存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun KeyfileResetDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var newMaster by remember { mutableStateOf("") }
    var confirmMaster by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("使用 .key 密钥重设主密码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("验证救援密钥后将原子重加密全库。", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    newMaster,
                    { newMaster = it },
                    label = { Text("新主密码（≥8 位）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(
                    confirmMaster,
                    { confirmMaster = it },
                    label = { Text("核对新主密码") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(
                    newPin,
                    { newPin = it },
                    label = { Text("新手机快捷 PIN（可选，≥4 位）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    visualTransformation = PasswordVisualTransformation(),
                )
                if (!err.isNullOrEmpty()) {
                    Text(err!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (newMaster.trim().length < 8) {
                    err = "新主密码至少 8 位"
                } else if (newMaster.trim() != confirmMaster.trim()) {
                    err = "两次输入的新主密码不一致"
                } else if (newPin.trim().isNotEmpty() && newPin.trim().length < 4) {
                    err = "手机 PIN 至少 4 位"
                } else {
                    onConfirm(newMaster.trim(), newPin.trim())
                }
            }) {
                Text("执行重加密")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
