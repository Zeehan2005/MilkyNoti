package io.github.zeehan2005.milkynoti.wear

import android.content.Context
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import io.github.zeehan2005.milkynoti.protocol.AlertProfile

class AlertPlayer(private val context: Context) {

    private val vibrator: Vibrator? = context.getSystemService(Vibrator::class.java)
    private var ringtone: Ringtone? = null

    fun play(profile: AlertProfile) {
        // 每次新提醒都从干净状态开始，避免上一次的震动/铃声残留。
        stop()
        if (profile.pattern.isNotEmpty()) {
            // VibrationEffect 的 repeat 是「从哪个下标开始循环」，-1 才是不循环。
            // 因此把业务语义的「额外重复次数」展开成一段有限波形，只有 -1 才真正循环。
            val timings = if (profile.repeat > 0) {
                LongArray(profile.pattern.size * (profile.repeat + 1)) { i ->
                    profile.pattern[i % profile.pattern.size]
                }
            } else {
                profile.pattern.toLongArray()
            }
            val vibrationRepeat = if (profile.repeat < 0) 0 else -1
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(VibrationEffect.createWaveform(timings, vibrationRepeat))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(timings, vibrationRepeat)
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "vibrate denied: ${e.message}")
            } catch (e: RuntimeException) {
                Log.w(TAG, "vibrate failed: ${e.message}")
            }
        }
        if (profile.sound != null) {
            try {
                ringtone = RingtoneManager.getRingtone(context, Settings.System.DEFAULT_NOTIFICATION_URI)
                // 只有持续型提醒（来电/闹钟）才循环，普通通知响一次即止。
                // setLooping 需要 API 28，更低版本无法循环铃声，仅响一次。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ringtone?.isLooping = profile.repeat < 0
                }
                ringtone?.play()
            } catch (e: SecurityException) {
                Log.w(TAG, "ringtone denied: ${e.message}")
            } catch (e: RuntimeException) {
                Log.w(TAG, "ringtone failed: ${e.message}")
            }
        }
    }

    fun stop() {
        vibrator?.cancel()
        stopSound()
    }

    private fun stopSound() {
        runCatching { ringtone?.stop() }
        ringtone = null
    }

    private companion object {
        const val TAG = "AlertPlayer"
    }
}
