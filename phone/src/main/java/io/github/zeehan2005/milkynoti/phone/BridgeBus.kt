package io.github.zeehan2005.milkynoti.phone

import io.github.zeehan2005.milkynoti.protocol.BridgeMessage
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow

object BridgeBus {
    /**
     * 出站消息用无界 Channel 而不是 SharedFlow：通知回调发生时 BridgeService 可能还没启动
     * 或正在重启，SharedFlow 在没有收集者时会直接丢弃消息，造成“手机发了通知、手表没反应”。
     * Channel 会把消息暂存到服务开始收集时再投递。
     */
    private val _outbound = Channel<BridgeMessage>(Channel.UNLIMITED)
    val outbound: Flow<BridgeMessage> = _outbound.receiveAsFlow()

    private val _pairing = MutableSharedFlow<String>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val pairing = _pairing.asSharedFlow()

    fun emit(message: BridgeMessage) {
        _outbound.trySend(message)
    }

    fun pairingRequest(fingerprint: String) {
        _pairing.tryEmit(fingerprint)
    }
}
