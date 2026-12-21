package com.pebblerecorder.app.recording

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.media.MicrophoneInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * One MediaRecorder session writing into a [RecordingTarget]'s private file. Not thread-safe by
 * itself: PebbleListenerService serializes the calls that change state; the read-only getters
 * are safe to poll from its level-stream loop.
 */
class AudioRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outputFile: ParcelFileDescriptor? = null
    private val bluetooth = BluetoothMicRoute(context)

    // Recording clock (SystemClock.elapsedRealtime, ms). Pauses are subtracted so the watch can
    // re-sync its timer after it was closed or disconnected mid-recording.
    private var startedAt = 0L
    private var pausedAt = 0L
    private var pausedTotalMs = 0L

    var target: RecordingTarget? = null
        private set
    var isPaused = false
        private set

    val isActive: Boolean get() = recorder != null

    /** Throws if the recorder can't be set up; the caller then cleans up with [release]. */
    fun start(target: RecordingTarget, format: RecordingFormat) {
        this.target = target
        val mic = RecordingSettings.preferredMic(context)
        bluetooth.begin(mic) // a Bluetooth headset needs its voice link up before it can be recorded
        val channels = RecordingSettings.channelsFor(context, mic ?: RecordingSettings.recordingDevice(context))
        recorder = try {
            open(target, format, mic, channels)
        } catch (e: Exception) {
            if (channels == 1) throw e
            // Not every phone can capture two channels from every mic: one is better than none.
            Log.w(TAG, "Stereo recording failed to start, falling back to mono", e)
            open(target, format, mic, 1)
        }

        startedAt = SystemClock.elapsedRealtime()
        pausedTotalMs = 0
        pausedAt = 0
    }

    private fun open(target: RecordingTarget, format: RecordingFormat, mic: AudioDeviceInfo?, channels: Int): MediaRecorder {
        outputFile?.close()
        val pfd = ParcelFileDescriptor.open(
            target.file,
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
        )
        outputFile = pfd
        val recorder = newMediaRecorder()
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            format.configure(recorder, RecordingSettings.quality(context), channels)
            // Choosing the input needs Android 9; before that Android always picks it.
            if (mic != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) recorder.setPreferredDevice(mic)
            recorder.setOutputFile(pfd.fileDescriptor)
            recorder.prepare()
            recorder.start()
        } catch (e: Exception) {
            recorder.release()
            throw e
        }
        return recorder
    }

    fun pause() {
        recorder?.pause()
        isPaused = true
        pausedAt = SystemClock.elapsedRealtime()
    }

    fun resume() {
        recorder?.resume()
        isPaused = false
        pausedTotalMs += SystemClock.elapsedRealtime() - pausedAt
        pausedAt = 0
    }

    /** Stops the recorder (throws if it recorded nothing usable). Call [release] afterwards. */
    fun stop() {
        recorder?.stop()
    }

    fun release() {
        try {
            recorder?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release MediaRecorder", e)
        }
        recorder = null

        try {
            outputFile?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to close output file descriptor", e)
        }
        outputFile = null
        bluetooth.end()
        target = null
        isPaused = false
    }

    fun elapsedSeconds(): Int {
        if (recorder == null) return 0
        val now = if (isPaused) pausedAt else SystemClock.elapsedRealtime()
        return ((now - startedAt - pausedTotalMs) / 1000).toInt().coerceAtLeast(0)
    }

    fun sizeBytes(): Long = target?.file?.length() ?: 0L

    /** Asks for [device] mid-recording, e.g. when a mic that dropped out comes back. */
    fun reroute(device: AudioDeviceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) runCatching { recorder?.setPreferredDevice(device) }
    }

    /** The input Android actually routed the recording to, which can differ from the one asked for. */
    fun routedDevice(): AudioDeviceInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) runCatching { recorder?.routedDevice }.getOrNull() else null

    /** The phone mics Android is recording from right now (empty if unknown or not recording). */
    @RequiresApi(Build.VERSION_CODES.P)
    fun activeMicrophones(): List<MicrophoneInfo> =
        runCatching { recorder?.activeMicrophones }.getOrNull().orEmpty()

    private fun newMediaRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()

    /** Peak amplitude (0..32767) since the last call. */
    fun maxAmplitude(): Int? = runCatching { recorder?.maxAmplitude }.getOrNull()

    private companion object {
        const val TAG = "AudioRecorder"
    }
}
