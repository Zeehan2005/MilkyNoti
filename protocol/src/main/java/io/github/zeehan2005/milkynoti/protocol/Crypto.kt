package io.github.zeehan2005.milkynoti.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object Crypto {
    private const val HMAC = "HmacSHA256"
    private const val SESSION_INFO = "MilkyNoti/session/v1"

    fun generateEphemeralKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair()
    }

    /** 身份密钥序列化后由各端保存到应用私有存储，进程重建后指纹与派生密钥保持稳定。 */
    fun encodeKeyPair(keyPair: KeyPair): String {
        val private = keyPair.private.encoded
        val public = keyPair.public.encoded
        val buffer = ByteBuffer.allocate(8 + private.size + public.size)
        buffer.putInt(private.size).put(private).putInt(public.size).put(public)
        return Base64.getEncoder().encodeToString(buffer.array())
    }

    fun decodeKeyPair(encoded: String): KeyPair {
        val buffer = ByteBuffer.wrap(Base64.getDecoder().decode(encoded))
        val privateBytes = ByteArray(buffer.getInt()).also { buffer.get(it) }
        val publicBytes = ByteArray(buffer.getInt()).also { buffer.get(it) }
        val factory = KeyFactory.getInstance("EC")
        return KeyPair(
            factory.generatePublic(X509EncodedKeySpec(publicBytes)),
            factory.generatePrivate(PKCS8EncodedKeySpec(privateBytes)),
        )
    }

    fun encodePublicKey(publicKey: PublicKey): String =
        Base64.getEncoder().encodeToString(publicKey.encoded)

    fun decodePublicKey(encoded: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(encoded)))

    fun ecdh(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val agreement = javax.crypto.KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerPublicKey, true)
        return agreement.generateSecret()
    }

    fun deriveSessionKey(sharedSecret: ByteArray, localPublic: ByteArray, peerPublic: ByteArray): ByteArray {
        // 两端必须按同一顺序拼接公钥，否则派生出不同的会话密钥。
        val (first, second) = ordered(localPublic, peerPublic)
        val salt = first + second
        return hkdf(sharedSecret, salt, SESSION_INFO.toByteArray(), 32)
    }

    /** 按字节序规范排列两个公钥，保证握手双方得到相同的 salt。 */
    private fun ordered(a: ByteArray, b: ByteArray): Pair<ByteArray, ByteArray> {
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            val av = a[i].toInt() and 0xFF
            val bv = b[i].toInt() and 0xFF
            if (av != bv) return if (av < bv) a to b else b to a
        }
        return if (a.size <= b.size) a to b else b to a
    }

    fun fingerprint(publicKey: ByteArray): String =
        sha256(publicKey).take(8).joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance(HMAC)
        val keyBytes = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(SecretKeySpec(keyBytes, HMAC))
        val prk = mac.doFinal(ikm)
        val output = ByteArrayOutputStream()
        var block = ByteArray(0)
        var counter = 1
        while (output.size() < length) {
            mac.init(SecretKeySpec(prk, HMAC))
            if (block.isNotEmpty()) mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()
            output.write(block)
            counter++
        }
        return output.toByteArray().copyOf(length)
    }

    fun nonce(sessionId: Int, counter: Long): ByteArray =
        ByteBuffer.allocate(12).putInt(sessionId).putLong(counter).array()

    fun encrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    fun decrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }
}

/** 会话状态：单调递增计数器保证 nonce 唯一并拒绝重放。 */
class SessionState(val sessionId: Int, val key: ByteArray) {
    private var txCounter = 0L
    private var rxHighWaterMark = -1L

    fun nextTxCounter(): Long = txCounter++

    fun acceptRx(counter: Long): Boolean {
        if (counter <= rxHighWaterMark) return false
        rxHighWaterMark = counter
        return true
    }

    fun resetRx() { rxHighWaterMark = -1L }
}
