// 职责：局域网同步的整页界面——配对（扫码 / 粘贴配对码 / 手输地址 / USB 直连）、实时阶段可视化步骤条、冲突等待、SAS 6 位核对码、跨世代输密码、取消与解除配对。
// 设计初心：同步过程中用户最怕两件事：不知道现在卡在哪、以及一按返回就把过程弄坏。所以这一页把阶段写成人话一行一行往下走，取消按钮常驻，运行时屏幕常亮、本地编辑入口全部让位。
// 数据源与口径：状态全部来自 PwGraphViewModel.lanSync；本页不自己存同步状态，退出再进也一样。
// 上下游调用关系：由 PwGraphApp 在「解锁后 + 打开同步页（SecondaryRoute.SYNC）」时渲染；扫码复用 platform/QrCodeScanner。

package com.pwgraph.android.ui.sync

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pwgraph.android.ui.PwGraphViewModel
import com.pwgraph.android.ui.common.ConfirmAlertDialog
import com.pwgraph.android.ui.common.PwSectionCard
import com.pwgraph.android.ui.common.PwStatusChip
import com.pwgraph.android.ui.common.PwTopBar
import com.pwgraph.android.ui.common.QrCameraDialog
import com.pwgraph.android.ui.common.SensitiveSurfaceGuard
import com.pwgraph.android.ui.common.rememberCameraPermissionAction
import com.pwgraph.android.ui.theme.PwMotion
import com.pwgraph.android.ui.theme.PwRadius
import com.pwgraph.android.ui.theme.PwSpacing

private val STAGE_LABELS = linkedMapOf(
    "connecting" to "连接电脑",
    "pairing" to "配对",
    "handshake" to "验证解锁状态",
    "upload" to "上传本机变更",
    "waiting_conflicts" to "等你在电脑上裁决冲突",
    "waiting_decision" to "等你在电脑上选定",
    "download" to "下载合并结果",
    "apply" to "校验并落盘",
    "ack" to "回执给电脑",
    "done" to "完成",
)

private val SYNC_STEP_KEYS = listOf("connecting", "handshake", "upload", "download", "apply", "done")

