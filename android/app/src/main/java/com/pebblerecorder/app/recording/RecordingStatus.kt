package com.pebblerecorder.app.recording

import com.pebblerecorder.app.connectivity.PebbleListenerService
import com.pebblerecorder.app.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class RecordingState { IDLE, RECORDING, PAUSED }

/** Something wrong with the external mic a recording is meant to use. */
enum class MicProblem { DISCONNECTED, SILENT }

/** A [problem] with the external mic called [label]. */
data class MicAlert(val problem: MicProblem, val label: String)

/** How far the current recording has got: seconds recorded (pauses excluded) and bytes on disk. */
data class RecordingProgress(val elapsedSeconds: Int = 0, val sizeBytes: Long = 0)

/**
 * In-memory, process-wide record of PebbleListenerService's current recording state, so
 * MainActivity can show it live without polling. Not persisted - a fresh process always starts
 * at IDLE, which PebbleListenerService corrects as soon as it arms/reports in.
 */
object RecordingStatus {
    private val _state = MutableStateFlow(RecordingState.IDLE)
    val state: StateFlow<RecordingState> = _state

    private val _progress = MutableStateFlow(RecordingProgress())
    val progress: StateFlow<RecordingProgress> = _progress

    private val _mic = MutableStateFlow<ActiveMic?>(null)

    /** The mic the recording is using, or while idle the one it would use; null if unknown. */
    val mic: StateFlow<ActiveMic?> = _mic

    fun updateMic(mic: ActiveMic?) {
        _mic.value = mic
    }

    private val _micAlert = MutableStateFlow<MicAlert?>(null)

    /** Set while the running recording's external mic has dropped out; null when all is well. */
    val micAlert: StateFlow<MicAlert?> = _micAlert

    fun updateMicAlert(alert: MicAlert?) {
        _micAlert.value = alert
    }

    fun update(newState: RecordingState) {
        _state.value = newState
    }

    fun updateProgress(elapsedSeconds: Int, sizeBytes: Long) {
        _progress.value = RecordingProgress(elapsedSeconds, sizeBytes)
    }
}
