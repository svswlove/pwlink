// 职责：实现独立一级 Tab「2FA 验证器」页面，包含「我的 2FA 一屏倒计时」与「免入库临时验码（相机扫码 / 相册识别 / Base32 粘贴）」双子模式。
// 设计初心：将高频使用的 2FA 验证器从旧版二级套娃菜单中解放为一级入口，提供环形倒计时、3位3位分段大字号与单点复制动画反馈。
// 数据源与口径：实时读取 PwGraphViewModel.totpAccounts 与 totpPreviewResult；离线算法由 TotpEngine 计算。
// 上下游调用关系：作为主 Tab AppTab.TOTP 在 PwGraphApp 中渲染，点账号标题区原地唤起全局 AccountSheetHost。

package com.pwgraph.android.ui.totp

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pwgraph.android.core.crypto.TotpEngine
import com.pwgraph.android.core.model.AccountDraft
import com.pwgraph.android.core.model.StoredTotpAccount
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.PwCountdownRing
import com.pwgraph.android.ui.common.PwEmptyState
import com.pwgraph.android.ui.common.PwSectionCard
import com.pwgraph.android.ui.common.PwSegmentedTabs
import com.pwgraph.android.ui.common.PwStatusChip
import com.pwgraph.android.ui.common.QrCameraDialog
import com.pwgraph.android.ui.common.SensitiveSurfaceGuard
import com.pwgraph.android.ui.common.rememberCameraPermissionAction
import com.pwgraph.android.ui.common.rememberQrPhotoPickerLauncher
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.avatarColor
import com.pwgraph.android.ui.theme.avatarShortText
import com.pwgraph.android.ui.theme.pressScale
import kotlinx.coroutines.delay

