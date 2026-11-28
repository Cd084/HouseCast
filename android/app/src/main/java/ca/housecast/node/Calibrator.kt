package ca.housecast.node

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Measures the output delay the sound card's timestamps don't account for
 * (typically Bluetooth, sometimes a slow USB DAC or a cheap amp's DSP).
 *
 * Plays a few short chirps and listens for them with the phone's mic. The
 * AudioTrack timestamp says when each chirp *should* be leaving the speaker;
 * the AudioRecord timestamp says when the mic actually heard it. The
 * difference is the hidden delay, which becomes this node's Snapcast latency
 * offset for the current output route.
 *
 * Put the phone close to the speaker it's driving, with the volume up.
 */
object Calibrator {
    private const val RATE = 48_000
    private const val CHIRP_MS = 60
    private val CHIRP_AT_MS = intArrayOf(400, 1100, 1800, 2500)
    private const val TOTAL_MS = 3300
    private const val SEARCH_BEFORE_MS = 40
    private const val SEARCH_AFTER_MS = 600

    class Result(val latencyMs: Int, val samplesMs: List<Double>)

    class CalibrationException(msg: String) : Exception(msg)

    @SuppressLint("MissingPermission")
    fun run(): Result {
        if (Build.VERSION.SDK_INT < 24) {
            throw CalibrationException("automatic calibration needs Android 7+; set the offset by ear in the admin page")
        }
        val chirp = chirp()
        val signal = ShortArray(RATE * TOTAL_MS / 1000)
        for (at in CHIRP_AT_MS) {
            val start = RATE * at / 1000
            for (i in chirp.indices) signal[start + i] = (chirp[i] * 0.7f * Short.MAX_VALUE).toInt().toShort()
        }

        val recBufBytes = maxOf(
            AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
            RATE, // 0.5 s
        )
        val source = MediaRecorder.AudioSource.UNPROCESSED
        val rec = runCatching {
            AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, recBufBytes)
        }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            ?: AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, recBufBytes)
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw CalibrationException("microphone unavailable (permission granted?)")
        }

        val playBufBytes = maxOf(
            AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT),
            RATE / 10 * 2,
        )
        val track = AudioTrack(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
            AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
            playBufBytes, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE,
        )

        val recorded = ShortArray(RATE * (TOTAL_MS + 1000) / 1000)
        var recFrames = 0
        val recTs = AudioTimestamp()
        var recTsGood: Pair<Long, Long>? = null // (framePosition, nanoTime)
        val playTs = AudioTimestamp()
        var playTsGood: Pair<Long, Long>? = null

        try {
            rec.startRecording()
            val reader = Thread {
                while (recFrames < recorded.size) {
                    val n = rec.read(recorded, recFrames, minOf(2048, recorded.size - recFrames))
                    if (n <= 0) break
                    recFrames += n
                    if (rec.getTimestamp(recTs, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                        recTsGood = recTs.framePosition to recTs.nanoTime
                    }
                }
            }
            reader.start()
            Thread.sleep(200)

            track.play()
            var off = 0
            while (off < signal.size) {
                val n = track.write(signal, off, minOf(RATE / 50, signal.size - off))
                if (n < 0) throw CalibrationException("playback failed ($n)")
                off += n
                if (track.getTimestamp(playTs) && playTs.framePosition > 0) {
                    playTsGood = playTs.framePosition to playTs.nanoTime
                }
            }
            reader.join((TOTAL_MS + 2000).toLong())
        } finally {
            runCatching { rec.stop() }
            rec.release()
            runCatching { track.stop() }
            track.release()
        }

        val (pf, pt) = playTsGood ?: throw CalibrationException("this device doesn't report playback timestamps")
        val (rf, rt) = recTsGood ?: throw CalibrationException("this device doesn't report recording timestamps")

        val template = FloatArray(chirp.size) { chirp[it] }
        val samples = mutableListOf<Double>()
        for (at in CHIRP_AT_MS) {
            val frame = RATE.toLong() * at / 1000
            val expectedNs = pt + (frame - pf) * 1_000_000_000L / RATE
            // Recorded frame index corresponding to the expected time.
            val expectedRecIdx = rf + (expectedNs - rt) * RATE / 1_000_000_000L
            val from = (expectedRecIdx - RATE * SEARCH_BEFORE_MS / 1000).toInt().coerceAtLeast(0)
            val to = (expectedRecIdx + RATE * SEARCH_AFTER_MS / 1000).toInt().coerceAtMost(recFrames - template.size)
            if (to <= from) continue
            val peak = findPeak(recorded, template, from, to) ?: continue
            samples += (peak - expectedRecIdx) * 1000.0 / RATE
        }
        if (samples.size < 2) {
            throw CalibrationException("couldn't hear the chirps: put the phone next to the speaker and turn it up")
        }
        val sorted = samples.sorted()
        val median = sorted[sorted.size / 2]
        val agreeing = sorted.filter { abs(it - median) < 8.0 }
        if (agreeing.size < 2) {
            throw CalibrationException("readings disagree (${sorted.joinToString { "%.0f".format(it) }} ms); try again somewhere quieter")
        }
        return Result(agreeing.average().roundToInt(), samples)
    }

    /** Index of the best normalized match of [t] in [x][from, to), or null if nothing stands out. */
    private fun findPeak(x: ShortArray, t: FloatArray, from: Int, to: Int): Int? {
        var tEnergy = 0.0
        for (v in t) tEnergy += v * v
        val scores = FloatArray(to - from)
        // Decimate the search by 2 first, then refine around the best hit.
        var best = -1
        var bestScore = 0.0
        var i = from
        while (i < to) {
            val s = score(x, t, i, tEnergy)
            scores[i - from] = s.toFloat()
            if (s > bestScore) { bestScore = s; best = i }
            i += 2
        }
        if (best < 0) return null
        for (j in maxOf(from, best - 2)..minOf(to - 1, best + 2)) {
            val s = score(x, t, j, tEnergy)
            if (s > bestScore) { bestScore = s; best = j }
        }
        // Must clearly beat the typical score in the window.
        val typical = scores.filterIndexed { k, _ -> k % 2 == 0 }.sorted().let { it[it.size / 2] }
        return if (bestScore > 0.25 && bestScore > typical * 4) best else null
    }

    /** Normalized cross-correlation (0..1) of the template at position p. */
    private fun score(x: ShortArray, t: FloatArray, p: Int, tEnergy: Double): Double {
        var dot = 0.0
        var e = 0.0
        for (k in t.indices) {
            val v = x[p + k].toDouble()
            dot += v * t[k]
            e += v * v
        }
        if (e <= 0) return 0.0
        return abs(dot) / Math.sqrt(e * tEnergy)
    }

    /** Hann-windowed linear sweep 700 Hz -> 4 kHz: survives small speakers and BT codecs. */
    private fun chirp(): FloatArray {
        val n = RATE * CHIRP_MS / 1000
        val f0 = 700.0
        val f1 = 4000.0
        val dur = n.toDouble() / RATE
        return FloatArray(n) { i ->
            val tt = i.toDouble() / RATE
            val phase = 2 * PI * (f0 * tt + (f1 - f0) * tt * tt / (2 * dur))
            val w = 0.5 - 0.5 * cos(2 * PI * i / (n - 1))
            (sin(phase) * w).toFloat()
        }
    }
}

/** A few beeps so you can tell which speaker a node is. Mixes over the stream. */
object Tones {
    fun identify() {
        val rate = 48_000
        val beep = rate / 6
        val gap = rate / 10
        val pcm = ShortArray((beep + gap) * 3)
        for (b in 0 until 3) {
            val f = doubleArrayOf(660.0, 880.0, 1320.0)[b]
            for (i in 0 until beep) {
                val env = minOf(1.0, i / 480.0, (beep - i) / 480.0)
                pcm[b * (beep + gap) + i] = (sin(2 * PI * f * i / rate) * env * 0.5 * Short.MAX_VALUE).toInt().toShort()
            }
        }
        val t = AudioTrack(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
            AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
            pcm.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        try {
            t.write(pcm, 0, pcm.size)
            t.play()
            Thread.sleep(pcm.size * 1000L / rate + 200)
        } finally {
            t.release()
        }
    }
}
