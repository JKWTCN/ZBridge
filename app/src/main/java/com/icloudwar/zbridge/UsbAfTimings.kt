package com.icloudwar.zbridge

internal data class UsbAfTiming(val latestMs: Long, val medianMs: Long, val p95Ms: Long, val count: Int)

internal data class UsbAfTimings(
    val receive: UsbAfTiming? = null,
    val inference: UsbAfTiming? = null,
    val applied: UsbAfTiming? = null,
)

internal class UsbAfTimingHistory {
    private val receive = Samples()
    private val inference = Samples()
    private val applied = Samples()
    private var firstFrameTick = 0L
    private var lastAppliedTick = 0L

    fun recordExchange(frame: UsbAfFrame, durationMs: Long) {
        if (frame.tick != 0L) {
            if (firstFrameTick == 0L) firstFrameTick = frame.tick
            receive.add(durationMs)
        }
        // The camera repeats its last applied tick, including one from before this session.
        val appliedTick = frame.appliedTick
        val distance = (appliedTick - firstFrameTick) and 0xffffffffL
        if (firstFrameTick != 0L && appliedTick != 0L && appliedTick != lastAppliedTick && distance < 0x80000000L) {
            applied.add(frame.appliedAgeMs)
        }
        lastAppliedTick = appliedTick
    }

    fun recordInference(durationMs: Long) = inference.add(durationMs)

    fun summarize() = UsbAfTimings(receive.summarize(), inference.summarize(), applied.summarize())

    private class Samples {
        private val values = LongArray(120)
        private var next = 0
        private var count = 0

        fun add(ms: Long) {
            values[next] = ms
            next = (next + 1) % values.size
            if (count < values.size) count++
        }

        fun summarize(): UsbAfTiming? {
            if (count == 0) return null
            val ordered = values.copyOf(count).apply { sort() }
            val median = (ordered[(count - 1) / 2] + ordered[count / 2]) / 2
            val p95 = ordered[(count * 95 + 99) / 100 - 1]
            val latest = values[(next + values.size - 1) % values.size]
            return UsbAfTiming(latest, median, p95, count)
        }
    }
}
