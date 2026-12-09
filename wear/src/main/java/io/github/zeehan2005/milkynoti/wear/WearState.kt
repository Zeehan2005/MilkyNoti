package io.github.zeehan2005.milkynoti.wear

import io.github.zeehan2005.milkynoti.protocol.AlertProfile
import io.github.zeehan2005.milkynoti.protocol.BridgeMessage
import io.github.zeehan2005.milkynoti.protocol.NotifAction
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class NotifItem(
    val key: String,
    val pkg: String,
    val app: String,
    val title: String,
    val text: String,
    val postedAt: Long,
    val alert: AlertProfile,
    val actions: List<NotifAction>,
)

object WearState {
    val items = MutableStateFlow<List<NotifItem>>(emptyList())

    private val _connection = MutableStateFlow("未连接")
    val connection = _connection.asStateFlow()

    /**
     * 只要尚未建立加密会话，就视为未连接。
     * 把“已连接”标题和详细状态绑定在同一个值上，避免出现
     * “已连接”却显示“订阅特征值”这种自相矛盾的状态。
     */
    val connected: StateFlow<Boolean> = _connection.map { it == "已加密连接" }
        .stateIn(
            scope = MainScope(),
            started = SharingStarted.Eagerly,
            initialValue = false,
        )

    fun setConnection(value: String) {
        _connection.value = value
    }

    val fingerprint = MutableStateFlow<String?>(null)
    val pairingReady = MutableStateFlow(false)
    val alerting = MutableStateFlow<NotifItem?>(null)
    /** 初始同步期间只补列表，不为每条存量通知重复震动。 */
    val syncing = MutableStateFlow(false)

    fun upsert(item: NotifItem) {
        items.value = listOf(item) + items.value.filterNot { it.key == item.key }
    }

    fun remove(key: String) {
        items.value = items.value.filterNot { it.key == key }
        if (alerting.value?.key == key) alerting.value = null
    }

    fun clear() {
        items.value = emptyList()
        alerting.value = null
    }
}

object WearBus {
    private val _outbound = MutableSharedFlow<BridgeMessage>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val outbound = _outbound.asSharedFlow()

    fun emit(message: BridgeMessage) {
        _outbound.tryEmit(message)
    }
}
