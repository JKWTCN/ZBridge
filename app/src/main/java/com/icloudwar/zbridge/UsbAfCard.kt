package com.icloudwar.zbridge

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun UsbAfCard(state: UsbAfUiState, start: () -> Unit, stop: () -> Unit) {
    val active = state.phase != UsbAfPhase.IDLE
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("USB 外接识别", style = MaterialTheme.typography.titleLarge)
            Text("手机识鸟 · 相机负责对焦", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(state.message, color = if (state.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            if (state.phase == UsbAfPhase.CONNECTING || state.phase == UsbAfPhase.STOPPING) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            state.timings.receive?.let { receive ->
                Text("最近 / 中位数 / P95（ms，最多 120 个样本）", style = MaterialTheme.typography.labelLarge)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TimingRow("USB 收帧", receive)
                    TimingRow("手机推理", state.timings.inference)
                    TimingRow("采样到交给 AF", state.timings.applied)
                }
            }
            state.preview?.let { source ->
                val focus = when (state.focus) { 1 -> "AF-S"; 2 -> "AF-C"; else -> "模式未知" }
                val area = when (state.area) { 4 -> "宽区域"; 6 -> "自动区域"; else -> "旧版协议" }
                Text("$focus · $area", style = MaterialTheme.typography.labelLarge)
                val rendered by produceState<Pair<UsbAfPreview, ImageBitmap>?>(null, source) {
                    val image = withContext(Dispatchers.Default) {
                        val pixels = IntArray(source.pixels.size) { index ->
                            val gray = source.pixels[index].toInt() and 255
                            0xff000000.toInt() or (gray shl 16) or (gray shl 8) or gray
                        }
                        Bitmap.createBitmap(pixels, UsbAfProtocol.WIDTH, UsbAfProtocol.HEIGHT,
                            Bitmap.Config.ARGB_8888).asImageBitmap()
                    }
                    value = source to image
                }
                val (preview, image) = rendered ?: return@let
                Box(Modifier.fillMaxWidth().aspectRatio(1.5f).clipToBounds()) {
                    Image(image, "相机灰度取景", Modifier.matchParentSize())
                    Canvas(Modifier.matchParentSize()) {
                        val scaleX = size.width / UsbAfProtocol.WIDTH
                        val scaleY = size.height / UsbAfProtocol.HEIGHT
                        if (preview.area == 4) {
                            val r = preview.region
                            drawRect(Color(0xffff5252), Offset(r.left * scaleX, r.top * scaleY),
                                Size((r.right - r.left) * scaleX, (r.bottom - r.top) * scaleY), style = Stroke(2.dp.toPx()))
                        }
                        preview.box?.let { box ->
                            val width = box.width * size.width / 65536f
                            val height = box.height * size.height / 65536f
                            drawRect(Color.Yellow, Offset(box.x * size.width / 65536f - width / 2,
                                box.y * size.height / 65536f - height / 2), Size(width, height), style = Stroke(2.dp.toPx()))
                        }
                    }
                }
            }
            if (active) {
                OutlinedButton(onClick = stop, enabled = state.phase != UsbAfPhase.STOPPING, modifier = Modifier.fillMaxWidth()) {
                    Text(if (state.phase == UsbAfPhase.PERMISSION) "取消" else "停止 USB 识别")
                }
            } else {
                Button(onClick = start, modifier = Modifier.fillMaxWidth()) { Text("开始 USB 识别") }
                Text("相机：照片 AF-S／AF-C → 宽区域或自动区域 AF（外接）。开始识别后可以锁屏。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun TimingRow(label: String, sample: UsbAfTiming?) {
    val values = sample?.let { "${it.latestMs} / ${it.medianMs} / ${it.p95Ms}（${it.count} 个）" } ?: "--"
    Text("$label  $values", style = MaterialTheme.typography.bodySmall)
}
