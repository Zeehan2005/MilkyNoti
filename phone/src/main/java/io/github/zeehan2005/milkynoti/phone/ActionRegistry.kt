package io.github.zeehan2005.milkynoti.phone

import android.app.PendingIntent
import android.app.RemoteInput
import java.util.concurrent.ConcurrentHashMap

data class PendingAction(
    val intent: PendingIntent,
    val replyKey: String?,
    val remoteInputs: Array<RemoteInput>?,
)

/** 通知里的 PendingIntent 不能序列化到 BLE，只在手机本地按 key 暂存。 */
object ActionRegistry {
    /** 通知主体 contentIntent 使用的特殊 actionId，不出现在手表操作列表里。 */
    const val CONTENT_ACTION_ID = "__content__"

    private val pending = ConcurrentHashMap<String, PendingAction>()

    private fun id(key: String, actionId: String) = "$key|$actionId"

    fun register(
        key: String,
        actionId: String,
        intent: PendingIntent,
        replyKey: String?,
        remoteInputs: Array<RemoteInput>?,
    ) {
        pending[id(key, actionId)] = PendingAction(intent, replyKey, remoteInputs)
    }

    fun take(key: String, actionId: String): PendingAction? {
        return pending.remove(id(key, actionId))
    }

    /** 只读获取，不移除条目，供可能重复触发的“在手机上打开”使用。 */
    fun peek(key: String, actionId: String): PendingAction? {
        return pending[id(key, actionId)]
    }

    fun drop(key: String) {
        pending.keys.removeIf { it.startsWith("$key|") }
    }
}
