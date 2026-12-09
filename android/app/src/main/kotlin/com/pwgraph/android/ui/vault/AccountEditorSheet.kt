// 职责：实现新建与编辑账号弹窗（含 4 段动画密码强度条、内联强密码生成器、2FA 扫码/相册识别、备用验证码导入、身份绑定与自定义字段）。
// 设计初心：让新建与编辑账号在手机触屏上具备清晰分组节奏，同时通过 SensitiveSurfaceGuard 强制防截屏。
// 数据源与口径：编辑态异步解密当前密码、TOTP 与自定义字段；提交构造 AccountDraft 交由 PwGraphViewModel 加密落盘。
// 上下游调用关系：由全局唯一宿主 AccountSheetHost 唤起。

package com.pwgraph.android.ui.vault

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.core.crypto.RecoveryCodes
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.AccountSummary
import com.pwgraph.android.core.model.CustomFieldItem
import com.pwgraph.android.core.model.NewIdentityInput
import com.pwgraph.android.core.model.VaultSnapshot
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.PasswordGeneratorPanel
import com.pwgraph.android.ui.common.QrCameraDialog
import com.pwgraph.android.ui.common.SensitiveSurfaceGuard
import com.pwgraph.android.ui.common.rememberCameraPermissionAction
import com.pwgraph.android.ui.common.rememberQrPhotoPickerLauncher
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius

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
    SensitiveSurfaceGuard(true, vm)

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

    var recordPasswordHistory by remember { mutableStateOf(true) }
    var loadedRcList by remember(editing) { mutableStateOf<List<String>>(emptyList()) }
    var rcRawInput by remember(editing) { mutableStateOf("") }
    var rcChunkChoice by remember(editing) { mutableIntStateOf(0) }
    var rcTouched by remember(editing) { mutableStateOf(false) }
    var showRcSection by remember { mutableStateOf(false) }

    var showPwGenPanel by remember { mutableStateOf(false) }
    var showQrCamera by remember { mutableStateOf(false) }

    val launchQrPhoto = rememberQrPhotoPickerLauncher(vm) { decoded ->
        try {
            TotpEngine.parseTotpSecret(decoded)
            totpSecret = decoded
            totpLoaded = true
            vm.showToast("已识别 2FA 二维码")
        } catch (e: Exception) {
            vm.showToast(e.message ?: "二维码不是有效 2FA 密钥", isError = true)
        }
    }
    val openQrCamera = rememberCameraPermissionAction(
        vm = vm,
        deniedMessage = "未授予相机权限，请改用旁边的相册选码或手动输入",
    ) { showQrCamera = true }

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

                // 4 段动画密码强度条
                if (password.isNotEmpty()) {
                    val activeColor = when (pwEval.score) {
                        1 -> MaterialTheme.colorScheme.error
                        2 -> MaterialTheme.colorScheme.tertiary
                        3 -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.secondary
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        for (idx in 1..4) {
                            val segColor by animateColorAsState(
                                targetValue = if (idx <= pwEval.score) activeColor else MaterialTheme.colorScheme.surfaceContainerHighest,
                                animationSpec = tween(220),
                                label = "editor_pw_seg_$idx",
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(PwRadius.pill))
                                    .background(segColor),
                            )
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { showPwGenPanel = !showPwGenPanel }) {
                        Icon(Icons.Rounded.Key, null, Modifier.size(16.dp))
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
                AnimatedVisibility(
                    visible = showPwGenPanel,
                    enter = PwMotion.expandVerticallySmooth(),
                    exit = PwMotion.shrinkVerticallySmooth(),
                ) {
                    PasswordGeneratorPanel(initialLength = 16f) { pw ->
                        password = pw
                        clearPassword = false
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
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = openQrCamera) {
                                Icon(Icons.Rounded.CameraAlt, contentDescription = "打开相机扫 2FA 二维码")
                            }
                            IconButton(onClick = launchQrPhoto) {
                                Icon(Icons.Rounded.QrCodeScanner, contentDescription = "从图片识别 2FA 二维码")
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
                AnimatedVisibility(
                    visible = showRcSection,
                    enter = PwMotion.expandVerticallySmooth(),
                    exit = PwMotion.shrinkVerticallySmooth(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                AnimatedVisibility(
                    visible = quickPhone.isNotBlank() || quickEmail.isNotBlank(),
                    enter = PwMotion.expandVerticallySmooth(),
                    exit = PwMotion.shrinkVerticallySmooth(),
                ) {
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
                            Icon(Icons.Rounded.Delete, null, Modifier.size(18.dp))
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
