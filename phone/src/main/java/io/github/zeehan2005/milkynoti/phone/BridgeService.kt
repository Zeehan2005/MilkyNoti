package io.github.zeehan2005.milkynoti.phone

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.os.IBinder
import android.util.Log
import io.github.zeehan2005.milkynoti.phone.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BridgeService : Service() {

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Default + job)
    private val linkState = MutableStateFlow("等待手表连接")
    private lateinit var peripheral: BlePeripheral

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannel(this)
        startForeground(NOTIFICATION_ID, foregroundNotification(linkState.value))
        peripheral = BlePeripheral(this, ::onLinkStateChange).also { it.start() }
        active = this
        scope.launch {
            linkState.collect { state -> updateForegroundNotification(state) }
        }
        scope.launch {
            BridgeBus.outbound.collect { message ->
                peripheral.send(message)
            }
        }
        // MIUI 等 ROM 会在后台静默解绑通知监听器，表现为「授权还在但收不到回调」。
        // 周期检查绑定状态，断了就主动请求重绑，避免镜像无声中断。
        scope.launch {
            while (isActive) {
                delay(LISTENER_CHECK_INTERVAL_MS)
                if (!NotificationCaptureService.isConnected) {
                    Log.w(TAG, "notification listener not connected, requesting rebind")
                    NotificationListenerService.requestRebind(
                        ComponentName(this@BridgeService, NotificationCaptureService::class.java),
                    )
                }
            }
        }
        Log.d(TAG, "bridge service started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        active = null
        scope.cancel()
        if (::peripheral.isInitialized) peripheral.stop()
        super.onDestroy()
    }

    private fun onLinkStateChange(state: String) {
        linkState.value = state
    }

    private fun foregroundNotification(state: String): Notification {
        val open = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            0,
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, NotificationHelper.CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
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
        private const val TAG = "BridgeService"
        private const val NOTIFICATION_ID = 1001
        private const val LISTENER_CHECK_INTERVAL_MS = 60_000L
        private var active: BridgeService? = null

        fun pendingFingerprint(): String? = active?.peripheral?.pendingFingerprint

        fun hasSession(): Boolean = active?.peripheral?.session != null

        fun confirmPairing(): Boolean {
            val svc = active ?: return false
            val fingerprint = svc.peripheral.pendingFingerprint ?: return false
            val ok = svc.peripheral.confirmPairing()
            if (ok) {
                // 记住指纹：下次同一手表连接时手机自动确认，不再需要人工介入。
                svc.scope.launch { BridgePrefs(svc.bridgeDataStore).setTrustedFingerprint(fingerprint) }
            }
            return ok
        }

        /** 忘记手表：持久化记录先清干净，再断开当前 GATT 链路。 */
        suspend fun forgetPaired() {
            val svc = active ?: return
            BridgePrefs(svc.bridgeDataStore).clearPairing()
            PhoneIdentity.clearPeerPublic(svc)
            svc.peripheral.forget()
            Log.d(TAG, "paired watch forgotten")
        }

        fun start(context: Context): Boolean {
            // 运行时权限未授予时系统会拒绝启动 connectedDevice 前台服务；
            // 开机自启和监听器回调等无界面路径必须先退出，避免 SecurityException。
            if (!PhonePermissions.canStartBridge(context)) {
                Log.w(TAG, "start ignored: required permissions not granted")
                return false
            }
            // 与 MainActivity 一样主动重绑通知监听器，覆盖开机自启等无 Activity 的场景。
            NotificationListenerService.requestRebind(
                ComponentName(context, NotificationCaptureService::class.java),
            )
            val intent = Intent(context, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            return true
        }
    }
}
