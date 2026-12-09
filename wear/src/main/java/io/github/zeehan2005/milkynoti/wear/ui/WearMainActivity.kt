package io.github.zeehan2005.milkynoti.wear.ui

import android.Manifest
import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.AppCard
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.CompactButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OpenOnPhoneDialog
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.timeTextCurvedText
import io.github.zeehan2005.milkynoti.protocol.BridgeMessage
import io.github.zeehan2005.milkynoti.wear.MirroredNotifications
import io.github.zeehan2005.milkynoti.wear.NotifItem
import io.github.zeehan2005.milkynoti.wear.WearBridgeService
import io.github.zeehan2005.milkynoti.wear.WearBus
import io.github.zeehan2005.milkynoti.wear.WearPrefs
import io.github.zeehan2005.milkynoti.wear.WearState
import kotlin.math.abs

private const val RouteNotifications = "notifications"
private const val RouteSettings = "settings"
private const val RouteDetail = "detail"

class WearMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { WearTheme { WearApp() } }
    }
}

@Composable
fun WearApp() {
    val context = LocalContext.current
    val notifications by WearState.items.collectAsState()
    val connection by WearState.connection.collectAsState()
    val connected by WearState.connected.collectAsState()
    val alerting by WearState.alerting.collectAsState()
    var selected by remember { mutableStateOf<NotifItem?>(null) }
    var showOpenOnPhone by remember { mutableStateOf(false) }
    var forgetConfirm by remember { mutableStateOf(false) }
    var pendingKey by remember {
        mutableStateOf((context as? Activity)?.intent?.getStringExtra(MirroredNotifications.EXTRA_KEY))
    }
    // Wear 导航组件同时处理返回键和右滑返回，并为目标切换提供转场动画。
    val navController = rememberSwipeDismissableNavController()

    val permissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { WearBridgeService.start(context) }

    LaunchedEffect(permissions) { permissionLauncher.launch(permissions) }

    // 从手表系统通知中心点开时，直接定位到对应通知详情。
    LaunchedEffect(notifications, pendingKey) {
        val key = pendingKey ?: return@LaunchedEffect
        val item = notifications.firstOrNull { it.key == key }
        if (item != null) {
            selected = item
            pendingKey = null
            if (navController.currentDestination?.route != RouteDetail) {
                navController.navigate(RouteDetail)
            }
        }
    }

    // 通知被手机侧清除后，已经打开的详情页不应继续显示过期内容。
    LaunchedEffect(notifications, selected) {
        val current = selected ?: return@LaunchedEffect
        if (notifications.none { it.key == current.key }) {
            selected = null
            navController.popBackStack()
        }
    }

    AppScaffold {
        SwipeDismissableNavHost(
            navController = navController,
            startDestination = RouteNotifications,
        ) {
            composable(RouteNotifications) {
                NotificationListScreen(
                    notifications = notifications,
                    connection = connection,
                    connected = connected,
                    onSelect = {
                        selected = it
                        navController.navigate(RouteDetail)
                    },
                    onDismiss = { WearBus.emit(BridgeMessage.Dismiss(it.key)) },
                    onSettings = { navController.navigate(RouteSettings) },
                )
            }
            composable(RouteSettings) {
                SettingsScreen(
                    onBack = { navController.popBackStack() },
                    onForget = { forgetConfirm = true },
                )
            }
            composable(RouteDetail) {
                val item = selected
                if (item != null) {
                    DetailScreen(
                        item = item,
                        onBack = { navController.popBackStack() },
                        onOpenOnPhone = { showOpenOnPhone = true },
                        onDone = { navController.popBackStack() },
                    )
                } else {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                }
            }
        }

        if (alerting != null) {
            AlertOverlay(
                item = alerting!!,
                onStop = { WearBridgeService.stopAlert() },
            )
        }

        OpenOnPhoneDialog(
            visible = showOpenOnPhone,
            onDismissRequest = { showOpenOnPhone = false },
            curvedText = { timeTextCurvedText("在手机上打开") },
        )

        AlertDialog(
            visible = forgetConfirm,
            onDismissRequest = { forgetConfirm = false },
            title = { Text("忘记已配对手机？") },
            text = { Text("将清除配对记录并重新扫描，下次连接需要重新核对指纹。") },
            edgeButton = {
                AlertDialogDefaults.EdgeButton(onClick = {
                    forgetConfirm = false
                    navController.popBackStack()
                    WearBridgeService.forgetPaired(context)
                }) { Text("忘记") }
            },
        ) {}
    }
}

