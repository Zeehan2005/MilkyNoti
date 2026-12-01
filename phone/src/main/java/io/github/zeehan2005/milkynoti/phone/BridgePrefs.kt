package io.github.zeehan2005.milkynoti.phone

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

val Context.bridgeDataStore: DataStore<Preferences> by preferencesDataStore(name = "MilkyNoti")

/**
 * 通知筛选完全追随手机系统设置，不再维护应用白名单。
 * 是否转发、如何提醒由 NotificationListenerService.Ranking 与通知渠道决定，
 * 与 Wear OS 的系统桥接策略一致。
 */
data class BridgePrefsSnapshot(
    val syncEnabled: Boolean = true,
    val trustedFingerprint: String? = null,
    /** 上次成功连接的手表 BLE 地址，用于识别对端并跳过重复配对。 */
    val peerAddress: String? = null,
)

class BridgePrefs(private val dataStore: DataStore<Preferences>) {
    object Keys {
        val SYNC = booleanPreferencesKey("sync_enabled")
        val FINGERPRINT = stringPreferencesKey("trusted_fingerprint")
        val PEER_ADDRESS = stringPreferencesKey("peer_address")
    }

    val flow: Flow<BridgePrefsSnapshot> = dataStore.data.map { prefs ->
        BridgePrefsSnapshot(
            syncEnabled = prefs[Keys.SYNC] ?: true,
            trustedFingerprint = prefs[Keys.FINGERPRINT],
            peerAddress = prefs[Keys.PEER_ADDRESS],
        )
    }

    suspend fun setSyncEnabled(value: Boolean) = dataStore.edit { it[Keys.SYNC] = value }
    suspend fun setTrustedFingerprint(value: String?) = dataStore.edit {
        if (value == null) it.remove(Keys.FINGERPRINT) else it[Keys.FINGERPRINT] = value
    }

    suspend fun setPeerAddress(value: String?) = dataStore.edit {
        if (value == null) it.remove(Keys.PEER_ADDRESS) else it[Keys.PEER_ADDRESS] = value
    }

    /** 忘记设备：同一个事务清掉信任指纹与地址，避免重连时读到半清除状态。 */
    suspend fun clearPairing() = dataStore.edit { prefs ->
        prefs.remove(Keys.FINGERPRINT)
        prefs.remove(Keys.PEER_ADDRESS)
    }
}
