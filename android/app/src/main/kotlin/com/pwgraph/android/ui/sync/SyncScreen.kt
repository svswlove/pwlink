// 职责：局域网同步的整页界面——配对（扫码 / 手输地址）、实时阶段、冲突等待、跨世代输密码、取消、解除配对。
// 设计初心：同步过程中用户最怕两件事：不知道现在卡在哪、以及一按返回就把过程弄坏。所以这一页
//         把阶段写成人话一行一行往下走，取消按钮常驻，运行时屏幕常亮、本地编辑入口全部让位。
//数据源与口径：状态全部来自 PwGraphViewModel.lanSync；本页不自己存同步状态，退出再进也一样。
// 上下游调用关系：由 PwGraphApp 在「解锁后 + 打开同步页」时渲染；扫码复用 platform/QrCodeScanner。

package com.pwgraph.android.ui.sync

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.pwgraph.android.platform.QrCodeScanner
import com.pwgraph.android.ui.PwGraphViewModel
import java.util.concurrent.Executors

/** 阶段代号 → 人话。顺序即进度顺序，页面据此画步骤条。 */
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

@Composable
fun SyncScreen(vm: PwGraphViewModel, onClose: () -> Unit) {
    val st = vm.lanSync
    var showManual by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var confirmUnpair by remember { mutableStateOf(false) }
    var showPasteCode by remember { mutableStateOf(false) }
    val context = LocalContext.current

    LaunchedEffect(Unit) { vm.refreshSyncInfo() }

    // 6 位核对码与「输入电脑主密码」弹窗都属于敏感界面：即使主人关掉防截屏总开关，
    // 这两处也强制 FLAG_SECURE（系统截屏与多任务缩略图都拿不到明文）
    val sensitiveVisible = st.sas.length == 6 || vm.syncPasswordPrompt != null
    DisposableEffect(sensitiveVisible) {
        if (sensitiveVisible) vm.beginSensitiveSurface()
        onDispose { if (sensitiveVisible) vm.endSensitiveSurface() }
    }

    // 同步进行中屏幕常亮：读到一半黑屏会把连接一起弄断
    DisposableEffect(st.running) {
        val window = (context as? android.app.Activity)?.window
        if (st.running) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    BackHandler {
        if (st.running) vm.cancelLanSync()
        onClose()
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = {
                if (st.running) vm.cancelLanSync()
                onClose()
            }) { Icon(Icons.Default.ArrowBack, contentDescription = "返回") }
            Text("电脑 ↔ 手机 同步", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }

        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- 状态卡 ----
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (st.running) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                        } else {
                            Icon(
                                if (st.paired) Icons.Default.CheckCircle else Icons.Default.LinkOff,
                                null, Modifier.size(18.dp),
                                tint = if (st.paired) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(10.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                when {
                                    st.running -> STAGE_LABELS[st.stage] ?: "同步中"
                                    st.stage == "done" -> "同步完成"
                                    st.stage == "error" -> "没成功"
                                    st.paired -> "已配对"
                                    else -> "还没配对电脑"
                                },
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                st.error ?: st.stageDetail.ifEmpty {
                                    if (st.paired) "上次地址：${st.endpoint.ifEmpty { "未知" }}" else "扫一次电脑上的配对二维码即可"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (st.error != null) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (st.coldRestorePending) {
                        Text(
                            "这份库来自冷备导入：下次同步会做一次全量对照（不会漏也不会多删），配对关系保留。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
            }

            // ---- 首次配对 ----
            if (!st.paired) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("配对电脑", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            "电脑上打开「同步」面板点「开始配对」，屏幕上会出现二维码。两边核对同一串 6 位数字后，由电脑端点允许。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = { showScanner = true },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !st.running,
                        ) {
                            Icon(Icons.Default.QrCodeScanner, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("扫电脑屏幕上的二维码")
                        }
                        OutlinedButton(
                            onClick = { showPasteCode = true },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !st.running,
                        ) { Text("粘贴配对码（相机扫不出时用）") }
                    }
                }
            }

            // ---- SAS 核对 ----
            if (st.sas.length == 6) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Column(
                        Modifier.padding(18.dp).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("两边数字必须一样", style = MaterialTheme.typography.labelMedium)
                        Text(
                            st.sas.chunked(3).joinToString("  "),
                            fontSize = 40.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 4.sp,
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

            // ---- 常规同步 ----
            if (st.paired) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("开始同步", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            "双端都解锁着才允许同步；期间两边都在改也没关系，冲突会在电脑上让你一条条挑。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = { vm.startLanSync() },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !st.running,
                        ) {
                            Icon(Icons.Default.Sync, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("开始同步（自动找电脑）")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { showManual = true },
                                modifier = Modifier.weight(1f),
                                enabled = !st.running,
                            ) { Text("输地址") }
                            OutlinedButton(
                                onClick = { vm.startLanSync(usbMode = true, useMdns = false) },
                                modifier = Modifier.weight(1f),
                                enabled = !st.running,
                            ) {
                                Icon(Icons.Default.Usb, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("USB 直连")
                            }
                        }
                        Text(
                            "USB 直连：先在电脑上执行 adb reverse tcp:47821 tcp:47821，再点这个按钮（走 127.0.0.1:47821）。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (st.running) {
                    OutlinedButton(
                        onClick = { vm.cancelLanSync() },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text("取消本次同步") }
                }

                OutlinedButton(
                    onClick = { showScanner = true },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !st.running,
                ) {
                    Icon(Icons.Default.QrCodeScanner, null, Modifier.size(18.dp))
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
        AlertDialog(
            onDismissRequest = { confirmUnpair = false },
            title = { Text("解除配对？") },
            text = { Text("解除后这台手机再也连不上这台电脑，要重新扫码配对。密码库与本机数据不受影响。") },
            confirmButton = {
                Button(
                    onClick = { confirmUnpair = false; vm.unpair() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("解除配对") }
            },
            dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text("取消") } },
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
        SyncQrScannerDialog(
            onDismiss = { showScanner = false },
            onScanned = { text ->
                showScanner = false
                vm.pairWithQrText(text)
            },
        )
    }
}

/** 只认配对码：扫到别的二维码（比如 2FA）就继续扫，不误配。 */
@Composable
private fun SyncQrScannerDialog(onDismiss: () -> Unit, onScanned: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    var handled by remember { mutableStateOf(false) }
    var camError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) { onDispose { executor.shutdown() } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("扫电脑上的配对二维码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.fillMaxWidth().height(280.dp).clip(RoundedCornerShape(12.dp))) {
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
                                            if (!text.isNullOrBlank() && text.trimStart().startsWith("{")) {
                                                handled = true
                                                ContextCompat.getMainExecutor(ctx).execute { onScanned(text) }
                                            }
                                        }
                                        imageProxy.close()
                                    }
                                    provider.unbindAll()
                                    provider.bindToLifecycle(
                                        lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis,
                                    )
                                } catch (_: Exception) {
                                    camError = "相机不可用，请改用手动输入 IP 与端口"
                                }
                            }, ContextCompat.getMainExecutor(ctx))
                            previewView
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    camError?.let { msg ->
                        Box(
                            Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)),
                            contentAlignment = Alignment.Center,
                        ) { Text(msg, color = Color.White, modifier = Modifier.padding(24.dp)) }
                    }
                }
                Text(
                    "把电脑屏幕上的码对准取景框即可；扫不出来就关掉这里，改用手动输入地址。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