/** AOSP 通知样式：应用名、标题、发送时间、正文，并保留左滑清除。 */
@Composable
private fun NotificationListScreen(
    notifications: List<NotifItem>,
    connection: String,
    connected: Boolean,
    onSelect: (NotifItem) -> Unit,
    onDismiss: (NotifItem) -> Unit,
    onSettings: () -> Unit,
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = contentPadding,
            rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(
                listState,
                hapticFeedbackEnabled = false,
            ),
        ) {
            item {
                ConnectionCard(
                    connection = connection,
                    connected = connected,
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            CardDefaults.minimumVerticalListContentPadding
                        ),
                )
            }

            item {
                CompactButton(
                    onClick = onSettings,
                    icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                    label = { Text("设置") },
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            CompactButtonDefaults.minimumVerticalListContentPadding
                        )
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                    transformation = SurfaceTransformation(transformationSpec),
                )
            }

            item {
                ListHeader(
                    transformation = SurfaceTransformation(transformationSpec),
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            ListHeaderDefaults.minimumTopListContentPadding,
                            ListHeaderDefaults.minimumBottomListContentPadding,
                        )
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                ) {
                    Text("通知")
                }
            }

            if (notifications.isNotEmpty()) {
                items(notifications, key = { it.key }) { notification ->
                    NotificationCard(
                        item = notification,
                        transformation = SurfaceTransformation(transformationSpec),
                        modifier = Modifier
                            .minimumVerticalContentPadding(
                                CardDefaults.minimumVerticalListContentPadding
                            )
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .animateItem(),
                        onClick = { onSelect(notification) },
                        onSwipeDismiss = { onDismiss(notification) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectionCard(connection: String, connected: Boolean, modifier: Modifier = Modifier) {
    AppCard(
        appName = { Text("MilkyNoti") },
        title = { Text(if (connected) "已连接" else "未连接") },
        time = { },
        modifier = modifier,
    ) {
        Text(connection)
    }
}

@Composable
private fun EmptyNotificationCard(connection: String) {
    AppCard(
        appName = { Text("MilkyNoti") },
        title = { Text(connection) },
        time = { },
    ) {
    }
}

@Composable
private fun NotificationCard(
    item: NotifItem,
    transformation: SurfaceTransformation,
    modifier: Modifier,
    onClick: () -> Unit,
    onSwipeDismiss: () -> Unit,
) {
    AppCard(
        onClick = onClick,
        appName = {
            Text(
                text = item.app.ifBlank { "未知应用" },
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        title = {
            Text(
                text = item.title.ifBlank { item.app.ifBlank { "无标题" } },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        time = {
            Text(
                text = relativeTime(item.postedAt),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        modifier = modifier.pointerInput(item.key) {
            var drag = 0f
            detectHorizontalDragGestures(
                onDragEnd = { drag = 0f },
                onDragCancel = { drag = 0f },
                onHorizontalDrag = { change, dragAmount ->
                    drag += dragAmount
                    if (abs(drag) > 96f) {
                        change.consume()
                        drag = 0f
                        onSwipeDismiss()
                    }
                },
            )
        },
        transformation = transformation,
    ) {
        Text(
            text = item.text.ifBlank { "无正文" },
            style = MaterialTheme.typography.bodySmall,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DetailScreen(
    item: NotifItem,
    onBack: () -> Unit,
    onOpenOnPhone: () -> Unit,
    onDone: () -> Unit,
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = contentPadding,
            rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(
                listState,
                hapticFeedbackEnabled = false,
            ),
        ) {
            item {
                CompactButton(
                    onClick = onBack,
                    colors = ButtonDefaults.outlinedButtonColors(),
                    border = ButtonDefaults.outlinedButtonBorder(enabled = true),
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            CompactButtonDefaults.minimumVerticalListContentPadding
                        )
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text("返回")
                }
            }

            item {
                AppCard(
                    appName = {
                        Text(
                            text = item.app.ifBlank { "未知应用" },
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    title = {
                        Text(
                            text = item.title.ifBlank { item.app.ifBlank { "无标题" } },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    time = {
                        Text(
                            text = relativeTime(item.postedAt),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                        )
                    },
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            CardDefaults.minimumVerticalListContentPadding
                        )
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(
                        text = item.text.ifBlank { "无正文" },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            item.actions.firstOrNull { it.isReply }?.let { action ->
                item {
                    OutlinedButton(
                        onClick = {
                            WearBus.emit(BridgeMessage.Reply(item.key, action.id, "收到"))
                            onDone()
                        },
                        modifier = Modifier
                            .minimumVerticalContentPadding(
                                ButtonDefaults.minimumVerticalListContentPadding
                            )
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .animateItem(),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text("回复：收到")
                    }
                }
            }

            item {
                OutlinedButton(
                    onClick = {
                        WearBus.emit(BridgeMessage.Dismiss(item.key))
                        onDone()
                    },
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            ButtonDefaults.minimumVerticalListContentPadding
                        )
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text("清除")
                }
            }

            item {
                OutlinedButton(
                    onClick = {
                        WearBus.emit(BridgeMessage.OpenOnPhone(item.key, item.pkg))
                        onOpenOnPhone()
                    },
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            ButtonDefaults.minimumVerticalListContentPadding
                        )
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text("在手机打开")
                }
            }
        }
    }
}

/** 设置二级菜单：忘记已配对手机，下次连接需重新核对指纹。 */
@Composable
private fun SettingsScreen(onBack: () -> Unit, onForget: () -> Unit) {
    val context = LocalContext.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    var muteWhilePhoneInUse by remember {
        mutableStateOf(WearPrefs.muteWhilePhoneInUse(context))
    }

    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = contentPadding,
            rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(
                listState,
                hapticFeedbackEnabled = false,
            ),
        ) {
            item {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            IconButtonDefaults.minimumVerticalListContentPadding
                        )
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            }

            item {
                ListHeader(
                    transformation = SurfaceTransformation(transformationSpec),
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            ListHeaderDefaults.minimumTopListContentPadding,
                            ListHeaderDefaults.minimumBottomListContentPadding,
                        )
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                ) {
                    Text("设置")
                }
            }

            item {
                SwitchButton(
                    checked = muteWhilePhoneInUse,
                    onCheckedChange = { checked ->
                        muteWhilePhoneInUse = checked
                        WearPrefs.setMuteWhilePhoneInUse(context, checked)
                    },
                    label = { Text("手机使用时静音") },
                    secondaryLabel = { Text("手机亮屏使用中时不震动") },
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            ButtonDefaults.minimumVerticalListContentPadding
                        )
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                    transformation = SurfaceTransformation(transformationSpec),
                )
            }

            item {
                AppCard(
                    onClick = onForget,
                    appName = { Text("配对管理") },
                    title = { Text("忘记已配对手机") },
                    appImage = { Icon(Icons.Filled.Delete, contentDescription = null) },
                    modifier = Modifier
                        .minimumVerticalContentPadding(
                            CardDefaults.minimumVerticalListContentPadding
                        )
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .animateItem(),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text("清除配对记录，下次连接需重新核对指纹。")
                }
            }
        }
    }
}

@Composable
private fun AlertOverlay(item: NotifItem, onStop: () -> Unit) {
    AlertDialog(
        visible = true,
        onDismissRequest = onStop,
        title = {
            Text(item.app.ifBlank { "未知应用" })
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = item.title.ifBlank { item.app.ifBlank { "无标题" } },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.text.ifBlank { "无正文" },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        edgeButton = {
            AlertDialogDefaults.EdgeButton(onClick = onStop) {
                Text("停止")
            }
        },
    ) {
    }
}

private fun relativeTime(postedAt: Long): String =
    DateUtils.getRelativeTimeSpanString(
        postedAt,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_RELATIVE,
    ).toString()
