package com.icloudwar.zbridge

import android.content.res.AssetManager
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate

internal enum class BirdPart(val label: String) { EYE("鸟眼"), HEAD("鸟头"), BODY("鸟身") }

internal data class BirdTarget(val box: AfBox, val part: BirdPart)

/** Owns both models for one USB session. All calls are made on the session's worker thread. */
internal class BirdDetector(assets: AssetManager) : AutoCloseable {
    private val fullFrame = AfRegion(0, 0, UsbAfProtocol.WIDTH, UsbAfProtocol.HEIGHT)
    private val body = BirdModelRunner(assets, "bird_body.tflite", 192, 128, 24 * 16 * 5)
    private val parts = if (assets.list("")?.contains("bird_parts.tflite") == true)
        BirdModelRunner(assets, "bird_parts.tflite", 128, 128, 32 * 32 * 10) else null

    fun detect(frame: UsbAfFrame): BirdTarget? {
        val bodyBox = body.run(frame.pixels, fullFrame)?.let {
            select(it, 24, 16, 1, 0, BODY_THRESHOLD, fullFrame, frame.region)
        }?.takeIf {
            // Very small predictions are unreliable on the grayscale flying-bird validation set.
            it.width * fullFrame.right >= MIN_BODY_PIXELS * 65536 &&
                it.height * fullFrame.bottom >= MIN_BODY_PIXELS * 65536
        } ?: LegacyBirdDetector.detect(frame) ?: return null

        val crop = crop(bodyBox)
        if (parts != null && crop.right - crop.left >= 20 && crop.bottom - crop.top >= 20) {
            val detail = parts.run(frame.pixels, crop)
            if (detail != null) {
                select(detail, 32, 32, 2, 0, EYE_THRESHOLD, crop, frame.region)?.let {
                    return BirdTarget(it, BirdPart.EYE)
                }
                select(detail, 32, 32, 2, 1, HEAD_THRESHOLD, crop, frame.region)?.let {
                    return BirdTarget(it, BirdPart.HEAD)
                }
            }
        }
        return BirdTarget(bodyBox, BirdPart.BODY)
    }

    override fun close() {
        try {
            parts?.close()
        } finally {
            body.close()
        }
    }

    private fun crop(box: AfBox): AfRegion {
        val x = box.x / 65536f * fullFrame.right
        val y = box.y / 65536f * fullFrame.bottom
        val halfWidth = box.width / 65536f * fullFrame.right * .625f
        val halfHeight = box.height / 65536f * fullFrame.bottom * .625f
        return AfRegion(
            floor(x - halfWidth).toInt().coerceIn(0, fullFrame.right - 1),
            floor(y - halfHeight).toInt().coerceIn(0, fullFrame.bottom - 1),
            ceil(x + halfWidth).toInt().coerceIn(1, fullFrame.right),
            ceil(y + halfHeight).toInt().coerceIn(1, fullFrame.bottom),
        )
    }

    private fun select(
        output: FloatArray, columns: Int, rows: Int, classes: Int, part: Int,
        threshold: Float, crop: AfRegion, region: AfRegion,
    ): AfBox? {
        check(output.size == columns * rows * classes * 5) { "识鸟模型输出尺寸无效" }
        var bestScore = threshold
        var best: AfBox? = null
        val cellWidth = (crop.right - crop.left).toFloat() / columns
        val cellHeight = (crop.bottom - crop.top).toFloat() / rows
        for (row in 0 until rows) {
            for (column in 0 until columns) {
                val base = ((row * columns + column) * classes + part) * 5
                val score = output[base]
                if (!score.isFinite() || score <= bestScore) continue
                if (!(1..4).all { output[base + it].isFinite() }) continue
                val x = crop.left + (column + output[base + 1].coerceIn(0f, .999f)) * cellWidth
                val y = crop.top + (row + output[base + 2].coerceIn(0f, .999f)) * cellHeight
                val width = exp(output[base + 3].coerceIn(-4f, 4f)) * cellWidth
                val height = exp(output[base + 4].coerceIn(-4f, 4f)) * cellHeight
                val candidate = AfBox(
                    fixed(x, fullFrame.right), fixed(y, fullFrame.bottom),
                    fixed(width.coerceAtLeast(3f), fullFrame.right),
                    fixed(height.coerceAtLeast(3f), fullFrame.bottom),
                )
                if (!region.contains(candidate.pixelX, candidate.pixelY)) continue
                best = candidate
                bestScore = score
            }
        }
        return best
    }

    private fun fixed(value: Float, extent: Int) =
        ceil(value * 65536 / extent).toInt().coerceIn(0, 65535)

    companion object {
        // Models emit logits. Compare directly to log(p / (1 - p)).
        private const val BODY_THRESHOLD = -.4895f // p = .38
        private const val MIN_BODY_PIXELS = 20
        private const val EYE_THRESHOLD = .4055f // p = .60
        private const val HEAD_THRESHOLD = -.3228f // p = .42
    }
}

