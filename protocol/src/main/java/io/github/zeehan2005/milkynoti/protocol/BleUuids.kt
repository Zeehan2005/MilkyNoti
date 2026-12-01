package io.github.zeehan2005.milkynoti.protocol

import java.util.UUID

object BleUuids {
    const val SERVICE_STRING = "9a7b2c10-4d5e-4f60-8a21-3b7c9d0e1f42"
    val SERVICE: UUID = UUID.fromString(SERVICE_STRING)

    const val SHORT_PAIR = "0001"
    const val SHORT_CTRL = "0002"
    const val SHORT_NOTIFY_OUT = "0003"
    const val SHORT_ACTION_IN = "0004"
    const val SHORT_DEVICE_INFO = "0005"

    val PAIR = characteristic(SHORT_PAIR)
    val CTRL = characteristic(SHORT_CTRL)
    val NOTIFY_OUT = characteristic(SHORT_NOTIFY_OUT)
    val ACTION_IN = characteristic(SHORT_ACTION_IN)
    val DEVICE_INFO = characteristic(SHORT_DEVICE_INFO)

    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun characteristic(short: String): UUID =
        UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
}
