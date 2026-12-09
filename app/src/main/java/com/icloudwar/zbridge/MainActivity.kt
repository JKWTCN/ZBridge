package com.icloudwar.zbridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.flowWithLifecycle
import com.icloudwar.zbridge.ui.theme.ZBridgeTheme

class MainActivity : ComponentActivity() {
    private val model by lazy { ViewModelProvider(this)[CameraViewModel::class.java] }
    private val usbModel by lazy { ViewModelProvider(this)[UsbAfViewModel::class.java] }
    private var pendingBluetoothAction: (() -> Unit)? = null

    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (cameraBluetoothPermissions().all(::granted)) {
            enableBluetoothIfNeeded()
        } else {
            pendingBluetoothAction = null
            model.report("需要蓝牙扫描和连接权限才能使用相机。", true)
        }
    }

    private val bluetoothEnable = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (cameraBluetoothPermissions().all(::granted) && model.bluetoothEnabled()) {
            continueBluetoothAction()
        } else {
            pendingBluetoothAction = null
            model.report("请打开手机蓝牙后重试。", true)
        }
    }

    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasLocation()) model.syncLocation()
        else model.report("请授权手机定位，才能把坐标写入相机。", true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by model.state.collectAsState()
            val usbUpdates = remember { usbModel.state.flowWithLifecycle(lifecycle) }
            val usb by usbUpdates.collectAsState(usbModel.state.value)
            ZBridgeTheme(dynamicColor = false) {
                CameraScreen(
                    state = state,
                    scan = { withBluetooth(model::scan) },
                    stopScan = model::stopScan,
                    pair = { camera -> withBluetooth { model.pair(camera) } },
                    reconnect = { withBluetooth(model::reconnect) },
                    disconnect = model::disconnect,
                    focus = model::focus,
                    shoot = model::takePhoto,
                    syncTime = model::syncTime,
                    syncLocation = ::requestLocation,
                    usb = usb,
                    startUsb = usbModel::connect,
                    stopUsb = usbModel::stop,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        usbModel.onForeground()
        model.onForeground()
    }

    override fun onStop() {
        model.onBackground()
        usbModel.onBackground()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        usbModel.onForeground()
    }

    private fun withBluetooth(action: () -> Unit) {
        pendingBluetoothAction = action
        if (cameraBluetoothPermissions().all(::granted)) enableBluetoothIfNeeded()
        else bluetoothPermission.launch(cameraBluetoothPermissions())
    }

    @SuppressLint("MissingPermission")
    private fun enableBluetoothIfNeeded() {
        if (model.bluetoothEnabled()) {
            continueBluetoothAction()
        } else {
            try {
                bluetoothEnable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: ActivityNotFoundException) {
                pendingBluetoothAction = null
                model.report("请在系统设置中开启蓝牙。", true)
            }
        }
    }

    private fun continueBluetoothAction() {
        val action = pendingBluetoothAction
        pendingBluetoothAction = null
        action?.invoke()
    }

    private fun requestLocation() {
        if (hasLocation()) model.syncLocation()
        else locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun hasLocation() = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
        granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}

@Composable
private fun CameraScreen(
    state: CameraUiState,
    scan: () -> Unit,
    stopScan: () -> Unit,
    pair: (NearbyCamera) -> Unit,
    reconnect: () -> Unit,
    disconnect: () -> Unit,
    focus: () -> Unit,
    shoot: () -> Unit,
    syncTime: () -> Unit,
    syncLocation: () -> Unit,
    usb: UsbAfUiState,
    startUsb: () -> Unit,
    stopUsb: () -> Unit,
) {
    val connected = state.phase == CameraPhase.READY
    val scanning = state.phase == CameraPhase.SCANNING
    val connecting = state.phase in setOf(CameraPhase.CONNECTING, CameraPhase.AUTHENTICATING, CameraPhase.BONDING)
    val colors = MaterialTheme.colorScheme

    Scaffold { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("ZBridge", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                    Text("尼康相机遥控", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }

                UsbAfCard(usb, startUsb, stopUsb)

                Card(colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerHigh)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.size(8.dp).background(
                                if (connected || scanning || connecting) colors.primary else colors.outline, CircleShape,
                            ))
                            Text(phaseLabel(state.phase), style = MaterialTheme.typography.labelLarge,
                                color = if (connected) colors.primary else colors.onSurfaceVariant)
                        }

                        state.activeName?.let { name ->
                            Text(name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                        }
                        state.battery?.let { Text("相机电量 $it%", color = colors.onSurfaceVariant) }

                        if (scanning || connecting) LinearProgressIndicator(Modifier.fillMaxWidth())

                        if (connected || connecting) {
                            OutlinedButton(onClick = disconnect, enabled = !connected || !state.busy,
                                modifier = Modifier.fillMaxWidth()) {
                                Text(if (connected) "断开连接" else "取消")
                            }
                        } else {
                            if (state.saved == null && !scanning) {
                                Text("在相机上打开「连接至智能设备 → 配对（蓝牙）→ 开始配对」。",
                                    color = colors.onSurfaceVariant)
                            }
                            val saved = state.saved
                            if (saved != null) {
                                Text(saved.name, style = MaterialTheme.typography.titleLarge)
                                Button(onClick = reconnect, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                                    Text("连接已配对相机")
                                }
                            }
                            if (scanning) {
                                OutlinedButton(onClick = stopScan, modifier = Modifier.fillMaxWidth()) { Text("停止扫描") }
                            } else if (saved != null) {
                                OutlinedButton(onClick = scan, modifier = Modifier.fillMaxWidth()) { Text("扫描相机") }
                            } else {
                                Button(onClick = scan, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                                    Text("扫描相机")
                                }
                            }
                        }
                    }
                }

                if (state.message != null) {
                    Text(state.message, style = MaterialTheme.typography.bodyMedium,
                        color = if (state.error) colors.error else colors.primary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }

                if (!connected && !connecting && state.nearby.isNotEmpty()) {
                    NearbyCameras(state.nearby, state.saved, pair)
                }

                if (connected) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("遥控拍摄", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        if (!state.remote) Text("此相机没有提供蓝牙遥控特征。", color = colors.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(onClick = focus, enabled = state.remote && !state.busy,
                                modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("半按对焦") }
                            Button(onClick = shoot, enabled = state.remote && !state.busy,
                                modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text("拍摄") }
                        }
                    }
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("同步到相机", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(onClick = syncTime, enabled = state.time && !state.busy,
                                modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text("同步时间") }
                            OutlinedButton(onClick = syncLocation, enabled = state.location && !state.busy,
                                modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text("同步定位") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NearbyCameras(cameras: List<NearbyCamera>, saved: SavedCamera?, pair: (NearbyCamera) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("附近的相机", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        cameras.forEach { camera ->
            val known = camera.address == saved?.address
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(camera.name, style = MaterialTheme.typography.titleMedium)
                        Text("${camera.address}  ·  ${camera.rssi} dBm", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { pair(camera) }) {
                        Text(if (known) "重新配对" else "配对")
                    }
                }
            }
        }
    }
}

private fun phaseLabel(phase: CameraPhase): String = when (phase) {
    CameraPhase.IDLE -> "相机未连接"
    CameraPhase.SCANNING -> "正在扫描相机"
    CameraPhase.CONNECTING -> "正在连接相机"
    CameraPhase.AUTHENTICATING -> "正在进行相机认证"
    CameraPhase.BONDING -> "等待蓝牙配对"
    CameraPhase.READY -> "蓝牙已连接"
}
