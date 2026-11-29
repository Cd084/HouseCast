package ca.housecast.node

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import ca.housecast.node.ui.MainActivity
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-update from the HouseCast server (which mirrors GitHub Releases).
 *
 * The admin includes {"update": {"version", "code", "url"}} in its replies
 * when a newer app is available. We post a notification; tapping it opens
 * the app, which downloads the APK from the server and hands it to Android's
 * PackageInstaller. Android then asks the user to confirm (apps can't update
 * themselves silently unless they're device owner).
 */
object AppUpdater {
    private const val TAG = "HouseCast/Update"
    private const val CHANNEL = "updates"
    private const val NOTIF_ID = 2
    const val ACTION_INSTALL = "ca.housecast.node.INSTALL_UPDATE"

    data class Offer(val version: String, val code: Int, val url: String)

    @Volatile var offer: Offer? = null
    @Volatile var status: String = ""
    private var notifiedCode = 0

    fun currentCode(): Int = BuildConfig.VERSION_CODE

    /** Called with each admin reply. [force] re-posts the notification (admin pressed Update). */
    fun onOffer(ctx: Context, o: Offer?, force: Boolean = false) {
        offer = o?.takeIf { it.code > currentCode() }
        val off = offer ?: return
        if (force || notifiedCode != off.code) {
            notifiedCode = off.code
            notify(ctx, off)
        }
    }

    private fun notify(ctx: Context, o: Offer) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val b = if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_HIGH))
            Notification.Builder(ctx, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(ctx).setPriority(Notification.PRIORITY_HIGH)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val open = PendingIntent.getActivity(
            ctx, 1, Intent(ctx, MainActivity::class.java).setAction(ACTION_INSTALL), flags,
        )
        nm.notify(
            NOTIF_ID,
            b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("HouseCast update ${o.version}")
                .setContentText("Tap to install (you're on ${BuildConfig.VERSION_NAME})")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    /** Download + install. Call off the main thread, from a visible activity. */
    fun install(ctx: Context, adminUrl: String) {
        val o = offer ?: run { status = "no update available"; return }
        try {
            status = "downloading ${o.version}…"
            val url = if (o.url.startsWith("http")) o.url else adminUrl.trimEnd('/') + o.url
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 10000
            c.readTimeout = 30000
            val pi = ctx.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            val id = pi.createSession(params)
            pi.openSession(id).use { session ->
                c.inputStream.use { input ->
                    session.openWrite("housecast-node.apk", 0, c.contentLength.toLong().takeIf { it > 0 } ?: -1L).use { out ->
                        input.copyTo(out, 1 shl 16)
                        session.fsync(out)
                    }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val cb = PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallReceiver::class.java), flags)
                status = "installing ${o.version}…"
                session.commit(cb.intentSender)
            }
        } catch (e: Exception) {
            Log.e(TAG, "update failed", e)
            status = "update failed: ${e.message}"
        }
    }
}

/** PackageInstaller results: launches Android's confirm screen when it needs the user. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                AppUpdater.status = "confirm the install on screen"
                ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> AppUpdater.status = "updated"
            else -> AppUpdater.status = "update failed: " +
                (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown") +
                " (a build signed with a different key must be uninstalled first)"
        }
    }
}
