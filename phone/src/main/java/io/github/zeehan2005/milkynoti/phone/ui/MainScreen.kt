package io.github.zeehan2005.milkynoti.phone.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import io.github.zeehan2005.milkynoti.phone.BridgeBus
import io.github.zeehan2005.milkynoti.phone.BridgeService
import io.github.zeehan2005.milkynoti.phone.NotificationHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val RouteHome = "home"
private const val RouteSettings = "settings"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var listenerEnabled by remember {
        mutableStateOf(
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName),
        )
    }
    var sessionReady by remember { mutableStateOf(BridgeService.hasSession()) }
    var fingerprint by remember { mutableStateOf(BridgeService.pendingFingerprint()) }
    var message by remember { mutableStateOf("") }
    var forgetConfirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val navController = rememberNavController()
    // 转场 lambda 不在组合上下文里，先准备好动画曲线。
    // 采用官方文档的写法：容器相对滑动，系统会自动处理布局方向（RTL）。
    val pageSpec = tween<IntOffset>(300, easing = FastOutSlowInEasing)

    LaunchedEffect(Unit) {
        BridgeBus.pairing.collect { fp ->
            fingerprint = fp
            message = "收到手表配对请求，请核对指纹后确认"
        }
    }
    // 兜底轮询：界面在配对请求之后才打开时也能直接显示待确认指纹，
    // 同时刷新通知使用权（从系统设置返回后无需重启应用）。
    LaunchedEffect(Unit) {
        while (true) {
            listenerEnabled = NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
            val connected = BridgeService.hasSession()
            val pending = BridgeService.pendingFingerprint()
            sessionReady = connected
            if (connected) {
                fingerprint = null
            } else if (pending != null && pending != fingerprint) {
                fingerprint = pending
                message = "收到手表配对请求，请核对指纹后确认"
            }
            delay(1000)
        }
    }
    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            snackbar.showSnackbar(message)
            message = ""
        }
    }

    // 用 NavHost 承载页面：系统返回键、返回动画和状态恢复都由导航组件统一处理。
    // 转场按 Material 共享轴（Shared axis X）规范，时长与曲线取自 MaterialTheme.motionScheme。
    NavHost(
        navController = navController,
        startDestination = RouteHome,
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        enterTransition = {
            slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.Start, pageSpec)
        },
        exitTransition = {
            slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.Start, pageSpec)
        },
        popEnterTransition = {
            slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.End, pageSpec)
        },
        popExitTransition = {
            slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End, pageSpec)
        },
        // 预测式返回的手势预览必须和松手后的 pop 转场一致，
        // 否则拖动时是默认的缩放淡出、松手后突变为滑动。
        predictivePopEnterTransition = {
            slideIntoContainer(AnimatedContentTransitionScope.SlideDirection.End, pageSpec)
        },
        predictivePopExitTransition = {
            slideOutOfContainer(AnimatedContentTransitionScope.SlideDirection.End, pageSpec)
        },
    ) {
        composable(RouteHome) {
            HomeScreen(
                snackbar = snackbar,
                listenerEnabled = listenerEnabled,
                sessionReady = sessionReady,
                fingerprint = fingerprint,
                onConfirmPairing = {
                    val ok = BridgeService.confirmPairing()
                    fingerprint = null
                    sessionReady = BridgeService.hasSession()
                    message = if (ok) "配对成功" else "配对失败，请重新发起配对。"
                },
                onTestNotification = {
                    message = if (NotificationHelper.sendTestNotification(context)) {
                        "已发出测试通知"
                    } else {
                        "请先授予通知发送权限"
                    }
                },
                onSettings = {
                    if (navController.currentDestination?.route != RouteSettings) {
                        navController.navigate(RouteSettings)
                    }
                },
            )
        }
        composable(RouteSettings) {
            SettingsScreen(
                snackbar = snackbar,
                onBack = { navController.popBackStack() },
                onForget = { forgetConfirm = true },
            )
        }
    }

    if (forgetConfirm) {
        AlertDialog(
            onDismissRequest = { forgetConfirm = false },
            title = { Text("忘记已配对设备？") },
            text = { Text("将清除手表配对记录并断开连接，下次连接需要重新核对指纹。") },
            confirmButton = {
                TextButton(onClick = {
                    forgetConfirm = false
                    navController.popBackStack()
                    scope.launch {
                        BridgeService.forgetPaired()
                        sessionReady = false
                        fingerprint = null
                        message = "已忘记配对设备"
                    }
                }) { Text("忘记") }
            },
            dismissButton = {
                TextButton(onClick = { forgetConfirm = false }) { Text("取消") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(
    snackbar: SnackbarHostState,
    listenerEnabled: Boolean,
    sessionReady: Boolean,
    fingerprint: String?,
    onConfirmPairing: () -> Unit,
    onTestNotification: () -> Unit,
    onSettings: () -> Unit,
) {
    val context = LocalContext.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("MilkyNoti") },
                actions = {
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "设置")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("手表配对", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        when {
                            sessionReady -> "已连接 - 通知会同步到手表"
                            fingerprint != null -> "收到配对请求，请核对指纹后确认。"
                            else -> "等待手表连接"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!sessionReady && fingerprint != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            fingerprint.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = onConfirmPairing) {
                            Text("确认配对")
                        }
                    }
                }
            }

            if (!listenerEnabled) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("需要通知使用权", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        Text("开启后手机通知才能镜像到手表", style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                            }
                        }) {
                            Text("去开启")
                        }
                    }
                }
            }

            Button(
                onClick = onTestNotification,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("发送测试通知")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onForget: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("设置") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val context = LocalContext.current
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            ListItem(
                supportingContent = { Text("开启后手机通知才能镜像到手表") },
                leadingContent = {
                    Icon(Icons.Filled.Notifications, contentDescription = null)
                },
                modifier = Modifier.clickable {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }
                },
            ) {
                Text("通知使用权")
            }
            ListItem(
                supportingContent = { Text("小米/红米必须开启，否则系统会解绑通知监听") },
                leadingContent = {
                    Icon(Icons.Filled.Refresh, contentDescription = null)
                },
                modifier = Modifier.clickable { openAutostartSettings(context) },
            ) {
                Text("自启动权限")
            }
            ListItem(
                supportingContent = { Text("清除配对记录，下次连接需重新核对指纹") },
                leadingContent = {
                    Icon(Icons.Filled.Delete, contentDescription = null)
                },
                modifier = Modifier.clickable(onClick = onForget),
            ) {
                Text("忘记已配对设备")
            }
        }
    }
}

/** 优先打开 MIUI 自启动管理页，非小米设备回退到应用详情页。 */
private fun openAutostartSettings(context: Context) {
    val autostart = Intent().setComponent(
        ComponentName(
            "com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity",
        ),
    )
    val opened = runCatching { context.startActivity(autostart) }.isSuccess
    if (!opened) {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        }
    }
}
