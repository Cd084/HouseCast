package ca.housecast.node

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/**
 * Keeps the node's Bluetooth speaker connected: radios get switched off,
 * walk out of range, or get grabbed by someone's phone. Every so often, if
 * the chosen speaker isn't connected, ask for it.
 *
 * Android has no public API to connect an A2DP device, so this calls the
 * hidden BluetoothA2dp.connect(). That works on most phones up to Android 12
 * (the kind of old phone this is for); newer ones may ignore it, in which
 * case the speaker's own auto-reconnect has to do the job.
 */
@SuppressLint("MissingPermission")
class BtKeeper(private val ctx: Context, private val prefs: Prefs) {
    private val adapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    @Volatile private var a2dp: BluetoothA2dp? = null

    fun start() {
        if (adapter == null || !hasPermission()) return
        adapter.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                a2dp = proxy as BluetoothA2dp
            }
            override fun onServiceDisconnected(profile: Int) {
                a2dp = null
            }
        }, BluetoothProfile.A2DP)
    }

    fun stop() {
        a2dp?.let { adapter?.closeProfileProxy(BluetoothProfile.A2DP, it) }
        a2dp = null
    }

    fun bondedDevices(): List<BluetoothDevice> =
        if (adapter == null || !hasPermission()) emptyList() else adapter.bondedDevices.orEmpty().sortedBy { it.name ?: it.address }

    fun isConnected(): Boolean {
        val mac = prefs.btDevice.ifBlank { return true }
        return a2dp?.connectedDevices?.any { it.address == mac } == true
    }

    /** Called periodically. Returns a short status for the UI. */
    fun tick(force: Boolean = false): String {
        val mac = prefs.btDevice
        if (mac.isBlank()) return "no Bluetooth speaker chosen"
        if (adapter == null) return "no Bluetooth on this phone"
        if (!hasPermission()) return "Bluetooth permission missing"
        @Suppress("DEPRECATION")
        if (!adapter.isEnabled) {
            if (Build.VERSION.SDK_INT < 33) adapter.enable()
            return "turning Bluetooth on"
        }
        val proxy = a2dp ?: return "waiting for Bluetooth service"
        if (proxy.connectedDevices.any { it.address == mac } && !force) return "speaker connected"
        val device = adapter.getRemoteDevice(mac)
        return try {
            val m = BluetoothA2dp::class.java.getMethod("connect", BluetoothDevice::class.java)
            m.invoke(proxy, device)
            "connecting to ${device.name ?: mac}"
        } catch (e: Exception) {
            Log.w(TAG, "A2DP connect failed", e)
            "can't reconnect automatically on this Android version"
        }
    }

    private fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "HouseCast/BT"
    }
}
