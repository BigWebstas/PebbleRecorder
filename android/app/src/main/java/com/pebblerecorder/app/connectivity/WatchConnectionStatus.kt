package com.pebblerecorder.app.connectivity

import io.rebble.pebblekit2.common.model.TransmissionResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Why a status reply to the watch failed via PebbleKit 2. */
enum class WatchSendError {
    NO_PERMISSIONS,
    WATCH_NOT_CONNECTED,
    TIMEOUT,
    WATCH_REJECTED,
    NO_COMPANION_APP,
    UNKNOWN,
}

/** Actionable phone-side watch connectivity problem, ordered by priority in [diagnoseWatchConnection]. */
enum class WatchIssue {
    NO_COMPANION_APP,
    PERMISSION_DENIED,
    BATTERY_RESTRICTED,
    SEND_FAILED,
    SERVICE_STOPPED,
}

/** Live snapshot of [PebbleListenerService] and watch communication health. */
data class WatchConnectionSnapshot(
    val serviceRunning: Boolean = false,
    val activeWatch: String? = null,
    val lastContactMs: Long? = null,
    val lastSendError: WatchSendError? = null,
)

/** Maps a `DefaultPebbleSender.sendDataToPebble` result map to an error, or null when healthy/transient. */
fun classifySendResults(results: Map<WatchIdentifier, TransmissionResult>?): WatchSendError? {
    if (results.isNullOrEmpty()) return WatchSendError.NO_COMPANION_APP
    if (results.values.any { it is TransmissionResult.Success }) return null
    if (results.values.all { it is TransmissionResult.FailedDifferentAppOpen }) return null
    val firstFailure = results.values.firstOrNull { it !is TransmissionResult.FailedDifferentAppOpen }
    return when (firstFailure) {
        is TransmissionResult.FailedNoPermissions -> WatchSendError.NO_PERMISSIONS
        is TransmissionResult.FailedWatchNotConnected -> WatchSendError.WATCH_NOT_CONNECTED
        is TransmissionResult.FailedTimeout -> WatchSendError.TIMEOUT
        is TransmissionResult.FailedWatchNacked -> WatchSendError.WATCH_REJECTED
        else -> WatchSendError.UNKNOWN
    }
}

/** Picks the most actionable watch connectivity issue to show the user, or null when all looks well. */
fun diagnoseWatchConnection(
    snapshot: WatchConnectionSnapshot,
    eligibleCompanionApps: Int,
    batteryUnrestricted: Boolean,
): WatchIssue? = when {
    eligibleCompanionApps == 0 -> WatchIssue.NO_COMPANION_APP
    snapshot.lastSendError == WatchSendError.NO_PERMISSIONS -> WatchIssue.PERMISSION_DENIED
    !batteryUnrestricted -> WatchIssue.BATTERY_RESTRICTED
    snapshot.lastSendError != null -> WatchIssue.SEND_FAILED
    !snapshot.serviceRunning -> WatchIssue.SERVICE_STOPPED
    else -> null
}

/**
 * In-memory, process-wide record of [PebbleListenerService] and watch reply outcomes so
 * [com.pebblerecorder.app.ui.MainActivity] can explain why the watch isn't hearing back instead
 * of failing silently in logcat.
 */
object WatchConnectionStatus {
    private val _snapshot = MutableStateFlow(WatchConnectionSnapshot())
    val snapshot: StateFlow<WatchConnectionSnapshot> = _snapshot

    fun setServiceRunning(running: Boolean) {
        _snapshot.update { it.copy(serviceRunning = running, activeWatch = if (running) it.activeWatch else null) }
    }

    fun onWatchOpened(watchId: String, nowMs: Long = System.currentTimeMillis()) {
        _snapshot.update { it.copy(activeWatch = watchId, lastContactMs = nowMs) }
    }

    fun onWatchMessage(watchId: String, nowMs: Long = System.currentTimeMillis()) {
        _snapshot.update { it.copy(activeWatch = watchId, lastContactMs = nowMs) }
    }

    fun onWatchClosed(watchId: String) {
        _snapshot.update { if (it.activeWatch == watchId) it.copy(activeWatch = null) else it }
    }

    fun onSendResult(
        results: Map<WatchIdentifier, TransmissionResult>?,
        nowMs: Long = System.currentTimeMillis(),
    ): WatchSendError? {
        val error = classifySendResults(results)
        val succeeded = results?.values?.any { it is TransmissionResult.Success } == true
        _snapshot.update { current ->
            current.copy(
                lastContactMs = if (succeeded) nowMs else current.lastContactMs,
                lastSendError = if (succeeded) null else error ?: current.lastSendError,
            )
        }
        return error
    }

    fun onSendException() {
        _snapshot.update { it.copy(lastSendError = WatchSendError.UNKNOWN) }
    }

    fun clearSendError() {
        _snapshot.update { it.copy(lastSendError = null) }
    }

    fun reset() {
        _snapshot.value = WatchConnectionSnapshot()
    }
}
