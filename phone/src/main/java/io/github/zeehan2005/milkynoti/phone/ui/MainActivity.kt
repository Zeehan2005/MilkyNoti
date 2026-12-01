package io.github.zeehan2005.milkynoti.phone.ui

import android.content.ComponentName
import android.os.Bundle
import android.service.notification.NotificationListenerService
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import io.github.zeehan2005.milkynoti.phone.BridgeService
import io.github.zeehan2005.milkynoti.phone.NotificationCaptureService
import io.github.zeehan2005.milkynoti.phone.PhonePermissions

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        // 授权结果返回后再启动，避免权限未授予时打开前台服务。
        BridgeService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // 进程重启（force-stop、系统回收、开机）后，系统不会自动重新绑定已授权的通知监听器，
        // 导致 onNotificationPosted 不再回调。主动请求重绑，恢复镜像链路。
        NotificationListenerService.requestRebind(
            ComponentName(this, NotificationCaptureService::class.java),
        )
        // 桥接服务不能再只依赖 onListenerConnected()：MIUI 拒绝绑定监听器时
        // 服务永远不会启动，GATT Server 也起不来，手表完全连不上。
        // 应用一打开就主动启动服务，与通知监听器是否绑定解耦；权限未授予时先申请。
        if (!BridgeService.start(this)) {
            permissionLauncher.launch(PhonePermissions.requestList())
        }
        setContent {
            MilkyNotiTheme {
                MainScreen()
            }
        }
    }
}
