package com.icloudwar.zbridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class NikonProtocolTest {
    @Test
    fun answersKnownCameraChallengeAndRejectsATamperedResponse() {
        val phone = bytes("01 db e1 13 ec 44 a1 7d 67 01 e5 3a 3c 51 a4 da 3f")
        val camera = bytes("02 29 fa 26 80 5e 3d 94 b9 e4 f2 b3 a8 13 6a d5 16")
        val expected = bytes("03 db e1 13 ec 44 a1 7d 67 53 ad f1 79 35 8a 83 23")

        assertArrayEquals(expected, NikonProtocol.stage3(phone, camera))
        assertNull(NikonProtocol.stage3(phone, camera.copyOf(16)))
        camera[16] = 0
        assertNull(NikonProtocol.stage3(phone, camera))
    }

    @Test
    fun encodesShutterAndCorrelatesTheReply() {
        assertArrayEquals(bytes("05 00 11 00 01"), NikonProtocol.remoteMode(true))
        assertArrayEquals(bytes("06 00 12 00 03 01"), NikonProtocol.keyEvent(3, true))
        assertArrayEquals(bytes("06 00 12 00 03 00"), NikonProtocol.keyEvent(3, false))
        assertEquals(1, NikonProtocol.remoteResult(bytes("04 00 12 01"), 0x12))
        assertNull(NikonProtocol.remoteResult(bytes("04 00 11 01"), 0x12))
        assertNull(NikonProtocol.remoteResult(bytes("05 00 12 01"), 0x12))
    }

    @Test
    fun encodesUtcTimeAndGpsWithoutInventingAltitude() {
        val local = Calendar.getInstance(TimeZone.getTimeZone("GMT+08:00")).apply {
            clear()
            set(2026, Calendar.NOVEMBER, 25, 19, 2, 3)
            set(Calendar.MILLISECOND, 450)
        }
        assertArrayEquals(bytes("ea 07 0b 19 0b 02 03 00 08 00"), NikonProtocol.timePayload(local))

        val gps = NikonProtocol.locationPayload(-12.125, 130.25, null, null, local.timeInMillis)
        assertArrayEquals(bytes("73 00 53 0c 07 32 00 45 82 0f 00 00 00 50 00 00 " +
            "ea 07 0b 19 0b 02 03 2d 01 57 47 53 2d 38 34 00 00 00 00 00 00 00 00 00 00"), gps)
    }

    private fun bytes(hex: String): ByteArray = hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()
}
