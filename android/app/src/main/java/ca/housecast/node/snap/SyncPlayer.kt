package ca.housecast.node.snap

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.util.Log

/**
 * Drives an AudioTrack from a [SyncEngine]. Writes ~10 ms blocks; before each
 * block asks the track when the next frame written will actually be heard.
 */
class SyncPlayer(
    val format: SnapProtocol.PcmFormat,
    timeSync: TimeSync,
) {
    val engine = SyncEngine(format.sampleRate, format.channels, timeSync)

    @Volatile private var running = false
    @Volatile private var gain = 1f
    @Volatile private var ducked = false
    private var thread: Thread? = null
    private var track: AudioTrack? = null

    /**
     * Output to aim the track at (the node's Bluetooth speaker), or null for
     * Android's default. Applied when the track opens; see [reopen].
     */
    @Volatile var preferredDevice: AudioDeviceInfo? = null

    /** Whether the track reports real presentation timestamps (vs. our estimate). */
    @Volatile var hasTimestamps = false
        private set

    fun start() {
        require(format.bits == 16) { "only 16-bit PCM is supported (got ${format.bits})" }
        running = true
        thread = Thread({ loop() }, "housecast-audio").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(1000)
        thread = null
    }

    /**
     * Closes the AudioTrack and opens a fresh one on [device]. Needed when the
     * output changes: on many phones (Android 8 especially) a track that is
     * already open stays on the speaker even after a Bluetooth speaker
     * connects. The queued audio is kept; the engine re-aligns on the new
     * output's timing by itself.
     */
    @Synchronized
    fun reopen(device: AudioDeviceInfo?) {
        preferredDevice = device
        if (!running) return
        stop()
        engine.resync()
        start()
    }

    /** volume 0..100 from snapserver; perceptual-ish curve. */
    fun setVolume(volume: Int, muted: Boolean) {
        val v = volume.coerceIn(0, 100) / 100f
        gain = if (muted) 0f else v * v
        applyGain()
    }

    /** Silence the stream (e.g. while calibrating) without losing sync. */
    fun setDucked(d: Boolean) {
        ducked = d
        applyGain()
    }

    private fun applyGain() {
        val g = if (ducked) 0f else gain
        @Suppress("DEPRECATION")
        track?.setStereoVolume(g, g)
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = format.sampleRate
        val ch = format.channels
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        // ~80 ms of device buffer: enough to ride out scheduling hiccups on
        // old phones; the timestamps account for it anyway.
        val bufBytes = maxOf(minBuf, rate * 80 / 1000 * format.frameBytes)
        val t = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(rate)
                .setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build(),
            bufBytes,
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        if (Build.VERSION.SDK_INT >= 23) preferredDevice?.let { runCatching { t.setPreferredDevice(it) } }
        track = t
        applyGain()
        val trackBufMs = bufBytes * 1000.0 / (rate * format.frameBytes)
        val getLatency = runCatching { AudioTrack::class.java.getMethod("getLatency") }.getOrNull()

        val block = rate / 100
        val buf = ShortArray(block * ch)
        val ts = AudioTimestamp()
        var framesWritten = 0L
        var lastTsFrame = -1L
        var tsStaleSince = 0L
        try {
            t.play()
            while (running) {
                val now = System.nanoTime()
                var nextOutUs: Long? = null
                if (t.getTimestamp(ts) && ts.nanoTime > 0) {
                    if (ts.framePosition != lastTsFrame) {
                        lastTsFrame = ts.framePosition
                        tsStaleSince = now
                    }
                    // A timestamp that hasn't moved for 1 s is stale (some
                    // devices stop updating after a route change).
                    if (now - tsStaleSince < 1_000_000_000L) {
                        hasTimestamps = true
                        nextOutUs = ts.nanoTime / 1000 + pendingFrames(framesWritten, ts.framePosition) * 1_000_000L / rate
                    }
                }
                if (nextOutUs == null && framesWritten > rate / 2) {
                    // Fallback for devices without usable timestamps: head
                    // position plus the mixer's reported latency.
                    hasTimestamps = false
                    val head = t.playbackHeadPosition.toLong()
                    val hwLatencyMs = getLatency?.let { (it.invoke(t) as Int) - trackBufMs }?.coerceAtLeast(0.0) ?: 0.0
                    nextOutUs = now / 1000 + pendingFrames(framesWritten, head) * 1_000_000L / rate + (hwLatencyMs * 1000).toLong()
                }
                val n = engine.render(buf, block, nextOutUs)
                var off = 0
                while (off < n * ch && running) {
                    val w = t.write(buf, off, n * ch - off)
                    if (w < 0) throw IllegalStateException("AudioTrack.write error $w")
                    off += w
                }
                framesWritten += n
            }
        } catch (e: Exception) {
            Log.e(TAG, "audio loop died", e)
        } finally {
            runCatching { t.pause(); t.flush() }
            t.release()
            track = null
        }
    }

    companion object {
        private const val TAG = "HouseCast/Player"

        /**
         * Frames written but not yet heard. Android keeps the played-frame
         * position in a 32-bit counter on many devices, so it wraps every 2^32
         * frames (24.9 hours at 48 kHz) while our written count doesn't.
         * Comparing the two directly then makes every chunk look ~25 h late
         * and the node goes silent. The real gap is under a second, so the
         * low 32 bits of the difference, read as signed, are always right.
         */
        fun pendingFrames(written: Long, position: Long): Long = (written - position).toInt().toLong()
    }
}
