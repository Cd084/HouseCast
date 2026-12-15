package ca.housecast.controller

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val vm: RemoteViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { HouseCastTheme { RemoteApp(vm) } }
    }

    override fun onStart() {
        super.onStart()
        vm.startPolling()
    }

    override fun onStop() {
        vm.stopPolling()
        super.onStop()
    }
}

private val Orange = Color(0xFFE08A4F)
private val Green = Color(0xFF4CAF6E)
private val Amber = Color(0xFFE0A84A)

@Composable
fun HouseCastTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme(primary = Orange)
        else -> lightColorScheme(primary = Color(0xFFC9682B))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteApp(vm: RemoteViewModel) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var showSettings by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("HouseCast")
                        Spacer(Modifier.width(10.dp))
                        val ok = error == null && state?.snapConnected == true
                        Dot(if (ok) Green else if (error == null && state != null) Amber else MaterialTheme.colorScheme.error)
                    }
                },
                actions = {
                    IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Server settings") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when {
                !settings.configured -> SettingsForm(vm, settings, onDone = {}, firstRun = true)
                state == null -> Column(Modifier.padding(24.dp)) {
                    Text(if (error != null) "Can't reach ${settings.url}" else "Connecting to ${settings.url}…")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                else -> Dashboard(vm, state!!, error)
            }
        }
    }
    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            confirmButton = {},
            title = { Text("Server") },
            text = { SettingsForm(vm, settings, onDone = { showSettings = false }, firstRun = false) },
        )
    }
}

@Composable
private fun SettingsForm(vm: RemoteViewModel, current: ServerSettings, onDone: () -> Unit, firstRun: Boolean) {
    var url by rememberSaveable { mutableStateOf(current.url) }
    var user by rememberSaveable { mutableStateOf(current.user) }
    var password by rememberSaveable { mutableStateOf(current.password) }
    var searching by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.padding(if (firstRun) 24.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (firstRun) {
            Text("Connect to your HouseCast server", style = MaterialTheme.typography.titleLarge)
            Text("The address of the admin page, e.g. http://192.168.1.50:8080", style = MaterialTheme.typography.bodyMedium)
        }
        OutlinedTextField(
            url, { url = it }, label = { Text("Server address") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = !searching,
            onClick = {
                searching = true
                note = null
                scope.launch {
                    val found = vm.discover()
                    searching = false
                    if (found != null) url = found else note = "No HouseCast server found on this Wi-Fi"
                }
            },
        ) { Text(if (searching) "Searching…" else "Find automatically") }
        note?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        OutlinedTextField(user, { user = it }, label = { Text("Admin user") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            password, { password = it }, label = { Text("Admin password (if set)") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )
        Button(enabled = url.isNotBlank(), onClick = {
            vm.saveSettings(ServerSettings(url, user, password))
            onDone()
        }) { Text("Connect") }
    }
}

// ---------------------------------------------------------------- dashboard

@Composable
private fun Dashboard(vm: RemoteViewModel, s: HcState, error: String?) {
    val byId = s.nodes.associateBy { it.id }
    val pending = s.nodes.filter { !it.approved && (it.registered || it.streaming) }
    val offline = s.nodes.filter { it.approved && it.snap?.connected != true }
    val appUpdate by vm.appUpdate.collectAsStateWithLifecycle()
    LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (error != null) item { Text("Connection problem: $error", color = MaterialTheme.colorScheme.error) }
        appUpdate?.let { o ->
            item {
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("HouseCast Remote ${o.version} is available (you have ${BuildConfig.VERSION_NAME})", Modifier.weight(1f))
                        Button(onClick = { vm.installUpdate() }) { Text("Install") }
                    }
                }
            }
        }
        if (!s.snapConnected) item { Text("Admin can't reach the Snapcast server", color = MaterialTheme.colorScheme.error) }
        items(s.players, key = { "p:" + it.name }) { PlayerCard(vm, it) }
        if (pending.isNotEmpty()) {
            item { SectionTitle("Waiting for approval", "New nodes stay muted until approved") }
            items(pending, key = { "n:" + it.id }) { n -> Card(Modifier.fillMaxWidth()) { NodeRow(vm, s, n) } }
        }
        item { SectionTitle("Zones", null) }
        s.groups.forEachIndexed { i, g ->
            val members = g.clients.mapNotNull { byId[it] }.filter { it.approved && it.streaming }
            if (members.isEmpty()) return@forEachIndexed
            item(key = "g:" + g.id) { ZoneCard(vm, s, g, i, members) }
        }
        if (s.groups.none { g -> g.clients.any { byId[it]?.let { n -> n.approved && n.streaming } == true } }) {
            item { Text("No nodes playing yet.", style = MaterialTheme.typography.bodyMedium) }
        }
        if (offline.isNotEmpty()) {
            item { SectionTitle("Not streaming", null) }
            items(offline, key = { "o:" + it.id }) { n -> Card(Modifier.fillMaxWidth()) { NodeRow(vm, s, n) } }
        }
    }
}