@Composable
fun TotpScreen(
    vm: PwGraphViewModel,
    onOpenAccountDetail: (Long) -> Unit,
) {
    var showCameraScanner by remember { mutableStateOf(false) }
    var showSavePreviewDialog by remember { mutableStateOf(false) }
    var filterQuery by remember { mutableStateOf("") }

    SensitiveSurfaceGuard(
        vm.totpShowCodes || vm.totpRevealedIds.isNotEmpty() || vm.totpPreviewResult != null,
        vm,
    )

    LaunchedEffect(Unit) {
        vm.refreshTotpLive()
    }

    val launchQrPhoto = rememberQrPhotoPickerLauncher(vm) { text ->
        vm.evaluateTotpPreview(text)
        vm.totpSubTab = 1
        vm.showToast("已离线识别二维码")
    }
    val openCameraScanner = rememberCameraPermissionAction(
        vm = vm,
        deniedMessage = "未授予相机权限，可改用相册选图识别",
    ) { showCameraScanner = true }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // 顶部紧凑分段切换
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = PwSpacing.md, vertical = PwSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
            ) {
                PwSegmentedTabs(
                    options = listOf(
                        "我的 2FA (${vm.totpAccounts.size})",
                        "免入库临时验码",
                    ),
                    selectedIndex = vm.totpSubTab,
                    onSelect = { idx ->
                        vm.touchActivity()
                        vm.totpSubTab = idx
                    },
                )
            }
        }

        AnimatedContent(
            targetState = vm.totpSubTab,
            transitionSpec = {
                PwMotion.tabTransition(forward = targetState > initialState)
            },
            modifier = Modifier.weight(1f),
            label = "totp_subtab_switch",
        ) { subTab ->
            if (subTab == 0) {
                MyTotpListContent(
                    vm = vm,
                    filterQuery = filterQuery,
                    onFilterQueryChange = { filterQuery = it },
                    onOpenCamera = openCameraScanner,
                    onOpenAccountDetail = onOpenAccountDetail,
                )
            } else {
                TempTotpPreviewContent(
                    vm = vm,
                    onOpenCamera = openCameraScanner,
                    onOpenPhoto = launchQrPhoto,
                    onSaveToVault = { showSavePreviewDialog = true },
                )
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
                vm.totpSubTab = 1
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
private fun MyTotpListContent(
    vm: PwGraphViewModel,
    filterQuery: String,
    onFilterQueryChange: (String) -> Unit,
    onOpenCamera: () -> Unit,
    onOpenAccountDetail: (Long) -> Unit,
) {
    val filtered = remember(vm.totpAccounts, filterQuery) {
        val q = filterQuery.trim().lowercase()
        if (q.isEmpty()) vm.totpAccounts
        else vm.totpAccounts.filter {
            q in it.platform.lowercase() || q in it.username.lowercase() || q in it.category.lowercase()
        }
    }

    if (vm.totpAccounts.isEmpty()) {
        PwEmptyState(
            icon = Icons.Rounded.Schedule,
            title = "暂无已存 2FA 密钥",
            subtitle = "编辑任意账号填入 Base32 密钥或扫码，即可在此一屏实时查看动态口令",
            actionLabel = "立即扫码临时验码",
            onAction = onOpenCamera,
        )
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(PwSpacing.md),
        verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
    ) {
        item(key = "totp_header_bar") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm),
            ) {
                if (vm.totpAccounts.size > 4) {
                    Surface(
                        shape = RoundedCornerShape(PwRadius.pill),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PwSpacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(PwSpacing.xs),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(17.dp),
                            )
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (filterQuery.isEmpty()) {
                                    Text(
                                        "筛选 2FA 平台或账号",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                BasicTextField(
                                    value = filterQuery,
                                    onValueChange = onFilterQueryChange,
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if (filterQuery.isNotEmpty()) {
                                IconButton(onClick = { onFilterQueryChange("") }, modifier = Modifier.size(24.dp)) {
                                    Icon(Icons.Rounded.Close, null, Modifier.size(14.dp))
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        text = "点击验证码区域即可安全复制",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }

                PwStatusChip(
                    text = if (vm.totpShowCodes) "全部遮蔽" else "全部显示",
                    icon = if (vm.totpShowCodes) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    containerColor = if (vm.totpShowCodes) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = if (vm.totpShowCodes) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    onClick = {
                        vm.touchActivity()
                        vm.totpShowCodes = !vm.totpShowCodes
                    },
                )
            }
        }

        items(filtered, key = { it.id }) { item ->
            val revealed = vm.totpShowCodes || item.id in vm.totpRevealedIds
            TotpAccountCard(
                item = item,
                revealed = revealed,
                modifier = Modifier.animateItem(placementSpec = PwMotion.itemPlacementSpring()),
                onToggleReveal = { vm.toggleTotpReveal(item.id) },
                onCopy = { vm.copySensitiveText("${item.platform} 2FA", item.code) },
                onOpenDetail = { onOpenAccountDetail(item.id) },
            )
        }
    }
}

@Composable
private fun TotpAccountCard(
    item: StoredTotpAccount,
    revealed: Boolean,
    modifier: Modifier = Modifier,
    onToggleReveal: () -> Unit,
    onCopy: () -> Unit,
    onOpenDetail: () -> Unit,
) {
    var copied by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1200L)
            copied = false
        }
    }

    val cardInteraction = remember { MutableInteractionSource() }
    Surface(
        shape = RoundedCornerShape(PwRadius.lg),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        modifier = modifier
            .fillMaxWidth()
            .pressScale(cardInteraction, pressedScale = 0.985f)
            .clip(RoundedCornerShape(PwRadius.lg))
            .clickable(
                interactionSource = cardInteraction,
                indication = LocalIndication.current,
                onClick = onOpenDetail,
            ),
    ) {
        Column(
            modifier = Modifier.padding(PwSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PwSpacing.md),
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(PwRadius.sm))
                        .background(avatarColor(item.platform)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = avatarShortText(item.platform),
                        color = Color.White,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.platform,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (item.username.isNotBlank()) {
                        Text(
                            text = item.username,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (item.error == null) {
                    PwCountdownRing(
                        remaining = item.remaining,
                        period = item.period,
                        size = 42.dp,
                    )
                }
            }

            if (item.error != null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(PwRadius.sm),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = item.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(PwSpacing.sm),
                    )
                }
            } else {
                val codeInteraction = remember { MutableInteractionSource() }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(PwRadius.md),
                    modifier = Modifier
                        .fillMaxWidth()
                        .pressScale(codeInteraction, pressedScale = 0.98f)
                        .clip(RoundedCornerShape(PwRadius.md))
                        .clickable(
                            interactionSource = codeInteraction,
                            indication = LocalIndication.current,
                        ) {
                            copied = true
                            onCopy()
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = PwSpacing.md, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AnimatedContent(
                            targetState = Pair(revealed, item.code),
                            transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(130)) },
                            modifier = Modifier.weight(1f),
                            label = "totp_card_code_${item.id}",
                        ) { (vis, code) ->
                            val formatted = if (vis) {
                                if (code.length == 6) "${code.take(3)} ${code.drop(3)}"
                                else if (code.length == 8) "${code.take(4)} ${code.drop(4)}"
                                else code
                            } else {
                                if (item.digits == 6) "••• •••" else "•".repeat(item.digits)
                            }
                            Text(
                                text = formatted,
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontFeatureSettings = "tnum",
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = if (vis) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        IconButton(onClick = onToggleReveal, modifier = Modifier.size(34.dp)) {
                            Icon(
                                imageVector = if (revealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "显示/遮蔽验证码",
                                modifier = Modifier.size(19.dp),
                            )
                        }
                        IconButton(
                            onClick = {
                                copied = true
                                onCopy()
                            },
                            modifier = Modifier.size(34.dp),
                        ) {
                            AnimatedContent(
                                targetState = copied,
                                transitionSpec = {
                                    (fadeIn(tween(150)) + scaleIn(initialScale = 0.7f)) togetherWith fadeOut(tween(120))
                                },
                                label = "totp_copy_icon_${item.id}",
                            ) { ok ->
                                Icon(
                                    imageVector = if (ok) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = "复制验证码",
                                    tint = if (ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TempTotpPreviewContent(
    vm: PwGraphViewModel,
    onOpenCamera: () -> Unit,
    onOpenPhoto: () -> Unit,
    onSaveToVault: () -> Unit,
) {
    var copiedPreview by remember { mutableStateOf(false) }
    LaunchedEffect(copiedPreview) {
        if (copiedPreview) {
            delay(1200L)
            copiedPreview = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(PwSpacing.md),
        verticalArrangement = Arrangement.spacedBy(PwSpacing.md),
    ) {
        PwSectionCard(
            title = "免入库临时验码",
            subtitle = "仅在内存中运算，不写磁盘，锁库或清空后立即销毁",
            icon = Icons.Rounded.QrCodeScanner,
        ) {
            OutlinedTextField(
                value = vm.totpPreviewSecret,
                onValueChange = { vm.evaluateTotpPreview(it) },
                label = { Text("粘贴 Base32 密钥或 otpauth://totp/... 链接") },
                trailingIcon = if (vm.totpPreviewSecret.isNotEmpty()) {
                    {
                        IconButton(onClick = { vm.evaluateTotpPreview("") }) {
                            Icon(Icons.Rounded.Close, contentDescription = "清空")
                        }
                    }
                } else null,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm)) {
                OutlinedButton(
                    onClick = onOpenCamera,
                    shape = RoundedCornerShape(PwRadius.pill),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.CameraAlt, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("相机扫码")
                }
                OutlinedButton(
                    onClick = onOpenPhoto,
                    shape = RoundedCornerShape(PwRadius.pill),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("相册选码")
                }
            }

            AnimatedVisibility(
                visible = !vm.totpPreviewError.isNullOrEmpty(),
                enter = PwMotion.expandVerticallySmooth(),
                exit = PwMotion.shrinkVerticallySmooth(),
            ) {
                Text(
                    text = vm.totpPreviewError.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            AnimatedVisibility(
                visible = vm.totpPreviewResult != null,
                enter = PwMotion.expandVerticallySmooth(),
                exit = PwMotion.shrinkVerticallySmooth(),
            ) {
                vm.totpPreviewResult?.let { res ->
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(PwRadius.md),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(PwSpacing.md),
                            verticalArrangement = Arrangement.spacedBy(PwSpacing.sm),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(PwSpacing.md),
                            ) {
                                PwCountdownRing(
                                    remaining = res.remaining,
                                    period = res.period,
                                    size = 46.dp,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    val metaTitle = listOf(vm.totpPreviewIssuer, vm.totpPreviewLabel)
                                        .filter { it.isNotEmpty() }
                                        .joinToString(" · ")
                                    if (metaTitle.isNotEmpty()) {
                                        Text(
                                            text = metaTitle,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        )
                                    }
                                    val formatted = if (res.code.length == 6) {
                                        "${res.code.take(3)} ${res.code.drop(3)}"
                                    } else {
                                        res.code
                                    }
                                    Text(
                                        text = formatted,
                                        style = MaterialTheme.typography.headlineMedium.copy(
                                            fontFamily = FontFamily.Monospace,
                                            fontFeatureSettings = "tnum",
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                    Text(
                                        text = "${res.algorithm} · ${res.digits} 位 · 周期 ${res.period}s",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm)) {
                                OutlinedButton(
                                    onClick = {
                                        copiedPreview = true
                                        vm.copySensitiveText("临时 2FA 验证码", res.code)
                                    },
                                    shape = RoundedCornerShape(PwRadius.pill),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(
                                        if (copiedPreview) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                        null,
                                        Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (copiedPreview) "已复制" else "复制口令")
                                }
                                Button(
                                    onClick = onSaveToVault,
                                    shape = RoundedCornerShape(PwRadius.pill),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("存入密码库")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
