package com.icloudwar.zbridge

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

internal enum class UsbAfPhase { IDLE, PERMISSION, CONNECTING, RUNNING, STOPPING }

internal data class UsbAfPreview(val image: Bitmap, val region: AfRegion, val area: Int?, val box: AfBox?)

internal data class UsbAfUiState(
    val phase: UsbAfPhase = UsbAfPhase.IDLE,
    val message: String = "用 OTG 数据线连接相机，在相机上选择 AF（外接）。",
    val error: Boolean = false,
    val preview: UsbAfPreview? = null,
    val focus: Int? = null,
    val area: Int? = null,
    val frames: Int = 0,
    val inferenceMs: Long = 0,
)

internal class UsbAfViewModel(private val app: Application) : AndroidViewModel(app) {
    private val manager = app.getSystemService(UsbManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ui = MutableStateFlow(UsbAfUiState())
    val state = ui.asStateFlow()
    private val stopRequested = AtomicBoolean()
    private var job: Job? = null
    @Volatile private var transport: UsbCameraTransport? = null
    @Volatile private var deviceId: Int? = null
    private val permissions = UsbPermissionFlow()
    private var permissionIntent: PendingIntent? = null
    private var permissionWatch: Job? = null
    private var foreground = false
    private val permissionAction = "${app.packageName}.USB_AF_PERMISSION"
    private val permissionTokenExtra = "${app.packageName}.USB_AF_PERMISSION_TOKEN"

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                permissionAction -> {
                    val request = permissions.pending ?: return
                    // Immutable PendingIntents keep our original token even when
                    // the system's fill-in EXTRA_DEVICE/GRANTED extras are absent.
                    if (intent.getStringExtra(permissionTokenExtra) != request.token) return
                    checkPermission(request, request.token)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        ?: return
                    if (deviceId == device.deviceId) {
                        stopRequested.set(true)
                        transport?.close()
                        ui.update { it.copy(preview = null, error = true, message = "相机 USB 已断开。") }
                    }
                    if (permissions.pending?.deviceId == device.deviceId) {
                        clearPermission()
                        ui.update { it.copy(phase = UsbAfPhase.IDLE, error = true, message = "相机 USB 已断开。") }
                    }
                }
            }
        }
    }

    init {
        ContextCompat.registerReceiver(app, receiver, IntentFilter(permissionAction).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun onForeground() {
        foreground = true
        permissions.pending?.let { checkPermission(it) }
    }

    fun onBackground() {
        foreground = false
        // The system permission dialog may stop the Activity. Preserve that
        // request; an actual recognition session still stops in the background.
        if (job?.isActive == true) stop()
    }

    fun connect() {
        if (job?.isActive == true || permissions.pending != null) return
        try {
            val usb = checkNotNull(manager) { "手机不支持 USB Host" }
            val devices = usb.deviceList.values.filter(UsbCameraTransport::matches)
            check(devices.isNotEmpty()) { "未找到 Z 7II，请检查 OTG、数据线和相机 MTP/PTP 设置。" }
            check(devices.size == 1) { "请只连接一台 Z 7II 后重试。" }
            val device = devices.single()
            if (usb.hasPermission(device)) start(device) else {
                val request = permissions.begin(device.deviceId, device.deviceName)
                ui.update { it.copy(phase = UsbAfPhase.PERMISSION, error = false, message = "请允许 ZBridge 访问 USB 相机。") }
                val intent = PendingIntent.getBroadcast(app, device.deviceId,
                    Intent(permissionAction).setPackage(app.packageName).putExtra(permissionTokenExtra, request.token),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
                permissionIntent = intent
                usb.requestPermission(device, intent)
                // Also reconcile the real grant if a phone drops the callback.
                permissionWatch = scope.launch {
                    while (permissions.pending == request) {
                        delay(250)
                        if (foreground) checkPermission(request)
                    }
                }
            }
        } catch (error: Exception) {
            clearPermission()
            ui.update { it.copy(phase = UsbAfPhase.IDLE, error = true, message = error.message ?: "USB 连接失败") }
        }
    }

    fun stop() {
        clearPermission()
        if (job?.isActive == true) {
            stopRequested.set(true)
            ui.update { it.copy(phase = UsbAfPhase.STOPPING, preview = null, message = "正在结束 USB 识别…") }
        } else if (ui.value.phase == UsbAfPhase.PERMISSION) {
            ui.update { it.copy(phase = UsbAfPhase.IDLE, message = "USB 识别已取消。") }
        }
    }

    private fun clearPermission() {
        permissions.cancel()
        permissionWatch?.cancel()
        permissionWatch = null
        permissionIntent?.cancel()
        permissionIntent = null
    }

    private fun checkPermission(request: UsbPermissionFlow.Request, callbackToken: String? = null) {
        if (permissions.pending != request) return
        try {
            val device = manager?.deviceList?.get(request.deviceName)?.takeIf {
                it.deviceId == request.deviceId && UsbCameraTransport.matches(it)
            }
            val result = permissions.check(request, device != null,
                device != null && manager?.hasPermission(device) == true, foreground, callbackToken)
            when (result) {
                UsbPermissionFlow.Result.START -> {
                    clearPermission()
                    start(checkNotNull(device))
                }
                UsbPermissionFlow.Result.DENIED, UsbPermissionFlow.Result.DETACHED -> {
                    clearPermission()
                    ui.update { it.copy(phase = UsbAfPhase.IDLE, error = true,
                        message = if (result == UsbPermissionFlow.Result.DENIED) "未获 USB 访问授权，请重试。" else "相机 USB 已断开。") }
                }
                UsbPermissionFlow.Result.WAIT, UsbPermissionFlow.Result.IGNORE -> Unit
            }
        } catch (error: Exception) {
            clearPermission()
            ui.update { it.copy(phase = UsbAfPhase.IDLE, error = true, message = error.message ?: "检查 USB 授权失败") }
        }
    }

    private fun start(device: UsbDevice) {
        if (!foreground || job?.isActive == true) return
        stopRequested.set(false)
        deviceId = device.deviceId
        ui.value = UsbAfUiState(phase = UsbAfPhase.CONNECTING, message = "正在连接 USB 相机…")
        job = scope.launch(Dispatchers.IO) {
            try {
                val link = UsbCameraTransport.open(checkNotNull(manager), device)
                transport = link
                UsbPtpSession(link).use { session ->
                    session.open()
                    var pending = intArrayOf()
                    var previewAt = 0L
                    var frames = 0
                    var waitingAt = SystemClock.elapsedRealtime()
                    while (isActive && !stopRequested.get()) {
                        val frame = session.exchange(pending)
                        if (stopRequested.get()) break
                        if (frame.tick == 0L) {
                            pending = intArrayOf()
                            val waiting = SystemClock.elapsedRealtime() - waitingAt > 500
                            ui.update { it.copy(phase = UsbAfPhase.RUNNING,
                                preview = if (waiting) null else it.preview,
                                message = "等待相机取景，请保持照片 AF-S／AF-C 和外接 AF 区域。") }
                            delay(25)
                            continue
                        }
                        val before = SystemClock.elapsedRealtime()
                        waitingAt = before
                        val box = BirdDetector.detect(frame)
                        val duration = SystemClock.elapsedRealtime() - before
                        // Avoid returning a result already known to exceed the camera's 500 ms limit.
                        pending = if (frame.ageMs + duration <= 500) UsbAfProtocol.result(frame.tick, box) else intArrayOf()
                        frames++
                        if (!stopRequested.get() && before - previewAt >= 150) {
                            previewAt = before
                            val pixels = IntArray(UsbAfProtocol.PIXELS) { index ->
                                val gray = frame.pixels[index].toInt() and 255
                                0xff000000.toInt() or (gray shl 16) or (gray shl 8) or gray
                            }
                            val image = Bitmap.createBitmap(pixels, UsbAfProtocol.WIDTH, UsbAfProtocol.HEIGHT, Bitmap.Config.ARGB_8888)
                            ui.update { it.copy(phase = UsbAfPhase.RUNNING, error = false,
                                preview = UsbAfPreview(image, frame.region, frame.area, box), focus = frame.focus,
                                area = frame.area, frames = frames, inferenceMs = duration,
                                message = when {
                                    pending.isEmpty() -> "手机识别用时较长，已跳过这张过期画面。"
                                    box != null -> "已识别到鸟。按相机 AF-ON 对焦。"
                                    else -> "正在识别，暂未找到区域内的鸟。"
                                }) }
                        }
                    }
                }
                ui.update { it.copy(message = "USB 识别已停止。", error = false) }
            } catch (error: Exception) {
                if (!stopRequested.get()) ui.update { it.copy(error = true, message = error.message ?: "USB 识别失败") }
            } finally {
                transport?.close()
                transport = null
                deviceId = null
                ui.update { it.copy(phase = UsbAfPhase.IDLE, preview = null,
                    message = if (stopRequested.get() && !it.error) "USB 识别已停止。" else it.message) }
            }
        }
    }

    override fun onCleared() {
        clearPermission()
        stopRequested.set(true)
        transport?.close()
        scope.cancel()
        app.unregisterReceiver(receiver)
    }
}
