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
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    private val ui = UsbAfService.ui
    val state = UsbAfService.state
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
    }

    fun connect() {
        if (!foreground || ui.value.phase != UsbAfPhase.IDLE) return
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
        when (ui.value.phase) {
            UsbAfPhase.PERMISSION -> cancelPermission()
            UsbAfPhase.CONNECTING, UsbAfPhase.RUNNING -> UsbAfService.requestStop(app)
            UsbAfPhase.IDLE, UsbAfPhase.STOPPING -> Unit
        }
    }

    private fun cancelPermission() {
        if (permissions.pending == null) return
        clearPermission()
        ui.update { it.copy(phase = UsbAfPhase.IDLE, message = "USB 识别已取消。") }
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
        if (foreground) UsbAfService.start(app, device)
    }

    override fun onCleared() {
        cancelPermission()
        scope.cancel()
        app.unregisterReceiver(receiver)
    }
}
