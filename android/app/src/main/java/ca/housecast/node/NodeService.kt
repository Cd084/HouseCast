package ca.housecast.node

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import ca.housecast.node.snap.SnapClient
import ca.housecast.node.ui.MainActivity
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Live status for the UI. */
object NodeState {
    @Volatile var quiet: String = ""
    @Volatile var admin: String = "starting"
    @Volatile var adminUrl: String = ""
    @Volatile var approved: Boolean? = null
    @Volatile var assignedName: String = ""
    @Volatile var bt: String = ""
    @Volatile var route: OutputRoute? = null
    @Volatile var lastCalibration: String = ""
    @Volatile var client: SnapClient? = null
}

/**
 * The node: a foreground service that keeps the Snapcast stream playing,
 * checks in with the admin, keeps Bluetooth connected, and runs calibration
 * on request. Runs until the app is disabled in its settings screen.
 */
class NodeService : Service() {
    private lateinit var prefs: Prefs
    private lateinit var audio: AudioManager
    private lateinit var bt: BtKeeper
    private lateinit var exec: ScheduledExecutorService
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var snap: SnapClient? = null
    private var admin: AdminLink? = null
    private var heartbeatSec = 10
    private var deviceCallback: Any? = null
    @Volatile private var calibrating = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        bt = BtKeeper(this, prefs)
        goForeground("Starting…")

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "housecast:node").apply { setReferenceCounted(false); acquire() }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "housecast:node").apply { setReferenceCounted(false); acquire() }

        if (prefs.maxMediaVolume) {
            // The phone is a line-level source; the amp/radio does volume.
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
        }
        NodeState.quiet = Quiet.enforce(this, prefs.quietPhone)
        bt.start()
        watchRoutes()

        exec = Executors.newSingleThreadScheduledExecutor()
        exec.execute { connectAdmin() }
        exec.scheduleWithFixedDelay({ safely { bt.tick().also { NodeState.bt = it } } }, 3, 20, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CALIBRATE -> exec.execute { calibrate() }
            ACTION_IDENTIFY -> exec.execute { safely { Tones.identify() } }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        exec.shutdownNow()
        snap?.stop()
        NodeState.client = null
        bt.stop()
        if (Build.VERSION.SDK_INT >= 23) (deviceCallback as? AudioDeviceCallback)?.let { audio.unregisterAudioDeviceCallback(it) }
        wakeLock?.release()
        wifiLock?.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------ admin

    private fun connectAdmin() {
        safely {
            var url = prefs.adminUrl
            if (url.isBlank()) {
                NodeState.admin = "looking for HouseCast server…"
                url = AdminLink.discover(this).orEmpty()
            }
            if (url.isBlank()) {
                NodeState.admin = "server not found; enter its address in settings"
                fallbackToCachedSnapserver()
                exec.schedule({ connectAdmin() }, 30, TimeUnit.SECONDS)
                return@safely
            }
            NodeState.adminUrl = url
            val link = AdminLink(url, prefs.nodeToken)
            val info = JSONObject()
                .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("android", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("app", BuildConfig.VERSION_NAME)
            try {
                val cfg = link.register(prefs.nodeId, prefs.nodeName, info)
                admin = link
                NodeState.admin = "connected to $url"
                applyConfig(cfg)
                exec.schedule({ heartbeat() }, 1, TimeUnit.SECONDS)
            } catch (e: Exception) {
                NodeState.admin = "can't reach $url (${e.message})"
                fallbackToCachedSnapserver()
                exec.schedule({ connectAdmin() }, 15, TimeUnit.SECONDS)
            }
        }
    }

    private fun heartbeat() {
        val link = admin ?: return
        try {
            val cfg = link.heartbeat(prefs.nodeId, status())
            NodeState.admin = "connected to ${NodeState.adminUrl}"
            applyConfig(cfg)
            for (c in cfg.commands) handleCommand(c)
        } catch (e: AdminLink.AdminException) {
            if (e.code == 404) {
                // Admin forgot us (DB reset / "Forget"): register again.
                admin = null
                exec.execute { connectAdmin() }
                return
            }
            NodeState.admin = e.message ?: "admin error"
        } catch (e: Exception) {
            NodeState.admin = "lost admin: ${e.message}"
        }
        if (!exec.isShutdown) exec.schedule({ heartbeat() }, heartbeatSec.toLong(), TimeUnit.SECONDS)
    }

    private fun applyConfig(cfg: AdminLink.Config) {
        heartbeatSec = cfg.heartbeatSec.coerceIn(3, 60)
        NodeState.approved = cfg.approved
        NodeState.assignedName = cfg.name
        prefs.lastSnapHost = cfg.snapHost
        prefs.lastSnapPort = cfg.snapPort
        ensureSnap(cfg.snapHost, cfg.snapPort)
        AppUpdater.onOffer(this, cfg.update, force = "update" in cfg.commands)
        updateNotification()
    }

    private fun fallbackToCachedSnapserver() {
        if (snap == null && prefs.lastSnapHost.isNotBlank()) ensureSnap(prefs.lastSnapHost, prefs.lastSnapPort)
    }

    private fun ensureSnap(host: String, port: Int) {
        val target = "$host:$port"
        if (snap?.target == target) return
        snap?.stop()
        snap = SnapClient(host, port, prefs.nodeId, prefs.nodeName, BuildConfig.VERSION_NAME).also {
            it.start()
            NodeState.client = it
        }
    }

    private fun handleCommand(cmd: String) {
        Log.i(TAG, "command: $cmd")
        when (cmd) {
            "calibrate" -> exec.execute { calibrate() }
            "identify" -> Thread { safely { Tones.identify() } }.start()
            "bt_connect" -> NodeState.bt = bt.tick(force = true)
            "reconnect" -> { snap?.stop(); snap = null; fallbackToCachedSnapserver() }
            // START_STICKY brings the service straight back in a fresh process.
            "restart" -> android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun status(): JSONObject {
        val c = snap
        val p = c?.player
        val route = OutputRoute.current(audio).also { NodeState.route = it }
        val j = JSONObject()
            .put("route", route.key)
            .put("route_name", route.name)
            .put("snap_connected", c?.connected == true)
            .put("playing", p?.engine?.synced == true)
            .put("app_version", BuildConfig.VERSION_NAME)
            .put("quiet", Quiet.enforce(this, prefs.quietPhone).also { NodeState.quiet = it })
        if (p != null) {
            j.put("sync_error_ms", p.engine.errorUs / 1000.0)
            j.put("buffer_ms", p.engine.queuedMs())
            j.put("underruns", p.engine.underruns)
        }
        registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { b ->
            val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level >= 0) j.put("battery", level * 100 / scale)
            j.put("charging", b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
            // Voltage/health let the admin spot worn batteries that show a fine %
            // but sag under load (and would brown out off the charger).
            val mv = b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
            if (mv in 2500..5000) j.put("battery_mv", mv)
            val temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (temp != Int.MIN_VALUE) j.put("battery_temp_c", temp / 10.0)
            j.put("battery_health", when (b.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "good"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
                BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
                BatteryManager.BATTERY_HEALTH_COLD -> "cold"
                BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
                else -> "unknown"
            })
        }
        @Suppress("DEPRECATION")
        val rssi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo?.rssi
        if (rssi != null && rssi > -127) j.put("wifi_rssi", rssi)
        return j
    }

    // ------------------------------------------------------------ calibration

    private fun calibrate() {
        if (calibrating) return
        calibrating = true
        val route = OutputRoute.current(audio)
        NodeState.lastCalibration = "calibrating ${route.name}…"
        snap?.setDucked(true)
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                // Mic access from a service needs the microphone FGS type
                // (may be refused if we were started from boot on Android 14).
                runCatching {
                    startForeground(NOTIF_ID, notification("Calibrating…"),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                }
            }
            Thread.sleep(300)
            val r = Calibrator.run()
            NodeState.lastCalibration = "${route.name}: ${r.latencyMs} ms (${r.samplesMs.joinToString { "%.0f".format(it) }})"
            admin?.calibration(prefs.nodeId, route.key, r.latencyMs, r.samplesMs)
        } catch (e: Exception) {
            NodeState.lastCalibration = "calibration failed: ${e.message}"
            Log.w(TAG, "calibration failed", e)
        } finally {
            snap?.setDucked(false)
            calibrating = false
            updateNotification()
        }
    }

    // ------------------------------------------------------------ routes

    private fun watchRoutes() {
        if (Build.VERSION.SDK_INT < 23) return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = routeChanged()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = routeChanged()
        }
        audio.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
        deviceCallback = cb
    }

    private fun routeChanged() {
        val r = OutputRoute.current(audio)
        if (r == NodeState.route) return
        Log.i(TAG, "output route -> $r")
        NodeState.route = r
        // Move the audio to the new output: reopen the track aimed at it.
        val device = OutputRoute.bluetoothDevice(audio, prefs.btDevice)
        NodeState.client?.player?.let { p -> exec.execute { safely { p.reopen(device) } } }
        // Android keeps a separate media volume per output, so a Bluetooth
        // speaker comes up at whatever it was last set to (often low). Set it
        // again now, and once more after the speaker has synced its own
        // volume with the phone (absolute volume), which can lower it again.
        if (prefs.maxMediaVolume && !exec.isShutdown) {
            val max = { safely { audio.setStreamVolume(AudioManager.STREAM_MUSIC, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0) } }
            exec.execute(max)
            exec.schedule(max, 3, TimeUnit.SECONDS)
        }
        // Tell the admin right away so it switches this node's latency offset.
        if (admin != null && !exec.isShutdown) exec.execute { safely { admin?.heartbeat(prefs.nodeId, status()) } }
        updateNotification()
    }

    // ------------------------------------------------------------ notification

    private fun goForeground(text: String) {
        val n = notification(text)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun updateNotification() {
        val name = NodeState.assignedName.ifBlank { prefs.nodeName }
        val text = when (NodeState.approved) {
            false -> "$name · waiting for approval"
            else -> "$name · ${NodeState.route?.name ?: ""}"
        }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val b = if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "HouseCast node", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        return b.setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("HouseCast")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "error", e)
        }
    }

    companion object {
        private const val TAG = "HouseCast/Node"
        private const val CHANNEL = "node"
        private const val NOTIF_ID = 1
        const val ACTION_CALIBRATE = "ca.housecast.node.CALIBRATE"
        const val ACTION_IDENTIFY = "ca.housecast.node.IDENTIFY"

        fun startForegroundCompat(ctx: Context, action: String? = null) {
            val i = Intent(ctx, NodeService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }
}
