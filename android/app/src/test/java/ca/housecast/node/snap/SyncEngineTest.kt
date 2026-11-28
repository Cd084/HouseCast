package ca.housecast.node.snap

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * Simulates a server, a network, and a sound card whose crystal is off by a
 * few hundred ppm, then checks that the engine keeps every frame within a
 * millisecond of where it should be heard.
 *
 * Each source frame carries its own index (split across the two channels),
 * so for every frame the "speaker" plays we know exactly which source frame
 * it was and when it should have played.
 */
class SyncEngineTest {
    private val rate = 48_000
    private val bufferMs = 1000

    private class Result(val maxErrUs: Double, val meanAbsErrUs: Double, val engine: SyncEngine)

    private fun simulate(
        ppm: Double,
        seconds: Int,
        latencyMs: Int = 0,
        outputLatencyUs: Long = 40_000,
        tsJitterUs: Long = 500,
        gapAtSec: Int? = null,
        settleSec: Int = 6,
    ): Result {
        val rnd = Random(42)
        val serverOffsetUs = 7_123_456_789L // server clock = local + this
        val ts = TimeSync()
        repeat(50) {
            // Asymmetric-ish network delays, a few ms.
            val up = 1500L + rnd.nextLong(0, 3000)
            val down = 1500L + rnd.nextLong(0, 3000)
            ts.add(c2sUs = serverOffsetUs + up, s2cUs = -serverOffsetUs + down)
        }
        val engine = SyncEngine(rate, 2, ts).apply {
            this.bufferMs = this@SyncEngineTest.bufferMs
            this.latencyMs = latencyMs
        }

        val chunkFrames = rate / 50 // 20 ms
        val t0Server = serverOffsetUs + 1_000_000L // first chunk's server time
        var nextChunk = 0
        val dacRate = rate * (1 + ppm / 1e6)
        val sinkBufferFrames = rate / 10 // 100 ms AudioTrack buffer
        val block = rate / 100
        val out = ShortArray(block * 2)

        var nowUs = 0L
        val dacStartUs = outputLatencyUs // DAC starts playing frame 0 here
        var framesWritten = 0L
        var maxErr = 0.0
        var sumErr = 0.0
        var count = 0L
        val endUs = seconds * 1_000_000L

        fun framesPlayed(t: Long): Long = if (t < dacStartUs) 0 else ((t - dacStartUs) * dacRate / 1e6).toLong()

        while (nowUs < endUs) {
            // Server sends chunks shortly after they are "recorded".
            while (true) {
                val chunkServer = t0Server + nextChunk * 20_000L
                val arrivesLocal = chunkServer - serverOffsetUs + 4_000
                if (arrivesLocal > nowUs) break
                val gap = gapAtSec != null && chunkServer - t0Server in (gapAtSec * 1_000_000L) until (gapAtSec * 1_000_000L + 300_000)
                if (!gap) {
                    val s = ShortArray(chunkFrames * 2)
                    for (i in 0 until chunkFrames) {
                        val idx = nextChunk * chunkFrames + i
                        s[2 * i] = (idx shr 15).toShort()
                        s[2 * i + 1] = (idx and 0x7fff).toShort()
                    }
                    engine.push(chunkServer, s)
                }
                nextChunk++
            }

            if (framesWritten - framesPlayed(nowUs) < sinkBufferFrames) {
                // Sound card timestamp: (frame position, time), slightly noisy.
                val nextOut: Long? = if (nowUs < dacStartUs) null else {
                    val fp = framesPlayed(nowUs)
                    val tsTime = nowUs + rnd.nextLong(-tsJitterUs, tsJitterUs + 1)
                    tsTime + ((framesWritten - fp) * 1e6 / rate).toLong()
                }
                val n = engine.render(out, block, nextOut)
                for (i in 0 until n) {
                    val hi = out[2 * i].toInt()
                    val lo = out[2 * i + 1].toInt()
                    val frame = framesWritten + i
                    val heardAt = dacStartUs + frame * 1e6 / dacRate
                    if ((hi != 0 || lo != 0) && heardAt > settleSec * 1e6) {
                        val idx = (hi shl 15) or lo
                        val shouldServer = t0Server + idx * 1e6 / rate + (bufferMs - latencyMs) * 1000.0
                        val should = shouldServer - serverOffsetUs
                        val err = heardAt - should
                        maxErr = maxOf(maxErr, abs(err))
                        sumErr += abs(err)
                        count++
                    }
                }
                framesWritten += n
            } else {
                nowUs += 2_000
            }
        }
        assertTrue("no audio was played", count > 0)
        return Result(maxErr, sumErr / count, engine)
    }

    @Test
    fun locksOnAndTracksAFastSoundCard() {
        val r = simulate(ppm = 250.0, seconds = 60)
        println("fast card: max ${r.maxErrUs} us, mean ${r.meanAbsErrUs} us, hard syncs ${r.engine.hardSyncs}")
        assertTrue("max error ${r.maxErrUs} us", r.maxErrUs < 1500)
        assertTrue(r.engine.hardSyncs == 0)
    }

    @Test
    fun tracksASlowSoundCard() {
        val r = simulate(ppm = -300.0, seconds = 60)
        println("slow card: max ${r.maxErrUs} us, mean ${r.meanAbsErrUs} us")
        assertTrue("max error ${r.maxErrUs} us", r.maxErrUs < 1500)
    }

    @Test
    fun appliesLatencyOffset() {
        // A Bluetooth node told to play 180 ms early must still be on time
        // relative to the shifted target.
        val r = simulate(ppm = 100.0, seconds = 30, latencyMs = 180)
        assertTrue("max error ${r.maxErrUs} us", r.maxErrUs < 1500)
    }

    @Test
    fun recoversFromNetworkGap() {
        // 300 ms of chunks never arrive at t=20 s: must come back in sync.
        val r = simulate(ppm = 150.0, seconds = 45, gapAtSec = 20)
        println("gap: max ${r.maxErrUs} us, underruns ${r.engine.underruns}")
        assertTrue("max error ${r.maxErrUs} us", r.maxErrUs < 1500)
    }
}
