package ca.housecast.node.snap

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The heart of synchronized playback. Pure logic, no Android, so it can be
 * unit-tested with a simulated sound card.
 *
 * Every PCM chunk from snapserver is stamped with a server time T. All nodes
 * agree that the sample at T must come out of the speaker at server time
 * T + buffer - latency, where buffer is the server-wide buffer and latency is
 * this node's offset for delay we can't see (e.g. Bluetooth).
 *
 * Before writing each block to the sound card, the player tells us *when*
 * that block's first frame will be heard (local monotonic time, from
 * AudioTrack.getTimestamp()). We compare that with when the next queued
 * frame *should* be heard:
 *
 *   error = willBeHeardAt - shouldBeHeardAt      (> 0: we're late)
 *
 * and correct in two ways:
 *  - hard: at start or after a big disruption, throw away late audio or
 *    insert silence to line up in one step.
 *  - soft: for the slow drift between this phone's sound card clock and the
 *    server's clock, drop or repeat a single frame here and there (at most
 *    ~0.8% of frames, which isn't audible) until the error is back near zero.
 */
class SyncEngine(
    val sampleRate: Int,
    val channels: Int,
    private val timeSync: TimeSync,
) {
    private class Chunk(val serverUs: Long, val samples: ShortArray) {
        var pos = 0 // in frames
    }

    private val queue = ArrayDeque<Chunk>()
    private val lock = Any()

    @Volatile var bufferMs: Int = 1000
    @Volatile var latencyMs: Int = 0

    /** Smoothed sync error, microseconds (> 0 = playing late). */
    @Volatile var errorUs: Double = 0.0
        private set
    @Volatile var synced = false
        private set
    @Volatile var underruns = 0
        private set
    @Volatile var hardSyncs = 0
        private set

    private var hadAudio = false

    fun push(serverUs: Long, samples: ShortArray) {
        synchronized(lock) {
            queue.addLast(Chunk(serverUs, samples))
            // Never hold more than buffer + 2 s; anything older is useless.
            val maxFrames = (bufferMs + 2000L) * sampleRate / 1000
            var total = queuedFramesLocked()
            while (total > maxFrames && queue.size > 1) {
                val c = queue.removeFirst()
                total -= c.samples.size / channels - c.pos
            }
        }
    }

    /** Forget the sync state (new output, new timing) but keep queued audio. */
    fun resync() {
        synced = false
        errorUs = 0.0
    }

    fun clear() {
        synchronized(lock) { queue.clear() }
        synced = false
        errorUs = 0.0
        hadAudio = false
    }

    /** Duration of audio currently queued, ms. */
    fun queuedMs(): Double = synchronized(lock) { queuedFramesLocked() * 1000.0 / sampleRate }

    private fun queuedFramesLocked(): Long = queue.sumOf { (it.samples.size / channels - it.pos).toLong() }

    /**
     * Fills [out] (interleaved) with the next block. [nextOutUs] is the local
     * time at which the first frame written now will be heard, or null if the
     * sound card can't tell us yet. Returns the number of frames to write.
     */
    fun render(out: ShortArray, blockFrames: Int, nextOutUs: Long?): Int {
        if (nextOutUs == null || !timeSync.ready) {
            return silence(out, blockFrames)
        }
        synchronized(lock) {
            val head = queue.firstOrNull()
            if (head == null) {
                if (synced && hadAudio) underruns++
                synced = false
                return silence(out, blockFrames)
            }
            val headServerUs = head.serverUs + head.pos * 1_000_000L / sampleRate
            val shouldHearUs = timeSync.toLocal(headServerUs + (bufferMs - latencyMs) * 1000L)
            val rawErr = (nextOutUs - shouldHearUs).toDouble()

            if (!synced || abs(errorUs) > HARD_US || abs(rawErr) > PANIC_US) {
                return hardSync(out, blockFrames, rawErr)
            }

            errorUs += SMOOTHING * (rawErr - errorUs)
            val errFrames = errorUs * sampleRate / 1_000_000.0
            val maxAdjust = max(1, blockFrames / 120) // ~0.8%
            val adjust = if (abs(errorUs) < DEADBAND_US) 0 else
                min(maxAdjust, max(1, (abs(errFrames) / 100).roundToInt()))

            val n = if (errorUs > 0) {
                // Late: consume blockFrames + adjust source frames, output blockFrames.
                resample(out, blockFrames, blockFrames + adjust)
            } else {
                // Early: consume blockFrames - adjust source frames, stretch to blockFrames.
                resample(out, blockFrames, blockFrames - adjust)
            }
            // The adjustment takes effect immediately; account for it so the
            // smoothed error doesn't lag behind and overshoot.
            val consumedExtraUs = (n.second - blockFrames) * 1_000_000.0 / sampleRate
            errorUs -= consumedExtraUs
            return n.first
        }
    }

    private fun hardSync(out: ShortArray, blockFrames: Int, errUs: Double): Int {
        if (synced) hardSyncs++
        synced = false
        if (errUs > 0) {
            // Late: discard audio that should already have been heard.
            var toDrop = (errUs * sampleRate / 1_000_000.0).roundToLong()
            while (toDrop > 0 && queue.isNotEmpty()) {
                val c = queue.first()
                val avail = c.samples.size / channels - c.pos
                if (avail <= toDrop) {
                    toDrop -= avail
                    queue.removeFirst()
                } else {
                    c.pos += toDrop.toInt()
                    toDrop = 0
                }
            }
            if (queue.isEmpty()) return silence(out, blockFrames)
            // Now aligned: play from here.
            synced = true
            hadAudio = true
            errorUs = 0.0
            return resample(out, blockFrames, blockFrames).first
        } else {
            // Early: write exactly enough silence to reach the start time.
            val wait = (-errUs * sampleRate / 1_000_000.0).roundToLong()
            if (wait < blockFrames) {
                synced = true
                hadAudio = true
                errorUs = 0.0
                val s = wait.toInt()
                java.util.Arrays.fill(out, 0, s * channels, 0)
                // Fill the rest of the block with audio so it starts on time.
                val rest = ShortArray((blockFrames - s) * channels)
                val got = resample(rest, blockFrames - s, blockFrames - s).first
                System.arraycopy(rest, 0, out, s * channels, got * channels)
                return s + got
            }
            return silence(out, blockFrames)
        }
    }

    /**
     * Reads [srcFrames] source frames and writes [outFrames] frames by
     * dropping or repeating frames spread evenly through the block. When
     * srcFrames == outFrames this is a plain copy. Returns (framesWritten,
     * framesConsumed); a short queue yields fewer.
     */
    private fun resample(out: ShortArray, outFrames: Int, srcFrames: Int): Pair<Int, Int> {
        val src = ShortArray(srcFrames * channels)
        val got = take(src, srcFrames)
        if (got < srcFrames) {
            // Partial underrun: play what we have, pad with silence, resync next time.
            System.arraycopy(src, 0, out, 0, got * channels)
            java.util.Arrays.fill(out, got * channels, outFrames * channels, 0)
            if (got < outFrames) {
                underruns++
                synced = false
            }
            return Pair(outFrames, got)
        }
        if (srcFrames == outFrames) {
            System.arraycopy(src, 0, out, 0, outFrames * channels)
        } else {
            for (i in 0 until outFrames) {
                val s = (i.toLong() * srcFrames / outFrames).toInt()
                System.arraycopy(src, s * channels, out, i * channels, channels)
            }
        }
        return Pair(outFrames, srcFrames)
    }

    /**
     * Copies up to [frames] frames from the queue. Stops early at a gap in
     * the timeline (chunks lost on the network, or the server skipped), so
     * audio after the gap is never played early; the next render() sees the
     * error and re-aligns.
     */
    private fun take(dst: ShortArray, frames: Int): Int {
        var done = 0
        var expectUs = Long.MIN_VALUE
        while (done < frames && queue.isNotEmpty()) {
            val c = queue.first()
            if (expectUs != Long.MIN_VALUE && c.pos == 0 && abs(c.serverUs - expectUs) > GAP_US) break
            val chunkFrames = c.samples.size / channels
            val n = min(chunkFrames - c.pos, frames - done)
            System.arraycopy(c.samples, c.pos * channels, dst, done * channels, n * channels)
            c.pos += n
            done += n
            if (c.pos >= chunkFrames) {
                expectUs = c.serverUs + chunkFrames * 1_000_000L / sampleRate
                queue.removeFirst()
            }
        }
        return done
    }

    private fun silence(out: ShortArray, frames: Int): Int {
        java.util.Arrays.fill(out, 0, frames * channels, 0)
        return frames
    }

    companion object {
        const val HARD_US = 25_000.0      // beyond this, jump instead of drift
        const val PANIC_US = 120_000.0    // a single raw reading this far off: jump now
        const val DEADBAND_US = 150.0     // don't bother correcting below this
        const val GAP_US = 2_000L         // timestamp jump between chunks that counts as a gap
        const val SMOOTHING = 0.03        // per block (~10 ms)
    }
}
