package ca.housecast.node

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Talks to the HouseCast admin server's node API. */
class AdminLink(private val baseUrl: String, private val token: String) {

    class Config(
        val name: String,
        val approved: Boolean,
        val snapHost: String,
        val snapPort: Int,
        val heartbeatSec: Int,
        val commands: List<String>,
        val update: AppUpdater.Offer? = null,
    )

    fun register(id: String, name: String, info: JSONObject): Config =
        parse(post("/api/node/register", JSONObject().put("id", id).put("name", name).put("info", info)))

    fun heartbeat(id: String, status: JSONObject): Config = parse(post("/api/node/$id/heartbeat", status))

    fun calibration(id: String, route: String, latencyMs: Int, samples: List<Double>) {
        post(
            "/api/node/$id/calibration",
            JSONObject().put("route", route).put("latency_ms", latencyMs).put("samples", org.json.JSONArray(samples)),
        )
    }

    private fun parse(j: JSONObject): Config {
        val snap = j.getJSONObject("snapserver")
        val cmds = j.optJSONArray("commands")
        return Config(
            name = j.getString("name"),
            approved = j.optBoolean("approved"),
            snapHost = snap.getString("host"),
            snapPort = snap.optInt("port", 1704),
            heartbeatSec = j.optInt("heartbeat_sec", 10),
            commands = List(cmds?.length() ?: 0) { cmds!!.getJSONObject(it).getString("cmd") },
            update = j.optJSONObject("update")?.let {
                AppUpdater.Offer(it.getString("version"), it.getInt("code"), it.getString("url"))
            },
        )
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        val c = URL(baseUrl + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 5000
            c.readTimeout = 8000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            if (token.isNotBlank()) c.setRequestProperty("X-HouseCast-Token", token)
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code >= 400) throw AdminException(code, text)
            return JSONObject(text)
        } finally {
            c.disconnect()
        }
    }

    class AdminException(val code: Int, body: String) : Exception("admin HTTP $code: ${body.take(200)}")

    companion object {
        /**
         * Finds the admin via mDNS (_housecast._tcp). Blocks up to [timeoutMs].
         * Needs a multicast lock: many phones drop multicast while screen-off.
         */
        fun discover(ctx: Context, timeoutMs: Long = 8000): String? {
            val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
            val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wifi.createMulticastLock("housecast-discovery").apply { setReferenceCounted(false); acquire() }
            val done = CountDownLatch(1)
            var found: String? = null
            val listener = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onServiceResolved(r: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = r.host?.hostAddress ?: return
                            found = "http://$host:${r.port}"
                            done.countDown()
                        }
                        override fun onResolveFailed(i: NsdServiceInfo, err: Int) {}
                    })
                }
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onServiceLost(i: NsdServiceInfo) {}
                override fun onStartDiscoveryFailed(t: String, e: Int) = done.countDown()
                override fun onStopDiscoveryFailed(t: String, e: Int) {}
            }
            try {
                nsd.discoverServices("_housecast._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
                done.await(timeoutMs, TimeUnit.MILLISECONDS)
            } finally {
                runCatching { nsd.stopServiceDiscovery(listener) }
                lock.release()
            }
            return found
        }
    }
}
