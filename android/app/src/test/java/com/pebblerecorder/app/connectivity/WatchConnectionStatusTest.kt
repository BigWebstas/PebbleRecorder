package com.pebblerecorder.app.connectivity

import io.rebble.pebblekit2.common.model.TransmissionResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class WatchConnectionStatusTest {

    private val watch = WatchIdentifier("pebble-time-2")

    @Before
    fun resetStatus() {
        WatchConnectionStatus.reset()
    }

    @Test
    fun classifySendResultsMapsEveryOutcome() {
        assertNull(classifySendResults(mapOf(watch to TransmissionResult.Success)))
        assertNull(classifySendResults(mapOf(watch to TransmissionResult.FailedDifferentAppOpen)))
        assertEquals(WatchSendError.NO_COMPANION_APP, classifySendResults(null))
        assertEquals(WatchSendError.NO_COMPANION_APP, classifySendResults(emptyMap()))
        assertEquals(WatchSendError.NO_PERMISSIONS, classifySendResults(mapOf(watch to TransmissionResult.FailedNoPermissions)))
        assertEquals(WatchSendError.WATCH_NOT_CONNECTED, classifySendResults(mapOf(watch to TransmissionResult.FailedWatchNotConnected)))
        assertEquals(WatchSendError.TIMEOUT, classifySendResults(mapOf(watch to TransmissionResult.FailedTimeout)))
        assertEquals(WatchSendError.WATCH_REJECTED, classifySendResults(mapOf(watch to TransmissionResult.FailedWatchNacked)))
        assertEquals(WatchSendError.UNKNOWN, classifySendResults(mapOf(watch to TransmissionResult.Unknown("boom"))))
    }

    @Test
    fun diagnosePrioritizesMostActionableIssue() {
        val healthy = WatchConnectionSnapshot(serviceRunning = true)
        assertNull(diagnoseWatchConnection(healthy, eligibleCompanionApps = 1, batteryUnrestricted = true))

        assertEquals(
            WatchIssue.NO_COMPANION_APP,
            diagnoseWatchConnection(
                WatchConnectionSnapshot(serviceRunning = false, lastSendError = WatchSendError.NO_PERMISSIONS),
                eligibleCompanionApps = 0,
                batteryUnrestricted = false,
            ),
        )
        assertEquals(
            WatchIssue.PERMISSION_DENIED,
            diagnoseWatchConnection(
                WatchConnectionSnapshot(serviceRunning = true, lastSendError = WatchSendError.NO_PERMISSIONS),
                eligibleCompanionApps = 1,
                batteryUnrestricted = false,
            ),
        )
        assertEquals(
            WatchIssue.BATTERY_RESTRICTED,
            diagnoseWatchConnection(
                WatchConnectionSnapshot(serviceRunning = true, lastSendError = WatchSendError.TIMEOUT),
                eligibleCompanionApps = 1,
                batteryUnrestricted = false,
            ),
        )
        assertEquals(
            WatchIssue.SEND_FAILED,
            diagnoseWatchConnection(
                WatchConnectionSnapshot(serviceRunning = true, lastSendError = WatchSendError.TIMEOUT),
                eligibleCompanionApps = 1,
                batteryUnrestricted = true,
            ),
        )
        assertEquals(
            WatchIssue.SERVICE_STOPPED,
            diagnoseWatchConnection(
                WatchConnectionSnapshot(serviceRunning = false),
                eligibleCompanionApps = 1,
                batteryUnrestricted = true,
            ),
        )
    }

    @Test
    fun statusTracksLifecycleAndClearsErrorOnSuccess() {
        WatchConnectionStatus.setServiceRunning(true)
        WatchConnectionStatus.onWatchOpened(watch.value, nowMs = 1000L)
        assertEquals(watch.value, WatchConnectionStatus.snapshot.value.activeWatch)
        assertEquals(1000L, WatchConnectionStatus.snapshot.value.lastContactMs)

        val err = WatchConnectionStatus.onSendResult(mapOf(watch to TransmissionResult.FailedNoPermissions), nowMs = 2000L)
        assertEquals(WatchSendError.NO_PERMISSIONS, err)
        assertEquals(WatchSendError.NO_PERMISSIONS, WatchConnectionStatus.snapshot.value.lastSendError)
        assertEquals(1000L, WatchConnectionStatus.snapshot.value.lastContactMs)

        // Transient FailedDifferentAppOpen doesn't erase a prior real error.
        assertNull(WatchConnectionStatus.onSendResult(mapOf(watch to TransmissionResult.FailedDifferentAppOpen), nowMs = 2500L))
        assertEquals(WatchSendError.NO_PERMISSIONS, WatchConnectionStatus.snapshot.value.lastSendError)

        // A real success clears the error and updates lastContactMs.
        assertNull(WatchConnectionStatus.onSendResult(mapOf(watch to TransmissionResult.Success), nowMs = 3000L))
        assertNull(WatchConnectionStatus.snapshot.value.lastSendError)
        assertEquals(3000L, WatchConnectionStatus.snapshot.value.lastContactMs)

        WatchConnectionStatus.onWatchClosed(watch.value)
        assertNull(WatchConnectionStatus.snapshot.value.activeWatch)
    }
}
