package io.github.zeehan2005.milkynoti.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.provider.Settings
import android.util.Log
import io.github.zeehan2005.milkynoti.protocol.BridgeMessage
import io.github.zeehan2005.milkynoti.wear.ui.WearMainActivity

/**
 * 把手机侧镜像过来的通知真正发布到手表系统通知栏，
 * 用户可以在手表通知中心看到、点开、划掉它。
 *
 * 系统通知渠道按手机通知渠道的「响铃 / 震动」组合分组。
 * 这样通知中心里的镜像通知本身就会遵循同一套提醒策略，也不需要额外再播放一次。
 */
class MirroredNotifications(private val context: Context) {

    private val manager: NotificationManager? =
        context.getSystemService(NotificationManager::class.java)
    private val posted = mutableMapOf<String, Int>()
    private var channelsEnsured = false

    fun ensureChannels() {
        val manager = manager ?: return
        if (channelsEnsured) return

        listOf(
            channel(
                id = CHANNEL_SOUND_VIBRATION,
                name = R.string.wear_mirrored_channel_sound_vibration,
                sound = true,
                vibration = true,
            ),
            channel(
                id = CHANNEL_SOUND,
                name = R.string.wear_mirrored_channel_sound,
                sound = true,
                vibration = false,
            ),
            channel(
                id = CHANNEL_VIBRATION,
                name = R.string.wear_mirrored_channel_vibration,
                sound = false,
                vibration = true,
            ),
            channel(
                id = CHANNEL_SILENT,
                name = R.string.wear_mirrored_channel_silent,
                sound = false,
                vibration = false,
                importance = NotificationManager.IMPORTANCE_LOW,
            ),
        ).forEach(manager::createNotificationChannel)
        channelsEnsured = true
    }

    private fun channel(
        id: String,
        name: Int,
        sound: Boolean,
        vibration: Boolean,
        importance: Int = NotificationManager.IMPORTANCE_HIGH,
    ): NotificationChannel = NotificationChannel(
        id,
        context.getString(name),
        importance,
    ).apply {
        description = context.getString(R.string.wear_mirrored_channel_desc)
        enableLights(false)
        if (sound) {
            setSound(Settings.System.DEFAULT_NOTIFICATION_URI, Notification.AUDIO_ATTRIBUTES_DEFAULT)
        } else {
            setSound(null, null)
        }
        enableVibration(vibration)
        if (vibration) {
            vibrationPattern = DEFAULT_VIBRATION_PATTERN
        }
    }

    fun post(item: NotifItem, silent: Boolean = false) {
        val manager = manager ?: return
        ensureChannels()
        val id = idFor(item.key)
        val channelId = if (silent) CHANNEL_SILENT else channelFor(item)
        val openIntent = Intent(context, WearMainActivity::class.java)
            .putExtra(EXTRA_KEY, item.key)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(
            context,
            id,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val deleteIntent = PendingIntent.getBroadcast(
            context,
            id,
            Intent(ACTION_DISMISS).setPackage(context.packageName).putExtra(EXTRA_KEY, item.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(item.title.ifBlank { item.app })
            .setContentText(item.text.ifBlank { item.app })
            .setSubText(item.app)
            .setWhen(item.postedAt)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open)
            .setDeleteIntent(deleteIntent)
            .setOngoing(false)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                    context.getString(R.string.wear_action_dismiss),
                    deleteIntent,
                ).build(),
            )
            .build()
        runCatching { manager.notify(id, notification) }
            .onFailure { Log.w(TAG, "post notification failed: ${it.message}") }
        posted[item.key] = id
    }

    fun remove(key: String) {
        val id = posted.remove(key) ?: idFor(key)
        runCatching { manager?.cancel(id) }
    }

    fun clear() {
        posted.values.distinct().forEach { runCatching { manager?.cancel(it) } }
        posted.clear()
    }

    companion object {
        private const val TAG = "MirroredNotifications"
        private const val CHANNEL_SOUND_VIBRATION = "phone_mirrored_sound_vibration_v2"
        private const val CHANNEL_SOUND = "phone_mirrored_sound_v2"
        private const val CHANNEL_VIBRATION = "phone_mirrored_vibration_v2"
        private const val CHANNEL_SILENT = "phone_mirrored_silent_v2"
        private val DEFAULT_VIBRATION_PATTERN = longArrayOf(0, 200, 100, 200)
        const val ACTION_DISMISS = "io.github.zeehan2005.milkynoti.wear.action.DISMISS"
        const val EXTRA_KEY = "io.github.zeehan2005.milkynoti.wear.extra.KEY"

        private fun channelFor(item: NotifItem): String = when {
            item.alert.sound != null && item.alert.pattern.isNotEmpty() -> CHANNEL_SOUND_VIBRATION
            item.alert.sound != null -> CHANNEL_SOUND
            item.alert.pattern.isNotEmpty() -> CHANNEL_VIBRATION
            else -> CHANNEL_SILENT
        }

        fun idFor(key: String): Int = (key.hashCode() and 0x7FFFFFFF).coerceAtLeast(1)
    }
}

/** 手表通知栏上的「清除」或左滑删除，都会把取消动作回传给手机。 */
class WatchActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MirroredNotifications.ACTION_DISMISS) return
        val key = intent.getStringExtra(MirroredNotifications.EXTRA_KEY) ?: return
        Log.d("WatchActionReceiver", "dismiss key=$key")
        WearBus.emit(BridgeMessage.Dismiss(key))
        MirroredNotifications(context).remove(key)
    }
}
