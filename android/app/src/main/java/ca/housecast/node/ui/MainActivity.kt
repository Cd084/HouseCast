package ca.housecast.node.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import ca.housecast.node.BtKeeper
import ca.housecast.node.BuildConfig
import ca.housecast.node.NodeService
import ca.housecast.node.NodeState
import ca.housecast.node.Prefs
import ca.housecast.node.Quiet
import ca.housecast.node.AppUpdater

/**
 * Setup and status screen. Plain Views (no AndroidX) so it runs on the
 * oldest phones. Once set up, the node runs from its service and this screen
 * is only needed to change settings or check on it.
 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var updateButton: Button
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            status.text = statusText()
            val o = AppUpdater.offer
            updateButton.visibility = if (o != null) View.VISIBLE else View.GONE
            if (o != null) updateButton.text = "Install update ${o.version} (you have ${BuildConfig.VERSION_NAME})"
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        requestPermissionsIfNeeded()

        val pad = dp(16)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        col.addView(TextView(this).apply {
            text = "HouseCast Node"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
        })
        status = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setPadding(0, dp(8), 0, dp(16))
        }
        col.addView(status)

        col.addView(label("Node name (the admin page can rename it)"))
        val name = edit(prefs.nodeName)
        col.addView(name)

        col.addView(label("Server address (blank = find automatically)"))
        val url = edit(prefs.adminUrl, "http://192.168.1.50:8080").apply { inputType = InputType.TYPE_TEXT_VARIATION_URI }
        col.addView(url)

        col.addView(label("Node token (only if the server requires one)"))
        val token = edit(prefs.nodeToken).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        col.addView(token)

        col.addView(label("Bluetooth speaker to keep connected"))
        val bt = BtKeeper(this, prefs)
        val devices = bt.bondedDevices()
        @Suppress("MissingPermission")
        val names = listOf("None (aux / USB / built-in)") + devices.map { "${it.name ?: "?"} (${it.address})" }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names)
            setSelection(devices.indexOfFirst { it.address == prefs.btDevice } + 1)
        }
        col.addView(spinner)

        val maxVol = CheckBox(this).apply {
            text = "Keep phone media volume at maximum (the amp controls volume)"
            isChecked = prefs.maxMediaVolume
        }
        col.addView(maxVol)
        val quiet = CheckBox(this).apply {
            text = "Quiet phone: silence ringer, notifications, alarms and system sounds (only HouseCast plays)"
            isChecked = prefs.quietPhone
        }
        col.addView(quiet)
        val enabled = CheckBox(this).apply {
            text = "Node enabled (starts on boot)"
            isChecked = prefs.enabled
        }
        col.addView(enabled)

        col.addView(button("Save & restart node") {
            prefs.nodeName = name.text.toString().ifBlank { prefs.nodeName }
            prefs.adminUrl = url.text.toString()
            prefs.nodeToken = token.text.toString()
            prefs.btDevice = devices.getOrNull(spinner.selectedItemPosition - 1)?.address.orEmpty()
            prefs.maxMediaVolume = maxVol.isChecked
            prefs.quietPhone = quiet.isChecked
            prefs.enabled = enabled.isChecked
            stopService(Intent(this, NodeService::class.java))
            if (prefs.enabled) ui.postDelayed({ NodeService.startForegroundCompat(this) }, 500)
            toast("Saved")
        })
        updateButton = button("Install update") { installUpdate() }.apply { visibility = View.GONE }
        col.addView(updateButton)
        col.addView(button("Calibrate delay (hold phone by the speaker)") {
            NodeService.startForegroundCompat(this, NodeService.ACTION_CALIBRATE)
        })
        col.addView(button("Identify (play beeps here)") {
            NodeService.startForegroundCompat(this, NodeService.ACTION_IDENTIFY)
        })
        if (Build.VERSION.SDK_INT >= 23) {
            col.addView(button("Allow Do Not Disturb access (fully silences other sounds)") {
                if (Quiet.hasDndAccess(this)) toast("Already allowed")
                else startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            })
            col.addView(button("Allow running in background (battery)") {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                if (pm.isIgnoringBatteryOptimizations(packageName)) {
                    toast("Already allowed")
                } else {
                    @Suppress("BatteryLife")
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                }
            })
        }
        col.addView(TextView(this).apply {
            text = "Node ID ${prefs.nodeId} · v${BuildConfig.VERSION_NAME}"
            setTextColor(Color.GRAY)
            textSize = 12f
            setPadding(0, dp(16), 0, 0)
        })

        setContentView(ScrollView(this).apply { addView(col, MATCH_PARENT, WRAP_CONTENT) })
        if (prefs.enabled) NodeService.startForegroundCompat(this)
        if (intent?.action == AppUpdater.ACTION_INSTALL) installUpdate()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == AppUpdater.ACTION_INSTALL) installUpdate()
    }

    private fun installUpdate() {
        val url = NodeState.adminUrl.ifBlank { prefs.adminUrl }
        if (url.isBlank()) return toast("Not connected to the HouseCast server yet")
        if (AppUpdater.offer == null) return toast("No update available")
        Thread { AppUpdater.install(this, url) }.start()
    }

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
        ui.removeCallbacks(tick)
        super.onPause()
    }

    private fun statusText(): String {
        val c = NodeState.client
        val p = c?.player
        val e = p?.engine
        return buildString {
            appendLine("Server:   ${NodeState.admin}")
            appendLine("Approved: ${when (NodeState.approved) { true -> "yes"; false -> "no, approve me in the admin page"; null -> "?" }}")
            if (NodeState.assignedName.isNotBlank()) appendLine("Name:     ${NodeState.assignedName}")
            appendLine("Stream:   ${when { c == null -> "not started"; c.connected -> "connected ${c.target}"; else -> "connecting ${c.target} ${c.lastError ?: ""}" }}")
            if (c != null && c.timeSync.ready) appendLine("Clock:    synced (±${c.timeSync.jitterUs / 1000.0} ms)")
            if (e != null) {
                appendLine("Playback: ${if (e.synced) "in sync" else "waiting for audio"}  err ${"%.2f".format(e.errorUs / 1000)} ms")
                appendLine("Buffer:   ${e.queuedMs().toInt()} ms  underruns ${e.underruns}  resyncs ${e.hardSyncs}")
                appendLine("Offset:   ${e.latencyMs} ms  ${if (p.hasTimestamps) "" else "(no hw timestamps: estimated)"}")
            }
            c?.settings?.let { appendLine("Volume:   ${it.volume}${if (it.muted) " (muted)" else ""}") }
            NodeState.route?.let { appendLine("Output:   ${it.name}") }
            if (NodeState.quiet.isNotBlank()) appendLine("Quiet:    ${when (NodeState.quiet) {
                "dnd" -> "yes (Do Not Disturb, media only)"
                "volumes" -> "yes (volumes at 0; allow DND access to be sure)"
                "off" -> "off"
                else -> NodeState.quiet + " (allow DND access)"
            }}")
            if (NodeState.bt.isNotBlank()) appendLine("BT:       ${NodeState.bt}")
            if (AppUpdater.status.isNotBlank()) appendLine("Update:   ${AppUpdater.status}")
            if (NodeState.lastCalibration.isNotBlank()) append("Calib:    ${NodeState.lastCalibration}")
        }
    }

    private fun requestPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT < 23) return
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) wanted += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // The Bluetooth list depends on BLUETOOTH_CONNECT: rebuild once granted.
        if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) recreate()
    }

    private fun label(t: String) = TextView(this).apply {
        text = t
        textSize = 13f
        setPadding(0, dp(10), 0, 0)
    }

    private fun edit(value: String, hint: String = "") = EditText(this).apply {
        setText(value)
        this.hint = hint
        setSingleLine()
    }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @Suppress("unused")
    private fun View.gone() { visibility = View.GONE }
}
