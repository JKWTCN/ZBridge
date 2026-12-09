package com.icloudwar.zbridge

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class AfRegion(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun contains(x: Int, y: Int) = x >= left && x < right && y >= top && y < bottom
}

internal data class AfBox(val x: Int, val y: Int, val width: Int, val height: Int) {
    val pixelX get() = x * UsbAfProtocol.WIDTH / 65536
    val pixelY get() = y * UsbAfProtocol.HEIGHT / 65536
}

internal data class UsbAfFrame(
    val tick: Long,
    val ageMs: Long,
    val keys: Long,
    val status: Int,
    val appliedTick: Long,
    val appliedAgeMs: Long,
    val region: AfRegion,
    val focus: Int?,
    val area: Int?,
    val pixels: ByteArray,
)

internal object UsbAfProtocol {
    const val WIDTH = 384
    const val HEIGHT = 256
    const val PIXELS = WIDTH * HEIGHT
    const val EXCHANGE = 0x94e0
    const val MAX_CONTAINER = 12 + 76 + PIXELS

    fun command(opcode: Int, transaction: Int, parameters: IntArray = intArrayOf()): ByteArray =
        ByteBuffer.allocate(12 + parameters.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(capacity())
            putShort(1)
            putShort(opcode.toShort())
            putInt(transaction)
            parameters.forEach { putInt(it) }
        }.array()

    fun result(tick: Long, box: AfBox?): IntArray {
        require(tick in 1..0xffffffffL)
        if (box == null) return intArrayOf(tick.toInt())
        require(listOf(box.x, box.y, box.width, box.height).all { it in 0..65535 })
        return intArrayOf(tick.toInt(), box.x, box.y, box.width, box.height)
    }

    fun frame(payload: ByteArray): UsbAfFrame {
        require(payload.size >= 52) { "外接识别响应头不完整" }
        val input = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        fun word() = input.int.toLong() and 0xffffffffL
        require(word() == 0x4255325aL) { "相机返回的外接识别标识不正确" }
        val version = word()
        require(version == 1L || version == 2L) { "暂不支持这个外接识别协议版本" }
        require(word() == WIDTH.toLong() && word() == HEIGHT.toLong()) { "取景尺寸不受支持" }
        val tick = word()
        val age = word()
        val keys = word()
        val status = word()
        require(status in 0L..5L) { "相机返回了未知的识别状态" }
        repeat(3) { word() } // Diagnostic candidate counts are not focus confirmation.
        val applied = word()
        val appliedAge = word()
        val header = if (version == 2L) 76 else 52
        require(payload.size == header + if (tick != 0L) PIXELS else 0) { "取景数据长度不正确" }
        var region = AfRegion(0, 0, WIDTH, HEIGHT)
        var focus: Int? = null
        var area: Int? = null
        if (version == 2L) {
            val edges = LongArray(4) { word() }
            val mode = word()
            val selected = word()
            if (tick != 0L) {
                require(edges[0] in 0 until edges[2] && edges[2] <= WIDTH &&
                    edges[1] in 0 until edges[3] && edges[3] <= HEIGHT) { "相机活动区域无效" }
                require(mode == 1L || mode == 2L) { "相机没有处于 AF-S 或 AF-C" }
                require(selected == 4L || selected == 6L) { "相机没有选择外接 AF 区域" }
                region = AfRegion(edges[0].toInt(), edges[1].toInt(), edges[2].toInt(), edges[3].toInt())
                focus = mode.toInt()
                area = selected.toInt()
            }
        }
        return UsbAfFrame(tick, age, keys, status.toInt(), applied, appliedAge, region, focus, area,
            payload.copyOfRange(header, payload.size))
    }
}

internal interface PtpTransport : AutoCloseable {
    val readChunkSize: Int
    fun write(bytes: ByteArray)
    fun read(bytes: ByteArray, offset: Int, length: Int): Int
}

