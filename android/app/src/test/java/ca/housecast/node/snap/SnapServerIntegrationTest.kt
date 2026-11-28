package ca.housecast.node.snap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Talks to a real snapserver. Skipped unless HC_SNAPSERVER=host:port is set
 * (and the server has a source producing audio), e.g.:
 *   HC_SNAPSERVER=localhost:1704 ./gradlew :app:testDebugUnitTest
 */
class SnapServerIntegrationTest {
    @Test
    fun handshakeTimeSyncAndChunks() {
        val target = System.getenv("HC_SNAPSERVER")
        assumeTrue("HC_SNAPSERVER not set", !target.isNullOrBlank())
        val (host, port) = target!!.split(":").let { it[0] to it[1].toInt() }

        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 3000)
            s.soTimeout = 5000
            val out = s.getOutputStream()
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            SnapProtocol.write(out, SnapProtocol.hello(1, "hc-integration-test", "integration", "JVM", "x86_64", "test"))
            val ts = TimeSync()
            var settings: SnapProtocol.ServerSettings? = null
            var format: SnapProtocol.PcmFormat? = null
            val chunks = mutableListOf<Pair<Long, Long>>() // (chunk server ts, server-now estimate at receipt)
            var id = 2
            val start = System.nanoTime()
            var lastTime = 0L
            var engine: SyncEngine? = null
            while (System.nanoTime() - start < 4_000_000_000L) {
                if (System.nanoTime() - lastTime > 50_000_000L) {
                    SnapProtocol.write(out, SnapProtocol.timeRequest(id++))
                    lastTime = System.nanoTime()
                }
                val r = SnapProtocol.read(input)
                when (val m = r.message) {
                    is SnapProtocol.ServerSettings -> settings = m
                    is SnapProtocol.CodecHeader -> {
                        assertEquals("pcm", m.codec)
                        format = SnapProtocol.parsePcmHeader(m.payload)
                        engine = SyncEngine(format.sampleRate, format.channels, ts)
                    }
                    is SnapProtocol.Time -> ts.add(m.latencyUs, r.localReceivedUs - r.header.sentUs)
                    is SnapProtocol.WireChunk -> {
                        if (ts.ready) chunks += m.timestampUs to ts.toServer(r.localReceivedUs)
                        val shorts = ShortArray(m.payload.size / 2)
                        ByteBuffer.wrap(m.payload).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                        engine?.push(m.timestampUs, shorts)
                    }
                    else -> {}
                }
            }
            println("settings=$settings format=$format offset=${ts.offsetUs}us jitter=${ts.jitterUs}us samples=${ts.sampleCount} chunks=${chunks.size}")
            assertTrue("no ServerSettings", settings != null)
            assertEquals(SnapProtocol.PcmFormat(48000, 2, 16), format)
            assertTrue("time sync never converged", ts.ready)
            assertTrue("jitter ${ts.jitterUs}", ts.jitterUs < 5_000)
            assertTrue("too few chunks: ${chunks.size}", chunks.size > 50)
            // Consecutive chunks are 20 ms apart in server time.
            val steps = chunks.zipWithNext { a, b -> b.first - a.first }
            assertTrue("chunk spacing ${steps.distinct().take(5)}", steps.count { it in 19_000..21_000 } > steps.size * 0.9)
            // Chunks arrive close to their own timestamp (well inside the buffer).
            val ages = chunks.map { (it.second - it.first) / 1000 }
            println("chunk age at receipt ms: min ${ages.min()} max ${ages.max()} (buffer ${settings!!.bufferMs})")
            assertTrue(ages.all { it > -100 && it < settings.bufferMs })
            // The engine, fed a perfect sound card, lines up and plays.
            val e = engine!!
            val buf = ShortArray(480 * 2)
            val nextOut = SnapProtocol.nowUs() + 50_000
            var written = 0L
            repeat(30) {
                written += e.render(buf, 480, nextOut + written * 1_000_000L / 48_000)
            }
            assertTrue("engine never synced", e.synced)
        }
    }
}
