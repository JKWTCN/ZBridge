package com.icloudwar.zbridge

internal object BirdDetector {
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