/** One owner, one in-flight transaction. USB transfer boundaries do not delimit PTP packets. */
internal class UsbPtpSession(private val transport: PtpTransport) : AutoCloseable {
    private val pending = ByteArray(UsbAfProtocol.MAX_CONTAINER + transport.readChunkSize)
    private var available = 0
    private var transaction = 0
    private var opened = false
    private var synchronized = true

    private data class Container(val kind: Int, val code: Int, val transaction: Int, val data: ByteArray)

    fun open() {
        check(!opened)
        request(0x1002, intArrayOf(1))
        opened = true
    }

    fun exchange(result: IntArray): UsbAfFrame {
        check(opened)
        return UsbAfProtocol.frame(checkNotNull(request(UsbAfProtocol.EXCHANGE, result)))
    }

    private fun request(opcode: Int, parameters: IntArray = intArrayOf()): ByteArray? {
        val id = if (opened) ++transaction else 0
        synchronized = false
        transport.write(UsbAfProtocol.command(opcode, id, parameters))
        var packet = container(opcode, id, "首包")
        var data: ByteArray? = null
        if (packet.kind == 2 && packet.code == opcode && opcode == UsbAfProtocol.EXCHANGE && packet.transaction == id) {
            data = packet.data
            packet = container(opcode, id, "响应包")
        }
        check(packet.kind == 3 && packet.transaction == id && packet.data.size <= 20 && packet.data.size % 4 == 0) {
            "USB 会话响应或事务号不匹配，请重新连接"
        }
        synchronized = true
        // C 1.70 preserves an existing session but resynchronizes transaction 0
        // before replying 0x201E. Its reply has no SessionID parameter. We own
        // the USB interface, so continue at transaction 1, as for a new session.
        val existingSession = opcode == 0x1002 && packet.code == 0x201e
        if (packet.code != 0x2001 && !existingSession) {
            val operation = when (opcode) {
                0x1002 -> "打开 USB 会话"
                0x1003 -> "关闭 USB 会话"
                else -> "USB 外接识别请求"
            }
            val hint = if (opcode == UsbAfProtocol.EXCHANGE && packet.code == 0x2005)
                "请加载外接识别模块，并在相机上选择宽区域或自动区域 AF（外接）" else
                "%s失败（操作 0x%04X，响应 0x%04X）".format(operation, opcode, packet.code)
            throw IllegalStateException(hint)
        }
        check(opcode != UsbAfProtocol.EXCHANGE || data != null) { "相机没有交付取景数据" }
        return data
    }

    private fun container(opcode: Int, id: Int, phase: String): Container {
        fun fill(size: Int, stage: String) {
            var empty = 0
            while (available < size) {
                val count = transport.read(pending, available, transport.readChunkSize)
                check(count >= 0) {
                    "USB 读取超时或相机已断开（0x%04X #%d %s，%d/%d 字节）".format(
                        opcode, id.toLong() and 0xffffffffL, stage, available, size)
                }
                if (count == 0) check(++empty <= 2) { "USB 连续返回空包" } else empty = 0
                available += count
            }
        }
        fill(12, "${phase}头")
        val header = ByteBuffer.wrap(pending).order(ByteOrder.LITTLE_ENDIAN)
        val length = header.int.toLong() and 0xffffffffL
        check(length in 12L..UsbAfProtocol.MAX_CONTAINER.toLong()) { "USB 容器长度无效" }
        val kind = header.short.toInt() and 0xffff
        val code = header.short.toInt() and 0xffff
        val id = header.int
        fill(length.toInt(), if (kind == 2) "取景数据" else "${phase}载荷")
        val data = pending.copyOfRange(12, length.toInt())
        available -= length.toInt()
        pending.copyInto(pending, 0, length.toInt(), length.toInt() + available)
        return Container(kind, code, id, data)
    }

    override fun close() {
        try {
            if (opened && synchronized) request(0x1003)
        } finally {
            opened = false
            transport.close()
        }
    }
}
