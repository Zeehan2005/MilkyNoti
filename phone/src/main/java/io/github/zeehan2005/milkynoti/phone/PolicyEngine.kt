package io.github.zeehan2005.milkynoti.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.StatusBarNotification
import io.github.zeehan2005.milkynoti.protocol.AlertProfile
import io.github.zeehan2005.milkynoti.protocol.NotifAction

/**
 * 转发策略完全追随手机的系统通知设置，等价于 Wear OS 的系统桥接行为：
 * - 用户在系统设置里关闭某个应用/渠道的通知 → 不转发（importance == NONE）。
 * - localOnly / ongoing（实时动态除外）/ noClear / 被暂停 → 不转发。
 * - 响铃和震动严格由通知渠道决定，不从重要性补默认提醒。
 * - 勿扰由 Ranking.matchesInterruptionFilter() 判定。
 * 不再维护任何应用白名单。
 */
class PolicyEngine(private val context: Context, private val prefs: BridgePrefs) {

    private val audioManager by lazy { context.getSystemService(AudioManager::class.java) }

    fun shouldForward(
        sbn: StatusBarNotification,
        ranking: Ranking?,
        prefsSnapshot: BridgePrefsSnapshot,
    ): Boolean {
        if (!prefsSnapshot.syncEnabled) return false
        // 自身通知默认不回环；测试通知是刻意发出的普通系统通知，用于验证真实镜像链路。
        if (sbn.packageName == context.packageName &&
            sbn.notification.channelId != NotificationHelper.TEST_CHANNEL_ID
        ) return false

        // 系统已根据用户设置算好的最终重要性：应用/渠道被关时是 NONE。
        if (ranking != null && ranking.getImportance() == NotificationManager.IMPORTANCE_NONE) return false
        // Ranking.isSuspended 需要 API 28，更低版本视为未被暂停。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && ranking?.isSuspended == true) return false

        val notification = sbn.notification
        val flags = notification.flags
        // 与 Wear OS 系统桥接一致的排除项。
        if (flags and FLAG_LOCAL_ONLY != 0) return false
        if (flags and Notification.FLAG_NO_CLEAR != 0) return false
        if (sbn.isOngoing && !isLiveUpdate(notification) && !isCallOrAlarm(sbn.packageName)) return false

        return true
    }

    fun actions(sbn: StatusBarNotification): List<NotifAction> {
        // 通知主体的 contentIntent 是系统点击通知时实际执行的 PendingIntent，
        // 与直接点击通知等价，本地暂存供手表“在手机上打开”使用。
        sbn.notification.contentIntent?.let {
            ActionRegistry.register(
                key = sbn.key,
                actionId = ActionRegistry.CONTENT_ACTION_ID,
                intent = it,
                replyKey = null,
                remoteInputs = null,
            )
        }
        val list = mutableListOf<NotifAction>()
        sbn.notification.actions?.forEachIndexed { index, action ->
            val actionId = index.toString()
            action.actionIntent?.let {
                ActionRegistry.register(
                    key = sbn.key,
                    actionId = actionId,
                    intent = it,
                    replyKey = action.remoteInputs?.firstOrNull()?.resultKey,
                    remoteInputs = action.remoteInputs,
                )
            }
            list += NotifAction(
                id = actionId,
                label = action.title?.toString() ?: "操作",
                isReply = !action.remoteInputs.isNullOrEmpty(),
            )
        }
        return list.take(3)
    }

    fun alertProfile(
        sbn: StatusBarNotification,
        ranking: Ranking?,
        channel: NotificationChannel?,
        interruptionFilter: Int,
    ): AlertProfile {
        // importance 以 Ranking 为准（系统算出的最终值，含用户渠道与勿扰调整）。
        val importance = ranking?.getImportance()?.takeIf { it != NotificationManager.IMPORTANCE_UNSPECIFIED }
            ?: channel?.importance
            ?: NotificationManager.IMPORTANCE_DEFAULT
        val isCritical = isCallOrAlarm(sbn.packageName)

        // 勿扰：系统判定该通知未通过过滤时静默；来电与闹钟穿透。
        val dndBlocks = when {
            interruptionFilter == NotificationListenerService.INTERRUPTION_FILTER_NONE -> true
            interruptionFilter == NotificationListenerService.INTERRUPTION_FILTER_ALARMS -> !isCritical
            interruptionFilter == NotificationListenerService.INTERRUPTION_FILTER_PRIORITY -> !isCritical
            ranking != null && !ranking.matchesInterruptionFilter() -> !isCritical
            else -> false
        }
        if (dndBlocks) return silent()

        val ringer = audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        val silentRinger = ringer == AudioManager.RINGER_MODE_SILENT && !isCritical
        val vibrateOnly = ringer == AudioManager.RINGER_MODE_VIBRATE && !isCritical

        // 渠道是唯一提醒能力来源：声音被用户关闭时不补默认铃声，震动被关闭时不补默认震动，
        // 两者都关闭时整条通知在手表上也保持静音。importance 为 LOW/MIN 时系统不会响铃。
        val channelSoundEnabled = channel?.sound != null &&
            importance >= NotificationManager.IMPORTANCE_DEFAULT
        val channelVibrationEnabled = channel?.shouldVibrate() == true
        val soundEnabled = channelSoundEnabled && !silentRinger && !vibrateOnly
        val vibrationEnabled = channelVibrationEnabled && !silentRinger
        val pattern = channel?.vibrationPattern?.toList()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_PATTERN

        return AlertProfile(
            pattern = if (vibrationEnabled) pattern else emptyList(),
            sound = if (soundEnabled) channel?.sound?.toString() else null,
            // -1 表示持续到用户停止（来电/闹钟）；普通通知只播一次，避免关不掉。
            repeat = if (isCritical) -1 else 0,
            ackRequired = isCritical,
            respectDnd = true,
        )
    }

    private fun silent() = AlertProfile(
        pattern = emptyList(),
        sound = null,
        repeat = 0,
        ackRequired = false,
        respectDnd = true,
    )

    private fun isCallOrAlarm(packageName: String): Boolean =
        packageName.contains("incallui") || packageName.contains("dialer") || packageName.contains("deskclock")

    /** 实时动态（导航、通话、媒体播放等 ongoing 通知）应像 Wear OS 一样桥接。 */
    private fun isLiveUpdate(notification: Notification): Boolean {
        val category = notification.category ?: return false
        return category in setOf(
            Notification.CATEGORY_CALL,
            Notification.CATEGORY_NAVIGATION,
            Notification.CATEGORY_TRANSPORT,
            Notification.CATEGORY_PROGRESS,
        )
    }

    companion object {
        // Notification.FLAG_LOCAL_ONLY 是隐藏常量，值固定为 0x100。
        private const val FLAG_LOCAL_ONLY = 0x100
        private val DEFAULT_PATTERN = listOf(200L, 100L, 200L)
    }
}
