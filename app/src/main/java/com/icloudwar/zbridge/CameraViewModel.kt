package com.icloudwar.zbridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Base64
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.Calendar
import kotlin.coroutines.resume

internal enum class CameraPhase { IDLE, SCANNING, CONNECTING, AUTHENTICATING, BONDING, READY }

internal data class NearbyCamera(val name: String, val address: String, val rssi: Int)
internal data class SavedCamera(val name: String, val address: String)

internal fun cameraBluetoothPermissions() = if (Build.VERSION.SDK_INT >= 31) {
    arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
} else {
    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
}


internal data class CameraUiState(
    val phase: CameraPhase = CameraPhase.IDLE,
    val nearby: List<NearbyCamera> = emptyList(),
    val saved: SavedCamera? = null,
    val activeName: String? = null,
    val battery: Int? = null,
    val remote: Boolean = false,
    val time: Boolean = false,
    val location: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
    val error: Boolean = false,
)

@SuppressLint("MissingPermission")
internal class CameraViewModel(private val app: Application) : AndroidViewModel(app) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bluetooth = app.getSystemService(BluetoothManager::class.java)
    private val preferences = app.getSharedPreferences("nikon_camera", Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val deviceId by lazy { loadIdentity() }
    private val clientName by lazy {
        "Android_ZBridge_" + deviceId.take(4).joinToString("") { "%02X".format(it.toInt() and 0xff) }
    }
    private val ui = MutableStateFlow(CameraUiState(saved = loadCamera()))
    val state = ui.asStateFlow()

    private var scanJob: Job? = null
    private val scannedDevices = mutableMapOf<String, BluetoothDevice>()
    private var work: Job? = null
    private var link: NikonGatt? = null
    private var foreground = false
    private var autoReconnectJob: Job? = null
    private var autoConnecting = false

    fun bluetoothEnabled(): Boolean = bluetooth?.adapter?.isEnabled == true

    fun onForeground() {
        foreground = true
        startAutoReconnect()
    }

    fun onBackground() {
        foreground = false
        stopAutoReconnect()
    }

    fun scan() {
        if (work?.isActive == true || link != null || scanJob?.isActive == true) return
        val automatic = stopAutoReconnect()
        scannedDevices.clear()
        ui.update { it.copy(phase = CameraPhase.SCANNING, nearby = emptyList(), message = null, error = false) }
        scanJob = scope.launch {
            try {
                automatic?.join()
                withTimeoutOrNull(15_000) {
                    advertisements().collect { result ->
                        scannedDevices[result.device.address] = result.device
                        val camera = NearbyCamera(scanName(result), result.device.address, result.rssi)
                        ui.update { current ->
                            current.copy(nearby = (current.nearby.filterNot { it.address == camera.address } + camera)
                                .sortedByDescending { it.rssi })
                        }
                    }
                }
                if (ui.value.nearby.isEmpty()) report("没找到相机。请在相机上选择「开始配对」，然后重新扫描。")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e)
            } finally {
                if (scanJob == coroutineContext[Job]) {
                    scanJob = null
                    ui.update { it.copy(phase = CameraPhase.IDLE) }
                }
            }
        }
    }

    fun stopScan() {
        val oldScan = scanJob ?: return
        scanJob = null
        oldScan.cancel()
        ui.update { it.copy(phase = CameraPhase.IDLE) }
    }

    fun pair(camera: NearbyCamera) {
        if (link != null || work?.isActive == true) return
        val automatic = stopAutoReconnect()
        val scanning = scanJob
        stopScan()
        startWork(closeOnFailure = true) {
            automatic?.join()
            scanning?.join()
            if (adapter().bondedDevices.any { isBondedCamera(it, setOf(camera.name)) }) {
                throw CameraException("手机仍保存着这台相机的配对记录。重新配对前，请在系统蓝牙设置中取消该相机配对，并在相机上重新开始配对。")
            }
            val device = scannedDevices[camera.address] ?: throw CameraException("请重新扫描相机后配对")
            val active = connect(device, camera.name)
            active.waitForRegistration()
            active.write(NikonProtocol.clientName, clientName.toByteArray(Charsets.US_ASCII).copyOf(32))
            val name = try {
                active.read(NikonProtocol.serverName).toString(Charsets.UTF_8)
                    .substringBefore('\u0000').trim().ifEmpty { camera.name }
            } catch (e: CameraException) {
                if (active.isOpen && active.has(NikonProtocol.serverName)) throw e
                camera.name
            }

            setPhase(CameraPhase.BONDING, name)
            // BLE authentication and classic Bluetooth bonding are separate stages.
            closeLink()
            delay(1_500)
            ensureBond(setOf(camera.name, name))
            val registered = SavedCamera(name, camera.address)
            saveCamera(registered)
            startAutoReconnect()

            val readyLink = reconnectTo(registered)
            publishReady(readyLink, name)
            report("配对完成")
        }
    }

    fun reconnect() {
        val saved = ui.value.saved ?: return
        if (link != null || work?.isActive == true) return
        val automatic = stopAutoReconnect()
        val scanning = scanJob
        stopScan()
        startWork(closeOnFailure = true) {
            automatic?.join()
            scanning?.join()
            if (adapter().bondedDevices.none { isBondedCamera(it, setOf(saved.name)) }) {
                setPhase(CameraPhase.BONDING, saved.name)
                ensureBond(setOf(saved.name))
            }
            val active = reconnectTo(saved)
            publishReady(active, saved.name)
            report("已重新连接")
        }
        startAutoReconnect()
    }

    fun disconnect() {
        stopAutoReconnect()
        clearConnection()
    }

    private fun clearConnection() {
        stopScan()
        val oldWork = work
        work = null
        oldWork?.cancel()
        closeLink()
        resetConnection()
    }

    fun focus() = tapRemote(2, "对焦指令已完成")

    fun takePhoto() = tapRemote(3, "相机已接受快门指令")

    fun syncTime() = withCamera {
        it.write(NikonProtocol.time, NikonProtocol.timePayload(Calendar.getInstance()))
        report("时间已发送到相机")
    }

    fun syncLocation() = withCamera { active ->
        report("正在获取手机定位…")
        val fix = currentLocation()
        val payload = NikonProtocol.locationPayload(
            fix.latitude,
            fix.longitude,
            fix.altitude.takeIf { fix.hasAltitude() },
            fix.extras?.let { if (it.containsKey("satellites")) it.getInt("satellites") else null },
            fix.time,
        )
        active.write(NikonProtocol.location, payload)
        report("定位已发送到相机")
    }

    fun report(message: String, error: Boolean = false) {
        ui.update { it.copy(message = message, error = error) }
    }

    private suspend fun connect(device: BluetoothDevice, name: String): NikonGatt {
        setPhase(CameraPhase.CONNECTING, name)
        val active = NikonGatt { lost, status ->
            if (link === lost && ui.value.phase == CameraPhase.READY) {
                clearConnection()
                report("相机连接断开（GATT $status）", true)
            }
        }
        link = active
        active.open(app, device)
        setPhase(CameraPhase.AUTHENTICATING, name)
        active.authenticate(ByteArray(8).also(random::nextBytes), deviceId)
        return active
    }

    private suspend fun reconnectTo(saved: SavedCamera): NikonGatt {
        setPhase(CameraPhase.CONNECTING, saved.name)
        val device = findSavedDevice(saved)
            ?: throw CameraException("未扫描到已登记的相机。请确认相机蓝牙已开启；若相机已重新开始配对，请扫描后重新配对。")
        return connectSaved(saved, device)
    }

    private suspend fun findSavedDevice(saved: SavedCamera): BluetoothDevice? {
        val prefix = deviceId.copyOf(4)
        return withTimeoutOrNull(5_000) {
            advertisements().first { result ->
                result.device.address == saved.address || (sameName(scanName(result), saved.name) &&
                    advertisesClient(result, prefix))
            }.device
        }
    }

    private suspend fun connectSaved(saved: SavedCamera, device: BluetoothDevice): NikonGatt {
        val active = connect(device, saved.name)
        if (device.address != saved.address) saveCamera(saved.copy(address = device.address))
        return active
    }

    private fun startAutoReconnect() {
        if (!foreground || autoReconnectJob != null || ui.value.saved == null) return
        autoReconnectJob = scope.launch {
            while (true) {
                ui.first { it.phase == CameraPhase.IDLE && !it.busy }
                val saved = ui.value.saved ?: return@launch
                try {
                    val permitted = cameraBluetoothPermissions().all {
                        ContextCompat.checkSelfPermission(app, it) == PackageManager.PERMISSION_GRANTED
                    }
                    if (permitted && bluetoothEnabled() &&
                        adapter().bondedDevices.any { isBondedCamera(it, setOf(saved.name)) }) {
                        val device = findSavedDevice(saved)
                        if (device != null) {
                            autoConnecting = true
                            val active = connectSaved(saved, device)
                            publishReady(active, saved.name)
                            report("已自动连接")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (autoConnecting) {
                        closeLink()
                        resetConnection()
                    }
                } finally {
                    autoConnecting = false
                }
                delay(10_000)
            }
        }
    }

    private fun stopAutoReconnect(): Job? {
        val job = autoReconnectJob ?: return null
        autoReconnectJob = null
        val wasConnecting = autoConnecting
        job.cancel()
        if (wasConnecting && ui.value.phase != CameraPhase.READY) {
            closeLink()
            resetConnection()
        }
        return job
    }

    private suspend fun publishReady(active: NikonGatt, name: String) {
        val level = if (active.has(NikonProtocol.battery)) {
            try {
                active.read(NikonProtocol.battery).firstOrNull()?.toInt()?.takeIf { it in 0..100 }
            } catch (e: CameraException) {
                if (!active.isOpen) throw e
                null
            }
        } else null
        ui.update {
            it.copy(phase = CameraPhase.READY, activeName = name, battery = level,
                remote = active.has(NikonProtocol.remote), time = active.has(NikonProtocol.time),
                location = active.has(NikonProtocol.location))
        }
    }

    private fun tapRemote(key: Byte, success: String) = withCamera { active ->
        active.remoteRequest(NikonProtocol.featureRequest())
        withRemoteReset(active, NikonProtocol.remoteMode(false)) {
            active.remoteRequest(NikonProtocol.remoteMode(true))
            withRemoteReset(active, NikonProtocol.keyEvent(key, false)) {
                active.remoteRequest(NikonProtocol.keyEvent(key, true))
                delay(160)
            }
        }
        report(success)
    }

    private suspend fun withRemoteReset(active: NikonGatt, reset: ByteArray, task: suspend () -> Unit) {
        var failure: Exception? = null
        try {
            task()
        } catch (e: Exception) {
            failure = e
            throw e
        } finally {
            if (active.isOpen) withContext(NonCancellable) {
                try {
                    active.remoteRequest(reset)
                } catch (e: Exception) {
                    val original = failure ?: throw e
                    original.addSuppressed(e)
                }
            }
        }
    }

    private fun withCamera(task: suspend (NikonGatt) -> Unit) {
        val active = link ?: return
        if (ui.value.phase == CameraPhase.READY) startWork { task(active) }
    }

    private fun startWork(closeOnFailure: Boolean = false, task: suspend () -> Unit) {
        if (work?.isActive == true) return
        ui.update { it.copy(busy = true, message = null, error = false) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (closeOnFailure || link?.isOpen != true) {
                    closeLink()
                    resetConnection()
                }
                reportError(e)
            } finally {
                if (work == coroutineContext[Job]) {
                    work = null
                    ui.update { it.copy(busy = false) }
                }
            }
        }
        work = job
        job.start()
    }

    private fun advertisements() = callbackFlow<ScanResult> {
        val scanner = adapter().bluetoothLeScanner ?: throw CameraException("请先打开手机蓝牙")
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { trySend(result) }
            override fun onScanFailed(errorCode: Int) { close(CameraException("蓝牙扫描失败（$errorCode）")) }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(NikonProtocol.service)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, callback)
        awaitClose { runCatching { scanner.stopScan(callback) } }
    }

    private fun isBondedCamera(device: BluetoothDevice, names: Set<String>): Boolean =
        isClassicCamera(device) &&
            device.bondState == BluetoothDevice.BOND_BONDED &&
            device.name?.let { candidate -> names.any { sameName(candidate, it) } } == true

    private suspend fun ensureBond(names: Set<String>) {
        val adapter = adapter()
        fun matches(device: BluetoothDevice): Boolean = isClassicCamera(device) &&
            device.name?.let { candidate -> names.any { sameName(candidate, it) } } == true

        if (adapter.bondedDevices.any { isBondedCamera(it, names) }) return
        val discovered = withTimeoutOrNull(25_000) {
            val filter = IntentFilter(BluetoothDevice.ACTION_FOUND).apply {
                addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            }
            broadcasts(filter, start = { adapter.startDiscovery() },
                stop = { adapter.cancelDiscovery() }).first(::matches)
        } ?: throw CameraException("未找到相机的经典蓝牙设备。请确认相机仍在配对页面。")

        report("请在手机和相机上核对并确认配对码。")
        val bonded = withTimeoutOrNull(60_000) {
            broadcasts(IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), start = {
                when (discovered.bondState) {
                    BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_BONDING -> true
                    else -> discovered.createBond()
                }
            }, initial = discovered).first {
                it.address == discovered.address && it.bondState != BluetoothDevice.BOND_BONDING
            }
        } ?: throw CameraException("等待确认配对超时")
        if (bonded.bondState != BluetoothDevice.BOND_BONDED) throw CameraException("相机配对未完成")
    }

    private fun isClassicCamera(device: BluetoothDevice): Boolean =
        device.type == BluetoothDevice.DEVICE_TYPE_CLASSIC ||
            (device.type == BluetoothDevice.DEVICE_TYPE_DUAL &&
                device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.IMAGING)

    private fun broadcasts(
        filter: IntentFilter,
        start: () -> Boolean,
        stop: () -> Unit = {},
        initial: BluetoothDevice? = null,
    ) = callbackFlow<BluetoothDevice> {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    ?.let { trySend(it) }
            }
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        try {
            if (!start()) throw CameraException("Android 未能启动相机配对")
            if (initial?.bondState == BluetoothDevice.BOND_BONDED) trySend(initial)
            awaitClose()
        } finally {
            app.unregisterReceiver(receiver)
            runCatching(stop)
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun currentLocation(): Location {
        val manager = app.getSystemService(LocationManager::class.java)
            ?: throw CameraException("这台手机没有可用的定位服务")
        if (!LocationManagerCompat.isLocationEnabled(manager)) throw CameraException("请先打开手机定位")
        val precise = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val providers = buildList {
            if (precise) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        for (provider in providers.filter(manager::isProviderEnabled)) {
            val fix = withTimeoutOrNull(15_000) {
                suspendCancellableCoroutine<Location?> { continuation ->
                    val signal = CancellationSignal()
                    continuation.invokeOnCancellation { signal.cancel() }
                    LocationManagerCompat.getCurrentLocation(manager, provider, signal, ContextCompat.getMainExecutor(app)) {
                        continuation.resume(it)
                    }
                }
            }
            if (fix != null) return fix
        }
        throw CameraException("未获取到定位，请在定位信号较好的地方重试")
    }

    private fun adapter() = bluetooth?.adapter ?: throw CameraException("这台手机没有可用的蓝牙适配器")

    private fun closeLink() {
        val old = link
        link = null
        old?.close()
    }

    private fun setPhase(phase: CameraPhase, name: String) {
        ui.update { it.copy(phase = phase, activeName = name) }
    }

    private fun resetConnection() {
        ui.update { CameraUiState(saved = it.saved, nearby = it.nearby) }
    }

    private fun reportError(e: Exception) = report(
        if (e is SecurityException) "蓝牙或定位权限不足，请在系统设置中授权。"
        else e.message ?: "相机操作失败，请重试。",
        true,
    )

    private fun loadIdentity(): ByteArray {
        val stored = preferences.getString("device_id", null)?.let {
            runCatching { Base64.decode(it, Base64.NO_WRAP) }.getOrNull()
        }
        if (stored?.size == 8) return stored
        val identity = ByteArray(8).also(random::nextBytes)
        identity[0] = 1
        if (!preferences.edit().putString("device_id", Base64.encodeToString(identity, Base64.NO_WRAP)).commit()) {
            throw CameraException("无法保存配对身份，请检查手机存储空间")
        }
        return identity
    }

    private fun loadCamera(): SavedCamera? {
        val address = preferences.getString("camera_address", null) ?: return null
        return SavedCamera(preferences.getString("camera_name", "Nikon") ?: "Nikon", address)
    }

    private fun saveCamera(camera: SavedCamera) {
        if (!preferences.edit().putString("camera_name", camera.name)
                .putString("camera_address", camera.address).commit()) {
            throw CameraException("相机已配对，但手机无法保存配对记录")
        }
        ui.update { it.copy(saved = camera) }
    }

    private fun scanName(result: ScanResult): String = result.scanRecord?.deviceName
        ?: result.device.name ?: "Nikon"

    private fun sameName(left: String, right: String): Boolean = left != "Nikon" &&
        left.filter(Char::isLetterOrDigit).equals(right.filter(Char::isLetterOrDigit), ignoreCase = true)

    private fun advertisesClient(result: ScanResult, prefix: ByteArray): Boolean {
        val data = result.scanRecord?.getManufacturerSpecificData(0x0399) ?: return false
        return data.size >= 4 && data.copyOf(4).contentEquals(prefix)
    }

    override fun onCleared() {
        scope.cancel()
        closeLink()
    }
}
