// 职责：实现移动端 Material You 门禁与初始化页面，支持指纹/面容一键解锁、手机独立 PIN 与主密码/助记词解锁、收拢式更多选项面板（.key 救援密钥、免解锁速记、切换库文件），以及首次启动双卡片选择 + 3 步引导建库向导。
// 设计初心：既让日常解锁聚焦于单一主动作、避免 16 框同屏与冗长说明拥堵首屏，又完整保留桌面端助记词、救援密钥与内存速记人工确认闸门。
// 数据源与口径：门禁状态与操作路由由 PwGraphViewModel 驱动，速记条目仅暂存内存队列。
// 上下游调用关系：在未解锁态由 PwGraphApp 渲染；解锁成功后以平滑缩放动画切换到主工作区。

package com.pwgraph.android.ui.gate

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pin
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.pwgraph.android.core.crypto.PasswordTools
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.PwSectionCard
import com.pwgraph.android.ui.common.PwSegmentedTabs
import com.pwgraph.android.ui.common.PwSettingItem
import com.pwgraph.android.ui.common.PwStatusChip
import com.pwgraph.android.ui.common.SensitiveSurfaceGuard
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing
import com.pwgraph.android.ui.theme.pressScale

@Composable
fun GateScreen(vm: PwGraphViewModel) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val status = vm.publicStatus

    var showQuickAddDialog by remember { mutableStateOf(false) }
    val importDbLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importColdBackup(uri)
    }
    val keyfileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.unlockWithKeyfileUri(uri)
    }

    val themeRot by animateFloatAsState(
        targetValue = if (vm.darkTheme) 180f else 0f,
        animationSpec = PwMotion.expressiveSpring(),
        label = "gate_theme_rot",
    )

    val shakeOffset = remember { Animatable(0f) }
    LaunchedEffect(vm.gateError) {
        if (!vm.gateError.isNullOrEmpty()) {
            shakeOffset.snapTo(0f)
            listOf(-14f, 12f, -8f, 5f, 0f).forEach { target ->
                shakeOffset.animateTo(target, tween(45))
            }
        }
    }

    val primaryGlow = MaterialTheme.colorScheme.primary.copy(alpha = if (vm.darkTheme) 0.16f else 0.10f)
    val secondaryGlow = MaterialTheme.colorScheme.secondary.copy(alpha = if (vm.darkTheme) 0.12f else 0.07f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // 柔和顶部氛围光晕
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primaryGlow, Color.Transparent),
                    center = Offset(size.width * 0.22f, size.height * 0.14f),
                    radius = size.width * 0.72f,
                ),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(secondaryGlow, Color.Transparent),
                    center = Offset(size.width * 0.85f, size.height * 0.30f),
                    radius = size.width * 0.58f,
                ),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PwSpacing.xl, vertical = PwSpacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 顶部：离线零知识胶囊 + 主题切换
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PwStatusChip(
                    text = "离线零知识 · 零联网",
                    icon = Icons.Rounded.Shield,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                IconButton(onClick = { vm.toggleDarkTheme() }) {
                    Icon(
                        imageVector = if (vm.darkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                        contentDescription = "切换主题",
                        modifier = Modifier.graphicsLayer { rotationZ = themeRot },
                    )
                }
            }

            Spacer(Modifier.height(PwSpacing.xl))

            // 居中品牌主视觉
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
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp),
                )
            }
            Spacer(Modifier.height(PwSpacing.md))
            Text(
                text = status.name.ifBlank { "PWlink" },
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (status.initialized) "账号 × 手机 × 邮箱全景关系图谱" else "首次启用或从电脑导入已有加密库",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            AnimatedVisibility(
                visible = status.initialized && status.hintText.isNotEmpty(),
                enter = PwMotion.expandVerticallySmooth(),
                exit = PwMotion.shrinkVerticallySmooth(),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(PwRadius.pill),
                    modifier = Modifier.padding(top = PwSpacing.sm),
                ) {
                    Text(
                        text = "提示：${status.hintText}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                }
            }

            AnimatedVisibility(
                visible = vm.pendingQueue.isNotEmpty(),
                enter = PwMotion.expandVerticallySmooth(),
                exit = PwMotion.shrinkVerticallySmooth(),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(PwRadius.md),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = PwSpacing.md),
                ) {
                    Text(
                        text = "⏳ 内存中有 ${vm.pendingQueue.size} 条待确认速记账号，解锁后需人工逐条勾选入库。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(PwSpacing.md),
                    )
                }
            }

            AnimatedVisibility(
                visible = !vm.gateError.isNullOrEmpty(),
                enter = PwMotion.expandVerticallySmooth(),
                exit = PwMotion.shrinkVerticallySmooth(),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(PwRadius.md),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = PwSpacing.md)
                        .graphicsLayer { translationX = shakeOffset.value },
                ) {
                    Text(
                        text = vm.gateError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(PwSpacing.md),
                    )
                }
            }

            Spacer(Modifier.height(PwSpacing.lg))

            if (!status.initialized) {
                InitVaultOnboarding(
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
                    onSwitchVaultFile = {
                        vm.suppressShieldForPicker()
                        importDbLauncher.launch(arrayOf("*/*"))
                    },
                    onQuickAdd = { showQuickAddDialog = true },
                    onKeyfile = {
                        vm.suppressShieldForPicker()
                        keyfileLauncher.launch(arrayOf("*/*"))
                    },
                )
            }

            AnimatedVisibility(
                visible = vm.isBusy,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(150)),
            ) {
                Row(
                    modifier = Modifier.padding(top = PwSpacing.lg),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(vm.busyMessage, style = MaterialTheme.typography.bodySmall)
                }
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
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnlockVaultCard(
    vm: PwGraphViewModel,
    onBiometric: () -> Unit,
    onSwitchVaultFile: () -> Unit,
    onQuickAdd: () -> Unit,
    onKeyfile: () -> Unit,
) {
    val status = vm.publicStatus
    val caps = vm.quickCaps
    var showCredentialForm by remember(caps.biometricEnrolledForVault) {
        mutableStateOf(!caps.biometricEnrolledForVault)
    }
    var usePinMode by remember(caps.pinEnrolledForVault) { mutableStateOf(caps.pinEnrolledForVault) }
    var useWordsMode by remember(status.pwMode) { mutableStateOf(false) }
    var passwordInput by remember { mutableStateOf("") }
    var pinInput by remember { mutableStateOf("") }
    var showPw by remember { mutableStateOf(false) }
    var showMoreSheet by remember { mutableStateOf(false) }
    SensitiveSurfaceGuard(showPw, vm)

    val wordCount = status.pwGroups.coerceIn(2, 8)
    val wordInputs = remember(wordCount) { mutableStateListOf("", "", "", "", "", "", "", "") }

    PwSectionCard {
        if (caps.biometricEnrolledForVault) {
            Button(
                onClick = onBiometric,
                shape = RoundedCornerShape(PwRadius.pill),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
            ) {
                Icon(Icons.Rounded.Fingerprint, contentDescription = null, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text("指纹 / 面容一键解锁", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            }

            TextButton(
                onClick = { showCredentialForm = !showCredentialForm },
                modifier = Modifier.align(Alignment.CenterHorizontally),
            ) {
                Text(if (showCredentialForm) "收起密码输入 ▴" else "改用 PIN / 主密码解锁 ▾")
            }
        }

        AnimatedVisibility(
            visible = showCredentialForm || !caps.biometricEnrolledForVault,
            enter = PwMotion.expandVerticallySmooth(),
            exit = PwMotion.shrinkVerticallySmooth(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(PwSpacing.md)) {
                if (caps.pinEnrolledForVault) {
                    PwSegmentedTabs(
                        options = listOf("手机 PIN", "主密码"),
                        selectedIndex = if (usePinMode) 0 else 1,
                        onSelect = { idx -> usePinMode = idx == 0 },
                    )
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
                                Icon(if (showPw) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = { vm.unlockWithDevicePin(pinInput) },
                        shape = RoundedCornerShape(PwRadius.pill),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text("PIN 解锁")
                    }
                } else {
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
                                    Icon(if (showPw) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null)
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
                        shape = RoundedCornerShape(PwRadius.pill),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text("解锁密码本")
                    }
                }
            }
        }

        // 收拢次级入口
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onQuickAdd) {
                Icon(Icons.Rounded.EditNote, null, Modifier.size(17.dp))
                Spacer(Modifier.width(4.dp))
                Text("免解锁速记")
            }
            TextButton(onClick = { showMoreSheet = true }) {
                Icon(Icons.Rounded.MoreHoriz, null, Modifier.size(17.dp))
                Spacer(Modifier.width(4.dp))
                Text("更多选项 ▾")
            }
        }
    }

    if (showMoreSheet) {
        ModalBottomSheet(onDismissRequest = { showMoreSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PwSpacing.xl, vertical = PwSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(PwSpacing.xs),
            ) {
                Text(
                    text = "更多解锁与库操作",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = PwSpacing.xs),
                )
                if (status.pwMode == "words") {
                    PwSettingItem(
                        title = if (useWordsMode) "切回单框输入完整主密码" else "按 $wordCount 组助记词输入",
                        subtitle = "切换主密码输入框形态",
                        icon = Icons.Rounded.Key,
                        onClick = {
                            useWordsMode = !useWordsMode
                            showCredentialForm = true
                            usePinMode = false
                            showMoreSheet = false
                        },
                    )
                }
                PwSettingItem(
                    title = "用 .key 救援密钥文件解锁",
                    subtitle = "支持新版 X25519（pwlink-kf-v2:）与旧版格式私钥文件",
                    icon = Icons.Rounded.FileOpen,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    onClick = {
                        showMoreSheet = false
                        onKeyfile()
                    },
                )
                PwSettingItem(
                    title = "免解锁速记一条",
                    subtitle = "仅暂存内存，解锁后需人工勾选确认才加密写入库",
                    icon = Icons.Rounded.EditNote,
                    iconTint = MaterialTheme.colorScheme.tertiary,
                    onClick = {
                        showMoreSheet = false
                        onQuickAdd()
                    },
                )
                PwSettingItem(
                    title = "导入或切换本地库文件",
                    subtitle = "从手机存储选取 .db 加密库替换本机库（会自动留快照）",
                    icon = Icons.Rounded.FileOpen,
                    onClick = {
                        showMoreSheet = false
                        onSwitchVaultFile()
                    },
                )
                Spacer(Modifier.height(PwSpacing.lg))
            }
        }
    }
}

