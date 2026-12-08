package com.icloudwar.zbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal class CameraException(message: String) : Exception(message)

@SuppressLint("MissingPermission")
internal class NikonGatt(private val onLost: (NikonGatt, Int) -> Unit) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val connected = CompletableDeferred<Unit>()
    private val authentication = Channel<ByteArray>(Channel.BUFFERED)
    private val registration = Channel<Unit>(Channel.CONFLATED)
    private val control = Channel<ByteArray>(Channel.BUFFERED)
    private var gatt: BluetoothGatt? = null
    private var pending: Pending? = null
    private var mtuRequested = false

    val isOpen: Boolean get() = gatt != null

    private enum class Operation { DISCOVER, MTU, READ, WRITE, DESCRIPTOR }

    private data class Pending(
        val operation: Operation,
        val uuid: UUID?,
        val completion: CompletableDeferred<ByteArray> = CompletableDeferred(),
    )

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) {
            dispatch(connection) {
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    connected.complete(Unit)
                } else if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    close(CameraException("蓝牙连接断开（GATT $status）"))
                    onLost(this@NikonGatt, status)
                }
            }
        }

        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) =
            dispatch(connection) { complete(Operation.DISCOVER, null, status) }

        override fun onMtuChanged(connection: BluetoothGatt, mtu: Int, status: Int) =
            dispatch(connection) { complete(Operation.MTU, null, BluetoothGatt.GATT_SUCCESS) }

        override fun onDescriptorWrite(connection: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            dispatch(connection) { complete(Operation.DESCRIPTOR, descriptor.characteristic.uuid, status) }

        override fun onCharacteristicWrite(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            dispatch(connection) { complete(Operation.WRITE, characteristic.uuid, status) }

        override fun onCharacteristicRead(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) = dispatch(connection) { complete(Operation.READ, characteristic.uuid, status, value) }

        @Deprecated("Callback for Android 12L and earlier")
        override fun onCharacteristicRead(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val value = characteristic.value?.copyOf() ?: byteArrayOf()
            dispatch(connection) { complete(Operation.READ, characteristic.uuid, status, value) }
        }

        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) =
            dispatch(connection) { receive(characteristic.uuid, value) }

        @Deprecated("Callback for Android 12L and earlier")
        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val value = characteristic.value?.copyOf() ?: return
            dispatch(connection) { receive(characteristic.uuid, value) }
        }
    }

    suspend fun open(context: Context, device: BluetoothDevice) {
        val connection = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw CameraException("无法发起蓝牙连接")
        gatt = connection
        await(18_000, "连接相机超时") { connected.await() }
        operation(Operation.DISCOVER, null, "发现相机服务") { connection.discoverServices() }
        if (connection.getService(NikonProtocol.service) == null) {
            throw CameraException("相机没有提供 Nikon LSS 服务")
        }
        subscribe(NikonProtocol.notifications, false)
        subscribe(NikonProtocol.authentication, true)
        if (has(NikonProtocol.remote)) subscribe(NikonProtocol.remote, true)
    }

    fun has(uuid: UUID): Boolean = find(uuid) != null

    suspend fun authenticate(nonce: ByteArray, deviceId: ByteArray) {
        val stage1 = NikonProtocol.stage1(nonce, deviceId)
        write(NikonProtocol.authentication, stage1)
        val stage2 = await(10_000, "等待相机认证第 2 阶段超时") { authentication.receive() }
        val stage3 = NikonProtocol.stage3(stage1, stage2)
            ?: throw CameraException("相机的 LSS 认证响应无效")
        write(NikonProtocol.authentication, stage3)
        val stage4 = await(10_000, "等待相机认证第 4 阶段超时") { authentication.receive() }
        if (!NikonProtocol.isStage(stage4, 4)) throw CameraException("相机未完成 LSS 认证")
    }

    suspend fun waitForRegistration() {
        // Some bodies send the 01 00 registration indication after Stage 4.
        withTimeoutOrNull(2_500) { registration.receive() }
    }

    suspend fun read(uuid: UUID): ByteArray {
        val connection = requireConnection()
        val characteristic = requireCharacteristic(uuid)
        return operation(Operation.READ, uuid, "读取 ${shortName(uuid)}") {
            connection.readCharacteristic(characteristic)
        }
    }

    @Suppress("DEPRECATION")
    suspend fun write(uuid: UUID, value: ByteArray) {
        val connection = requireConnection()
        val characteristic = requireCharacteristic(uuid)
        if (value.size > 20 && !mtuRequested) {
            operation(Operation.MTU, null, "协商蓝牙 MTU", allowRejected = true) { connection.requestMtu(247) }
            mtuRequested = true
        }
        operation(Operation.WRITE, uuid, "写入 ${shortName(uuid)}") {
            val writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            if (Build.VERSION.SDK_INT >= 33) {
                connection.writeCharacteristic(characteristic, value, writeType) == BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.writeType = writeType
                characteristic.value = value
                connection.writeCharacteristic(characteristic)
            }
        }
    }

    suspend fun remoteRequest(frame: ByteArray): ByteArray {
        while (control.tryReceive().isSuccess) Unit
        write(NikonProtocol.remote, frame)
        val opcode = frame[2]
        return await(5_000, "等待相机遥控应答超时（${opcode.toString(16)}）") {
            var reply = control.receive()
            var result = NikonProtocol.remoteResult(reply, opcode)
            while (result == null) {
                reply = control.receive()
                result = NikonProtocol.remoteResult(reply, opcode)
            }
            if (result != 1) throw CameraException("相机拒绝了遥控指令（$result）")
            reply
        }
    }

    fun close(cause: CameraException = CameraException("蓝牙连接已关闭")) {
        val connection = gatt
        gatt = null
        connected.completeExceptionally(cause)
        pending?.completion?.completeExceptionally(cause)
        authentication.close(cause)
        registration.close(cause)
        control.close(cause)
        runCatching { connection?.disconnect() }
        runCatching { connection?.close() }
    }

    @Suppress("DEPRECATION")
    private suspend fun subscribe(uuid: UUID, indicate: Boolean) {
        val connection = requireConnection()
        val characteristic = requireCharacteristic(uuid)
        val descriptor = characteristic.getDescriptor(NikonProtocol.cccd)
            ?: throw CameraException("相机缺少 ${shortName(uuid)} 的订阅描述符")
        if (!connection.setCharacteristicNotification(characteristic, true)) {
            throw CameraException("无法订阅 ${shortName(uuid)}")
        }
        val value = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        operation(Operation.DESCRIPTOR, uuid, "订阅 ${shortName(uuid)}") {
            if (Build.VERSION.SDK_INT >= 33) {
                connection.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } else {
                descriptor.value = value
                connection.writeDescriptor(descriptor)
            }
        }
    }

    private suspend fun operation(
        kind: Operation,
        uuid: UUID?,
        label: String,
        allowRejected: Boolean = false,
        start: () -> Boolean,
    ): ByteArray {
        check(pending == null)
        val request = Pending(kind, uuid)
        pending = request
        try {
            if (!start()) {
                if (allowRejected) return byteArrayOf()
                throw CameraException("$label 失败，Android 未接受操作")
            }
            return withTimeoutOrNull(8_000) { request.completion.await() } ?: run {
                val failure = CameraException("$label 超时，请重新连接")
                close(failure)
                throw failure
            }
        } finally {
            pending = null
        }
    }

    private fun complete(kind: Operation, uuid: UUID?, status: Int, value: ByteArray = byteArrayOf()) {
        val request = pending ?: return
        if (request.operation != kind || request.uuid != uuid) return
        if (status == BluetoothGatt.GATT_SUCCESS) request.completion.complete(value)
        else request.completion.completeExceptionally(CameraException("蓝牙操作失败（${uuid?.let(::shortName) ?: kind} · GATT $status）"))
    }

    private fun receive(uuid: UUID, value: ByteArray) {
        when (uuid) {
            NikonProtocol.authentication -> authentication.trySend(value)
            NikonProtocol.remote -> control.trySend(value)
            NikonProtocol.notifications -> if (value.contentEquals(byteArrayOf(1, 0))) registration.trySend(Unit)
        }
    }

    private fun dispatch(connection: BluetoothGatt, action: () -> Unit) {
        mainHandler.post { if (gatt === connection) action() }
    }

    private fun requireConnection(): BluetoothGatt = gatt ?: throw CameraException("相机未连接")

    private fun find(uuid: UUID): BluetoothGattCharacteristic? =
        gatt?.getService(NikonProtocol.service)?.getCharacteristic(uuid)

    private fun requireCharacteristic(uuid: UUID): BluetoothGattCharacteristic =
        find(uuid) ?: throw CameraException("相机不支持 ${shortName(uuid)}")

    private fun shortName(uuid: UUID): String = uuid.toString().substring(4, 8)

    private suspend fun <T : Any> await(timeout: Long, message: String, task: suspend () -> T): T =
        withTimeoutOrNull(timeout) { task() } ?: throw CameraException(message)
}
