package ca.housecast.node.snap

import android.os.Build
import android.util.Log
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Connects to snapserver's stream port, keeps the clocks in sync, and feeds
 * PCM chunks to a [SyncPlayer]. Reconnects forever until [stop].
 */
class SnapClient(
    private val host: String,
    private val port: Int,
    private val nodeId: String,
    private val nodeName: String,
    private val appVersion: String,
) {
    val timeSync = TimeSync()

    @Volatile var connected = false
        private set
    @Volatile var player: SyncPlayer? = null
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var settings: SnapProtocol.ServerSettings? = null
        private set

    @Volatile private var running = false
    @Volatile private var ducked = false
    private var socket: Socket? = null
    private var thread: Thread? = null
    private var msgId = 0

    val target get() = "$host:$port"

    fun start() {
        running = true
        thread = Thread({ connectLoop() }, "housecast-snap").apply { start() }
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        thread?.join(2000)
        player?.stop()
        player = null
    }

    fun setDucked(d: Boolean) {
        ducked = d
        player?.setDucked(d)
    }

    private fun nextId(): Int = synchronized(this) { msgId = (msgId + 1) and 0xffff; msgId }

    private fun connectLoop() {
        var backoffMs = 1000L
        while (running) {
            try {
                Socket().use { s ->
                    socket = s
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(host, port), 5000)
                    s.soTimeout = 15_000 // server sends audio/time replies constantly
                    backoffMs = 1000L
                    session(s)
                }
            } catch (e: Exception) {
                if (running) {
                    lastError = e.message ?: e.javaClass.simpleName
                    Log.w(TAG, "snapserver $host:$port: $lastError")
                }
            } finally {
                connected = false
                player?.engine?.clear()
            }
            if (!running) break
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                break
            }
            backoffMs = minOf(backoffMs * 2, 10_000L)
        }
    }

    private fun session(s: Socket) {
        val out = s.getOutputStream()
        val input = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
        timeSync.reset()
        SnapProtocol.write(
            out,
            SnapProtocol.hello(
                nextId(), nodeId, nodeName,
                os = "Android ${Build.VERSION.RELEASE}",
                arch = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
                version = "housecast-$appVersion",
            ),
        )
        connected = true
        lastError = null
        val timer = Thread({ timeLoop(out) }, "housecast-time").apply { start() }
        try {
            while (running) {
                val r = SnapProtocol.read(input)
                when (val m = r.message) {
                    is SnapProtocol.Time -> {
                        val s2c = r.localReceivedUs - r.header.sentUs
                        timeSync.add(m.latencyUs, s2c)
                    }
                    is SnapProtocol.WireChunk -> player?.engine?.push(m.timestampUs, toShorts(m.payload))
                    is SnapProtocol.CodecHeader -> onCodec(m)
                    is SnapProtocol.ServerSettings -> {
                        settings = m
                        applySettings()
                    }
                    is SnapProtocol.Error -> {
                        lastError = "server: ${m.error} ${m.message}"
                        Log.w(TAG, lastError!!)
                    }
                    else -> {}
                }
            }
        } finally {
            timer.interrupt()
        }
    }

    /** A quick burst to converge fast, then once a second (as snapclient does). */
    private fun timeLoop(out: OutputStream) {
        try {
            var n = 0
            while (running && connected) {
                SnapProtocol.write(out, SnapProtocol.timeRequest(nextId()))
                Thread.sleep(if (n++ < 50) 25L else 1000L)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            Log.w(TAG, "time loop: ${e.message}")
            runCatching { socket?.close() }
        }
    }

    private fun onCodec(m: SnapProtocol.CodecHeader) {
        if (m.codec != "pcm") {
            lastError = "unsupported codec '${m.codec}': set codec = pcm in snapserver.conf"
            Log.e(TAG, lastError!!)
            player?.stop()
            player = null
            return
        }
        val fmt = SnapProtocol.parsePcmHeader(m.payload)
        if (player?.format == fmt) {
            player?.engine?.clear()
            return
        }
        player?.stop()
        player = SyncPlayer(fmt, timeSync).also {
            it.start()
            it.setDucked(ducked)
        }
        applySettings()
        Log.i(TAG, "stream format $fmt")
    }

    private fun applySettings() {
        val s = settings ?: return
        val p = player ?: return
        p.engine.bufferMs = s.bufferMs
        p.engine.latencyMs = s.latencyMs
        p.setVolume(s.volume, s.muted)
    }

    private fun toShorts(b: ByteArray): ShortArray {
        val out = ShortArray(b.size / 2)
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    companion object {
        private const val TAG = "HouseCast/Snap"
    }
}
