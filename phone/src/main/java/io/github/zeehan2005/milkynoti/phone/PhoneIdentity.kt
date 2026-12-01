package io.github.zeehan2005.milkynoti.phone

import android.content.Context
import io.github.zeehan2005.milkynoti.protocol.Crypto
import java.security.KeyPair
import java.security.PublicKey

/**
 * 身份密钥与已确认手表公钥保存在应用私有 SharedPreferences。
 * ECDH 需要可导出的私钥，因此不放 Android Keystore；其他普通应用读不到该私有目录。
 */
object PhoneIdentity {
    private const val PREFS_NAME = "MilkyNoti_identity"
    private const val KEY_IDENTITY = "identity"
    private const val KEY_PEER_PUBLIC = "peer_public"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun identity(context: Context): KeyPair {
        prefs(context).getString(KEY_IDENTITY, null)?.let { encoded ->
            runCatching { Crypto.decodeKeyPair(encoded) }.getOrNull()?.let { return it }
        }
        val fresh = Crypto.generateEphemeralKeyPair()
        prefs(context).edit().putString(KEY_IDENTITY, Crypto.encodeKeyPair(fresh)).apply()
        return fresh
    }

    fun peerPublic(context: Context): PublicKey? =
        prefs(context).getString(KEY_PEER_PUBLIC, null)
            ?.let { runCatching { Crypto.decodePublicKey(it) }.getOrNull() }

    fun savePeerPublic(context: Context, key: PublicKey) {
        prefs(context).edit().putString(KEY_PEER_PUBLIC, Crypto.encodePublicKey(key)).apply()
    }

    fun clearPeerPublic(context: Context) {
        prefs(context).edit().remove(KEY_PEER_PUBLIC).apply()
    }
}
