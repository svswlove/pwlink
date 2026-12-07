// 职责：提供跨页面复用的安全护栏与 UI 公共组件（SensitiveSurfaceGuard、AccountSheetHost、PasswordGeneratorPanel、相机权限与相册扫码启动器、确认弹窗）。
// 设计初心：消除 5 个业务页重复挂载账号详情/编辑弹窗的样板代码与状态错配 Bug，并将敏感界面 FLAG_SECURE 护栏与相机权限申请收口到一处。
// 数据源与口径：纯 UI 组合组件，状态由调用方或 PwGraphViewModel 驱动。
// 上下游调用关系：被 VaultScreen、GraphScreen、IdentitiesScreen、WatchtowerScreen、ToolsAndSettingsScreen 与 SyncScreen 复用。

package com.pwgraph.android.ui.common

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.platform.QrCodeScanner
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.vault.AccountDetailBottomSheet
import com.pwgraph.android.ui.vault.AccountEditorDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 敏感内容展示期间强制开启 Activity FLAG_SECURE，退出或锁库时自动释放。
 */
@Composable
fun SensitiveSurfaceGuard(
    active: Boolean,
    vm: PwGraphViewModel,
) {
    DisposableEffect(active) {
        if (active) vm.beginSensitiveSurface()
        onDispose { if (active) vm.endSensitiveSurface() }
    }
}

/**
 * 统一「请求 CAMERA 权限后再执行动作」的启动器，避免首次扫码静默失败。
 */
@Composable
fun rememberCameraPermissionAction(
    vm: PwGraphViewModel,
    deniedMessage: String = "未授予相机权限，请改用相册选图或手动输入",
    onGranted: () -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onGranted() else vm.showToast(deniedMessage, isError = true)
    }
    return {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            onGranted()
        } else {
            launcher.launch(Manifest.permission.CAMERA)
        }
    }
}

/**
 * 统一从相册选图并在后台线程（Dispatchers.Default）降采样识别二维码。
 */
@Composable
fun rememberQrPhotoPickerLauncher(
    vm: PwGraphViewModel,
    onDecoded: (String) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                val text = withContext(Dispatchers.Default) {
                    QrCodeScanner.decodeFromImageUri(context, uri)
                }
                if (text != null) {
                    onDecoded(text)
                } else {
                    vm.showToast("未在图片中识别到二维码", isError = true)
                }
            }
        }
    }
    return {
        vm.suppressShieldForPicker()
        launcher.launch("image/*")
    }
}

/**
 * 公共强密码生成器小面板（供新建/编辑账号、更新密码与密码生成器共用）。
 */
@Composable
fun PasswordGeneratorPanel(
    initialLength: Float = 16f,
    onGenerated: (String) -> Unit,
) {
    var genLength by remember { mutableFloatStateOf(initialLength) }
    var genSegments by remember { mutableStateOf(false) }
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
                        onGenerated(
                            PasswordTools.generatePassword(
                                length = genLength.toInt(),
                                mode = if (genSegments) "segments" else "random",
                                excludeAmbiguous = true,
                            ),
                        )
                    },
                ) { Text("生成填入") }
            }
        }
    }
}

/**
 * 统一的二次确认弹窗。
 */
@Composable
fun ConfirmAlertDialog(
    title: String,
    message: String,
    confirmText: String,
    destructive: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = if (destructive) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) { Text(confirmText) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * 跨页面共用的「账号详情 Sheet + 编辑弹窗」宿主：统一消除 5 个页面间的重复样板代码。
 */
@Composable
fun AccountSheetHost(
    snap: VaultSnapshot,
    vm: PwGraphViewModel,
    detailAccountId: Long?,
    onDetailAccountIdChange: (Long?) -> Unit,
    editingAccount: AccountSummary?,
    showEditor: Boolean,
    defaultCategory: String = "",
    onOpenEditor: (AccountSummary?) -> Unit,
    onDismissEditor: () -> Unit,
    onLocateInGraph: (AccountSummary) -> Unit = { acc ->
        onDetailAccountIdChange(null)
        vm.jumpToAccountInGraph(acc.id)
    },
    onBackToOrigin: (() -> Unit)? = null,
) {
    val detailAcc = detailAccountId?.let { id -> snap.accounts.find { it.id == id } }
    if (detailAcc != null) {
        AccountDetailBottomSheet(
            account = detailAcc,
            snap = snap,
            vm = vm,
            onDismiss = { onDetailAccountIdChange(null) },
            onEdit = { onOpenEditor(detailAcc) },
            onLocateInGraph = { onLocateInGraph(detailAcc) },
            onOpenOtherAccount = { targetId -> onDetailAccountIdChange(targetId) },
            onDelete = {
                onDetailAccountIdChange(null)
                vm.deleteAccount(detailAcc.id)
            },
            onBackToOrigin = onBackToOrigin,
        )
    }

    if (showEditor) {
        AccountEditorDialog(
            editing = editingAccount,
            defaultCategory = editingAccount?.category ?: defaultCategory,
            snap = snap,
            vm = vm,
            onDismiss = onDismissEditor,
            onSaved = { newId ->
                onDismissEditor()
                onDetailAccountIdChange(newId)
            },
        )
    }
}
