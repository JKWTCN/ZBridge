package com.icloudwar.zbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.Executors
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class UsbAfService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var deviceId: Int? = null
    private var latestStartId = 0

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                ?: return
            if (device.deviceId == deviceId) stopRecognition("相机 USB 已断开。", error = true)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(this, detachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_START -> if (job == null) startRecognition(intent)
            ACTION_STOP -> if (job != null) stopRecognition("正在结束 USB 识别…") else stopSelfResult(startId)
            else -> if (job == null) stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private fun startRecognition(intent: Intent) {
        job = scope.launch(start = CoroutineStart.LAZY) {
            var wakeLock: PowerManager.WakeLock? = null
            try {
                val requested = checkNotNull(IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java))
                val manager = getSystemService(UsbManager::class.java)
                val device = manager.deviceList[requested.deviceName]?.takeIf {
                    it.deviceId == requested.deviceId && UsbCameraTransport.matches(it)
                } ?: error("相机 USB 已断开。")
                check(manager.hasPermission(device)) { "未获 USB 访问授权，请重试。" }
                startForeground(NOTIFICATION_ID, notification())
                deviceId = device.deviceId

                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:UsbAf")
                wakeLock.acquire()
                Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
                    withContext(worker) {
                        BirdDetector(assets).use { detector -> recognize(manager, device, detector) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ui.update {
                    if (it.phase == UsbAfPhase.STOPPING) it
                    else it.copy(error = true, message = error.message ?: "USB 识别失败")
                }
            } finally {
                wakeLock?.takeIf { it.isHeld }?.release()
                job = null
                deviceId = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(latestStartId)
                ui.update { it.copy(phase = UsbAfPhase.IDLE, preview = null,
                    message = if (it.error) it.message else "USB 识别已停止。") }
            }
        }
        job?.start()
    }

    private fun stopRecognition(message: String, error: Boolean = false) {
        if (job?.isActive != true) return
        ui.update { it.copy(phase = UsbAfPhase.STOPPING, preview = null, error = error, message = message) }
        job?.cancel()
    }

    private suspend fun recognize(manager: UsbManager, device: UsbDevice, detector: BirdDetector) {
        val context = currentCoroutineContext()
        UsbPtpSession(UsbCameraTransport.open(manager, device)).use { session ->
            session.open()
            var pending = intArrayOf()
            val timings = UsbAfTimingHistory()
            var publishedAt = 0L
            var waitingAt = SystemClock.elapsedRealtime()
            while (true) {
                context.ensureActive()
                val requestedAt = SystemClock.elapsedRealtime()
                val frame = session.exchange(pending)
                val receivedAt = SystemClock.elapsedRealtime()
                context.ensureActive()
                timings.recordExchange(frame, receivedAt - requestedAt)
                if (frame.tick == 0L) {
                    pending = intArrayOf()
                    if (receivedAt - publishedAt >= 150) {
                        publishedAt = receivedAt
                        val waiting = receivedAt - waitingAt > 500
                        val snapshot = timings.summarize()
                        publish { it.copy(phase = UsbAfPhase.RUNNING,
                            preview = if (waiting) null else it.preview, timings = snapshot,
                            message = "等待相机取景，请保持照片 AF-S／AF-C 和外接 AF 区域。") }
                    }
                    delay(25)
                    continue
                }
                val before = SystemClock.elapsedRealtime()
                waitingAt = receivedAt
                val target = detector.detect(frame)
                val box = target?.box
                val duration = SystemClock.elapsedRealtime() - before
                timings.recordInference(duration)
                // Avoid returning a result already known to exceed the camera's 500 ms limit.
                pending = if (frame.ageMs + duration <= 500) UsbAfProtocol.result(frame.tick, box) else intArrayOf()
                if (receivedAt - publishedAt >= 150) {
                    publishedAt = receivedAt
                    val preview = if (ui.subscriptionCount.value > 0)
                        UsbAfPreview(frame.pixels, frame.region, frame.area, box) else null
                    val snapshot = timings.summarize()
                    publish { it.copy(phase = UsbAfPhase.RUNNING, error = false, preview = preview,
                        focus = frame.focus, area = frame.area, timings = snapshot,
                        message = when {
                            pending.isEmpty() -> "手机识别用时较长，已跳过这张过期画面。"
                            target != null -> "已识别到${target.part.label}。按相机 AF-ON 对焦。"
                            else -> "正在识别，暂未找到区域内的鸟。"
                        }) }
                }
            }
        }
    }

    private fun publish(update: (UsbAfUiState) -> UsbAfUiState) {
        ui.update { if (it.phase == UsbAfPhase.STOPPING) it else update(it) }
    }

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(NOTIFICATION_CHANNEL, "USB 外接识别", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, UsbAfService::class.java)
            .setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("USB 外接识别运行中")
            .setContentText("手机锁屏后仍会继续识别。")
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止识别", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        unregisterReceiver(detachReceiver)
        super.onDestroy()
    }

    companion object {
        private const val ACTION_START = "com.icloudwar.zbridge.action.START_USB_AF"
        private const val ACTION_STOP = "com.icloudwar.zbridge.action.STOP_USB_AF"
        private const val NOTIFICATION_CHANNEL = "usb_af"
        private const val NOTIFICATION_ID = 1

        val ui = MutableStateFlow(UsbAfUiState())
        val state = ui.asStateFlow()

        fun start(context: Context, device: UsbDevice) {
            if (ui.value.phase != UsbAfPhase.IDLE && ui.value.phase != UsbAfPhase.PERMISSION) return
            ui.value = UsbAfUiState(phase = UsbAfPhase.CONNECTING, message = "正在连接 USB 相机…")
            ContextCompat.startForegroundService(context, Intent(context, UsbAfService::class.java)
                .setAction(ACTION_START).putExtra(UsbManager.EXTRA_DEVICE, device))
        }

        fun requestStop(context: Context) {
            context.startService(Intent(context, UsbAfService::class.java).setAction(ACTION_STOP))
        }
    }
}
