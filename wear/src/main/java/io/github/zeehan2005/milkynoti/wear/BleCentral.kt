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
    private var connectionJob: Job? = null
    private var reconnectAttempts = 0
    private var handshakeAttempts = 0

    private fun clearGatt() {
        try {
            gatt?.close()
        } catch (e: SecurityException) {
            Log.w(TAG, "close denied: ${e.message}")
        }
        gatt = null
        pairChar = null
        ctrlChar = null
        notifyChar = null
        actionChar = null
        mtu = 23
    }

    fun start(resetBackoff: Boolean = true) {
        // 从 stop() 恢复时确保 scope 可用。
        if (!scope.isActive) scope = newScope()
        reconnectJob?.cancel()
        reconnectJob = null
        if (resetBackoff) reconnectAttempts = 0
        // 每次启动扫描都从干净的链路状态开始，避免上一次残留的 session/offerSent 跳过握手。
        session = null
        pendingKey = null
        pendingPeerPublic = null
        rxCounter = 0
        reassembler = FrameReassembler()
        offerSent = false
        handshakeAttempts = 0
        resetSubscriptions()
        val scanner = adapter?.bluetoothLeScanner ?: run {
            WearState.setConnection("蓝牙不可用")
            scheduleReconnect()
            return
        }
        // 手机 BLE 地址通常是随机地址且会轮换，按地址过滤会漏掉设备；
        // 只按服务 UUID 扫描，配对身份仍由指纹校验保证。
        startScan()
    }

    private fun startScan() {
        if (isScanning) return
        val scanner = adapter?.bluetoothLeScanner ?: run {
            WearState.setConnection("蓝牙不可用")
            scheduleReconnect()
            return
        }
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(BleUuids.SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        WearState.setConnection("正在扫描手机")
        isScanning = true
        try {
            scanner.startScan(filters, settings, scanCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "startScan denied: ${e.message}")
            isScanning = false
            WearState.setConnection("缺少蓝牙权限")
            scheduleReconnect()
            return
        }

        // 扫描可能因系统限制或蓝牙波动静默停止，定期重启保证重连能持续尝试。
        scanFallbackJob?.cancel()
        scanFallbackJob = scope.launch {
            delay(15_000)
            if (isScanning) {
                Log.d(TAG, "scan watchdog: restarting scan")
                stopScan()
                startScan()
            }
        }
    }

    private fun stopScan() {
        scanFallbackJob?.cancel()
        scanFallbackJob = null
        if (!isScanning) return
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "stopScan denied: ${e.message}")
        }
        isScanning = false
    }

    fun stop() {
        stopScan()
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempts = 0
        resumeJob?.cancel()
        resumeJob = null
        handshakeJob?.cancel()
        handshakeJob = null
        connectionJob?.cancel()
        connectionJob = null
        scope.cancel()
        clearGatt()
        session = null
        pendingKey = null
        rxCounter = 0
        reassembler = FrameReassembler()
        offerSent = false
        resetSubscriptions()
        WearState.pairingReady.value = false
        WearState.setConnection("未连接")
    }

    /** 忘记手机：清除配对记录并断开当前连接，随后开放扫描等待新配对。 */
    fun forget() {
        stop()
        WearPrefs.clearPairing(context)
        WearState.fingerprint.value = null
        start()
    }

    /** 断线/失败后自动重连，退避重试直到成功；不需要用户点「重新连接」。 */
    private fun scheduleReconnect() {
        if (!scope.isActive) return
        // 不能因为已有一个重试任务在等待就跳过清理：旧 session 残留会让新连接跳过握手。
        reconnectJob?.cancel()
        stopScan()
        resumeJob?.cancel()
        handshakeJob?.cancel()
        connectionJob?.cancel()
        clearGatt()
        session = null
        pendingKey = null
        pendingPeerPublic = null
        rxCounter = 0
        reassembler = FrameReassembler()
        offerSent = false
        handshakeAttempts = 0
        resetSubscriptions()
        WearState.pairingReady.value = false
        val attempt = ++reconnectAttempts
        val delayMs = (2_000L + (attempt - 1) * 2_000L).coerceAtMost(30_000L)
        WearState.setConnection(if (attempt == 1) "连接失败，正在重试" else "连接失败，${delayMs / 1000} 秒后重试")
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!scope.isActive || gatt != null || isScanning) return@launch
            Log.d(TAG, "auto reconnecting (attempt $attempt)")
            start(resetBackoff = false)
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
            WearState.setConnection("正在连接")
            Log.d(TAG, "scan found device=${device.address}")
            val connection = try {
                device.connectGatt(context, false, gattCallback)
            } catch (e: SecurityException) {
                Log.w(TAG, "connectGatt denied: ${e.message}")
                WearState.setConnection("缺少蓝牙权限")
                null
            }
            if (connection == null) {
                scheduleReconnect()
                return
            }
            gatt = connection
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            WearState.setConnection("扫描失败：$errorCode")
            scheduleReconnect()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                WearState.setConnection("连接失败：$status")
                resumeJob?.cancel()
                scheduleReconnect()
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt?.device?.address?.let { WearPrefs.setPeerAddress(context, it) }
                reconnectJob?.cancel()
                reconnectJob = null
                WearState.setConnection("连接已建立，等待服务")
                try {
                    gatt?.requestMtu(517)
                } catch (e: SecurityException) {
                    Log.w(TAG, "requestMtu denied: ${e.message}")
                    scheduleReconnect()
                }
                // 若 MTU/服务发现/订阅回调丢失，不能永远停在中间状态。
                connectionJob?.cancel()
                connectionJob = scope.launch {
                    delay(8_000)
                    if (session == null && gatt != null) {
                        Log.w(TAG, "connection setup timeout at ${WearState.connection.value}, reconnecting")
                        scheduleReconnect()
                    }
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
                WearState.setConnection("连接断开")
                scheduleReconnect()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "MTU request failed: $status, continuing with default")
            } else {
                this@BleCentral.mtu = mtu
            }
            try {
                gatt?.discoverServices()
            } catch (e: SecurityException) {
                Log.w(TAG, "discoverServices denied: ${e.message}")
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "service discovery failed: $status")
                scheduleReconnect()
                return
            }
            val service = gatt?.getService(BleUuids.SERVICE)
            if (service == null) {
                Log.e(TAG, "service ${BleUuids.SERVICE} not found")
                WearState.setConnection("未找到桥接服务")
                scheduleReconnect()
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
                WearState.setConnection("未找到可订阅特征值")
                scheduleReconnect()
                return
            }
            // 每次重新发现服务都视为新链路，重置握手状态，
            // 否则上一次连接残留的 offerSent 会让本次不再发起握手。
            offerSent = false
            handshakeAttempts = 0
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
        WearState.setConnection("订阅特征值")
        subscribeNext()
    }

    /** 一次只写一个 CCCD；回调或超时后再推进下一个，避免被系统拒绝。 */
    private fun subscribeNext() {
        val characteristic = subscribeQueue.removeFirstOrNull()
        if (characteristic == null) {
            pendingCccdUuid = null
            pendingCccdToken++
            Log.d(TAG, "all CCCD writes finished offerSent=$offerSent session=${session != null}")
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
        // CCCD 订阅完成意味着当前 GATT 链路已经就绪。旧链路残留的 session/offerSent
        // 曾让这里直接 return，界面则永远停在“订阅特征值”，手机端收不到任何写请求。
        if (session != null) {
            Log.w(TAG, "clearing stale session before handshake")
            session = null
        }
        if (offerSent) {
            Log.w(TAG, "resetting stale offerSent before handshake")
            offerSent = false
        }
        // 订阅已完成，连接阶段看门狗不再适用；后续由握手看门狗接管。
        connectionJob?.cancel()
        offerSent = true
        handshakeJob?.cancel()
        handshakeJob = scope.launch {
            // 握手整体看门狗：同一条链路反复失败时改走重连，避免永远停在配对界面。
            delay(8_000)
            if (session != null || !scope.isActive) return@launch
            handshakeAttempts++
            resumeJob?.cancel()
            if (handshakeAttempts >= 3) {
                Log.w(TAG, "handshake stuck after $handshakeAttempts attempts, reconnecting")
                scheduleReconnect()
                return@launch
            }
            Log.w(TAG, "handshake incomplete after 8s, retrying")
            offerSent = false
            startHandshake()
        }
        if (WearPrefs.peerPublicKey(context) == null) {
            sendPairOffer()
            return
        }
        Log.d(TAG, "sending SessionResume")
        val pair = pairChar
        if (pair == null) {
            Log.w(TAG, "pair characteristic missing, falling back to PairOffer")
            sendPairOffer()
            return
        }
        write(pair, MessageCodec.encode(BridgeMessage.SessionResume(0)))
        WearState.setConnection("恢复会话")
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
        WearState.setConnection("等待配对确认")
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
                WearState.setConnection("等待手机确认配对")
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
                        reconnectAttempts = 0
                        handshakeAttempts = 0
                        reassembler = FrameReassembler()
                        WearState.pairingReady.value = true
                        WearState.setConnection("已加密连接")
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
                        reconnectAttempts = 0
                        handshakeAttempts = 0
                        reassembler = FrameReassembler()
                        WearState.pairingReady.value = true
                        WearState.setConnection("已加密连接")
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
