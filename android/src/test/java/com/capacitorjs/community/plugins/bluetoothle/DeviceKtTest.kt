package com.capacitorjs.community.plugins.bluetoothle

import android.bluetooth.BluetoothGatt
import java.util.concurrent.ConcurrentHashMap
import junit.framework.TestCase

class DeviceKtTest : TestCase() {

    fun testGattStatusName() {
        assertEquals("GATT_SUCCESS", gattStatusName(0))
        assertEquals("GATT_CONN_TIMEOUT", gattStatusName(8))
        assertEquals("GATT_ERROR", gattStatusName(133))
        assertEquals("unnamed", gattStatusName(42))
    }

    fun testGattErrorStatus() {
        assertEquals("status 0x83 (131)", gattErrorStatus(0x83))
        assertEquals("status 0x05 (5)", gattErrorStatus(BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION))
        assertEquals("status 0x85 (133)", gattErrorStatus(133))
    }

    fun testGattFailureMessageKeepsTheOriginalMessage() {
        assertEquals(
            "Reading characteristic failed. status 0x83 (131).",
            gattFailureMessage("Reading characteristic failed.", 0x83)
        )
        assertEquals(
            "Reading RSSI failed. status 0x05 (5).",
            gattFailureMessage("Reading RSSI failed.", BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION)
        )
    }

    fun testTimeoutHandlerFiresWhileRegistered() {
        val timeoutMap = ConcurrentHashMap<String, TimeoutHandler>()
        var didRun = false
        val timeoutHandler = TimeoutHandler("connect", timeoutMap) {
            didRun = true
        }
        timeoutMap["connect"] = timeoutHandler

        timeoutHandler.run()

        assertTrue(didRun)
        assertFalse(timeoutMap.containsKey("connect"))
    }

    fun testTimeoutHandlerSkipsWhenAlreadySettled() {
        // The operation settled and removed the handler from the map before
        // the looper executed it.
        val timeoutMap = ConcurrentHashMap<String, TimeoutHandler>()
        var didRun = false
        val timeoutHandler = TimeoutHandler("connect", timeoutMap) {
            didRun = true
        }

        timeoutHandler.run()

        assertFalse(didRun)
    }

    fun testTimeoutHandlerSkipsWhenReplacedByNewerOperation() {
        // A newer operation registered its own timeout under the same key.
        // The stale handler must neither fire nor unregister the new one.
        val timeoutMap = ConcurrentHashMap<String, TimeoutHandler>()
        var staleRan = false
        var currentRan = false
        val staleHandler = TimeoutHandler("connect", timeoutMap) {
            staleRan = true
        }
        val currentHandler = TimeoutHandler("connect", timeoutMap) {
            currentRan = true
        }
        timeoutMap["connect"] = currentHandler

        staleHandler.run()

        assertFalse(staleRan)
        assertFalse(currentRan)
        assertSame(currentHandler, timeoutMap["connect"])
    }

    fun testDisconnectNotifierFiresOnce() {
        // close() and the GATT callback can report the same disconnect.
        var count = 0
        val notifier = DisconnectNotifier()

        notifier.notify { count++ }
        notifier.notify { count++ }

        assertEquals(1, count)
    }

    fun testDisconnectNotifierFiresAgainAfterReset() {
        // A new connection attempt arms the notifier again.
        var count = 0
        val notifier = DisconnectNotifier()

        notifier.notify { count++ }
        notifier.reset()
        notifier.notify { count++ }

        assertEquals(2, count)
    }

    fun testDisconnectNotifierSuppressStopsTheEvent() {
        // A connection that never completed must not report a disconnect.
        var count = 0
        val notifier = DisconnectNotifier()

        notifier.suppress()
        notifier.notify { count++ }

        assertEquals(0, count)
    }

    fun testEmptyDiscoveryRetryGrowsDelayThenGivesUp() {
        val retry = EmptyDiscoveryRetry(maxRetries = 3, baseDelayMs = 300L)

        assertEquals(300L, retry.nextDelay())
        assertEquals(600L, retry.nextDelay())
        assertEquals(900L, retry.nextDelay())
        assertNull(retry.nextDelay())
        assertNull(retry.nextDelay())
    }

    fun testEmptyDiscoveryRetryResetStartsOver() {
        val retry = EmptyDiscoveryRetry(maxRetries = 1, baseDelayMs = 300L)
        assertEquals(300L, retry.nextDelay())
        assertNull(retry.nextDelay())

        retry.reset()

        assertEquals(300L, retry.nextDelay())
    }
}
