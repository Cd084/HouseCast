package ca.housecast.node

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Brings the node back after a reboot or app update (power cuts happen). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (Prefs(context).enabled) NodeService.startForegroundCompat(context)
        }
    }
}
