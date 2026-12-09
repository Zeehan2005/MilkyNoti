package io.github.zeehan2005.milkynoti.phone

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.util.Log
import io.github.zeehan2005.milkynoti.protocol.BleUuids
import io.github.zeehan2005.milkynoti.protocol.BridgeMessage
import io.github.zeehan2005.milkynoti.protocol.Crypto
import io.github.zeehan2005.milkynoti.protocol.Frame
import io.github.zeehan2005.milkynoti.protocol.FrameFlags
import io.github.zeehan2005.milkynoti.protocol.MessageCodec
import io.github.zeehan2005.milkynoti.protocol.NotificationKey
import io.github.zeehan2005.milkynoti.protocol.SessionState
import io.github.zeehan2005.milkynoti.protocol.decodeFrame
import io.github.zeehan2005.milkynoti.protocol.encodeFrame
import io.github.zeehan2005.milkynoti.protocol.maxPlaintextChunk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.security.KeyFactory
import java.security.KeyPair
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import kotlin.math.ceil

@Suppress("DEPRECATION")
class BlePeripheral(
    private val context: Context,
    private val onLinkStateChange: (String) -> Unit,
) {

    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = manager?.adapter
    private var server: BluetoothGattServer? = null
    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            Log.d(TAG, "advertising started")
        }

        override fun onStartFailure(errorCode: Int) {
            // 断开后立即重启广播时系统可能尚未释放上一次广播，忽略即可。
            if (errorCode == AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED) {
                Log.d(TAG, "advertising already active")
                return
            }
            Log.w(TAG, "advertising failed: $errorCode")
            onLinkStateChange("广播失败：$errorCode")
        }
    }
    private var connectedDevice: BluetoothDevice? = null
    private val localKeys: KeyPair = PhoneIdentity.identity(context)
    private val preferences = BridgePrefs(context.bridgeDataStore)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var mtu = 23
    private var rxCounter = 0L
    private var msgCounter = 0L
    private val reassembler = io.github.zeehan2005.milkynoti.protocol.FrameReassembler()

    /** 当前生效的会话；配对确认后才会赋值。 */
    var session: SessionState? = null
        private set
    var pendingFingerprint: String? = null
        private set

    private var pendingKey: ByteArray? = null
    private var pendingPeerPublic: PublicKey? = null
    private var pendingSessionId = 0

    fun start() {
        if (server != null) return
        val manager = manager ?: run {
            onLinkStateChange("蓝牙不可用")
            return
        }
        server = try {
            manager.openGattServer(context, gattCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "openGattServer denied: ${e.message}")
            return
        }
        val service = BluetoothGattService(BleUuids.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        val pair = BluetoothGattCharacteristic(
            BleUuids.PAIR,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        pair.addDescriptor(cccd())
        service.addCharacteristic(pair)

        val ctrl = BluetoothGattCharacteristic(
            BleUuids.CTRL,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        ctrl.addDescriptor(cccd())
        service.addCharacteristic(ctrl)

        val notifyOut = BluetoothGattCharacteristic(
            BleUuids.NOTIFY_OUT,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        notifyOut.addDescriptor(cccd())
        service.addCharacteristic(notifyOut)

        service.addCharacteristic(
            BluetoothGattCharacteristic(
                BleUuids.ACTION_IN,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
        )
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                BleUuids.DEVICE_INFO,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ).apply { value = "NB-1.0".toByteArray() }
        )

        val result = try {
            server?.addService(service)
        } catch (e: SecurityException) {
            Log.w(TAG, "addService denied: ${e.message}")
            return
        }
        Log.d(TAG, "addService result=$result")

        onLinkStateChange("等待手表连接")
        startAdvertising()
    }

    /**
     * 广播必须能重复启动：系统在建立 GATT 连接后会停止广播，
     * 断开后若不显式重启，手表将永远扫不到手机，表现为「重连失败」。
     */
    private fun startAdvertising() {
        val advertiser = adapter?.bluetoothLeAdvertiser ?: run {
            onLinkStateChange("蓝牙不可用")
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(BleUuids.SERVICE))
            .setIncludeDeviceName(false)
            .build()
        try {
            advertiser.startAdvertising(settings, data, advertiseCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "startAdvertising denied: ${e.message}")
        }
    }

    fun stop() {
        try {
            adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "stopAdvertising denied: ${e.message}")
        }
        try {
            server?.close()
        } catch (e: SecurityException) {
            Log.w(TAG, "close denied: ${e.message}")
        }
        server = null
        connectedDevice = null
        onLinkStateChange("未连接")
    }

    /** 忘记设备时丢弃当前会话并断开链路，防止手表继续用旧密钥恢复会话。 */
    fun forget() {
        session = null
        pendingFingerprint = null
        pendingPeerPublic = null
        pendingKey = null
        rxCounter = 0
        connectedDevice?.let { device ->
            try {
                server?.cancelConnection(device)
            } catch (e: SecurityException) {
                Log.w(TAG, "cancelConnection denied: ${e.message}")
            }
        }
        connectedDevice = null
        onLinkStateChange("等待手表连接")
    }

    /** 用户在手机上确认指纹后调用。 */
    fun confirmPairing(): Boolean {
        val key = pendingKey
        val fingerprint = pendingFingerprint
        if (key == null || fingerprint == null) {
            Log.w(TAG, "confirmPairing ignored: no pending offer")
            return false
        }
        session = SessionState(pendingSessionId, key)
        rxCounter = 0
        onLinkStateChange("已连接 - 通知会同步到手表")
        pendingPeerPublic?.let { PhoneIdentity.savePeerPublic(context, it) }
        val message = BridgeMessage.PairConfirm(fingerprint, pendingSessionId)
        Log.d(TAG, "confirmPairing fp=$fingerprint session=$pendingSessionId")
        notify(BleUuids.CTRL, MessageCodec.encode(message))
        // 会话密钥生效后立刻补一次通知栏中已有的通知。
        NotificationCaptureService.syncActive()
        return true
    }

    fun send(message: BridgeMessage) {
        val current = session ?: run {
            Log.w(TAG, "send ${message::class.simpleName} ignored: no session")
            return
        }
        val device = connectedDevice ?: run {
            Log.w(TAG, "send ${message::class.simpleName} ignored: no connected device")
            return
        }
        val bytes = MessageCodec.encode(message)
        val chunkSize = maxPlaintextChunk(mtu).coerceAtLeast(64)
        val count = maxOf(1, ceil(bytes.size.toDouble() / chunkSize).toInt())
        val id = ++msgCounter
        for (i in 0 until count) {
            val from = i * chunkSize
            val to = minOf(from + chunkSize, bytes.size)
            val flags = (if (i == 0) FrameFlags.SYN else 0) or
                (if (i == count - 1) FrameFlags.END or FrameFlags.ACK_REQ else 0)
            val header = Frame(id, i, count, flags, ByteArray(0))
            val counter = current.nextTxCounter()
            val cipher = Crypto.encrypt(
                key = current.key,
                nonce = Crypto.nonce(current.sessionId, counter),
                aad = header.aad,
                plaintext = bytes.copyOfRange(from, to),
            )
            notify(BleUuids.NOTIFY_OUT, encodeFrame(header.copy(ciphertext = cipher)))
        }
        Log.d(TAG, "sent ${message::class.simpleName} in $count frame(s)")
    }

    private fun cccd(): BluetoothGattDescriptor = BluetoothGattDescriptor(
        BleUuids.CCCD,
        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
    ).apply { value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE }

    private fun notify(characteristicUuid: java.util.UUID, value: ByteArray) {
        val device = connectedDevice
        if (device == null) {
            Log.w(TAG, "notify $characteristicUuid failed: no connected device")
            return
        }
        val characteristic = server?.getService(BleUuids.SERVICE)?.getCharacteristic(characteristicUuid)
        if (characteristic == null) {
            Log.w(TAG, "notify $characteristicUuid failed: characteristic missing")
            return
        }
        val ok = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server?.notifyCharacteristicChanged(device, characteristic, false, value)
            } else {
                characteristic.value = value
                server?.notifyCharacteristicChanged(device, characteristic, false)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "notifyCharacteristicChanged denied: ${e.message}")
            null
        }
        Log.d(TAG, "notify $characteristicUuid size=${value.size} result=$ok")
    }

    private fun respond(device: BluetoothDevice, requestId: Int, status: Int, offset: Int, value: ByteArray? = null) {
        try {
            server?.sendResponse(device, requestId, status, offset, value)
        } catch (e: SecurityException) {
            Log.w(TAG, "sendResponse denied: ${e.message}")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothGatt.STATE_CONNECTED) {
                connectedDevice = device
                // 记住已识别的手表，下次由手表直接按此地址回连。
                scope.launch { preferences.setPeerAddress(device.address) }
                Log.d(TAG, "connected device=${device.address}")
                onLinkStateChange("正在协商会话")
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                if (connectedDevice == device) connectedDevice = null
                session = null
                pendingFingerprint = null
                pendingKey = null
                onLinkStateChange("等待手表连接")
                // 断开后系统可能已停止广播，必须重启，否则手表重连时扫不到手机。
                startAdvertising()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            this@BlePeripheral.mtu = mtu
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val value = characteristic.value ?: ByteArray(0)
            respond(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            Log.d(TAG, "write request ${characteristic.uuid} size=${value.size}")
            when (characteristic.uuid) {
                BleUuids.PAIR -> {
                    val decoded = runCatching { MessageCodec.decode(value) }.getOrNull()
                    if (decoded is BridgeMessage.SessionResume) handleResume() else handlePairOffer(value)
                }
                BleUuids.CTRL -> runCatching { MessageCodec.decode(value) }
                    .getOrNull()
                    ?.let { message ->
                        if (message is BridgeMessage.Ack) Log.d(TAG, "ack ${message.msgId}")
                    }
                BleUuids.ACTION_IN -> handleActionFrame(value)
            }
        }
    }

    /** 已确认过的手表重连时直接恢复会话，不再要求用户核对指纹。 */
    private fun handleResume() {
        if (session != null) return
        val peer = PhoneIdentity.peerPublic(context)
        if (peer == null) {
            Log.w(TAG, "SessionResume ignored: no trusted watch")
            return
        }
        val key = Crypto.deriveSessionKey(
            Crypto.ecdh(localKeys.private, peer),
            localKeys.public.encoded,
            peer.encoded,
        )
        val sessionId = (System.nanoTime() and Int.MAX_VALUE.toLong()).toInt()
        session = SessionState(sessionId, key)
        rxCounter = 0
        pendingFingerprint = null
        pendingKey = null
        onLinkStateChange("已连接 - 通知会同步到手表")
        notify(BleUuids.CTRL, MessageCodec.encode(BridgeMessage.SessionResumeAck(sessionId)))
        Log.d(TAG, "session resumed id=$sessionId")
        // 重连期间产生的新通知需要补发，手表端会在 SyncStart 时清掉旧镜像。
        NotificationCaptureService.syncActive()
    }

    private fun handlePairOffer(value: ByteArray) {
        val offer = runCatching { MessageCodec.decode(value) }.getOrNull() as? BridgeMessage.PairOffer
        if (offer == null) {
            Log.w(TAG, "failed to decode watch PairOffer")
            return
        }
        val peerPublic = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(offer.publicKey))
        pendingPeerPublic = peerPublic
        val shared = Crypto.ecdh(localKeys.private, peerPublic)
        val key = Crypto.deriveSessionKey(shared, localKeys.public.encoded, offer.publicKey)
        pendingKey = key
        pendingFingerprint = offer.fingerprint
        pendingSessionId = (System.nanoTime() and Int.MAX_VALUE.toLong()).toInt()
        onLinkStateChange("等待配对确认")
        Log.d(TAG, "watch offer fp=${offer.fingerprint}, sending phone offer")
        notify(
            BleUuids.PAIR,
            MessageCodec.encode(
                BridgeMessage.PairOffer(localKeys.public.encoded, Crypto.fingerprint(localKeys.public.encoded)),
            ),
        )
        // 已确认过的指纹直接自动建立会话；只有新设备才要求用户核对指纹。
        scope.launch {
            val trusted = preferences.flow.first().trustedFingerprint
            if (trusted != null && trusted == offer.fingerprint) {
                Log.d(TAG, "auto-confirm known fingerprint")
                confirmPairing()
            } else {
                BridgeBus.pairingRequest(offer.fingerprint)
            }
        }
    }

    private fun handleActionFrame(value: ByteArray) {
        val current = session ?: return
        val frame = decodeFrame(value) ?: return
        val counter = rxCounter++
        if (!current.acceptRx(counter)) return
        val plaintextPart = runCatching {
            Crypto.decrypt(current.key, Crypto.nonce(current.sessionId, counter), frame.aad, frame.ciphertext)
        }.getOrNull() ?: return
        val full = reassembler.add(frame.copy(ciphertext = plaintextPart)) ?: return
        val message = runCatching { MessageCodec.decode(full) }.getOrNull() ?: return
        when (message) {
            is BridgeMessage.Dismiss -> {
                // key 格式：userId|packageName|id|tag|uid（见 NotificationKey）。
                // 之前误把 parts[1] 当 id、parts[2] 当 tag，导致 cancel 命不中通知。
                val parsed = NotificationKey.parse(message.key)
                Log.d(TAG, "dismiss key=${message.key} parsed=$parsed")
                if (parsed == null) {
                    Log.w(TAG, "dismiss ignored: bad key=${message.key}")
                    return
                }
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager)
                    ?.cancel(parsed.tag, parsed.id)
                ActionRegistry.drop(message.key)
            }
            is BridgeMessage.Reply -> {
                val action = ActionRegistry.take(message.key, message.actionId) ?: return
                val replyKey = action.replyKey ?: "key"
                val results = Bundle().apply { putCharSequence(replyKey, message.text) }
                val inputs = action.remoteInputs?.takeIf { it.isNotEmpty() }
                    ?: arrayOf(RemoteInput.Builder(replyKey).build())
                val intent = Intent().also { RemoteInput.addResultsToIntent(inputs, it, results) }
                runCatching { action.intent.send(context, 0, intent) }
            }
            is BridgeMessage.OpenOnPhone -> {
                // 优先执行通知自身的 contentIntent，与用户直接点击通知等价，可跳转到具体界面。
                val content = ActionRegistry.peek(message.key, ActionRegistry.CONTENT_ACTION_ID)
                val opened = content != null && runCatching { content.intent.send() }.isSuccess
                if (!opened) {
                    // 通知未提供 contentIntent 或发送失败时，回退到打开应用首页。
                    val launch = context.packageManager.getLaunchIntentForPackage(message.pkg)
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(launch) }
                    }
                }
            }
            else -> Unit
        }
    }

    private companion object {
        const val TAG = "BlePeripheral"
    }
}
