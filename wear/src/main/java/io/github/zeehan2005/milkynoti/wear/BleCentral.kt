package io.github.zeehan2005.milkynoti.wear

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import io.github.zeehan2005.milkynoti.protocol.BleUuids
import io.github.zeehan2005.milkynoti.protocol.BridgeMessage
import io.github.zeehan2005.milkynoti.protocol.Crypto
import io.github.zeehan2005.milkynoti.protocol.FrameReassembler
import io.github.zeehan2005.milkynoti.protocol.MessageCodec
import io.github.zeehan2005.milkynoti.protocol.SessionState
import io.github.zeehan2005.milkynoti.protocol.decodeFrame
import io.github.zeehan2005.milkynoti.protocol.encodeFrame
import io.github.zeehan2005.milkynoti.protocol.maxPlaintextChunk
import java.security.KeyFactory
import java.security.KeyPair
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

@Suppress("DEPRECATION")
class BleCentral(private val context: Context) {

    private val _inbound = MutableSharedFlow<BridgeMessage>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val inbound = _inbound.asSharedFlow()

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(BluetoothManager::class.java))?.adapter
    private var gatt: BluetoothGatt? = null
    private var pairChar: BluetoothGattCharacteristic? = null
    private var ctrlChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var actionChar: BluetoothGattCharacteristic? = null

    private val localKeys: KeyPair = WearPrefs.identityKeyPair(context)
    private var pendingKey: ByteArray? = null
    private var pendingPeerPublic: PublicKey? = null
    private var session: SessionState? = null
    private var rxCounter = 0L
    private var mtu = 23
    private var reassembler = FrameReassembler()
    // stop() 会 cancel scope；重连时必须换新 scope，否则订阅超时/PairOffer 重试等协程全部失效。
    private var scope = newScope()

    private fun newScope() = CoroutineScope(Dispatchers.Default + SupervisorJob())
    // Android BLE 同一时刻只允许一个 GATT 操作，CCCD 写入必须串行排队。
    private val subscribeQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var pendingCccdUuid: java.util.UUID? = null
    private var pendingCccdToken = 0
    private var offerSent = false
    private var isScanning = false
    private var scanFallbackJob: Job? = null
    private var reconnectJob: Job? = null
    private var resumeJob: Job? = null
    private var handshakeJob: Job? = null

    fun start() {
        // 从 stop() 恢复时确保 scope 可用。
        if (!scope.isActive) scope = newScope()
        reconnectJob?.cancel()
        reconnectJob = null
        val scanner = adapter?.bluetoothLeScanner ?: run {
            WearState.connection.value = "蓝牙不可用"
            return
        }
        // 优先按已记住的地址扫描，识别到同一台手机后直接连接，无需手动操作。
        val known = WearPrefs.peerAddress(context)
        startScan(known)
    }

    private fun startScan(knownAddress: String?) {
        if (isScanning) return
        val scanner = adapter?.bluetoothLeScanner ?: run {
            WearState.connection.value = "蓝牙不可用"
            return
        }
        val filters = if (knownAddress != null) {
            listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(BleUuids.SERVICE))
                    .setDeviceAddress(knownAddress)
                    .build(),
            )
        } else {
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(BleUuids.SERVICE)).build())
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        WearState.connection.value = if (knownAddress != null) "正在连接已配对手机" else "正在扫描手机"
        isScanning = true
        scanner.startScan(filters, settings, scanCallback)

        // 已配对手机不在附近时退回普通扫描，允许换新手机配对。
        scanFallbackJob?.cancel()
        if (knownAddress != null) {
            scanFallbackJob = scope.launch {
                delay(10_000)
                if (isScanning) {
                    Log.d(TAG, "known phone not found, falling back to open scan")
                    stopScan()
                    startScan(null)
                }
            }
        }
    }

    private fun stopScan() {
        if (!isScanning) return
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "stopScan denied: ${e.message}")
        }
        isScanning = false
        scanFallbackJob?.cancel()
        scanFallbackJob = null
    }

    fun stop() {
        stopScan()
        reconnectJob?.cancel()
        reconnectJob = null
        resumeJob?.cancel()
        resumeJob = null
        handshakeJob?.cancel()
        handshakeJob = null
        scope.cancel()
        try {
            gatt?.close()
        } catch (e: SecurityException) {
            Log.w(TAG, "close denied: ${e.message}")
        }
        gatt = null
        session = null
        pendingKey = null
        rxCounter = 0
        reassembler = FrameReassembler()
        offerSent = false
        resetSubscriptions()
        WearState.pairingReady.value = false
        WearState.connection.value = "未连接"
    }

    /** 忘记手机：清除配对记录并断开当前连接，随后开放扫描等待新配对。 */
    fun forget() {
        stop()
        WearPrefs.clearPairing(context)
        WearState.fingerprint.value = null
        start()
    }

    /** 断线后自动重连已识别的手机，不需要用户点「重新连接」。 */
    private fun scheduleReconnect() {
        if (!scope.isActive) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(2_500)
            if (!scope.isActive || gatt != null || isScanning) return@launch
            Log.d(TAG, "auto reconnecting")
            start()
        }
    }

    fun sendAction(message: BridgeMessage) {
        val current = session ?: run {
            Log.w(TAG, "sendAction ignored: no session")
            return
        }
        val bytes = MessageCodec.encode(message)
        val chunk = maxPlaintextChunk(mtu).coerceAtLeast(64)
        val count = maxOf(1, ceil(bytes.size.toDouble() / chunk).toInt())
        // 同一条消息的所有分片必须共用 msgId，否则手机端无法重组。
        val msgId = System.currentTimeMillis() and 0xFFFFFFFFL
        for (i in 0 until count) {
            val from = i * chunk
            val to = minOf(from + chunk, bytes.size)
            val flags = (if (i == 0) io.github.zeehan2005.milkynoti.protocol.FrameFlags.SYN else 0) or
                (if (i == count - 1) io.github.zeehan2005.milkynoti.protocol.FrameFlags.END else 0)
            val header = io.github.zeehan2005.milkynoti.protocol.Frame(msgId, i, count, flags, ByteArray(0))
            val counter = current.nextTxCounter()
            val cipher = Crypto.encrypt(current.key, Crypto.nonce(current.sessionId, counter), header.aad, bytes.copyOfRange(from, to))
            actionChar?.let { write(it, encodeFrame(header.copy(ciphertext = cipher))) }
        }
        Log.d(TAG, "sendAction ${message::class.simpleName} in $count frame(s), msgId=$msgId")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device ?: return
            stopScan()
            WearState.connection.value = "正在连接"
            Log.d(TAG, "scan found device=${device.address}")
            gatt = try {
                device.connectGatt(context, false, gattCallback)
            } catch (e: SecurityException) {
                Log.w(TAG, "connectGatt denied: ${e.message}")
                WearState.connection.value = "缺少蓝牙权限"
                null
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            WearState.connection.value = "扫描失败：$errorCode"
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                WearState.connection.value = "连接失败：$status"
                resumeJob?.cancel()
                scheduleReconnect()
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt?.device?.address?.let { WearPrefs.setPeerAddress(context, it) }
                reconnectJob?.cancel()
                reconnectJob = null
                WearState.connection.value = "正在协商 MTU"
                try {
                    gatt?.requestMtu(517)
                } catch (e: SecurityException) {
                    Log.w(TAG, "requestMtu denied: ${e.message}")
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                session = null
                pendingKey = null
                rxCounter = 0
                reassembler = FrameReassembler()
                offerSent = false
                resumeJob?.cancel()
                handshakeJob?.cancel()
                resetSubscriptions()
                WearState.pairingReady.value = false
                WearState.connection.value = "连接断开"
                scheduleReconnect()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                this@BleCentral.mtu = mtu
                try {
                    gatt?.discoverServices()
                } catch (e: SecurityException) {
                    Log.w(TAG, "discoverServices denied: ${e.message}")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "service discovery failed: $status")
                return
            }
            val service = gatt?.getService(BleUuids.SERVICE)
            if (service == null) {
                Log.e(TAG, "service ${BleUuids.SERVICE} not found")
                WearState.connection.value = "未找到桥接服务"
                return
            }
            pairChar = service.getCharacteristic(BleUuids.PAIR)
            ctrlChar = service.getCharacteristic(BleUuids.CTRL)
            notifyChar = service.getCharacteristic(BleUuids.NOTIFY_OUT)
            actionChar = service.getCharacteristic(BleUuids.ACTION_IN)
            Log.d(TAG, "chars pair=${pairChar != null} ctrl=${ctrlChar != null} notify=${notifyChar != null} action=${actionChar != null}")

            // 必须等 CCCD 全部写入完成再发 PairOffer，否则手机回传的公钥通知可能丢失。
            // 注意：连续调用 writeDescriptor 会被系统拒绝（status=201）且不再回调，必须串行。
            val subscribeTargets = listOfNotNull(pairChar, ctrlChar, notifyChar)
            if (subscribeTargets.isEmpty()) {
                Log.e(TAG, "no subscribable characteristics")
                WearState.connection.value = "未找到可订阅特征值"
                return
            }
            // 每次重新发现服务都视为新链路，重置握手状态，
            // 否则上一次连接残留的 offerSent 会让本次不再发起握手。
            offerSent = false
            handshakeJob?.cancel()
            resumeJob?.cancel()
            beginSubscriptions(subscribeTargets)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt?,
            descriptor: BluetoothGattDescriptor?,
            status: Int,
        ) {
            Log.d(TAG, "descriptor write ${descriptor?.uuid} status=$status")
            if (descriptor?.uuid != pendingCccdUuid) {
                Log.w(TAG, "stale descriptor callback, ignored")
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "descriptor write failed status=$status, advancing anyway")
            }
            pendingCccdUuid = null
            subscribeNext()
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int,
        ) {
            Log.d(TAG, "characteristic write ${characteristic?.uuid} status=$status")
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleChanged(characteristic.uuid, value)
        }

    }

    private fun resetSubscriptions() {
        subscribeQueue.clear()
        pendingCccdUuid = null
        pendingCccdToken++
    }

    private fun beginSubscriptions(targets: List<BluetoothGattCharacteristic>) {
        subscribeQueue.clear()
        subscribeQueue.addAll(targets)
        WearState.connection.value = "订阅特征值"
        subscribeNext()
    }

    /** 一次只写一个 CCCD；回调或超时后再推进下一个，避免被系统拒绝。 */
    private fun subscribeNext() {
        val characteristic = subscribeQueue.removeFirstOrNull()
        if (characteristic == null) {
            pendingCccdUuid = null
            pendingCccdToken++
            Log.d(TAG, "all CCCD writes finished")
            startHandshake()
            return
        }
        val enabled = try {
            gatt?.setCharacteristicNotification(characteristic, true)
        } catch (e: SecurityException) {
            Log.w(TAG, "setCharacteristicNotification denied: ${e.message}")
            null
        }
        val descriptor = characteristic.getDescriptor(BleUuids.CCCD)
        Log.d(TAG, "subscribe ${characteristic.uuid} local=$enabled cccd=${descriptor != null} remaining=${subscribeQueue.size}")
        if (descriptor == null) {
            subscribeNext()
            return
        }
        val token = ++pendingCccdToken
        pendingCccdUuid = descriptor.uuid
        val immediate = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt?.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ?: -1
            } else {
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt?.writeDescriptor(descriptor) ?: -1
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "writeDescriptor denied: ${e.message}")
            -1
        }
        Log.d(TAG, "writeDescriptor ${characteristic.uuid} immediate=$immediate token=$token")
        if (immediate != BluetoothGatt.GATT_SUCCESS) {
            // 同步返回失败不会产生回调，直接推进下一个。
            Log.w(TAG, "writeDescriptor rejected immediately ($immediate), advancing")
            pendingCccdUuid = null
            scope.launch {
                delay(80)
                subscribeNext()
            }
        } else {
            // 回调丢失时兜底推进，避免永久卡在订阅阶段。
            scope.launch {
                delay(3000)
                if (pendingCccdToken == token && pendingCccdUuid != null) {
                    Log.w(TAG, "descriptor write timeout for ${characteristic.uuid}, advancing")
                    pendingCccdUuid = null
                    subscribeNext()
                }
            }
        }
    }

    /** 已保存过手机公钥时先请求恢复会话，超时或没有记录才走完整配对。 */
    private fun startHandshake() {
        if (offerSent || session != null) return
        offerSent = true
        handshakeJob?.cancel()
        handshakeJob = scope.launch {
            // 握手整体看门狗：重连期间链路反复抖动时，避免 offerSent 残留导致永远不再尝试。
            delay(8_000)
            if (session == null) {
                Log.w(TAG, "handshake incomplete after 8s, retrying")
                resumeJob?.cancel()
                offerSent = false
                startHandshake()
            }
        }
        if (WearPrefs.peerPublicKey(context) == null) {
            sendPairOffer()
            return
        }
        Log.d(TAG, "sending SessionResume")
        pairChar?.let { write(it, MessageCodec.encode(BridgeMessage.SessionResume(0))) }
        WearState.connection.value = "恢复会话"
        resumeJob?.cancel()
        resumeJob = scope.launch {
            delay(2_000)
            if (session == null) {
                Log.w(TAG, "SessionResume timed out, falling back to PairOffer")
                sendPairOffer()
            }
        }
    }

    /** CCCD 就绪后才发送 PairOffer，并重试三次，避免通知丢包导致双方互等。 */
    private fun sendPairOffer() {
        val offer = BridgeMessage.PairOffer(
            publicKey = localKeys.public.encoded,
            fingerprint = Crypto.fingerprint(localKeys.public.encoded),
        )
        val bytes = MessageCodec.encode(offer)
        Log.d(TAG, "send PairOffer fp=${offer.fingerprint} size=${bytes.size}")
        pairChar?.let { write(it, bytes) }
        WearState.connection.value = "等待配对确认"
        scope.launch {
            repeat(3) { attempt ->
                delay(1500)
                if (pendingKey != null || session != null) return@launch
                Log.d(TAG, "retry PairOffer #${attempt + 1}")
                pairChar?.let { write(it, bytes) }
            }
        }
    }

    private fun write(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        val g = gatt ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                characteristic.value = value
                g.writeCharacteristic(characteristic)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "write denied: ${e.message}")
        }
    }

    private fun handleChanged(uuid: java.util.UUID, value: ByteArray) {
        Log.d(TAG, "changed ${uuid} size=${value.size}")
        when (uuid) {
            BleUuids.PAIR -> {
                val offer = runCatching { MessageCodec.decode(value) }.getOrNull() as? BridgeMessage.PairOffer
                if (offer == null) {
                    Log.w(TAG, "failed to decode phone PairOffer")
                    return
                }
                val peer = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(offer.publicKey))
                pendingPeerPublic = peer
                val shared = Crypto.ecdh(localKeys.private, peer)
                pendingKey = Crypto.deriveSessionKey(shared, localKeys.public.encoded, offer.publicKey)
                WearState.fingerprint.value = Crypto.fingerprint(offer.publicKey)
                WearState.connection.value = "等待手机确认配对"
                Log.d(TAG, "phone offer fp=${offer.fingerprint}, pendingKey ready")
            }
            BleUuids.CTRL -> {
                when (val message = runCatching { MessageCodec.decode(value) }.getOrNull()) {
                    is BridgeMessage.SessionResumeAck -> {
                        val peer = WearPrefs.peerPublicKey(context)
                        if (peer == null) {
                            Log.w(TAG, "SessionResumeAck but no saved phone public key")
                            return
                        }
                        resumeJob?.cancel()
                        val key = Crypto.deriveSessionKey(
                            Crypto.ecdh(localKeys.private, peer),
                            localKeys.public.encoded,
                            peer.encoded,
                        )
                        session = SessionState(message.sessionId, key)
                        rxCounter = 0
                        reassembler = FrameReassembler()
                        WearState.pairingReady.value = true
                        WearState.connection.value = "已加密连接"
                        Log.d(TAG, "session resumed id=${message.sessionId}")
                    }
                    is BridgeMessage.PairConfirm -> {
                        val key = pendingKey
                        if (key == null) {
                            Log.w(TAG, "PairConfirm arrived but no pendingKey; still waiting for phone offer")
                            return
                        }
                        pendingPeerPublic?.let { WearPrefs.setPeerPublicKey(context, it) }
                        session = SessionState(message.sessionId, key)
                        rxCounter = 0
                        WearState.pairingReady.value = true
                        WearState.connection.value = "已加密连接"
                        Log.d(TAG, "session ${message.sessionId} ready")
                    }
                    else -> Log.w(TAG, "unexpected CTRL message: $message")
                }
            }
            BleUuids.NOTIFY_OUT -> handleData(value)
        }
    }

    private fun handleData(value: ByteArray) {
        val current = session ?: return
        val frame = decodeFrame(value) ?: return
        val counter = rxCounter++
        if (!current.acceptRx(counter)) return
        val part = runCatching {
            Crypto.decrypt(current.key, Crypto.nonce(current.sessionId, counter), frame.aad, frame.ciphertext)
        }.getOrNull() ?: return
        val full = reassembler.add(frame.copy(ciphertext = part)) ?: return
        val message = runCatching { MessageCodec.decode(full) }.getOrNull() ?: return
        _inbound.tryEmit(message)
    }

    private companion object {
        const val TAG = "BleCentral"
    }
}
