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
            LaunchedEffect(flagSecure) {
                applyFlagSecure(flagSecure)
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

    private fun applyFlagSecure(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}
