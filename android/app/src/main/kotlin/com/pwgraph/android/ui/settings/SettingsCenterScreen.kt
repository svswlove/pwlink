// 职责：实现独立全屏二级路由「设置与数据中心」（快捷操作栏、安全与解锁、数据与维护、实用工具、隐私与关于）。
// 设计初心：替代旧版 ToolsAndSettingsScreen 的 4 段 TabRow 套娃，用 Material You 分组卡片让所有系统设置、冷备、快照、回收站、生成器入口清晰直达。
// 数据源与口径：直接绑定 PwGraphViewModel 的安全设置、密钥清单、冷备、快照、回收站与更新检查。
// 上下游调用关系：由 PwGraphApp 通过 SecondaryRoute.SETTINGS 渲染，可跳转 SyncScreen / TrashScreen / PasswordGeneratorScreen。

package com.pwgraph.android.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Password
import androidx.compose.material.icons.rounded.Pin
import androidx.compose.material.icons.rounded.ScreenshotMonitor
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.pwgraph.android.BuildConfig
import com.pwgraph.android.core.update.UpdateResult
import com.pwgraph.android.core.update.fetchLatestRelease
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.ConfirmAlertDialog
import com.pwgraph.android.ui.common.PwSectionCard
import com.pwgraph.android.ui.common.PwSettingItem
import com.pwgraph.android.ui.common.PwStatusChip
import com.pwgraph.android.ui.common.PwTopBar
import com.pwgraph.android.ui.common.SensitiveSurfaceGuard
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.pressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private fun keyfileDateLabel(raw: String?): String? {
    val ms = raw?.trim()?.toLongOrNull() ?: return null
    return try {
        Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()
            .format(DateTimeFormatter.ofPattern("MM-dd-yy"))
    } catch (_: Exception) {
        null
    }
}

private fun keyfileStaleLabel(keyfileMs: String?, keyMs: String?): String {
    val kf = keyfileDateLabel(keyfileMs) ?: "（旧版生成，未记录时间）"
    val key = keyfileDateLabel(keyMs) ?: "（旧版生成，未记录时间）"
    return "⚠ 这把密钥是 $kf 生成的，库的主钥匙已经在 $key 换过一代——它打不开现在的库，" +
        "只能开那一代之前的旧备份。要保底请重新生成一份（旧的别删，留着开旧备份）。"
}

