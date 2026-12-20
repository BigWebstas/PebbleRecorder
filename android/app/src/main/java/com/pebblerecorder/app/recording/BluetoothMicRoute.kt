package com.pebblerecorder.app.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val TAG = "BluetoothMicRoute"
private const val SCO_CONNECT_TIMEOUT_MS = 3_000L

/**
 * A Bluetooth headset's mic only carries audio once the phone opens a voice (SCO) link to it - the
 * same link a phone call uses. [begin] opens it for the length of a recording and [end] closes it
 * again, restoring the audio mode it found. Does nothing for any other kind of mic.
 *
 * While the link is open the headset plays no music (A2DP), exactly as during a call.
 */
class BluetoothMicRoute(context: Context) {
    private val context = context.applicationContext
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var active = false
    private var previousMode = AudioManager.MODE_NORMAL

    /** Routes capture to [device] if it's a Bluetooth mic. Blocks briefly while the link comes up. */
    fun begin(device: AudioDeviceInfo?) {
        if (device == null || MicKind.of(device) != MicKind.BLUETOOTH || active) return
        previousMode = audioManager.mode
        // Many phones only route a headset's mic in communication mode, as in a call.
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        active = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            routeModern(device)
        } else {
            routeLegacy()
        }
        if (!active) {
            Log.w(TAG, "Couldn't route to Bluetooth mic ${device.productName}; Android will pick another")
            audioManager.mode = previousMode
        }
    }

    fun end() {
        if (!active) return
        active = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to close Bluetooth link", e)
        }
        audioManager.mode = previousMode
    }

    /** Android 12+: pick the headset as the communication device; the matching output is listed separately. */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun routeModern(device: AudioDeviceInfo): Boolean {
        val candidates = audioManager.availableCommunicationDevices.filter { it.type == device.type }
        val target = candidates.firstOrNull { it.address == device.address } ?: candidates.firstOrNull()
            ?: return false
        return runCatching { audioManager.setCommunicationDevice(target) }.getOrDefault(false)
    }

    /** Android 8-11: start SCO and wait for the headset to confirm the link. */
    @Suppress("DEPRECATION")
    private fun routeLegacy(): Boolean {
        val connected = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) connected.countDown()
            }
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return try {
            audioManager.startBluetoothSco()
            audioManager.isBluetoothScoOn = true
            val ok = connected.await(SCO_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!ok) {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            ok
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start Bluetooth SCO", e)
            false
        } finally {
            context.unregisterReceiver(receiver)
        }
    }
}
