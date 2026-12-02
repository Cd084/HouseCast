package ca.housecast.node.snap

import org.junit.Assert.assertEquals
import org.junit.Test

/** The played-frame position wraps at 2^32 on many devices (24.9 h at 48 kHz). */
class FramePositionWrapTest {
    private val wrap = 1L shl 32

    @Test
    fun normal() {
        assertEquals(3840L, SyncPlayer.pendingFrames(1_000_000L, 1_000_000L - 3840))
    }

    @Test
    fun positionWrappedToSmallNumber() {
        val written = wrap + 5000 // 24.9 h in
        val position = 1160L // device counter wrapped back past zero
        assertEquals(3840L, SyncPlayer.pendingFrames(written, position))
    }

    @Test
    fun positionReportedAsNegative32Bit() {
        val written = (1L shl 31) + 2000 // 12.4 h in, signed 32-bit counters go negative
        val position = (Int.MIN_VALUE + 2000 - 3840).toLong()
        assertEquals(3840L, SyncPlayer.pendingFrames(written, position))
    }

    @Test
    fun manyWrapsLater() {
        val written = 7 * wrap + 123_456
        val position = (123_456L - 960) and 0xffffffffL
        assertEquals(960L, SyncPlayer.pendingFrames(written, position))
    }

    @Test
    fun positionSlightlyAheadIsNegative() {
        assertEquals(-10L, SyncPlayer.pendingFrames(wrap + 5, 15L))
    }
}