@Composable
private fun SectionTitle(title: String, sub: String?) {
    Column(Modifier.padding(top = 4.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        sub?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun PlayerCard(vm: RemoteViewModel, p: HcPlayer) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            AlbumArt(p.art, Modifier.size(72.dp).clip(RoundedCornerShape(8.dp)))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                val live = if (p.onSpeakers && p.state != "stopped") " · on the speakers" else ""
                Text("${p.name} · ${p.state}$live", style = MaterialTheme.typography.labelMedium)
                Text(
                    p.title ?: if (p.reachable) "Nothing playing" else "${p.name} unreachable",
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(listOfNotNull(p.artist, p.album).joinToString(" — "), style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row {
                    val playing = p.state == "playing"
                    p.controls.forEach { c ->
                        when (c) {
                            "skipPrevious" -> IconButton(enabled = p.reachable, onClick = { vm.player(p, "skipPrevious") }) {
                                Icon(Icons.Default.SkipPrevious, "Previous")
                            }
                            "playpause" -> IconButton(enabled = p.reachable, onClick = { vm.player(p, if (playing) "pause" else "play") }) {
                                Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) "Pause" else "Play")
                            }
                            "skipNext" -> IconButton(enabled = p.reachable, onClick = { vm.player(p, "skipNext") }) {
                                Icon(Icons.Default.SkipNext, "Next")
                            }
                            "stop" -> IconButton(enabled = p.reachable, onClick = { vm.player(p, "stop") }) {
                                Icon(Icons.Default.Stop, "Stop")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoneCard(vm: RemoteViewModel, s: HcState, g: HcGroup, index: Int, members: List<HcNode>) {
    var rename by remember { mutableStateOf(false) }
    var streamMenu by remember { mutableStateOf(false) }
    val title = g.name.ifBlank { "Zone ${index + 1}" }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable { rename = true }) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            Box {
                TextButton(onClick = { streamMenu = true }) { Text(g.streamId ?: "no stream") }
                DropdownMenu(streamMenu, { streamMenu = false }) {
                    s.streams.forEach { st ->
                        DropdownMenuItem(text = { Text("${st.id} (${st.status})") }, onClick = {
                            streamMenu = false
                            vm.setZoneStream(g, st.id)
                        })
                    }
                }
            }
            IconButton(onClick = { vm.toggleZoneMute(g) }) {
                Icon(if (g.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, if (g.muted) "Unmute zone" else "Mute zone",
                    tint = if (g.muted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
        }
        members.forEachIndexed { i, n ->
            if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 12.dp))
            NodeRow(vm, s, n)
        }
    }
    if (rename) TextDialog("Rename zone", title, onDismiss = { rename = false }) { vm.renameZone(g, it) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NodeRow(vm: RemoteViewModel, s: HcState, n: HcNode) {
    var expanded by rememberSaveable(n.id) { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }
    val snap = n.snap
    Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(if (n.streaming) Green else if (n.online) Amber else MaterialTheme.colorScheme.outline)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(n.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(summary(n), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!n.approved) {
                Button(onClick = { vm.setApproved(n, true) }) { Text("Approve") }
            } else if (snap != null) {
                IconButton(onClick = { vm.toggleMute(n) }) {
                    Icon(if (snap.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, if (snap.muted) "Unmute" else "Mute",
                        tint = if (snap.muted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        if (snap != null && n.approved) VolumeSlider(snap.volume) { vm.setVolume(n, it) }

        AnimatedVisibility(expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                details(n).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (snap != null) LatencyEditor(snap.latency, n.routeName) { vm.setLatency(n, it) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val app = n.registered && n.online
                    FilledTonalButton(enabled = app, onClick = { vm.command(n, "calibrate") }) { Text("Calibrate") }
                    FilledTonalButton(enabled = app, onClick = { vm.command(n, "identify") }) { Text("Identify") }
                    OutlinedButton(enabled = snap != null, onClick = { dialog = "move" }) { Text("Move to…") }
                    OutlinedButton(onClick = { dialog = "rename" }) { Text("Rename") }
                    if (app) OutlinedButton(onClick = { vm.command(n, "bt_connect") }) { Text("Reconnect BT") }
                    if (app && n.updateAvailable) Button(onClick = { vm.command(n, "update") }) { Text("Update app") }
                    if (n.approved) OutlinedButton(onClick = { vm.setApproved(n, false) }) { Text("Revoke") }
                    OutlinedButton(onClick = { dialog = "forget" }) { Text("Forget", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
    when (dialog) {
        "rename" -> TextDialog("Rename node", n.name, onDismiss = { dialog = null }) { vm.rename(n, it) }
        "forget" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Forget ${n.name}?") },
            text = { Text("It will have to register and be approved again.") },
            confirmButton = { TextButton(onClick = { dialog = null; vm.forget(n) }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
        "move" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Move ${n.name} to") },
            text = {
                Column {
                    s.groups.forEachIndexed { i, g ->
                        if (g.id != snap?.groupId) {
                            val names = g.clients.mapNotNull { id -> s.nodes.find { it.id == id }?.name }
                            TextButton(onClick = { dialog = null; vm.moveTo(n, g.id) }) {
                                Text(g.name.ifBlank { "Zone ${i + 1}" } + if (names.isNotEmpty()) " (${names.joinToString()})" else "")
                            }
                        }
                    }
                    TextButton(onClick = { dialog = null; vm.newZone(n) }) { Text("New zone of its own") }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun VolumeSlider(volume: Int, onSet: (Int) -> Unit) {
    // Local value while dragging; send once on release.
    var dragging by remember { mutableStateOf<Float?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Slider(
            value = dragging ?: volume.toFloat(),
            onValueChange = { dragging = it },
            onValueChangeFinished = { dragging?.let { onSet(it.toInt()) }; dragging = null },
            valueRange = 0f..100f,
            modifier = Modifier.weight(1f),
        )
        Text("${(dragging ?: volume.toFloat()).toInt()}", Modifier.width(36.dp), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun LatencyEditor(latency: Int, routeName: String?, onSet: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Delay offset: $latency ms", style = MaterialTheme.typography.bodyMedium)
            Text("for ${routeName ?: "current output"} · higher = plays earlier", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (d in listOf(-10, -1, 1, 10)) {
            TextButton(onClick = { onSet(latency + d) }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text(if (d > 0) "+$d" else "$d")
            }
        }
    }
}

@Composable
private fun TextDialog(title: String, initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(text, { text = it }, singleLine = true) },
        confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = { onDismiss(); onSave(text) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Dot(color: Color) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(color))
}

private fun summary(n: HcNode): String = listOfNotNull(
    when {
        n.streaming -> null
        n.online -> "app online, not streaming"
        n.lastSeen != null -> "offline"
        else -> null
    },
    n.routeName,
    n.battery?.let { "🔋$it%" + if (n.charging == true) "⚡" else "" },
    n.syncErrorMs?.takeIf { n.streaming }?.let { "±%.1f ms".format(kotlin.math.abs(it)) },
    if (n.updateAvailable) "⬆ update" else null,
    if (!n.registered) n.snap?.client ?: "Snapcast client" else null,
).joinToString(" · ")

private fun details(n: HcNode): List<String> = listOfNotNull(
    listOfNotNull(n.model, n.android?.let { "Android $it" }, n.snap?.ip).joinToString(" · ").ifBlank { null },
    n.appVersion?.let { "App v$it" + if (n.updateAvailable) " · update available" else "" },
    n.syncErrorMs?.let { "Sync error %.2f ms · buffer %d ms · %d underruns".format(it, (n.bufferMs ?: 0.0).toInt(), n.underruns ?: 0) },
    n.wifiRssi?.let { "Wi-Fi $it dBm" },
    if (n.latencyByRoute.isNotEmpty()) "Calibrations: " + n.latencyByRoute.entries.joinToString { "${it.key.substringBefore(':')}${if (it.key.contains(':')) "(" + it.key.substringAfter(':').takeLast(5) + ")" else ""} ${it.value} ms" } else null,
    if (!n.online && n.lastSeen != null) "Last seen " + DateFormat.getDateTimeInstance().format(Date((n.lastSeen * 1000).toLong())) else null,
)

// ---------------------------------------------------------------- album art (tiny loader, no image library)

private val artCache = LruCache<String, Bitmap>(16)

@Composable
private fun AlbumArt(url: String?, modifier: Modifier) {
    val bmp by produceState<Bitmap?>(url?.let { artCache.get(it) }, url) {
        if (url == null || value != null) return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching { URL(url).openStream().use { BitmapFactory.decodeStream(it) } }.getOrNull()
        }?.also { artCache.put(url, it) }
    }
    val b = bmp
    if (b != null) {
        Image(b.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
    } else {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.MusicNote, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
