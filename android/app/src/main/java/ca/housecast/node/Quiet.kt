package ca.housecast.node

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Keeps everything except HouseCast (media) silent on a node phone:
 * ringtones, notifications, alarms, system/touch/charging sounds, keypad tones.
 *
 * Two levels:
 *  - "volumes": those streams' volumes held at 0 (works everywhere).
 *  - "dnd": additionally Do Not Disturb with only media allowed, which also
 *    stops sounds that ignore stream volumes. Needs the user to grant
 *    Do Not Disturb access once (Settings > Notification policy access).
 *
 * Called on start and on every heartbeat, so anything that turns a sound
 * back on is undone within seconds.
 */
object Quiet {
    private const val TAG = "HouseCastQuiet"
    private val STREAMS = intArrayOf(
        AudioManager.STREAM_NOTIFICATION,
        AudioManager.STREAM_SYSTEM,
        AudioManager.STREAM_ALARM,
        AudioManager.STREAM_DTMF,
        AudioManager.STREAM_RING,
    )
    private val NAMES = mapOf(
        AudioManager.STREAM_NOTIFICATION to "notifications",
        AudioManager.STREAM_SYSTEM to "system",
        AudioManager.STREAM_ALARM to "alarms",
        AudioManager.STREAM_DTMF to "keypad",
        AudioManager.STREAM_RING to "ringer",
    )

    fun hasDndAccess(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 23 &&
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).isNotificationPolicyAccessGranted

    /** Applies quiet mode; returns the status reported to the admin. */
    fun enforce(ctx: Context, enabled: Boolean): String {
        if (!enabled) return "off"
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val dnd = hasDndAccess(ctx)
        if (dnd && Build.VERSION.SDK_INT >= 23) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            try {
                // Priority-only DND where the only allowed category is media
                // (API 28+; before that, priority mode never blocked media).
                val categories = if (Build.VERSION.SDK_INT >= 28) NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA else 0
                val want = NotificationManager.Policy(categories, 0, 0)
                val cur = nm.notificationPolicy
                if (cur.priorityCategories != want.priorityCategories) nm.notificationPolicy = want
                if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_PRIORITY) {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                }
                if (audio.ringerMode != AudioManager.RINGER_MODE_SILENT) audio.ringerMode = AudioManager.RINGER_MODE_SILENT
            } catch (e: Exception) {
                Log.w(TAG, "DND: ${e.message}")
            }
        }
        val loud = mutableListOf<String>()
        for (s in STREAMS) {
            try {
                if (audio.getStreamVolume(s) != 0) audio.setStreamVolume(s, 0, 0)
            } catch (e: SecurityException) {
                // Ringer-linked streams can't go to 0 without DND access on Android 7+.
            } catch (e: Exception) {
                Log.w(TAG, "stream $s: ${e.message}")
            }
            // Some phones won't take a stream below 1 (often alarms); DND covers those.
            if (audio.getStreamVolume(s) != 0) loud += NAMES[s] ?: "stream $s"
        }
        return when {
            dnd -> "dnd"
            loud.isEmpty() -> "volumes"
            else -> "partial: " + loud.joinToString(", ")
        }
    }
}
