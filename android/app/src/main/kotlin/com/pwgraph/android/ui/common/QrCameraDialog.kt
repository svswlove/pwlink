// 职责：一个可复用的「相机扫码」弹窗（CameraX 预览 + ZXing 连续识别），给 2FA 密钥导入等场景共用。
// 设计初心：同一个扫码动作在工具页和账号编辑页曾经是两套实现——工具页能开相机，账号编辑页只给了相册选图，
//           用户点扫码图标却跳去相册。抽成公共组件，让「扫码」在任何入口都是真的开相机。
// 数据源与口径：帧解码走 platform/QrCodeScanner.decodeCameraImageProxy；识别结果的合法性由调用方用 validate 判定。
// 上下游调用关系：被 ui/tools/ToolsAndSettingsScreen（2FA 验码页）与 ui/vault/VaultScreen（账号编辑页）调用。

package com.pwgraph.android.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.pwgraph.android.platform.QrCodeScanner
import java.util.concurrent.Executors

/**
 * 相机扫码弹窗。
 *
 * @param title 弹窗标题，用它说清「在扫什么」。
 * @param validate 判定识别内容是否可用；返回 false 时保持扫码状态并提示 [invalidHint]，不关弹窗。
 * @param invalidHint 识别到内容但判定不通过时的提示语。
 * @param fallbackHint 相机初始化失败时的提示语；不同入口旁边的替代手段不同，所以由调用方给。
 * @param onScanned 判定通过后回调原文（调用方负责后续解析）。
 */
@Composable
fun QrCameraDialog(
    title: String,
    validate: (String) -> Boolean,
    invalidHint: String,
    onScanned: (String) -> Unit,
    onDismiss: () -> Unit,
    fallbackHint: String = "相机不可用（这台设备可能没有后置摄像头），请改用「相册选码」或手动输入",
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    var handled by remember { mutableStateOf(false) }
    var camError by remember { mutableStateOf<String?>(null) }
    var scanHint by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose { executor.shutdown() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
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
                                            if (validate(text)) {
                                                handled = true
                                                ContextCompat.getMainExecutor(ctx).execute { onScanned(text) }
                                            } else {
                                                ContextCompat.getMainExecutor(ctx).execute { scanHint = invalidHint }
                                            }
                                        }
                                    }
                                    imageProxy.close()
                                }
                                provider.unbindAll()
                                provider.bindToLifecycle(
                                    lifecycleOwner,
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    preview,
                                    analysis,
                                )
                            } catch (_: Exception) {
                                // 无后置相机 / 相机被占用 / 初始化失败：提示改用其它方式，不让主线程崩
                                camError = fallbackHint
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
                // 扫到了但不是要的东西：相机继续工作，只在底部提示，不遮住预览
                scanHint?.let { msg ->
                    Box(
                        modifier = Modifier.fillMaxSize().padding(bottom = 8.dp),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Text(
                            msg,
                            color = Color.White,
                            modifier = Modifier
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
