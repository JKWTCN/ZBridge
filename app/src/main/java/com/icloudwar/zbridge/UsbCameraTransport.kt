package com.icloudwar.zbridge

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.util.concurrent.atomic.AtomicBoolean

internal class UsbCameraTransport private constructor(
    private val connection: UsbDeviceConnection,
    private val face: UsbInterface,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) : PtpTransport {
    private val closed = AtomicBoolean()
    override val readChunkSize = BULK_TRANSFER_BYTES

    override fun write(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            check(!closed.get()) { "USB 已断开" }
            val count = connection.bulkTransfer(output, bytes, offset, minOf(BULK_TRANSFER_BYTES, bytes.size - offset), 3500)
            check(count > 0) { "USB 写入超时或相机已断开" }
            offset += count
        }
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        check(!closed.get()) { "USB 已断开" }
        return connection.bulkTransfer(input, bytes, offset, length, 3500)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            connection.releaseInterface(face)
            connection.close()
        }
    }

    companion object {
        // Use the read size already verified on a phone with the Z 7II PTP path.
        const val BULK_TRANSFER_BYTES = 16 * 1024

        fun matches(device: UsbDevice) = device.vendorId == 0x04b0 && device.productId == 0x044b

        fun open(manager: UsbManager, device: UsbDevice): UsbCameraTransport {
            val faces = (0 until device.interfaceCount).map(device::getInterface).filter {
                it.interfaceClass == 6 && it.interfaceSubclass == 1 && it.interfaceProtocol == 1 && it.alternateSetting == 0
            }
            check(faces.size == 1) { "未找到唯一的相机 PTP 接口，请确认 MTP/PTP 模式" }
            val face = faces.single()
            val endpoints = (0 until face.endpointCount).map(face::getEndpoint)
                .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val input = endpoints.singleOrNull { it.direction == UsbConstants.USB_DIR_IN }
            val output = endpoints.singleOrNull { it.direction == UsbConstants.USB_DIR_OUT }
            check(input != null && output != null) { "相机没有提供 PTP 数据端点" }
            val connection = checkNotNull(manager.openDevice(device)) { "无法打开相机，请重新授权 USB 访问" }
            try {
                check(connection.claimInterface(face, true)) { "相机 USB 接口被其他应用占用" }
                return UsbCameraTransport(connection, face, input, output)
            } catch (error: Exception) {
                connection.close()
                throw error
            }
        }
    }
}
