package com.icloudwar.zbridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Calendar
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

internal object NikonProtocol {
    val service = uuid("de00")
    val authentication = uuid("2000")
    val clientName = uuid("2002")
    val serverName = uuid("2003")
    val time = uuid("2006")
    val location = uuid("2007")
    val notifications = uuid("2008")
    val battery = uuid("2a19")
    val remote = uuid("2021")
    val cccd: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    fun stage1(nonce: ByteArray, deviceId: ByteArray): ByteArray {
        require(nonce.size == 8 && deviceId.size == 8)
        return byteArrayOf(1) + nonce + deviceId
    }

    // Smart-device handshake from gkoh/furble (MIT). See assets/furble-LICENSE.txt.
    private val authenticationKey = SecretKeySpec(
        byteArrayOf(-1, -1, -86, 0x55, 0x11, 0x22, 0x33, 0),
        "Blowfish",
    )
    private val authenticationIv = IvParameterSpec(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
    private val challenges = longArrayOf(
        0x704066e40433d552L, 0xed4b8fac15f7e47buL.toLong(),
        0x24471f118b5ea1fcL, 0x05960c312b8c7f41L,
        0xfda588c1eba8b1f3uL.toLong(), 0x991660561bd3d550uL.toLong(),
        0xcd32687fa9e28a30uL.toLong(), 0x2a8fe834dec7ebf4L,
    )

    fun stage3(stage1: ByteArray, stage2: ByteArray): ByteArray? {
        if (!isStage(stage1, 1) || !isStage(stage2, 2)) return null
        val phoneNonce = stage1.copyOfRange(1, 9)
        val cameraNonce = stage2.copyOfRange(1, 9)
        val response = stage2.copyOfRange(9, 17)
        val cipher = Cipher.getInstance("Blowfish/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, authenticationKey, authenticationIv)

        fun digest(challenge: Long, first: ByteArray, second: ByteArray): ByteArray {
            val input = ByteBuffer.allocate(24).putLong(challenge).put(first).put(second).array()
            return cipher.doFinal(input).copyOfRange(16, 24)
        }

        val challenge = challenges.firstOrNull {
            MessageDigest.isEqual(digest(it, cameraNonce, phoneNonce), response)
        } ?: return null
        return byteArrayOf(3) + phoneNonce + digest(challenge, phoneNonce, cameraNonce)
    }

    fun isStage(frame: ByteArray, stage: Int): Boolean =
        frame.size == 17 && frame[0].toInt() == stage

    fun featureRequest(): ByteArray = byteArrayOf(4, 0, 1, 0)

    fun remoteMode(active: Boolean): ByteArray = byteArrayOf(5, 0, 0x11, 0, flag(active))

    fun keyEvent(key: Byte, pressed: Boolean): ByteArray =
        byteArrayOf(6, 0, 0x12, 0, key, flag(pressed))

    fun remoteResult(frame: ByteArray, opcode: Byte): Int? {
        if (frame.size < 4 || frame[2] != opcode) return null
        val size = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
        return if (size == frame.size) frame[3].toInt() and 0xff else null
    }

    fun timePayload(local: Calendar): ByteArray {
        val utc = utcCalendar(local.timeInMillis)
        val offsetMinutes = local.get(Calendar.ZONE_OFFSET) / 60_000
        val daylight = when (local.get(Calendar.DST_OFFSET) / 60_000) {
            0 -> 0
            30 -> 2
            60 -> 4
            120 -> 8
            else -> -1
        }
        return ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .putCalendar(utc).put(daylight.toByte())
            .put((offsetMinutes / 60).toByte()).put(abs(offsetMinutes % 60).toByte()).array()
    }

    fun locationPayload(
        latitude: Double,
        longitude: Double,
        altitude: Double?,
        satellites: Int?,
        timestamp: Long,
    ): ByteArray {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        val utc = utcCalendar(timestamp)
        var fields = 0x73
        if (satellites != null) fields = fields or 0x04
        if (altitude != null) fields = fields or 0x08
        return ByteBuffer.allocate(41).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(fields.toShort())
            .putCoordinate(latitude, 'N', 'S').putCoordinate(longitude, 'E', 'W')
            .put((satellites ?: 0).coerceIn(0, 255).toByte())
            .put(if ((altitude ?: 0.0) < 0) 'M'.code.toByte() else 'P'.code.toByte())
            .putShort(abs(altitude ?: 0.0).toInt().coerceAtMost(65535).toShort())
            .putCalendar(utc).put((utc.get(Calendar.MILLISECOND) / 10).toByte())
            .put(1).put("WGS-84".toByteArray(Charsets.US_ASCII)).array()
    }

    private fun ByteBuffer.putCoordinate(coordinate: Double, positive: Char, negative: Char): ByteBuffer {
        val degrees = abs(coordinate).toInt()
        val minutes = (abs(coordinate) - degrees) * 60
        val fraction = ((minutes - minutes.toInt()) * 10_000).toInt()
        return put((if (coordinate < 0) negative else positive).code.toByte())
            .put(degrees.toByte()).put(minutes.toInt().toByte())
            .put((fraction / 100).toByte()).put((fraction % 100).toByte())
    }

    private fun ByteBuffer.putCalendar(time: Calendar): ByteBuffer =
        putShort(time.get(Calendar.YEAR).toShort()).put((time.get(Calendar.MONTH) + 1).toByte())
            .put(time.get(Calendar.DAY_OF_MONTH).toByte()).put(time.get(Calendar.HOUR_OF_DAY).toByte())
            .put(time.get(Calendar.MINUTE).toByte()).put(time.get(Calendar.SECOND).toByte())

    private fun utcCalendar(timestamp: Long): Calendar =
        Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = timestamp }

    private fun flag(value: Boolean): Byte = if (value) 1 else 0

    private fun uuid(short: String): UUID = UUID.fromString("0000$short-3dd4-4255-8d62-6dc7b9bd5561")
}
