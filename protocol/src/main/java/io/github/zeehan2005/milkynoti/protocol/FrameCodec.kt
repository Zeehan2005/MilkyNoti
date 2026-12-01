package io.github.zeehan2005.milkynoti.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val HEADER_SIZE = 9
private const val TAG_SIZE = 16
private const val ATT_OVERHEAD = 5

/** Android 14 起首个 MTU 请求固定为 517；实际负载按 min(mtu,517) - 5 收敛。 */
fun maxEncryptedPayload(mtu: Int): Int = minOf(mtu, 517) - ATT_OVERHEAD

/** 每片可容纳的明文字节数（扣除帧头与 GCM 标签）。 */
fun maxPlaintextChunk(mtu: Int): Int = maxEncryptedPayload(mtu) - HEADER_SIZE - TAG_SIZE

object FrameFlags {
    const val SYN = 1
    const val END = 2
    const val ACK_REQ = 4
}

data class Frame(
    val msgId: Long,
    val index: Int,
    val count: Int,
    val flags: Int,
    val ciphertext: ByteArray,
) {
    val aad: ByteArray
        get() {
            val uuid = BleUuids.SERVICE
            val bb = ByteBuffer.allocate(16 + HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
            bb.putLong(uuid.mostSignificantBits)
            bb.putLong(uuid.leastSignificantBits)
            bb.putInt((msgId and 0xFFFFFFFFL).toInt())
            bb.putShort(index.toShort())
            bb.putShort(count.toShort())
            bb.put(flags.toByte())
            return bb.array()
        }
}

fun encodeFrame(frame: Frame): ByteArray {
    require(frame.ciphertext.size <= maxEncryptedPayload(Int.MAX_VALUE))
    val bb = ByteBuffer.allocate(HEADER_SIZE + frame.ciphertext.size).order(ByteOrder.BIG_ENDIAN)
    bb.putInt((frame.msgId and 0xFFFFFFFFL).toInt())
    bb.putShort(frame.index.toShort())
    bb.putShort(frame.count.toShort())
    bb.put(frame.flags.toByte())
    bb.put(frame.ciphertext)
    return bb.array()
}

fun decodeFrame(bytes: ByteArray): Frame? {
    if (bytes.size < HEADER_SIZE + TAG_SIZE) return null
    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
    val msgId = (bb.int.toLong() and 0xFFFFFFFFL)
    val index = bb.short.toInt() and 0xFFFF
    val count = bb.short.toInt() and 0xFFFF
    val flags = bb.get().toInt() and 0xFF
    val cipher = ByteArray(bytes.size - HEADER_SIZE)
    bb.get(cipher)
    return Frame(msgId, index, count, flags, cipher)
}

/** 按 msgId 重组分片；重复 msgId 直接丢弃，实现去重与重放保护的第一层。 */
class FrameReassembler {
    private val parts = HashMap<Long, MutableMap<Int, ByteArray>>()
    private val completed = ArrayDeque<Long>()

    fun add(frame: Frame): ByteArray? {
        if (frame.count <= 0 || frame.index !in 0 until frame.count) return null
        if (frame.msgId in completed) return null
        if (frame.count == 1) {
            markCompleted(frame.msgId)
            return frame.ciphertext
        }
        val map = parts.getOrPut(frame.msgId) { HashMap() }
        map[frame.index] = frame.ciphertext
        if (map.size != frame.count) return null
        val out = ByteArrayOutputStreamCompat()
        for (i in 0 until frame.count) {
            val part = map[i] ?: return null
            out.write(part)
        }
        parts.remove(frame.msgId)
        markCompleted(frame.msgId)
        return out.toByteArray()
    }

    private fun markCompleted(id: Long) {
        completed.addLast(id)
        while (completed.size > 256) completed.removeFirst()
    }
}

private class ByteArrayOutputStreamCompat {
    private val chunks = ArrayList<ByteArray>()
    fun write(bytes: ByteArray) { chunks.add(bytes) }
    fun toByteArray(): ByteArray {
        val size = chunks.sumOf { it.size }
        val out = ByteArray(size)
        var pos = 0
        chunks.forEach { System.arraycopy(it, 0, out, pos, it.size); pos += it.size }
        return out
    }
}