@Composable
fun SyncScreen(vm: PwGraphViewModel, onClose: () -> Unit) {
    val st = vm.lanSync
    var showManual by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var confirmUnpair by remember { mutableStateOf(false) }
    var showPasteCode by remember { mutableStateOf(false) }
    val context = LocalContext.current

    LaunchedEffect(Unit) { vm.refreshSyncInfo() }

    SensitiveSurfaceGuard(st.sas.length == 6 || vm.syncPasswordPrompt != null, vm)
    val openSyncScanner = rememberCameraPermissionAction(
        vm = vm,
        deniedMessage = "未授予相机权限，请改用「粘贴配对码」或手动输入地址",
    ) { showScanner = true }

    DisposableEffect(st.running) {
        val window = (context as? android.app.Activity)?.window
        if (st.running) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    BackHandler {
        if (st.running) vm.cancelLanSync()
        onClose()
    }

    val spinAngle = if (st.running) {
        val inf = rememberInfiniteTransition(label = "sync_screen_spin")
        val a by inf.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(1100, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "sync_screen_spin_deg",
        )
        a
    } else {
        0f
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        PwTopBar(
            title = "电脑 ↔ 手机 同步",
            subtitle = if (st.paired) "已配对 · 局域网端到端加密" else "扫码一次完成配对",
            onBack = {
                if (st.running) vm.cancelLanSync()
                onClose()
            },
            actions = {
                if (st.paired) {
                    PwStatusChip(
                        text = "已配对",
                        dotColor = MaterialTheme.colorScheme.secondary,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Spacer(Modifier.width(PwSpacing.sm))
                }
            },
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(PwSpacing.md),
            verticalArrangement = Arrangement.spacedBy(PwSpacing.md),
        ) {
            // ---- 状态卡 ----
            PwSectionCard(
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (st.running) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Sync,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .size(22.dp)
                                    .graphicsLayer { rotationZ = spinAngle },
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(
                                    if (st.paired) MaterialTheme.colorScheme.secondaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (st.paired) Icons.Rounded.CheckCircle else Icons.Rounded.LinkOff,
                                contentDescription = null,
                                tint = if (st.paired) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(PwSpacing.md))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = when {
                                st.running -> STAGE_LABELS[st.stage] ?: "同步中"
                                st.stage == "done" -> "同步完成"
                                st.stage == "error" -> "没成功"
                                st.paired -> "已配对"
                                else -> "还没配对电脑"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = st.error ?: st.stageDetail.ifEmpty {
                                if (st.paired) "上次地址：${st.endpoint.ifEmpty { "未知" }}" else "扫一次电脑上的配对二维码即可"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (st.error != null) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // 同步阶段可视步骤条
                AnimatedVisibility(
                    visible = st.running || st.stage == "done",
                    enter = PwMotion.expandVerticallySmooth(),
                    exit = PwMotion.shrinkVerticallySmooth(),
                ) {
                    val activeIdx = SYNC_STEP_KEYS.indexOf(
                        when (st.stage) {
                            "pairing" -> "connecting"
                            "waiting_conflicts", "waiting_decision" -> "upload"
                            "ack" -> "apply"
                            else -> st.stage
                        },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        SYNC_STEP_KEYS.forEachIndexed { idx, _ ->
                            val reached = activeIdx >= idx
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(PwRadius.pill))
                                    .background(
                                        if (reached) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.surfaceContainerHighest,
                                    )
                                    .padding(vertical = 3.dp),
                            )
                        }
                    }
                }

                if (st.coldRestorePending) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(PwRadius.sm),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "这份库来自冷备导入：下次同步会做一次全量对照（不会漏也不会多删），配对关系保留。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(PwSpacing.sm),
                        )
                    }
                }
            }

            // ---- SAS 核对 ----
            AnimatedVisibility(
                visible = st.sas.length == 6,
                enter = PwMotion.expandVerticallySmooth(),
                exit = PwMotion.shrinkVerticallySmooth(),
            ) {
                PwSectionCard(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
                ) {
                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("两边数字必须一样", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                        Text(
                            text = st.sas.chunked(3).joinToString("  "),
                            fontSize = 40.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 4.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(st.pcSummary, style = MaterialTheme.typography.bodySmall)
                        Text(
                            "不一样就立刻取消——那说明中间有人在冒充。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            // ---- 首次配对 ----
            if (!st.paired) {
                PwSectionCard(
                    title = "配对电脑",
                    subtitle = "电脑上打开「设置与数据中心 → 设备同步」点「开始配对」，核对 6 位数字后由电脑端允许",
                    icon = Icons.Rounded.QrCodeScanner,
                ) {
                    Button(
                        onClick = openSyncScanner,
                        shape = RoundedCornerShape(PwRadius.pill),
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !st.running,
                    ) {
                        Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("扫电脑屏幕上的二维码")
                    }
                    OutlinedButton(
                        onClick = { showPasteCode = true },
                        shape = RoundedCornerShape(PwRadius.pill),
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !st.running,
                    ) { Text("粘贴配对码（相机扫不出时用）") }
                }
            }

            // ---- 常规同步 ----
            if (st.paired) {
                PwSectionCard(
                    title = "开始同步",
                    subtitle = "双端都解锁才允许同步；两边都有修改时，冲突会在电脑端逐条裁决",
                    icon = Icons.Rounded.Sync,
                ) {
                    Button(
                        onClick = { vm.startLanSync() },
                        shape = RoundedCornerShape(PwRadius.pill),
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !st.running,
                    ) {
                        if (st.running) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(17.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Icon(Icons.Rounded.Sync, null, Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(if (st.running) "正在同步…" else "开始同步（自动找电脑）")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(PwSpacing.sm), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { showManual = true },
                            shape = RoundedCornerShape(PwRadius.pill),
                            modifier = Modifier.weight(1f),
                            enabled = !st.running,
                        ) { Text("输地址") }
                        OutlinedButton(
                            onClick = { vm.startLanSync(usbMode = true, useMdns = false) },
                            shape = RoundedCornerShape(PwRadius.pill),
                            modifier = Modifier.weight(1f),
                            enabled = !st.running,
                        ) {
                            Icon(Icons.Rounded.Usb, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("USB 直连")
                        }
                    }
                    Text(
                        "USB 直连：先在电脑执行 adb reverse tcp:47821 tcp:47821，再点此按钮（走 127.0.0.1:47821）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                AnimatedVisibility(
                    visible = st.running,
                    enter = PwMotion.expandVerticallySmooth(),
                    exit = PwMotion.shrinkVerticallySmooth(),
                ) {
                    OutlinedButton(
                        onClick = { vm.cancelLanSync() },
                        shape = RoundedCornerShape(PwRadius.pill),
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text("取消本次同步") }
                }

                OutlinedButton(
                    onClick = openSyncScanner,
                    shape = RoundedCornerShape(PwRadius.pill),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !st.running,
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("扫电脑上的重连二维码")
                }

                TextButton(onClick = { confirmUnpair = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("解除配对", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    if (showManual) {
        var host by remember { mutableStateOf("") }
        var port by remember { mutableStateOf("47821") }
        AlertDialog(
            onDismissRequest = { showManual = false },
            title = { Text("手动填写电脑地址") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(host, { host = it }, label = { Text("IP，例如 192.168.3.38") }, singleLine = true)
                    OutlinedTextField(port, { port = it }, label = { Text("端口，默认 47821") }, singleLine = true)
                    Text(
                        "配对时只认二维码里的证书指纹；这里填的地址只用于「已经配对过、但要重新找准方向」。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val p = port.trim().toIntOrNull() ?: 0
                        showManual = false
                        if (host.isNotBlank() && p > 0) vm.startLanSync(host, p, useMdns = false)
                    },
                ) { Text("连接") }
            },
            dismissButton = { TextButton(onClick = { showManual = false }) { Text("取消") } },
        )
    }

    if (showPasteCode) {
        var code by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPasteCode = false },
            title = { Text("粘贴电脑上的配对码") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "把电脑同步面板里那串以 { 开头的文本原样粘进来，效果与扫码完全一样（同样会核对 6 位数字）。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        code, { code = it },
                        label = { Text("配对码") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showPasteCode = false
                        vm.pairWithQrText(code.trim())
                    },
                    enabled = code.trim().startsWith("{"),
                ) { Text("开始配对") }
            },
            dismissButton = { TextButton(onClick = { showPasteCode = false }) { Text("取消") } },
        )
    }

    if (confirmUnpair) {
        ConfirmAlertDialog(
            title = "解除配对？",
            message = "解除后这台手机再也连不上这台电脑，要重新扫码配对。密码库与本机数据不受影响。",
            confirmText = "解除配对",
            onDismiss = { confirmUnpair = false },
            onConfirm = { confirmUnpair = false; vm.unpair() },
        )
    }

    vm.syncPasswordPrompt?.let { prompt ->
        var pw by remember(prompt) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { vm.submitSyncPassword(null) },
            title = { Text("电脑换了主密码") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "电脑端的主密码比手机新，需要在这台手机上输入一次电脑的主密码，才能用新的钥匙打开下发的库。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        pw, { pw = it },
                        label = { Text("电脑当前主密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    Text(
                        "输入框内容不写盘、不进日志；取消则本次同步中止，手机本地不会有任何改动。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(onClick = { vm.submitSyncPassword(pw) }, enabled = pw.isNotEmpty()) { Text("用它继续") }
            },
            dismissButton = { TextButton(onClick = { vm.submitSyncPassword(null) }) { Text("取消") } },
        )
    }

    if (showScanner) {
        QrCameraDialog(
            title = "扫电脑上的配对二维码",
            validate = { raw -> raw.trimStart().startsWith("{") },
            invalidHint = "这不是电脑端同步配对二维码",
            fallbackHint = "相机不可用，请改用手动输入 IP 与端口",
            onScanned = { text ->
                showScanner = false
                vm.pairWithQrText(text)
            },
            onDismiss = { showScanner = false },
        )
    }
}