@Composable
private fun InitVaultOnboarding(
    vm: PwGraphViewModel,
    onImportExisting: () -> Unit,
) {
    var inWizard by remember { mutableStateOf(false) }
    var step by remember { mutableIntStateOf(1) }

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
    SensitiveSurfaceGuard(showPw, vm)

    BackHandler(enabled = inWizard) {
        if (step > 1) step -= 1 else inWizard = false
    }

    AnimatedContent(
        targetState = inWizard,
        transitionSpec = {
            PwMotion.routeTransition(entering = targetState)
        },
        label = "init_onboarding_mode",
    ) { wizard ->
        if (!wizard) {
            Column(verticalArrangement = Arrangement.spacedBy(PwSpacing.md)) {
                val importInteraction = remember { MutableInteractionSource() }
                Surface(
                    shape = RoundedCornerShape(PwRadius.lg),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .pressScale(importInteraction, pressedScale = 0.98f)
                        .clip(RoundedCornerShape(PwRadius.lg))
                        .clickable(
                            interactionSource = importInteraction,
                            indication = LocalIndication.current,
                            onClick = onImportExisting,
                        ),
                ) {
                    Row(
                        modifier = Modifier.padding(PwSpacing.lg),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(PwSpacing.md),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .clip(RoundedCornerShape(PwRadius.md))
                                .background(MaterialTheme.colorScheme.primary),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FileOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            PwStatusChip(
                                text = "推荐跨端用户",
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            )
                            Text(
                                text = "导入电脑端已有密码库",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "选择从电脑导出的 vault.db 密文容器，解锁后即可绑定手机指纹并开启局域网同步",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                            )
                        }
                    }
                }

                val createInteraction = remember { MutableInteractionSource() }
                Surface(
                    shape = RoundedCornerShape(PwRadius.lg),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 1.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .pressScale(createInteraction, pressedScale = 0.98f)
                        .clip(RoundedCornerShape(PwRadius.lg))
                        .clickable(
                            interactionSource = createInteraction,
                            indication = LocalIndication.current,
                        ) {
                            step = 1
                            inWizard = true
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(PwSpacing.lg),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(PwSpacing.md),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .clip(RoundedCornerShape(PwRadius.md))
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AddCircleOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = "在手机新建零知识密码库",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "3 步快速向导设置主密码与快捷 PIN，稍后也可随时扫码与电脑合并",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        } else {
            PwSectionCard {
                // 顶部向导进度与返回
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = { if (step > 1) step -= 1 else inWizard = false },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "上一步")
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = when (step) {
                            1 -> "第 1/3 步 · 设定主密码"
                            2 -> "第 2/3 步 · 快捷 PIN 与提示词"
                            else -> "第 3/3 步 · 核对并创建"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }

                // 3 段动画进度条
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (idx in 1..3) {
                        val c by animateColorAsState(
                            targetValue = if (idx <= step) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                            animationSpec = tween(220),
                            label = "wizard_step_$idx",
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(4.dp)
                                .clip(RoundedCornerShape(PwRadius.pill))
                                .background(c),
                        )
                    }
                }

                AnimatedContent(
                    targetState = step,
                    transitionSpec = {
                        PwMotion.tabTransition(forward = targetState >= initialState)
                    },
                    label = "wizard_step_content",
                ) { currentStep ->
                    Column(verticalArrangement = Arrangement.spacedBy(PwSpacing.md)) {
                        when (currentStep) {
                            1 -> {
                                OutlinedTextField(
                                    value = vaultName,
                                    onValueChange = { vaultName = it },
                                    label = { Text("密码本名称") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                PwSegmentedTabs(
                                    options = listOf("完整主密码", "2～8 组助记词"),
                                    selectedIndex = if (pwMode == "single") 0 else 1,
                                    onSelect = { pwMode = if (it == 0) "single" else "words" },
                                )
                                if (pwMode == "single") {
                                    val eval = remember(singleMaster) { PasswordTools.evaluatePassword(singleMaster) }
                                    OutlinedTextField(
                                        value = singleMaster,
                                        onValueChange = { singleMaster = it },
                                        label = { Text("主密码（至少 8 位）") },
                                        singleLine = true,
                                        visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                                        trailingIcon = {
                                            IconButton(onClick = { showPw = !showPw }) {
                                                Icon(if (showPw) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null)
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    if (singleMaster.isNotEmpty()) {
                                        val sCol = when (eval.score) {
                                            1 -> MaterialTheme.colorScheme.error
                                            2 -> MaterialTheme.colorScheme.tertiary
                                            3 -> MaterialTheme.colorScheme.primary
                                            else -> MaterialTheme.colorScheme.secondary
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                                            for (i in 1..4) {
                                                Box(
                                                    Modifier
                                                        .weight(1f)
                                                        .height(4.dp)
                                                        .clip(RoundedCornerShape(PwRadius.pill))
                                                        .background(if (i <= eval.score) sCol else MaterialTheme.colorScheme.surfaceContainerHighest),
                                                )
                                            }
                                        }
                                    }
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
                                            Icon(Icons.Rounded.Remove, contentDescription = "减少组数")
                                        }
                                        IconButton(onClick = { if (wordCount < 8) wordCount++ }) {
                                            Icon(Icons.Rounded.Add, contentDescription = "增加组数")
                                        }
                                    }
                                    val joinedLen = (0 until wordCount).sumOf {
                                        wordParts[it].trim().codePointCount(0, wordParts[it].trim().length)
                                    }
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
                                        vm.gateError = null
                                        step = 2
                                    },
                                    shape = RoundedCornerShape(PwRadius.pill),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("下一步")
                                }
                            }

                            2 -> {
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
                                Row(horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm)) {
                                    OutlinedButton(
                                        onClick = { step = 1 },
                                        shape = RoundedCornerShape(PwRadius.pill),
                                        modifier = Modifier.weight(1f),
                                    ) { Text("上一步") }
                                    Button(
                                        onClick = {
                                            if (devicePin.trim().isNotEmpty() && devicePin.trim().length < 4) {
                                                vm.gateError = "手机端快捷 PIN 至少需要 4 位"
                                                return@Button
                                            }
                                            vm.gateError = null
                                            step = 3
                                        },
                                        shape = RoundedCornerShape(PwRadius.pill),
                                        modifier = Modifier.weight(1f),
                                    ) { Text("下一步") }
                                }
                            }

                            else -> {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    shape = RoundedCornerShape(PwRadius.md),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(PwSpacing.md),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text("密码本名称：${vaultName.trim().ifEmpty { "我的密码本" }}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            text = "主密码形态：${if (pwMode == "single") "完整主密码" else "$wordCount 组助记词拼接"}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = "快捷 PIN：${if (devicePin.trim().length >= 4) "已设置（绑定本机硬件芯片）" else "暂不设置（稍后可在设置中心开启）"}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        if (hintText.trim().isNotEmpty()) {
                                            Text(
                                                text = "公开提示词：${hintText.trim()}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm)) {
                                    OutlinedButton(
                                        onClick = { step = 2 },
                                        shape = RoundedCornerShape(PwRadius.pill),
                                        modifier = Modifier.weight(1f),
                                    ) { Text("上一步") }
                                    Button(
                                        onClick = {
                                            val master = if (pwMode == "single") {
                                                singleMaster.trim()
                                            } else {
                                                (0 until wordCount).joinToString("") { wordParts[it].trim() }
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
                                        shape = RoundedCornerShape(PwRadius.pill),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text("创建并加密初始化")
                                    }
                                }
                            }
                        }
                    }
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
