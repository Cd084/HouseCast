package ca.housecast.controller

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates HouseCast Remote from the HouseCast server, which mirrors the
 * latest GitHub Release. Android shows its own "install update?" screen.
 */
object SelfUpdater {
    data class Offer(val version: String, val code: Int, val url: String)

    /** Downloads and starts the install; returns an error message or null. Call off the main thread. */
    fun install(ctx: Context, serverBase: String, o: Offer): String? = try {
        val url = if (o.url.startsWith("http")) o.url else serverBase + o.url
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 30000
        val pi = ctx.packageManager.packageInstaller
        val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        pi.openSession(id).use { session ->
            c.inputStream.use { input ->
                session.openWrite("housecast-remote.apk", 0, c.contentLengthLong.takeIf { it > 0 } ?: -1L).use { out ->
                    input.copyTo(out, 1 shl 16)
                    session.fsync(out)
                }
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            session.commit(PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallReceiver::class.java), flags).intentSender)
        }
        null
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
            ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
