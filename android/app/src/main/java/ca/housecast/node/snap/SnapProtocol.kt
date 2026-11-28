package ca.housecast.node.snap

import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Snapcast binary stream protocol (port 1704), protocol version 2.
 *
 * Every message is a 26-byte little-endian base header followed by `size`
 * bytes of payload:
 *   u16 type, u16 id, u16 refersTo,
 *   i32 sent.sec, i32 sent.usec, i32 received.sec, i32 received.usec,
 *   u32 size
 *
 * Timestamps in the header are the sender's own clock. We use the monotonic
 * clock ([nowUs]) everywhere so that it lines up with AudioTrack timestamps.
 */
object SnapProtocol {
    const val HEADER_SIZE = 26

    const val TYPE_CODEC_HEADER = 1
    const val TYPE_WIRE_CHUNK = 2
    const val TYPE_SERVER_SETTINGS = 3
    const val TYPE_TIME = 4
    const val TYPE_HELLO = 5
    const val TYPE_CLIENT_INFO = 7
    const val TYPE_ERROR = 8

    /** Local monotonic time in microseconds (same clock as AudioTimestamp.nanoTime). */
    fun nowUs(): Long = System.nanoTime() / 1000

    class Header(
        val type: Int,
        val id: Int,
        val refersTo: Int,
        val sentUs: Long,
        val receivedUs: Long,
        val size: Int,
    )

    sealed interface Message
    data class CodecHeader(val codec: String, val payload: ByteArray) : Message
    data class WireChunk(val timestampUs: Long, val payload: ByteArray) : Message
    data class ServerSettings(val bufferMs: Int, val latencyMs: Int, val volume: Int, val muted: Boolean) : Message
    /** Server's reply: [latencyUs] = server receive time - our send time (c2s). */
    data class Time(val latencyUs: Long) : Message
    data class Error(val code: Int, val error: String, val message: String) : Message
    data class Unknown(val type: Int) : Message

    class Received(val header: Header, val message: Message, val localReceivedUs: Long)

    fun read(input: DataInputStream): Received {
        val hb = ByteArray(HEADER_SIZE)
        input.readFully(hb)
        val localReceived = nowUs()
        val h = ByteBuffer.wrap(hb).order(ByteOrder.LITTLE_ENDIAN)
        val type = h.short.toInt() and 0xffff
        val id = h.short.toInt() and 0xffff
        val refersTo = h.short.toInt() and 0xffff
        val sent = tvToUs(h.int, h.int)
        val received = tvToUs(h.int, h.int)
        val size = h.int
        if (size < 0 || size > 16 * 1024 * 1024) throw EOFException("bad message size $size")
        val body = ByteArray(size)
        input.readFully(body)
        val header = Header(type, id, refersTo, sent, received, size)
        val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val msg: Message = when (type) {
            TYPE_CODEC_HEADER -> CodecHeader(readString(b), readBytes(b))
            TYPE_WIRE_CHUNK -> {
                val ts = tvToUs(b.int, b.int)
                WireChunk(ts, readBytes(b))
            }
            TYPE_SERVER_SETTINGS -> {
                val j = JSONObject(readString(b))
                ServerSettings(
                    bufferMs = j.optInt("bufferMs", 1000),
                    latencyMs = j.optInt("latency", 0),
                    volume = j.optInt("volume", 100),
                    muted = j.optBoolean("muted", false),
                )
            }
            TYPE_TIME -> Time(tvToUs(b.int, b.int))
            TYPE_ERROR -> {
                val code = b.int
                Error(code, readString(b), readString(b))
            }
            else -> Unknown(type)
        }
        return Received(header, msg, localReceived)
    }

    fun encode(type: Int, id: Int, refersTo: Int, payload: ByteArray, sentUs: Long = nowUs()): ByteArray {
        val bb = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(type.toShort())
        bb.putShort(id.toShort())
        bb.putShort(refersTo.toShort())
        bb.putInt((sentUs / 1_000_000).toInt())
        bb.putInt((sentUs % 1_000_000).toInt())
        bb.putInt(0)
        bb.putInt(0)
        bb.putInt(payload.size)
        bb.put(payload)
        return bb.array()
    }

    fun jsonPayload(json: JSONObject): ByteArray {
        val s = json.toString().toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(4 + s.size).order(ByteOrder.LITTLE_ENDIAN).putInt(s.size).put(s).array()
    }

    fun hello(id: Int, nodeId: String, hostName: String, os: String, arch: String, version: String): ByteArray {
        val j = JSONObject()
            .put("Arch", arch)
            .put("ClientName", "HouseCast")
            .put("HostName", hostName)
            .put("ID", nodeId)
            .put("Instance", 1)
            .put("MAC", "00:00:00:00:00:00")
            .put("OS", os)
            .put("SnapStreamProtocolVersion", 2)
            .put("Version", version)
        return encode(TYPE_HELLO, id, 0, jsonPayload(j))
    }

    /** A Time request. The payload (latency) is unused in requests. */
    fun timeRequest(id: Int, sentUs: Long = nowUs()): ByteArray {
        val p = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(0).array()
        return encode(TYPE_TIME, id, 0, p, sentUs)
    }

    fun clientInfo(id: Int, volume: Int, muted: Boolean): ByteArray =
        encode(TYPE_CLIENT_INFO, id, 0, jsonPayload(JSONObject().put("volume", volume).put("muted", muted)))

    fun write(out: OutputStream, bytes: ByteArray) {
        synchronized(out) {
            out.write(bytes)
            out.flush()
        }
    }

    private fun tvToUs(sec: Int, usec: Int): Long = sec.toLong() * 1_000_000L + usec.toLong()

    private fun readString(b: ByteBuffer): String = String(readBytes(b), Charsets.UTF_8)

    private fun readBytes(b: ByteBuffer): ByteArray {
        val n = b.int
        require(n >= 0 && n <= b.remaining()) { "bad field size $n" }
        val out = ByteArray(n)
        b.get(out)
        return out
    }

    /** Parses the 44-byte RIFF/WAVE header snapserver sends for the pcm codec. */
    data class PcmFormat(val sampleRate: Int, val channels: Int, val bits: Int) {
        val frameBytes get() = channels * bits / 8
    }

    fun parsePcmHeader(payload: ByteArray): PcmFormat {
        require(payload.size >= 44) { "short WAV header" }
        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        require(String(payload, 0, 4, Charsets.US_ASCII) == "RIFF") { "not RIFF" }
        val channels = b.getShort(22).toInt()
        val rate = b.getInt(24)
        val bits = b.getShort(34).toInt()
        return PcmFormat(rate, channels, bits)
    }
}