private class BirdModelRunner(
    private val assets: AssetManager,
    private val file: String,
    private val width: Int,
    private val height: Int,
    outputSize: Int,
) : AutoCloseable {
    private val pixels = FloatArray(width * height)
    private val input = ByteBuffer.allocateDirect(pixels.size * 4).order(ByteOrder.nativeOrder())
    private val output = ByteBuffer.allocateDirect(outputSize * 4).order(ByteOrder.nativeOrder())
    private val scores = FloatArray(outputSize)
    private var gpu = true
    private var backend = open() ?: openCpu()

    fun run(frame: ByteArray, crop: AfRegion): FloatArray? {
        val current = backend ?: return null
        resize(frame, crop)
        val result = attempt("运行") { infer(current.interpreter) }
        if (result != null) return result

        close()
        if (gpu) {
            val fallback = openCpu() ?: return null
            backend = fallback
            attempt("运行") { infer(fallback.interpreter) }?.let { return it }
            close()
        }
        return null
    }

    private fun openCpu(): Backend? {
        gpu = false
        return open()
    }

    private fun open(): Backend? = attempt("加载") {
        val model = assets.openFd(file).use { asset ->
            asset.createInputStream().use { stream ->
                stream.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.declaredLength)
            }
        }
        val delegate = if (gpu) CompatibilityList().use { compatibility ->
            if (!compatibility.isDelegateSupportedOnThisDevice) return null
            GpuDelegate(compatibility.bestOptionsForThisDevice)
        } else null
        val options = Interpreter.Options().setNumThreads(2)
        if (delegate != null) options.addDelegate(delegate)
        val interpreter = try {
            Interpreter(model, options)
        } catch (error: Throwable) {
            delegate?.close()
            throw error
        }
        Log.i(TAG, "$file ${backendName()}")
        Backend(interpreter, delegate)
    }

    override fun close() {
        val current = backend
        backend = null
        if (current != null) attempt("关闭") { current.close() }
    }

    private fun infer(interpreter: Interpreter): FloatArray {
        input.rewind()
        input.asFloatBuffer().put(pixels)
        output.rewind()
        interpreter.run(input, output)
        output.rewind()
        output.asFloatBuffer().get(scores)
        return scores
    }

    private fun backendName() = if (gpu) "GPU" else "CPU"

    private inline fun <T> attempt(operation: String, action: () -> T): T? = try {
        action()
    } catch (error: Exception) {
        Log.w(TAG, "$operation $file ${backendName()} 失败", error)
        null
    } catch (error: LinkageError) {
        Log.w(TAG, "$operation $file ${backendName()} 失败", error)
        null
    }

    private fun resize(frame: ByteArray, crop: AfRegion) {
        val sx = (crop.right - crop.left).toFloat() / width
        val sy = (crop.bottom - crop.top).toFloat() / height
        for (row in 0 until height) {
            val y = (crop.top + (row + .5f) * sy - .5f).coerceIn(crop.top.toFloat(), (crop.bottom - 1).toFloat())
            val y0 = y.toInt()
            val top = y0 * UsbAfProtocol.WIDTH
            val bottom = minOf(y0 + 1, crop.bottom - 1) * UsbAfProtocol.WIDTH
            val dy = y - y0
            for (column in 0 until width) {
                val x = (crop.left + (column + .5f) * sx - .5f).coerceIn(crop.left.toFloat(), (crop.right - 1).toFloat())
                val x0 = x.toInt()
                val x1 = minOf(x0 + 1, crop.right - 1)
                val dx = x - x0
                val a = (frame[top + x0].toInt() and 255) * (1 - dx) + (frame[top + x1].toInt() and 255) * dx
                val b = (frame[bottom + x0].toInt() and 255) * (1 - dx) + (frame[bottom + x1].toInt() and 255) * dx
                pixels[row * width + column] = (a * (1 - dy) + b * dy).roundToInt() / 255f
            }
        }
    }

    companion object {
        private const val TAG = "ZBridgeBird"
    }
    private class Backend(val interpreter: Interpreter, private val delegate: GpuDelegate?) : AutoCloseable {
        override fun close() {
            try {
                interpreter.close()
            } finally {
                delegate?.close()
            }
        }
    }
}

private object LegacyBirdDetector {
    private val loadError = runCatching { System.loadLibrary("zbridge_bird") }.exceptionOrNull()

    @Synchronized
    fun detect(frame: UsbAfFrame): AfBox? {
        check(loadError == null) { "手机无法加载识鸟模型，请使用支持的 ARM 或 x86_64 安装包" }
        val r = frame.region
        val hit = detectNative(frame.pixels, r.left, r.top, r.right, r.bottom) ?: return null
        check(hit.size == 4) { "识别结果无效" }
        return AfBox(hit[0], hit[1], hit[2], hit[3]).takeIf { r.contains(it.pixelX, it.pixelY) }
    }

    private external fun detectNative(pixels: ByteArray, left: Int, top: Int, right: Int, bottom: Int): IntArray?
}
