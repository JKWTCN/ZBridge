package com.icloudwar.zbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsbAfTimingsTest {
    @Test
    fun countsNewAfCandidatesAcrossTickWrapAndIgnoresEmptyFrameTransfers() {
        val history = UsbAfTimingHistory()
        history.recordExchange(frame(0, 0xffffffe0L, 40), 3)
        history.recordExchange(frame(0xfffffff0L, 0xffffffe0L, 40), 20)
        assertNull(history.summarize().applied)
        history.recordExchange(frame(0, 0xfffffff0L, 60), 4)
        history.recordExchange(frame(12, 0xfffffff0L, 60), 30)
        history.recordExchange(frame(0, 12, 80), 5)

        val summary = history.summarize()
        assertEquals(UsbAfTiming(30, 25, 30, 2), summary.receive)
        assertEquals(UsbAfTiming(80, 70, 80, 2), summary.applied)
    }

    @Test
    fun summarizeUsesOnlyTheLatest120SamplesAndKeepsZeroMillisecondSamples() {
        val history = UsbAfTimingHistory()
        history.recordInference(0)
        assertEquals(UsbAfTiming(0, 0, 0, 1), history.summarize().inference)
        for (ms in 1L..130L) history.recordInference(ms)
        assertEquals(UsbAfTiming(130, 70, 124, 120), history.summarize().inference)
    }

    private fun frame(tick: Long, applied: Long, ageMs: Long) = UsbAfFrame(
        tick, 0, 0, 0, applied, ageMs, AfRegion(0, 0, 384, 256), null, null, byteArrayOf(),
    )
}
