package io.github.zeehan2005.milkynoti.wear

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import io.github.zeehan2005.milkynoti.protocol.BridgeMessage
import io.github.zeehan2005.milkynoti.wear.ui.WearMainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class WearBridgeService : Service() {

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Default + job)
    private lateinit var central: BleCentral
    private lateinit var mirrored: MirroredNotifications

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, foregroundNotification(WearState.connection.value))
        central = BleCentral(this)
        mirrored = MirroredNotifications(this).also { it.ensureChannels() }
        active = this
        central.start()

        scope.launch {
            WearState.connection.collect { state -> updateForegroundNotification(state) }
        }

        scope.launch {
            WearBus.outbound.collect { central.sendAction(it) }
        }
        scope.launch {
            central.inbound.collect(::handleInbound)
        }
        Log.d(TAG, "wear bridge started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        active = null
        scope.cancel()
        if (::mirrored.isInitialized) mirrored.clear()
        if (::central.isInitialized) central.stop()
        super.onDestroy()
    }

    private fun handleInbound(message: BridgeMessage) {
        when (message) {
            is BridgeMessage.NotifAdd -> {
                val item = NotifItem(
                    key = message.key,
                    pkg = message.pkg,
                    app = message.app,
                    title = message.title,
                    text = message.text,
                    postedAt = message.postedAt,
                    alert = message.alert,
                    actions = message.actions,
                )
                WearState.upsert(item)
                // 无论应用界面是否打开，通知都进入手表系统通知中心。
                // 初始同步时使用静音渠道，避免存量通知逐条响铃或震动。
                // 手机正被使用时按用户开关一律静音，连提醒弹窗也不打断用户。
                val syncing = WearState.syncing.value
                val mutedByPhoneUse = message.phoneInUse && WearPrefs.muteWhilePhoneInUse(this)
                mirrored.post(item, silent = syncing || mutedByPhoneUse)
                if (!syncing && !mutedByPhoneUse) {
                    if (message.alert.ackRequired) WearState.alerting.value = item
                }
            }
            is BridgeMessage.NotifRemove -> {
                WearState.remove(message.key)
                mirrored.remove(message.key)
            }
            is BridgeMessage.SyncStart -> {
                // 开始补发存量通知：清空旧镜像并静默，避免全体重新震动。
                WearState.syncing.value = true
                WearState.clear()
                mirrored.clear()
            }
            is BridgeMessage.SyncEnd -> WearState.syncing.value = false
            else -> Unit
        }
    }

    private fun createChannel() {
        val manager = getSystemService(android.app.NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            android.app.NotificationChannel(
                CHANNEL,
                getString(R.string.wear_channel_name),
                android.app.NotificationManager.IMPORTANCE_LOW,
            )
        )
    }

    private fun foregroundNotification(state: String): Notification {
        val open = Intent(this, WearMainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.wear_app_name))
            .setContentText(state)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private fun updateForegroundNotification(state: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, foregroundNotification(state))
    }

    companion object {
        private const val TAG = "WearBridgeService"
        private const val CHANNEL = "wear_bridge"
        private const val NOTIFICATION_ID = 2001

        private var active: WearBridgeService? = null

        fun start(context: Context) {
            // 开机自启等无界面路径没有权限申请入口；缺少蓝牙权限时系统会拒绝启动
            // connectedDevice 前台服务，这里先退出，避免开机广播里抛 SecurityException。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED ||
                    context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            ) {
                Log.w(TAG, "start ignored: bluetooth permissions not granted")
                return
            }
            val intent = Intent(context, WearBridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        /**
         * 服务已在运行时，startForegroundService 不会重新执行 onCreate，
         * central.start() 也就不会调用，导致「重新连接」按钮点了没反应。
         * 这里停掉旧 GATT/扫描再重新扫描，实现真正的重连。
         */
        fun reconnect(context: Context) {
            val svc = active
            if (svc == null) {
                Log.w(TAG, "reconnect: service not active, starting instead")
                start(context)
                return
            }
            Log.d(TAG, "reconnect: restarting central")
            svc.central.stop()
            svc.mirrored.clear()
            WearState.clear()
            WearState.connection.value = "正在扫描手机"
            svc.central.start()
        }

        fun stopAlert() {
            WearState.alerting.value = null
        }

        /** 忘记手机：服务在运行时直接清记录并重扫，未运行时清记录后启动服务。 */
        fun forgetPaired(context: Context) {
            val svc = active
            if (svc == null) {
                WearPrefs.clearPairing(context)
                WearState.fingerprint.value = null
                WearState.clear()
                start(context)
                return
            }
            svc.central.forget()
            svc.mirrored.clear()
            WearState.clear()
        }
    }
}
