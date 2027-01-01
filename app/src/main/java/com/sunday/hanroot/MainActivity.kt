package com.sunday.hanroot

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.sunday.hanroot.ui.HanRootApp
import com.sunday.hanroot.ui.HanRootController

/**
 * 主界面 Activity：
 * 保持继承 AppCompatActivity 以兼容 AppCompatDelegate 多语言切换，
 * 界面由基于 Miuix 0.9.5-rc08 液态玻璃的 Jetpack Compose 容器 [HanRootApp] 全量驱动。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var controller: HanRootController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        controller = HanRootController(this)
        controller.initialize()

        setContent {
            HanRootApp(controller = controller)
        }
    }

    override fun onResume() {
        super.onResume()
        controller.onResume()
    }

    override fun onPause() {
        super.onPause()
        controller.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        controller.onConfigurationChanged()
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.onDestroy()
    }
}
