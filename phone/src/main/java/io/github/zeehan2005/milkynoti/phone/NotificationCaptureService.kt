package io.github.zeehan2005.milkynoti.phone

import android.app.NotificationChannel
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import io.github.zeehan2005.milkynoti.protocol.BridgeMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class NotificationCaptureService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val preferences by lazy { BridgePrefs(bridgeDataStore) }
    private val engine by lazy { PolicyEngine(this, preferences) }

    override fun onCreate() {
        super.onCreate()
        active = this
    }

    override fun onDestroy() {
        if (active === this) active = null
        isConnected = false
        super.onDestroy()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.d(TAG, "listener connected")
        active = this
        isConnected = true
        BridgeService.start(this)
        // 监听器刚绑定时若手表已连接，立即补一次存量通知；否则等会话建立后再补。
        syncActiveNotifications()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.w(TAG, "listener disconnected")
        isConnected = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) sbn.uid else -1
        Log.d(
            TAG,
            "posted key=${sbn.key} pkg=${sbn.packageName} channel=${sbn.notification.channelId} " +
                "uid=$uid ongoing=${sbn.isOngoing} flags=${sbn.notification.flags}",
        )
        handlePosted(sbn, rankingMap)
    }

    /** 少数 ROM 仍走旧回调，兜底处理；新回调不再调用 super，避免重复。 */
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        Log.d(TAG, "posted(legacy) key=${sbn.key} pkg=${sbn.packageName}")
        handlePosted(sbn, null)
    }

    private fun handlePosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        scope.launch {
            val prefs = preferences.flow.first()
            val message = buildMessage(sbn, rankingMap, prefs)
            if (message != null) {
                Log.d(TAG, "emit NotifAdd key=${sbn.key} title=${message.title} text=${message.text}")
                BridgeBus.emit(message)
            }
        }
    }

    /**
     * 把通知栏里已经存在的通知镜像到手表。
     * 只在会话建立后调用才有意义；无会话时消息会被发送端丢弃，不会堆积到以后。
     */
    fun syncActiveNotifications() {
        scope.launch {
            val prefs = preferences.flow.first()
            if (!prefs.syncEnabled || !BridgeService.hasSession()) {
                Log.d(TAG, "initial sync skipped: sync=${prefs.syncEnabled} session=${BridgeService.hasSession()}")
                return@launch
            }
            val active = runCatching { getActiveNotifications() }.getOrDefault(emptyArray())
            val rankingMap = runCatching { getCurrentRanking() }.getOrNull()
            Log.d(TAG, "initial sync ${active.size} notification(s)")

            // SyncStart 让手表先清掉旧镜像并进入「静默同步」状态，避免存量通知集体震动。
            BridgeBus.emit(BridgeMessage.SyncStart(System.currentTimeMillis()))
            var forwarded = 0
            for (sbn in active) {
                val message = buildMessage(sbn, rankingMap, prefs) ?: continue
                BridgeBus.emit(message)
                forwarded++
            }
            BridgeBus.emit(BridgeMessage.SyncEnd(System.currentTimeMillis()))
            Log.d(TAG, "initial sync done: forwarded=$forwarded")
        }
    }

    private suspend fun buildMessage(
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
        prefs: BridgePrefsSnapshot,
    ): BridgeMessage.NotifAdd? {
        // Ranking 是系统根据用户通知设置、渠道与勿扰算好的最终判定。
        val ranking = Ranking().also { rankingMap?.getRanking(sbn.key, it) }
        val forward = engine.shouldForward(sbn, ranking, prefs)
        Log.d(
            TAG,
            "decision key=${sbn.key} forward=$forward importance=${ranking.getImportance()} " +
                "sync=${prefs.syncEnabled}",
        )
        if (!forward) return null

        // Ranking.channel 通常已包含用户修改后的渠道配置；部分 ROM/旧回调不提供它，
        // 再用监听器权限按包名和 UserHandle 查询一次。仍查不到时策略层会 fail-closed 保持静音。
        val channel = resolveChannel(sbn, ranking)
        Log.d(
            TAG,
            "channel resolved key=${sbn.key} id=${channel?.id} sound=${channel?.sound} " +
                "vibrate=${channel?.shouldVibrate()} importance=${channel?.importance}",
        )

        val extras = sbn.notification.extras
        val title = extras?.getCharSequence("android.title")?.toString().orEmpty()
        val text = extras?.getCharSequence("android.text")?.toString().orEmpty()

        return BridgeMessage.NotifAdd(
            key = sbn.key,
            pkg = sbn.packageName,
            app = loadAppLabel(sbn),
            title = title,
            text = text,
            postedAt = sbn.postTime,
            channel = sbn.notification.channelId ?: "",
            alert = engine.alertProfile(
                sbn = sbn,
                ranking = ranking,
                channel = channel,
                interruptionFilter = currentInterruptionFilter,
            ),
            actions = engine.actions(sbn),
            phoneInUse = PhoneUsageMonitor.isInUse(this),
        )
    }

    private fun resolveChannel(
        sbn: StatusBarNotification,
        ranking: Ranking?,
    ): NotificationChannel? {
        val channelId = sbn.notification.channelId
        val rankedChannel = ranking?.channel
        if (channelId == null) return rankedChannel
        if (rankedChannel?.id == channelId) return rankedChannel

        val user = sbn.user ?: return rankedChannel
        return runCatching {
            getNotificationChannels(sbn.packageName, user)
                .firstOrNull { it.id == channelId }
        }.onFailure {
            Log.w(TAG, "query channel failed: pkg=${sbn.packageName} id=$channelId ${it.message}")
        }.getOrNull()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        super.onNotificationRemoved(sbn)
        Log.d(TAG, "removed key=${sbn.key} pkg=${sbn.packageName}")
        ActionRegistry.drop(sbn.key)
        BridgeBus.emit(BridgeMessage.NotifRemove(sbn.key))
    }

    /** 解析不到应用名时不能退回包名：app 字段只表示应用名称，包名另有 pkg 字段承载。 */
    private fun loadAppLabel(sbn: StatusBarNotification): String {
        val packageName = sbn.packageName
        val label = runCatching {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        }.getOrNull()
        return label?.takeIf { it.isNotBlank() && it != packageName } ?: run {
            val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) sbn.uid else -1
            Log.w(TAG, "app label unavailable: pkg=$packageName uid=$uid")
            "未知应用"
        }
    }

    companion object {
        private const val TAG = "CaptureService"

        @Volatile
        private var active: NotificationCaptureService? = null

        /** 监听器当前是否被系统绑定；MIUI 会在后台静默解绑，需要看门狗兜底重绑。 */
        @Volatile
        var isConnected: Boolean = false
            private set

        /** 会话建立后由手机侧调用，补发通知栏中已有的通知。 */
        fun syncActive() {
            active?.syncActiveNotifications()
                ?: Log.w(TAG, "syncActive ignored: listener not connected")
        }
    }
}
