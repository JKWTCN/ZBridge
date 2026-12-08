package com.icloudwar.zbridge

import org.junit.Assert.*
import org.junit.Test

class UsbPermissionFlowTest {
    @Test
    fun boundCallbackUsesActualPermissionWithoutAnySystemExtras() {
        val flow = UsbPermissionFlow()
        val request = flow.begin(7, "/dev/bus/usb/001/007")
        assertEquals(UsbPermissionFlow.Result.START,
            flow.check(request, connected = true, permitted = true, foreground = true, callbackToken = request.token))
        assertNull(flow.pending)
        assertEquals(UsbPermissionFlow.Result.IGNORE,
            flow.check(request, true, true, true, request.token))
    }

    @Test
    fun grantWhilePermissionDialogStopsActivityWaitsUntilForeground() {
        val flow = UsbPermissionFlow()
        val request = flow.begin(7, "camera")
        assertEquals(UsbPermissionFlow.Result.WAIT, flow.check(request, true, false, false))
        assertEquals(UsbPermissionFlow.Result.WAIT, flow.check(request, true, true, false, request.token))
        assertEquals(request, flow.pending)
        assertEquals(UsbPermissionFlow.Result.START, flow.check(request, true, true, true))
        assertNull(flow.pending)
    }

    @Test
    fun grantedDeviceCanContinueWhenPermissionBroadcastIsLost() {
        val flow = UsbPermissionFlow()
        val request = flow.begin(7, "camera")
        assertEquals(UsbPermissionFlow.Result.WAIT, flow.check(request, true, false, true))
        assertEquals(UsbPermissionFlow.Result.START, flow.check(request, true, true, true))
    }

    @Test
    fun cancelAndRetryIgnoreDelayedRepliesEvenForTheSameDevice() {
        val flow = UsbPermissionFlow()
        val old = flow.begin(7, "camera")
        flow.cancel()
        assertEquals(UsbPermissionFlow.Result.IGNORE, flow.check(old, true, true, true, old.token))
        val current = flow.begin(7, "camera")
        assertNotEquals(old.token, current.token)
        assertEquals(UsbPermissionFlow.Result.IGNORE, flow.check(current, true, false, true, old.token))
        assertEquals(UsbPermissionFlow.Result.IGNORE, flow.check(old, true, true, true, old.token))
        assertEquals(current, flow.pending)
        assertEquals(UsbPermissionFlow.Result.START, flow.check(current, true, true, true, current.token))
    }

    @Test
    fun refusalAndUnplugCompleteTheRequestInsteadOfLeavingItWaiting() {
        val flow = UsbPermissionFlow()
        val denied = flow.begin(7, "camera")
        assertEquals(UsbPermissionFlow.Result.DENIED, flow.check(denied, true, false, true, denied.token))
        assertNull(flow.pending)
        val unplugged = flow.begin(8, "camera")
        assertEquals(UsbPermissionFlow.Result.DETACHED, flow.check(unplugged, false, false, true))
        assertNull(flow.pending)
    }
}
