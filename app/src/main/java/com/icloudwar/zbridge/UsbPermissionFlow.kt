package com.icloudwar.zbridge

import java.util.UUID

/** Tracks the user's pending request across permission dialogs, cancellation and delayed replies. */
internal class UsbPermissionFlow {
    data class Request(val deviceId: Int, val deviceName: String, val token: String)
    enum class Result { IGNORE, WAIT, START, DENIED, DETACHED }

    var pending: Request? = null
        private set

    fun begin(deviceId: Int, deviceName: String): Request =
        Request(deviceId, deviceName, UUID.randomUUID().toString()).also { pending = it }

    fun cancel() { pending = null }

    fun check(
        request: Request,
        connected: Boolean,
        permitted: Boolean,
        foreground: Boolean,
        callbackToken: String? = null,
    ): Result {
        if (request != pending || (callbackToken != null && callbackToken != request.token)) return Result.IGNORE
        val result = when {
            !connected -> Result.DETACHED
            callbackToken != null && !permitted -> Result.DENIED
            permitted && foreground -> Result.START
            else -> Result.WAIT
        }
        if (result != Result.WAIT) pending = null
        return result
    }
}
