package ca.housecast.node.snap

/**
 * Estimates (server clock - local clock), NTP style.
 *
 * For each Time round trip:
 *   c2s = serverReceived - clientSent  = offset + uplinkDelay
 *   s2c = clientReceived - serverSent  = -offset + downlinkDelay
 *   offset ≈ (c2s - s2c) / 2         (assumes symmetric delay)
 *
 * Wi-Fi delay is anything but symmetric on a bad sample (power-save wakeups,
 * retries), so we keep a window of samples and prefer the ones with the
 * smallest round-trip time: those are the least likely to have been delayed
 * one way. The estimate is the median offset of the fastest third.
 */
class TimeSync(private val window: Int = 100) {
    private data class Sample(val offsetUs: Long, val rttUs: Long)

    private val samples = ArrayDeque<Sample>()

    @Volatile
    var offsetUs: Long = 0
        private set

    @Volatile
    var jitterUs: Long = 0
        private set

    val sampleCount: Int
        @Synchronized get() = samples.size

    /** True once we have enough samples to trust [offsetUs] for playback. */
    val ready: Boolean get() = sampleCount >= 5

    @Synchronized
    fun reset() {
        samples.clear()
        offsetUs = 0
        jitterUs = 0
    }

    @Synchronized
    fun add(c2sUs: Long, s2cUs: Long) {
        val rtt = c2sUs + s2cUs
        if (rtt < 0) return // clock nonsense; ignore
        samples.addLast(Sample((c2sUs - s2cUs) / 2, rtt))
        while (samples.size > window) samples.removeFirst()

        val best = samples.sortedBy { it.rttUs }.take(maxOf(3, samples.size / 3))
        val offsets = best.map { it.offsetUs }.sorted()
        offsetUs = offsets[offsets.size / 2]
        jitterUs = offsets.last() - offsets.first()
    }

    /** Server time for a given local time. */
    fun toServer(localUs: Long): Long = localUs + offsetUs

    /** Local time for a given server time. */
    fun toLocal(serverUs: Long): Long = serverUs - offsetUs
}
