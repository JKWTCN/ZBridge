package com.icloudwar.zbridge

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class UsbAfProtocolTest {
    @Test
    fun parsesBothFocusModesAndRegionsAndKeepsUnsignedTicks() {
        for (focus in 1..2) for (area in listOf(4, 6)) {
            val frame = UsbAfProtocol.frame(payload(focus = focus, area = area))
            assertEquals(0xf1234567L, frame.tick)
            assertEquals(focus, frame.focus)
            assertEquals(area, frame.area)
            assertEquals(UsbAfProtocol.PIXELS, frame.pixels.size)
            assertEquals(AfRegion(96, 64, 288, 192), frame.region)
            assertEquals(0x83.toByte(), frame.pixels[0])
        }
    }

    @Test
    fun readsLegacyFramesAndEmptyMenuFramesWithoutInventingAFModes() {
        val legacy = UsbAfProtocol.frame(payload(version = 1))
        assertEquals(AfRegion(0, 0, 384, 256), legacy.region)
        assertNull(legacy.focus)
        assertNull(legacy.area)
        val empty = UsbAfProtocol.frame(payload(tick = 0))
        assertEquals(0L, empty.tick)
        assertTrue(empty.pixels.isEmpty())
    }

    @Test
    fun rejectsTruncatedFramesInvalidRegionsUnknownVersionsAndUnsignedModes() {
        assertThrows(IllegalArgumentException::class.java) { UsbAfProtocol.frame(payload().copyOf(100)) }
        assertThrows(IllegalArgumentException::class.java) { UsbAfProtocol.frame(payload().copyOf(UsbAfProtocol.PIXELS + 77)) }
        for ((offset, value) in listOf(0 to 0, 4 to 3, 8 to 1, 28 to 6, 52 to -1, 60 to 400, 68 to -1, 72 to 5)) {
            val bytes = payload()
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
            assertThrows("offset $offset", IllegalArgumentException::class.java) { UsbAfProtocol.frame(bytes) }
        }
    }

    @Test
    fun encodesMissAndHitWithTheOriginalTickAndFullImageQ16() {
        assertArrayEquals(intArrayOf(0xf1234567.toInt()), UsbAfProtocol.result(0xf1234567L, null))
        assertArrayEquals(intArrayOf(100, 32768, 32768, 10923, 12288),
            UsbAfProtocol.result(100, AfBox(32768, 32768, 10923, 12288)))
        assertThrows(IllegalArgumentException::class.java) { UsbAfProtocol.result(0, null) }
        assertThrows(IllegalArgumentException::class.java) { UsbAfProtocol.result(1, AfBox(65536, 0, 1, 1)) }
    }

    @Test
    fun reassemblesFragmentedHeadersPixelsAndCoalescedDataAndResponse() {
        val io = ScriptedTransport(fragment = 143)
        UsbPtpSession(io).use { session ->
            session.open()
            val frame = session.exchange(intArrayOf())
            assertEquals(0xf1234567L, frame.tick)
            assertEquals(0x83.toByte(), frame.pixels.last())
        }
        assertEquals(listOf(0x1002, 0x94e0, 0x1003), io.commands.map { header(it).first })
        assertEquals(listOf(0, 1, 2), io.commands.map { header(it).second })
        assertTrue(io.closed)
    }

    @Test
    fun readsFullFrameAndResponseWithTwo64KiBReads() {
        val io = ScriptedTransport(fragment = 64 * 1024, readChunkSize = 64 * 1024)
        UsbPtpSession(io).use { session ->
            session.open()
            io.readLengths.clear()
            val frame = session.exchange(intArrayOf())
            assertEquals(listOf(64 * 1024, 64 * 1024), io.readLengths)
            assertEquals(0x83.toByte(), frame.pixels.last())
        }
    }

    @Test
    fun readsFullFrameWithTheCameraTransportChunkSize() {
        val io = ScriptedTransport(readChunkSize = UsbCameraTransport.BULK_TRANSFER_BYTES)
        UsbPtpSession(io).use { session ->
            session.open()
            io.readLengths.clear()
            assertEquals(0x83.toByte(), session.exchange(intArrayOf()).pixels.last())
            assertEquals(List(7) { 16 * 1024 }, io.readLengths)
        }
    }

    @Test
    fun reportsWhetherTheFrameOrItsResponseTimedOut() {
        val failures = listOf(
            "data timeout" to "取景数据，2048/98392 字节",
            "response timeout" to "响应包头，0/12 字节",
        )
        for ((fault, stage) in failures) {
            val io = ScriptedTransport(fault = fault)
            val failure = assertThrows(IllegalStateException::class.java) {
                UsbPtpSession(io).use { it.open(); it.exchange(intArrayOf()) }
            }
            assertTrue(failure.message!!.contains("0x94E0 #1 $stage"))
            assertEquals(listOf(0x1002, 0x94e0), io.commands.map { header(it).first })
            assertTrue(io.closed)
        }
    }

    @Test
    fun unsupportedOperationStillClosesASynchronizedSession() {
        val io = ScriptedTransport(responseCode = 0x2005)
        val failure = assertThrows(IllegalStateException::class.java) {
            UsbPtpSession(io).use { it.open(); it.exchange(intArrayOf()) }
        }
        assertTrue(failure.message!!.contains("外接"))
        assertEquals(0x1003, header(io.commands.last()).first)
        assertTrue(io.closed)
    }

    @Test
    fun reusesAnExistingSessionWithOrWithoutAReportedSessionId() {
        // C 1.70 omits the parameter; other MTP responders can include it.
        for (sessionId in listOf(null, 7)) {
            val io = ScriptedTransport(openResponseCode = 0x201e, sessionId = sessionId)
            UsbPtpSession(io).use { session ->
                session.open()
                assertEquals(0xf1234567L, session.exchange(intArrayOf()).tick)
            }
            assertEquals(listOf(0x1002, 0x94e0, 0x1003), io.commands.map { header(it).first })
            assertEquals(listOf(0, 1, 2), io.commands.map { header(it).second })
            assertTrue(io.closed)
        }
    }

    @Test
    fun doesNotAcceptAlreadyOpenForAnExchangeOrMaskOtherOpenFailures() {
        val exchange = ScriptedTransport(responseCode = 0x201e)
        val exchangeFailure = assertThrows(IllegalStateException::class.java) {
            UsbPtpSession(exchange).use { it.open(); it.exchange(intArrayOf()) }
        }
        assertTrue(exchangeFailure.message!!.contains("0x94E0"))
        assertTrue(exchangeFailure.message!!.contains("0x201E"))
        assertEquals(0x1003, header(exchange.commands.last()).first)
        assertTrue(exchange.closed)

        val open = ScriptedTransport(openResponseCode = 0x200f)
        val openFailure = assertThrows(IllegalStateException::class.java) {
            UsbPtpSession(open).use { it.open() }
        }
        assertTrue(openFailure.message!!.contains("0x1002"))
        assertEquals(listOf(0x1002), open.commands.map { header(it).first })
        assertTrue(open.closed)
    }

    @Test
    fun rejectsWrongTransactionsAndOversizedContainersWithoutWritingAnotherCommand() {
        for (fault in listOf("transaction", "length", "timeout")) {
            val io = ScriptedTransport(fault = fault)
            assertThrows(IllegalStateException::class.java) {
                UsbPtpSession(io).use { it.open(); it.exchange(intArrayOf()) }
            }
            assertEquals(listOf(0x1002, 0x94e0), io.commands.map { header(it).first })
            assertTrue(io.closed)
        }
    }

    private class ScriptedTransport(
        val fragment: Int = 16384,
        val responseCode: Int = 0x2001,
        val fault: String? = null,
        val openResponseCode: Int = 0x2001,
        val sessionId: Int? = null,
        override val readChunkSize: Int = 16 * 1024,
    ) : PtpTransport {
        val commands = mutableListOf<ByteArray>()
        val readLengths = mutableListOf<Int>()
        var closed = false
        private var pending = byteArrayOf()

        override fun write(bytes: ByteArray) {
            assertTrue("Previous response was not consumed", pending.isEmpty())
            commands += bytes
            val (opcode, transaction) = header(bytes)
            if (opcode == 0x94e0 && fault == "timeout") return
            val id = transaction + if (opcode == 0x94e0 && fault == "transaction") 1 else 0
            val code = when (opcode) {
                0x1002 -> openResponseCode
                0x94e0 -> responseCode
                else -> 0x2001
            }
            pending = if (opcode == 0x94e0 && code == 0x2001) container(2, opcode, id, payload()) else byteArrayOf()
            if (opcode == 0x94e0 && fault == "response timeout") return
            if (opcode == 0x94e0 && fault == "data timeout") {
                pending = pending.copyOf(2048)
                return
            }
            val responseParameters = if (opcode == 0x1002 && code == 0x201e && sessionId != null)
                ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sessionId).array() else byteArrayOf()
            pending += container(3, code, id, responseParameters)
            if (opcode == 0x94e0 && fault == "length") {
                ByteBuffer.wrap(pending).order(ByteOrder.LITTLE_ENDIAN).putInt(UsbAfProtocol.MAX_CONTAINER + 1)
            }
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            readLengths += length
            if (pending.isEmpty()) return -1
            val count = minOf(fragment, pending.size, length)
            pending.copyInto(bytes, offset, 0, count)
            pending = pending.copyOfRange(count, pending.size)
            return count
        }

        override fun close() { closed = true }
    }

    companion object {
        private fun header(command: ByteArray): Pair<Int, Int> {
            val input = ByteBuffer.wrap(command).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(command.size, input.int)
            assertEquals(1, input.short.toInt())
            return (input.short.toInt() and 0xffff) to input.int
        }

        private fun container(kind: Int, code: Int, id: Int, payload: ByteArray = byteArrayOf()): ByteArray =
            ByteBuffer.allocate(12 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(12 + payload.size).putShort(kind.toShort()).putShort(code.toShort()).putInt(id).put(payload).array()

        private fun payload(version: Int = 2, tick: Long = 0xf1234567L, focus: Int = 1, area: Int = 4): ByteArray {
            val header = if (version == 2) 76 else 52
            return ByteBuffer.allocate(header + if (tick == 0L) 0 else UsbAfProtocol.PIXELS).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x4255325a); putInt(version); putInt(384); putInt(256)
                putInt(tick.toInt()); putInt(5); putInt(2); putInt(1)
                repeat(3) { putInt(0) }; putInt(123); putInt(20)
                if (version == 2) {
                    if (tick != 0L) { putInt(96); putInt(64); putInt(288); putInt(192) }
                    else repeat(4) { putInt(0) }
                    putInt(focus); putInt(area)
                }
                if (tick != 0L) put(ByteArray(UsbAfProtocol.PIXELS) { 0x83.toByte() })
            }.array()
        }
    }
}
