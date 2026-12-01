package io.github.zeehan2005.milkynoti.wear

import android.content.Context
import io.github.zeehan2005.milkynoti.protocol.Crypto
import java.security.KeyPair
import java.security.PublicKey

/** 手表侧记住已配对手机的 BLE 地址与身份密钥，实现再次启动时自动恢复会话。 */
object WearPrefs {
    private const val PREFS_NAME = "MilkyNoti_wear"
    private const val KEY_PEER_ADDRESS = "peer_address"
    private const val KEY_IDENTITY = "identity"
    private const val KEY_PEER_PUBLIC = "peer_public"
    private const val KEY_MUTE_WHILE_PHONE_IN_USE = "mute_while_phone_in_use"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun peerAddress(context: Context): String? =
        prefs(context).getString(KEY_PEER_ADDRESS, null)
            ?.takeIf { it.isNotBlank() }

    fun setPeerAddress(context: Context, address: String) {
        prefs(context).edit().putString(KEY_PEER_ADDRESS, address).apply()
    }

    fun clearPeerAddress(context: Context) {
        prefs(context).edit().remove(KEY_PEER_ADDRESS).apply()
    }

    fun identityKeyPair(context: Context): KeyPair {
        prefs(context).getString(KEY_IDENTITY, null)?.let { encoded ->
            runCatching { Crypto.decodeKeyPair(encoded) }.getOrNull()?.let { return it }
        }
        val fresh = Crypto.generateEphemeralKeyPair()
        prefs(context).edit().putString(KEY_IDENTITY, Crypto.encodeKeyPair(fresh)).apply()
        return fresh
    }

    fun peerPublicKey(context: Context): PublicKey? =
        prefs(context).getString(KEY_PEER_PUBLIC, null)
            ?.let { runCatching { Crypto.decodePublicKey(it) }.getOrNull() }

    fun setPeerPublicKey(context: Context, key: PublicKey) {
        prefs(context).edit().putString(KEY_PEER_PUBLIC, Crypto.encodePublicKey(key)).apply()
    }

    /** 忘记设备：地址与对方公钥一起清掉，重连时不会再请求恢复旧会话。 */
    fun clearPairing(context: Context) {
        prefs(context).edit()
            .remove(KEY_PEER_ADDRESS)
            .remove(KEY_PEER_PUBLIC)
            .apply()
    }

    /** 手机亮屏使用中时手表静音不震动；默认开启。 */
    fun muteWhilePhoneInUse(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MUTE_WHILE_PHONE_IN_USE, true)

    fun setMuteWhilePhoneInUse(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_MUTE_WHILE_PHONE_IN_USE, value).apply()
    }
}
