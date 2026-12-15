package ca.housecast.controller

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume

// ---------------------------------------------------------------- model (mirrors GET /api/state)

data class HcState(
    val snapConnected: Boolean,
    val snapHost: String,
    val nodes: List<HcNode>,
    val groups: List<HcGroup>,
    val streams: List<HcStream>,
    val players: List<HcPlayer>,
    val latestAppVersion: String? = null,
)

data class HcNode(
    val id: String,
    val registered: Boolean,
    val name: String,
    val approved: Boolean,
    val online: Boolean,
    val lastSeen: Double?,
    val model: String?,
    val android: String?,
    val route: String?,
    val routeName: String?,
    val syncErrorMs: Double?,
    val bufferMs: Double?,
    val underruns: Int?,
    val battery: Int?,
    val charging: Boolean?,
    val wifiRssi: Int?,
    val latencyByRoute: Map<String, Int>,
    val snap: HcSnap?,
    val appVersion: String? = null,
    val updateAvailable: Boolean = false,
) {
    val streaming get() = snap?.connected == true
}

data class HcSnap(
    val connected: Boolean,
    val volume: Int,
    val muted: Boolean,
    val latency: Int,
    val groupId: String,
    val ip: String?,
    val client: String?,
)

data class HcGroup(val id: String, val name: String, val streamId: String?, val muted: Boolean, val clients: List<String>)

data class HcStream(val id: String, val status: String?)

data class HcPlayer(
    val name: String,
    val reachable: Boolean,
    val state: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val art: String?,
    val timeMs: Long?,
    val durationMs: Long?,
    /** Buttons this player supports: skipPrevious, playpause, skipNext, stop. */
    val controls: List<String> = listOf("skipPrevious", "playpause", "skipNext"),
    val onSpeakers: Boolean = false,
)

object StateParser {
    fun parse(text: String): HcState {
        val j = JSONObject(text)
        val snap = j.getJSONObject("snapserver")
        val players = j.optJSONObject("players") ?: JSONObject()
        return HcState(
            snapConnected = snap.optBoolean("connected"),
            snapHost = snap.optString("host"),
            nodes = j.getJSONArray("nodes").objects().map(::node),
            groups = j.getJSONArray("groups").objects().map { g ->
                HcGroup(
                    id = g.getString("id"),
                    name = g.optString("name"),
                    streamId = g.optStringOrNull("stream_id"),
                    muted = g.optBoolean("muted"),
                    clients = g.getJSONArray("clients").let { a -> List(a.length()) { a.getString(it) } },
                )
            },
            streams = j.getJSONArray("streams").objects().map { HcStream(it.getString("id"), it.optStringOrNull("status")) },
            players = players.keys().asSequence().map { name ->
                val p = players.getJSONObject(name)
                HcPlayer(
                    name = name,
                    reachable = p.optBoolean("reachable"),
                    state = p.optString("state", "unknown"),
                    title = p.optStringOrNull("title"),
                    artist = p.optStringOrNull("artist"),
                    album = p.optStringOrNull("album"),
                    art = p.optStringOrNull("art"),
                    timeMs = p.optLongOrNull("time_ms"),
                    durationMs = p.optLongOrNull("duration_ms"),
                    controls = p.optJSONArray("controls")?.let { a -> List(a.length()) { a.getString(it) } }
                        ?: listOf("skipPrevious", "playpause", "skipNext"),
                    onSpeakers = p.optBoolean("on_speakers"),
                )
            }.toList(),
            latestAppVersion = j.optJSONObject("updates")?.optStringOrNull("latest"),
        )
    }

