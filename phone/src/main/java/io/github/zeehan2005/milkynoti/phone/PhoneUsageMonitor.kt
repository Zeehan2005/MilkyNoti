package io.github.zeehan2005.milkynoti.phone

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager

/**
 * 手机是否正被用户使用：屏幕点亮且已解锁。
 * 只在通知到达时评估一次，无需常驻广播；锁屏界面亮着不算使用。
 */
object PhoneUsageMonitor {
    fun isInUse(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java) ?: return false
        if (!power.isInteractive) return false
        val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return true
        return !keyguard.isKeyguardLocked
    }
}
