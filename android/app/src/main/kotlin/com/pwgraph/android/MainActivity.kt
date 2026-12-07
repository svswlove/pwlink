// 职责：pwgraph Android 主 Activity 入口，继承 FragmentActivity 以承载 BiometricPrompt，并统筹 FLAG_SECURE 防截屏动态管控与前后台防窥生命周期。
// 设计初心：确保密码本界面默认开启系统防截屏与多任务缩略图遮挡，同时在解锁态切换隐私设置时实时生效。
// 数据源与口径：挂载 PwGraphViewModel 与 PwGraphApp Compose 根视图。
// 上下游调用关系：AndroidManifest.xml 声明的唯一 LAUNCHER Activity。

package com.pwgraph.android

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import com.pwgraph.android.ui.PwGraphApp
import com.pwgraph.android.ui.PwGraphViewModel

class MainActivity : FragmentActivity() {
    private val viewModel: PwGraphViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyFlagSecure(viewModel.flagSecureEnabled)

        setContent {
            val flagSecure = viewModel.flagSecureEnabled
            // 敏感界面（密码/身份明文、新主密码输入、6 位核对码）不受用户关掉总开关的影响
            val sensitiveActive = viewModel.sensitiveSurfaceCount > 0 ||
                viewModel.revealedAccountIds.isNotEmpty() ||
                viewModel.revealedIdentityIds.isNotEmpty()
            val darkTheme = viewModel.darkTheme
            LaunchedEffect(flagSecure, sensitiveActive) {
                applyFlagSecure(flagSecure || sensitiveActive)
            }
            // 状态栏/导航栏图标随主题反色：浅色主题画深色图标，深色主题画浅色图标，
            // 避免白底上看不见状态栏（targetSdk 35 起强制 edge-to-edge，不手动设就会错配）
            LaunchedEffect(darkTheme) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
            PwGraphApp(vm = viewModel)
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppForeground()
    }

    override fun onPause() {
        viewModel.onAppBackground()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            viewModel.onWindowFocused()
        }
    }

    private fun applyFlagSecure(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
