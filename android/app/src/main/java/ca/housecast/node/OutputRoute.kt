package ca.housecast.node

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Where audio is going right now. The key picks which latency calibration the
 * admin applies: a phone on aux and the same phone on a Bluetooth radio need
 * very different offsets.
 */
data class OutputRoute(val key: String, val name: String) {
    companion object {
        fun current(am: AudioManager): OutputRoute {
            if (Build.VERSION.SDK_INT < 23) {
                @Suppress("DEPRECATION")
                return when {
                    am.isBluetoothA2dpOn -> OutputRoute("bt", "Bluetooth")
                    am.isWiredHeadsetOn -> OutputRoute("wired", "Wired/aux")
                    else -> OutputRoute("speaker", "Phone speaker")
                }
            }
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }?.let { d ->
                val addr = if (Build.VERSION.SDK_INT >= 28) d.address.orEmpty() else ""
                val name = d.productName?.toString().orEmpty().ifBlank { "Bluetooth" }
                return OutputRoute("bt:" + addr.ifBlank { name }, name)
            }
            devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
                    (Build.VERSION.SDK_INT >= 26 && it.type == AudioDeviceInfo.TYPE_USB_HEADSET)
            }?.let { return OutputRoute("usb", "USB audio") }
            devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_LINE_ANALOG || it.type == AudioDeviceInfo.TYPE_AUX_LINE
            }?.let { return OutputRoute("wired", "Wired/aux") }
            devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_HDMI }?.let { return OutputRoute("hdmi", "HDMI") }
            return OutputRoute("speaker", "Phone speaker")
        }

        /**
         * The connected Bluetooth (A2DP) output to send audio to: the node's
         * chosen speaker [mac] if Android tells us addresses (API 28+), else
         * any connected one. Null when none is connected or on API < 23.
         */
        fun bluetoothDevice(am: AudioManager, mac: String): AudioDeviceInfo? {
            if (Build.VERSION.SDK_INT < 23) return null
            val bt = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            if (bt.isEmpty()) return null
            if (Build.VERSION.SDK_INT >= 28 && mac.isNotBlank()) {
                bt.firstOrNull { it.address.equals(mac, ignoreCase = true) }?.let { return it }
            }
            return bt.first()
        }
    }
}
