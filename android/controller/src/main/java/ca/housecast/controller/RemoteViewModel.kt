package ca.housecast.controller

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

data class ServerSettings(val url: String, val user: String, val password: String) {
    val configured get() = url.isNotBlank()
}

class RemoteViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("remote", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(
        ServerSettings(
            prefs.getString("url", "").orEmpty(),
            prefs.getString("user", "admin").orEmpty(),
            prefs.getString("password", "").orEmpty(),
        ),
    )
    val settings: StateFlow<ServerSettings> = _settings.asStateFlow()

    private val _state = MutableStateFlow<HcState?>(null)
    val state: StateFlow<HcState?> = _state.asStateFlow()

    /** null = connected fine; otherwise why we can't reach the server. */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages = _messages.asSharedFlow()

    /** A newer HouseCast Remote on the server, if any. */
    private val _appUpdate = MutableStateFlow<SelfUpdater.Offer?>(null)
    val appUpdate: StateFlow<SelfUpdater.Offer?> = _appUpdate.asStateFlow()
    private var lastUpdateCheck = 0L

    private var api = makeApi(_settings.value)
    private var pollJob: Job? = null

    private fun makeApi(s: ServerSettings) = HouseCastApi(s.url, s.user, s.password)

    /** Poll while the UI is visible. */
    fun startPolling() {
        if (pollJob?.isActive == true || !_settings.value.configured) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                refresh()
                delay(2000)
            }
        }
    }

    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun refresh() {
        try {
            _state.value = api.state()
            _error.value = null
            if (System.currentTimeMillis() - lastUpdateCheck > 3_600_000) {
                lastUpdateCheck = System.currentTimeMillis()
                runCatching { api.updates().optJSONObject("remote") }.getOrNull()?.let { o ->
                    val offer = SelfUpdater.Offer(o.getString("version"), o.getInt("code"), o.getString("url"))
                    _appUpdate.value = offer.takeIf { it.code > BuildConfig.VERSION_CODE }
                }
            }
        } catch (e: Exception) {
            _error.value = e.message ?: e.javaClass.simpleName
        }
    }

    fun saveSettings(s: ServerSettings) {
        val url = s.url.trim().trimEnd('/').let { if (it.isNotBlank() && !it.startsWith("http")) "http://$it" else it }
        val clean = s.copy(url = url, user = s.user.trim().ifBlank { "admin" })
        prefs.edit().putString("url", clean.url).putString("user", clean.user).putString("password", clean.password).apply()
        _settings.value = clean
        api = makeApi(clean)
        _state.value = null
        _error.value = null
        stopPolling()
        startPolling()
    }

    suspend fun discover(): String? = discoverServer(getApplication())

    fun installUpdate() {
        val o = _appUpdate.value ?: return
        val base = api.base
        _messages.tryEmit("Downloading ${o.version}…")
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val err = SelfUpdater.install(getApplication(), base, o)
            if (err != null) _messages.tryEmit("Update failed: $err")
        }
    }

    // ------------------------------------------------------------ actions

    fun setVolume(n: HcNode, volume: Int) {
        patchNode(n.id) { it.copy(snap = it.snap?.copy(volume = volume)) }
        editNode(n.id, JSONObject().put("volume", volume))
    }

    fun toggleMute(n: HcNode) {
        val muted = !(n.snap?.muted ?: true)
        patchNode(n.id) { it.copy(snap = it.snap?.copy(muted = muted)) }
        editNode(n.id, JSONObject().put("muted", muted))
    }

    fun setLatency(n: HcNode, ms: Int) {
        patchNode(n.id) { it.copy(snap = it.snap?.copy(latency = ms)) }
        editNode(n.id, JSONObject().put("latency", ms.coerceIn(-2000, 2000)))
    }

    fun rename(n: HcNode, name: String) = editNode(n.id, JSONObject().put("name", name.trim()))
    fun setApproved(n: HcNode, approved: Boolean) = editNode(n.id, JSONObject().put("approved", approved))
    fun moveTo(n: HcNode, groupId: String) = editNode(n.id, JSONObject().put("group_id", groupId))
    fun newZone(n: HcNode) = editNode(n.id, JSONObject().put("new_group", true))

    fun forget(n: HcNode) = act("Forgot ${n.name}") { _state.value = StateParser.parse(api.forgetNode(n.id)) }

    fun command(n: HcNode, cmd: String) = act(
        when (cmd) {
            "calibrate" -> "Calibrating ${n.name}: keep it quiet near that speaker"
            "identify" -> "Beeping on ${n.name}"
            else -> "Sent $cmd to ${n.name}"
        },
    ) { api.command(n.id, cmd) }

    fun renameZone(g: HcGroup, name: String) = editGroup(g.id, JSONObject().put("name", name.trim()))
    fun setZoneStream(g: HcGroup, streamId: String) = editGroup(g.id, JSONObject().put("stream_id", streamId))
    fun toggleZoneMute(g: HcGroup) {
        _state.value = _state.value?.let { s -> s.copy(groups = s.groups.map { if (it.id == g.id) it.copy(muted = !g.muted) else it }) }
        editGroup(g.id, JSONObject().put("muted", !g.muted))
    }

    fun player(p: HcPlayer, action: String) = act(null) {
        api.player(p.name, action)
        delay(400)
        refresh()
    }

    private fun editNode(id: String, body: JSONObject) = act(null) { _state.value = StateParser.parse(api.editNode(id, body)) }
    private fun editGroup(id: String, body: JSONObject) = act(null) { _state.value = StateParser.parse(api.editGroup(id, body)) }

    private fun patchNode(id: String, f: (HcNode) -> HcNode) {
        _state.value = _state.value?.let { s -> s.copy(nodes = s.nodes.map { if (it.id == id) f(it) else it }) }
    }

    private fun act(success: String?, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
                success?.let { _messages.tryEmit(it) }
            } catch (e: Exception) {
                _messages.tryEmit(e.message ?: "Failed")
                refresh()
            }
        }
    }
}
