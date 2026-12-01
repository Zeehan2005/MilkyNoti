package io.github.zeehan2005.milkynoti.protocol

import kotlinx.serialization.Serializable

@Serializable
data class AlertProfile(
    val pattern: List<Long> = listOf(200L, 100L, 200L),
    val sound: String? = null,
    /** 额外重复次数：0 = 播一次，-1 = 持续到用户停止（仅来电/闹钟）。 */
    val repeat: Int = 0,
    val ackRequired: Boolean = false,
    val respectDnd: Boolean = true,
)

@Serializable
data class NotifAction(
    val id: String,
    val label: String,
    val isReply: Boolean = false,
)

@Serializable
sealed class BridgeMessage {
    @Serializable
    data class NotifAdd(
        val key: String,
        val pkg: String,
        val app: String,
        val title: String,
        val text: String,
        val postedAt: Long,
        val channel: String,
        val alert: AlertProfile,
        val actions: List<NotifAction> = emptyList(),
        /** 通知产生时手机是否正被使用（亮屏且已解锁）；手表可据此静音。 */
        val phoneInUse: Boolean = false,
    ) : BridgeMessage()

    @Serializable
    data class NotifRemove(val key: String) : BridgeMessage()

    @Serializable
    data class SyncStart(val cursor: Long) : BridgeMessage()

    @Serializable
    data class SyncEnd(val cursor: Long) : BridgeMessage()

    @Serializable
    data class Dismiss(val key: String) : BridgeMessage()

    @Serializable
    data class Reply(val key: String, val actionId: String, val text: String) : BridgeMessage()

    @Serializable
    data class OpenOnPhone(val key: String, val pkg: String = "") : BridgeMessage()

    @Serializable
    data class Ack(val msgId: Long) : BridgeMessage()

    @Serializable
    data class Credit(val frames: Int) : BridgeMessage()

    @Serializable
    data class PairOffer(val publicKey: ByteArray, val fingerprint: String) : BridgeMessage()

    @Serializable
    data class PairConfirm(val fingerprint: String, val sessionId: Int) : BridgeMessage()

    @Serializable
    data class Rekey(val sessionId: Int) : BridgeMessage()

    /** 断线重连时请求恢复会话；不重新交换公钥，也不要求用户再次确认指纹。 */
    @Serializable
    data class SessionResume(val requestId: Int) : BridgeMessage()

    /** 手机同意恢复并给出新的 sessionId；计数器从 0 重新开始，避免复用旧 nonce。 */
    @Serializable
    data class SessionResumeAck(val sessionId: Int) : BridgeMessage()
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
object MessageCodec {
    private val cbor = kotlinx.serialization.cbor.Cbor { ignoreUnknownKeys = true }

    fun encode(message: BridgeMessage): ByteArray =
        cbor.encodeToByteArray(BridgeMessage.serializer(), message)

    fun decode(bytes: ByteArray): BridgeMessage =
        cbor.decodeFromByteArray(BridgeMessage.serializer(), bytes)
}

/**
 * 解析 StatusBarNotification.getKey()。
 * AOSP 格式为 `userId|packageName|id|tag|uid`，其中 tag 为空时是字符串 "null"。
 * 例如 `0|io.github.zeehan2005.milkynoti.phone|2002|MilkyNoti_test|10283`。
 */
object NotificationKey {
    data class Parts(val id: Int, val tag: String?)

    fun parse(key: String): Parts? {
        val parts = key.split("|")
        if (parts.size < 5) return null
        val id = parts[2].toIntOrNull() ?: return null
        val tag = parts[3].takeIf { it != "null" && it.isNotEmpty() }
        return Parts(id, tag)
    }
}