@Composable
fun SettingsCenterScreen(
    vm: PwGraphViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val caps = vm.quickCaps
    val scope = rememberCoroutineScope()

    var showPinDialog by remember { mutableStateOf(false) }
    var showChangeMasterDialog by remember { mutableStateOf(false) }
    var confirmImport by remember { mutableStateOf(false) }
    var pendingImportUri by remember { mutableStateOf<Uri?>(null) }
    var confirmRollbackFile by remember { mutableStateOf<File?>(null) }
    var checking by remember { mutableStateOf(false) }
    var updateResult by remember { mutableStateOf<UpdateResult?>(null) }

    SensitiveSurfaceGuard(showChangeMasterDialog || showPinDialog, vm)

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

    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        PwTopBar(
            title = "设置与数据中心",
            subtitle = vm.publicStatus.name.ifBlank { "PWlink" },
            onBack = onBack,
        )

        LazyColumn(
            contentPadding = PaddingValues(PwSpacing.md),
            verticalArrangement = Arrangement.spacedBy(PwSpacing.md),
            modifier = Modifier.fillMaxSize(),
        ) {
            // 顶部快捷操作条：[立即锁库] [局域网同步] [浅色/深色]
            item(key = "settings_quick_bar") {
                val themeRot by animateFloatAsState(
                    targetValue = if (vm.darkTheme) 180f else 0f,
                    animationSpec = PwMotion.expressiveSpring(),
                    label = "theme_icon_rot",
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm),
                ) {
                    QuickActionTile(
                        icon = Icons.Rounded.Lock,
                        label = "立即锁库",
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f),
                        onClick = { vm.lockVault("已手动锁定密码本") },
                    )
                    QuickActionTile(
                        icon = Icons.Rounded.Sync,
                        label = if (vm.lanSync.paired) "局域网同步" else "配对电脑",
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f),
                        onClick = { vm.openSync() },
                    )
                    QuickActionTile(
                        icon = if (vm.darkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                        label = if (vm.darkTheme) "切浅色" else "切深色",
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        iconRotation = themeRot,
                        modifier = Modifier.weight(1f),
                        onClick = { vm.toggleDarkTheme() },
                    )
                }
            }

            // 分组 1：安全与解锁
            item(key = "settings_security") {
                PwSectionCard(
                    title = "安全与解锁",
                    subtitle = "硬件绑定快捷解锁、防截屏与空闲锁屏策略",
                    icon = Icons.Rounded.Security,
                ) {
                    PwSettingItem(
                        title = "指纹 / 面容生物识别解锁",
                        subtitle = when {
                            !caps.biometricHardwareAvailable -> "当前设备未检测到可用强生物识别"
                            caps.biometricEnrolledForVault -> "已绑定 Android Keystore 硬件芯片"
                            else -> "未启用（不改动电脑端简易密码）"
                        },
                        icon = Icons.Rounded.Fingerprint,
                        trailing = {
                            Switch(
                                checked = caps.biometricEnrolledForVault,
                                enabled = caps.biometricHardwareAvailable,
                                onCheckedChange = { wantOn ->
                                    if (wantOn && activity != null) vm.enrollBiometric(activity)
                                    else vm.disableBiometric()
                                },
                            )
                        },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    PwSettingItem(
                        title = "手机端独立短 PIN（≥4 位）",
                        subtitle = if (caps.pinEnrolledForVault) "已启用硬件绑定 PIN" else "未设置",
                        icon = Icons.Rounded.Pin,
                        trailing = {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (caps.pinEnrolledForVault) {
                                    TextButton(onClick = { vm.disableDevicePin() }) { Text("停用") }
                                }
                                Button(
                                    onClick = { showPinDialog = true },
                                    shape = RoundedCornerShape(PwRadius.pill),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(if (caps.pinEnrolledForVault) "重设" else "设置")
                                }
                            }
                        },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    PwSettingItem(
                        title = "防截屏与多任务防窥（FLAG_SECURE）",
                        subtitle = "阻止系统截屏/录屏及最近任务卡片抓拍明文",
                        icon = Icons.Rounded.ScreenshotMonitor,
                        trailing = {
                            Switch(checked = vm.flagSecureEnabled, onCheckedChange = { vm.setFlagSecure(it) })
                        },
                    )

                    PwSettingItem(
                        title = "切后台全屏防窥遮罩",
                        subtitle = "切后台立即遮挡画面，超时 60 秒自动清钥锁屏",
                        icon = Icons.Rounded.Shield,
                        trailing = {
                            Switch(checked = vm.blurShieldEnabled, onCheckedChange = { vm.setBlurShield(it) })
                        },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "空闲自动锁定：${if (vm.autoLockMinutes == 0) "不自动锁" else "${vm.autoLockMinutes} 分钟"}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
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

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    PwSettingItem(
                        title = "修改主密码",
                        subtitle = "全库原子重加密（同时重封局域网同步配对密钥）",
                        icon = Icons.Rounded.Key,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        onClick = { showChangeMasterDialog = true },
                    )
                }
            }

            // 救援密钥只读清单
            item(key = "settings_keyfiles") {
                PwSectionCard(
                    title = "救援密钥清单",
                    subtitle = "手机端只读展示，新增或移除请在电脑端操作后同步",
                    icon = Icons.Rounded.Key,
                    iconTint = MaterialTheme.colorScheme.secondary,
                ) {
                    if (vm.vaultPreferences["has_keyfile"] == "1") {
                        val keyfileStale = vm.vaultPreferences["keyfile_stale"] == "1"
                        Surface(
                            color = if (keyfileStale) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            shape = RoundedCornerShape(PwRadius.sm),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (keyfileStale) {
                                    keyfileStaleLabel(vm.vaultPreferences["keyfile_created_at"], vm.vaultPreferences["key_created_at"])
                                } else {
                                    "旧版 U 盘救援密钥已存在 · 生成于 ${keyfileDateLabel(vm.vaultPreferences["keyfile_created_at"]) ?: "未记录时间"}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (keyfileStale) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(PwSpacing.md),
                            )
                        }
                    }

                    if (vm.kfEntries.isEmpty()) {
                        Text(
                            text = "未登记新版 X25519 救援密钥。新版密钥不再绑主钥匙世代，换过主密码也能正常解锁。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        vm.kfEntries.forEach { entry ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = entry.label.ifBlank { "未命名密钥" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = keyfileDateLabel(entry.createdAt) ?: "未记录时间",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 分组 2：数据与维护
            item(key = "settings_data") {
                PwSectionCard(
                    title = "数据与维护",
                    subtitle = "局域网同步、回收站、单文件冷备与历史快照",
                    icon = Icons.Rounded.Storage,
                    iconTint = MaterialTheme.colorScheme.secondary,
                ) {
                    PwSettingItem(
                        title = "电脑 ↔ 手机 局域网同步",
                        subtitle = if (vm.lanSync.paired) {
                            "已配对 · 上次地址 ${vm.lanSync.endpoint.ifEmpty { "未知" }}"
                        } else {
                            "尚未配对，支持扫码配对或 USB 直连"
                        },
                        icon = Icons.Rounded.Sync,
                        iconTint = MaterialTheme.colorScheme.primary,
                        onClick = { vm.openSync() },
                    )

                    PwSettingItem(
                        title = "回收站 (${vm.trashItems.size})",
                        subtitle = "已删除的账号与身份快照（只留在本机，不参与同步）",
                        icon = Icons.Rounded.DeleteOutline,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        onClick = { vm.openTrash() },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    Text(
                        text = "冷备导出仅包含加密库本体（不含配对凭据）；导入会先留本机快照并清空同步基线。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                vm.suppressShieldForPicker()
                                exportDbLauncher.launch("pwlink-vault-${LocalDate.now()}.db")
                            },
                            shape = RoundedCornerShape(PwRadius.pill),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.FileUpload, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导出加密库")
                        }
                        OutlinedButton(
                            onClick = {
                                vm.suppressShieldForPicker()
                                importDbLauncher.launch(arrayOf("application/octet-stream", "*/*"))
                            },
                            shape = RoundedCornerShape(PwRadius.pill),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.FileDownload, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导入加密库")
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "本机回滚快照 (${vm.syncHistory.size}/5)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    if (vm.syncHistory.isEmpty()) {
                        Text(
                            text = "同步落盘、冷备导入与快照回滚前都会自动在本机留一份快照，最多 5 份。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        vm.syncHistory.forEach { entry ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                shape = RoundedCornerShape(PwRadius.sm),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(entry.fileName, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            "${entry.modifiedAt} · ${entry.sizeBytes / 1024} KB",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(onClick = { confirmRollbackFile = entry.file }) { Text("回滚") }
                                }
                            }
                        }
                    }
                }
            }

            // 分组 3：实用工具
            item(key = "settings_tools") {
                PwSectionCard(
                    title = "实用工具",
                    icon = Icons.Rounded.Password,
                ) {
                    PwSettingItem(
                        title = "高强度密码生成器",
                        subtitle = "随机高熵字符或易读分段口令，实时熵值评估与三色高亮",
                        icon = Icons.Rounded.Password,
                        onClick = { vm.openGenerator() },
                    )
                }
            }

            // 分组 4：隐私与关于
            item(key = "settings_privacy_about") {
                PwSectionCard(
                    title = "隐私与关于",
                    icon = Icons.Rounded.Info,
                ) {
                    PwSettingItem(
                        title = "默认隐私遮蔽字段配置",
                        subtitle = "自定义解锁后小眼睛默认遮罩的字段范围",
                        icon = Icons.Rounded.VisibilityOff,
                        onClick = { vm.showPrivacyConfigSheet = true },
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("PWlink 离线密码本", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "v${BuildConfig.VERSION_NAME}（构建 ${BuildConfig.VERSION_CODE}）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(
                            onClick = {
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
                            },
                            enabled = !checking,
                            shape = RoundedCornerShape(PwRadius.pill),
                        ) {
                            Text(if (checking) "检查中…" else "检查更新")
                        }
                    }

                    AnimatedVisibility(
                        visible = updateResult != null,
                        enter = PwMotion.expandVerticallySmooth(),
                        exit = PwMotion.shrinkVerticallySmooth(),
                    ) {
                        updateResult?.let { r ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                when {
                                    r.error.isNotEmpty() -> Text(
                                        r.error,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    r.hasUpdate -> {
                                        PwStatusChip(
                                            text = "发现新版本 v${r.latest}",
                                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                                            contentColor = MaterialTheme.colorScheme.primary,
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
                                                shape = RoundedCornerShape(PwRadius.pill),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) { Text("打开发布页（手动下载安装）") }
                                        }
                                    }
                                    else -> Text(
                                        "已是最新版本（v${r.current}）",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                }
                            }
                        }
                    }

                    Text(
                        "检查更新仅向 GitHub 查询版本号，不上传任何库内数据；本软件不会自动下载或安装更新。",
                        style = MaterialTheme.typography.labelSmall,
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
                    Text(
                        "注意：修改主密码会更换底层主密钥，电脑端旧简易密码与手机端快捷解锁需在解锁后重新绑定。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedTextField(oldPw, { oldPw = it }, label = { Text("当前主密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(newPw, { newPw = it }, label = { Text("新主密码（≥8 位）") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(newPw2, { newPw2 = it }, label = { Text("核对新主密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(hint, { hint = it.take(200) }, label = { Text("公开提示词（可选）") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (newPw.trim().length < 8 || newPw.trim() != newPw2.trim()) {
                            vm.showToast("新主密码至少 8 位且两次需一致", isError = true)
                        } else {
                            showChangeMasterDialog = false
                            vm.changeMasterPassword(oldPw, newPw.trim(), hint, null, null)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("确认重加密") }
            },
            dismissButton = { TextButton(onClick = { showChangeMasterDialog = false }) { Text("取消") } },
        )
    }

    if (confirmImport) {
        ConfirmAlertDialog(
            title = "用这份文件替换本机密码库？",
            message = "替换后本机会锁定，需要用这份库的主密码解锁。本机当前库存会先留一份快照（可在「本机回滚快照」里找回）。" +
                "配对关系保留，但同步基线会清空，下次连电脑做全量对照。",
            confirmText = "替换并锁定",
            onDismiss = { confirmImport = false; pendingImportUri = null },
            onConfirm = {
                val uri = pendingImportUri
                confirmImport = false
                pendingImportUri = null
                if (uri != null) vm.importColdBackup(uri)
            },
        )
    }

    confirmRollbackFile?.let { file ->
        ConfirmAlertDialog(
            title = "回滚到历史快照？",
            message = "将使用 ${file.name} 替换当前密码库（操作前会自动为当前状态再留一份快照）。",
            confirmText = "确认回滚",
            destructive = false,
            onDismiss = { confirmRollbackFile = null },
            onConfirm = {
                confirmRollbackFile = null
                vm.rollbackHistorySnapshot(file)
            },
        )
    }
}

@Composable
private fun QuickActionTile(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    iconRotation: Float = 0f,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Surface(
        shape = RoundedCornerShape(PwRadius.lg),
        color = containerColor,
        border = BorderStroke(1.dp, contentColor.copy(alpha = 0.14f)),
        modifier = modifier
            .pressScale(interactionSource, pressedScale = 0.95f)
            .clip(RoundedCornerShape(PwRadius.lg))
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onClick,
            ),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 14.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier
                    .size(22.dp)
                    .graphicsLayer { rotationZ = iconRotation },
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
            )
        }
    }
}
