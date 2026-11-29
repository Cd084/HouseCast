package ca.housecast.node

import android.content.Context
import android.os.Build
import java.util.UUID

/** Node settings (plain SharedPreferences). */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("housecast", Context.MODE_PRIVATE)

    /** Stable identity; also the Snapcast client ID. */
    val nodeId: String
        get() = sp.getString("node_id", null) ?: ("hc-" + UUID.randomUUID().toString().replace("-", "").take(16))
            .also { sp.edit().putString("node_id", it).apply() }

    var nodeName: String
        get() = sp.getString("node_name", null) ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        set(v) = sp.edit().putString("node_name", v).apply()

    /** e.g. http://192.168.129.57:8080 — blank means discover via mDNS. */
    var adminUrl: String
        get() = sp.getString("admin_url", "") ?: ""
        set(v) = sp.edit().putString("admin_url", v.trim().trimEnd('/')).apply()

    var nodeToken: String
        get() = sp.getString("node_token", "") ?: ""
        set(v) = sp.edit().putString("node_token", v.trim()).apply()

    /** MAC of the Bluetooth speaker to keep connected, blank for none. */
    var btDevice: String
        get() = sp.getString("bt_device", "") ?: ""
        set(v) = sp.edit().putString("bt_device", v).apply()

    var maxMediaVolume: Boolean
        get() = sp.getBoolean("max_media_volume", true)
        set(v) = sp.edit().putBoolean("max_media_volume", v).apply()

    /** Silence ringer, notifications, alarms and system sounds (see Quiet). */
    var quietPhone: Boolean
        get() = sp.getBoolean("quiet_phone", true)
        set(v) = sp.edit().putBoolean("quiet_phone", v).apply()

    var enabled: Boolean
        get() = sp.getBoolean("enabled", true)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    /** Last snapserver the admin gave us, so we can play even if the admin is down. */
    var lastSnapHost: String
        get() = sp.getString("snap_host", "") ?: ""
        set(v) = sp.edit().putString("snap_host", v).apply()
    var lastSnapPort: Int
        get() = sp.getInt("snap_port", 1704)
        set(v) = sp.edit().putInt("snap_port", v).apply()
}