    private fun node(n: JSONObject): HcNode {
        val info = n.optJSONObject("info") ?: JSONObject()
        val st = n.optJSONObject("status") ?: JSONObject()
        val lat = n.optJSONObject("latency_by_route") ?: JSONObject()
        val s = n.optJSONObject("snap")
        return HcNode(
            id = n.getString("id"),
            registered = n.optBoolean("registered"),
            name = n.optString("name"),
            approved = n.optBoolean("approved"),
            online = n.optBoolean("online"),
            lastSeen = n.optDoubleOrNull("last_seen"),
            model = info.optStringOrNull("model"),
            android = info.optStringOrNull("android"),
            route = st.optStringOrNull("route"),
            routeName = st.optStringOrNull("route_name"),
            syncErrorMs = st.optDoubleOrNull("sync_error_ms"),
            bufferMs = st.optDoubleOrNull("buffer_ms"),
            underruns = st.optIntOrNull("underruns"),
            battery = st.optIntOrNull("battery"),
            charging = if (st.has("charging")) st.optBoolean("charging") else null,
            wifiRssi = st.optIntOrNull("wifi_rssi"),
            latencyByRoute = lat.keys().asSequence().associateWith { lat.optInt(it) },
            snap = s?.let {
                HcSnap(
                    connected = it.optBoolean("connected"),
                    volume = it.optInt("volume"),
                    muted = it.optBoolean("muted"),
                    latency = it.optInt("latency"),
                    groupId = it.optString("group_id"),
                    ip = it.optStringOrNull("ip"),
                    client = it.optStringOrNull("client"),
                )
            },
            appVersion = n.optStringOrNull("app_version"),
            updateAvailable = n.optBoolean("update_available"),
        )
    }

    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
    private fun JSONObject.optStringOrNull(k: String): String? = if (isNull(k) || !has(k)) null else optString(k)
    private fun JSONObject.optDoubleOrNull(k: String): Double? = if (isNull(k) || !has(k)) null else optDouble(k)
    private fun JSONObject.optIntOrNull(k: String): Int? = if (isNull(k) || !has(k)) null else optInt(k)
    private fun JSONObject.optLongOrNull(k: String): Long? = if (isNull(k) || !has(k)) null else optLong(k)
}

// ---------------------------------------------------------------- HTTP client

class ApiException(val code: Int, msg: String) : Exception(msg)

class HouseCastApi(private val baseUrl: String, private val user: String, private val password: String) {

    suspend fun state(): HcState = StateParser.parse(request("GET", "/api/state"))

    suspend fun editNode(id: String, body: JSONObject) = request("POST", "/api/nodes/${enc(id)}", body)
    suspend fun forgetNode(id: String) = request("DELETE", "/api/nodes/${enc(id)}")
    suspend fun command(id: String, cmd: String) = request("POST", "/api/nodes/${enc(id)}/command", JSONObject().put("cmd", cmd))
    suspend fun editGroup(id: String, body: JSONObject) = request("POST", "/api/groups/${enc(id)}", body)
    suspend fun player(name: String, action: String) = request("POST", "/api/players/${enc(name)}/$action")
    suspend fun updates(): JSONObject = JSONObject(request("GET", "/api/updates"))
    val base: String get() = baseUrl.trimEnd('/')

    private suspend fun request(method: String, path: String, body: JSONObject? = null): String = withContext(Dispatchers.IO) {
        val c = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 4000
            c.readTimeout = 8000
            if (password.isNotEmpty()) {
                val token = Base64.encodeToString("$user:$password".toByteArray(), Base64.NO_WRAP)
                c.setRequestProperty("Authorization", "Basic $token")
            }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code >= 400) {
                val detail = runCatching { JSONObject(text).optString("detail") }.getOrNull()?.ifBlank { null }
                throw ApiException(code, if (code == 401) "wrong admin password" else detail ?: "HTTP $code")
            }
            text
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}

// ---------------------------------------------------------------- discovery

/** Finds the HouseCast server via mDNS (_housecast._tcp), or null after [timeoutMs]. */
suspend fun discoverServer(ctx: Context, timeoutMs: Long = 6000): String? {
    val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    val lock = wifi.createMulticastLock("housecast-remote").apply { setReferenceCounted(false); acquire() }
    var started: NsdManager.DiscoveryListener? = null
    try {
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onServiceFound(info: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        nsd.resolveService(info, object : NsdManager.ResolveListener {
                            override fun onServiceResolved(r: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = r.host?.hostAddress ?: return
                                if (cont.isActive) cont.resume("http://$host:${r.port}")
                            }
                            override fun onResolveFailed(i: NsdServiceInfo, e: Int) {}
                        })
                    }
                    override fun onDiscoveryStarted(t: String) {}
                    override fun onDiscoveryStopped(t: String) {}
                    override fun onServiceLost(i: NsdServiceInfo) {}
                    override fun onStartDiscoveryFailed(t: String, e: Int) { if (cont.isActive) cont.resume(null) }
                    override fun onStopDiscoveryFailed(t: String, e: Int) {}
                }
                nsd.discoverServices("_housecast._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
                started = listener
            }
        }
    } finally {
        started?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        lock.release()
    }
}
