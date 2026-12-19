package com.xisohi.car.voiceassistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.xisohi.car.voiceassistant.core.VoiceAssistantService
import com.xisohi.car.voiceassistant.download.ModelManager

/**
 * 桌面图标入口（透明、无界面）。
 *
 * 目的：日常点图标只是想"把悬浮球叫出来"，不需要每次看整页设置。
 *
 * 判定顺序：
 *  1. 服务已在运行 → 不重复启动，提示一句就退出；
 *  2. 启动服务的前置条件缺任何一项（离线模型 / 悬浮窗权限 / 麦克风 / Android 13+ 通知权限）
 *     → 转 MainActivity，由它负责弹权限、拉起悬浮窗授权页、提示下载模型；
 *  3. 全部齐备 → 直接起服务后退出，屏幕上只剩悬浮球。
 *
 * 设置页入口：长按悬浮球 800ms（FloatViewService），或点常驻通知（VoiceAssistantService）。
 * 注意：manifest 里必须挂透明主题，否则本页会闪一下黑底/白底。
 */
class QuickStartActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ① 已经在跑：不重复启动，给一句提示就退
        if (VoiceAssistantService.isRunning) {
            Toast.makeText(this, getString(R.string.toast_running_in_background), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // ② 前置条件不齐：交给设置页处理（权限弹窗、悬浮窗授权、模型下载都在那边）
        if (!isReadyToStart()) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        // ③ 静默起服务，悬浮球由 VoiceAssistantService.onCreate 拉起
        try {
            VoiceAssistantService.start(this)
        } catch (e: Exception) {
            // Android 12+ 后台启动限制等情况：退回设置页，让用户手动点启动按钮
            Toast.makeText(this, "启动失败：${e.message}，请在设置页手动启动", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    /**
     * 与 MainActivity 里"启动服务"按钮的校验保持一致：
     * 模型就绪 + 悬浮窗权限 + 麦克风 +（Android 13+）通知权限。
     * 任何一项缺失都回设置页，绝不在这里起一个录不了音或看不见球的服务。
     */
    private fun isReadyToStart(): Boolean {
        if (!ModelManager.isModelReady(this)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return false
        val required = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) required.add(Manifest.permission.POST_NOTIFICATIONS)
        return required.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }
}
