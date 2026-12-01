package io.github.zeehan2005.milkynoti.phone

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import io.github.zeehan2005.milkynoti.phone.ui.MainActivity

class PhoneApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannel(this)
        NotificationHelper.createTestChannel(this)
    }
}

object NotificationHelper {
    const val CHANNEL_ID = "MilkyNoti_foreground"
    const val TEST_CHANNEL_ID = "MilkyNoti_test"
    const val TEST_TAG = "MilkyNoti_test"
    const val TEST_NOTIFICATION_ID = 2002

    fun createChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.bridge_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = context.getString(R.string.bridge_channel_desc) }
        manager.createNotificationChannel(channel)
    }

    /** 测试通知走的是普通系统通知渠道，因此会被通知监听器照常捕获并镜像。 */
    fun createTestChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(TEST_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            TEST_CHANNEL_ID,
            "测试通知",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "用于验证手机通知自动镜像到手表"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 200, 100, 200)
        }
        manager.createNotificationChannel(channel)
    }

    fun canPostNotifications(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * 发出一条真实系统通知。镜像不是这里手工构造消息，而是由
     * NotificationCaptureService 捕获后按系统通知设置决定是否转发。
     */
    fun sendTestNotification(context: Context): Boolean {
        if (!canPostNotifications(context)) return false
        createTestChannel(context)
        val open = Intent(context, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            context,
            0,
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, TEST_CHANNEL_ID)
            .setContentTitle(context.getString(R.string.app_name) + " 测试")
            .setContentText("这条通知应当被自动镜像到手表，清除后手表同步移除。")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(TEST_TAG, TEST_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w("NotificationHelper", "notify denied: ${e.message}")
            return false
        }
        return true
    }

    fun cancelTestNotification(context: Context) {
        NotificationManagerCompat.from(context).cancel(TEST_TAG, TEST_NOTIFICATION_ID)
    }
}
