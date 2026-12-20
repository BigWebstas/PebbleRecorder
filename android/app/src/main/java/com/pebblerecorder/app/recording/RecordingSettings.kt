package com.pebblerecorder.app.recording

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.hardware.usb.UsbManager
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.MicrophoneInfo
import android.os.Build
import androidx.annotation.RequiresApi
import com.pebblerecorder.app.R

private const val PREFS_NAME = "recording_prefs"
private const val KEY_FORMAT = "format"
private const val KEY_QUALITY = "quality"
private const val KEY_MIC = "mic"
private const val KEY_MAX_MINUTES = "max_minutes"
private const val KEY_SILENCE_MINUTES = "silence_minutes"
private const val KEY_AUTO_DELETE_DAYS = "auto_delete_days"
private const val KEY_SPEAKER_CHANNELS = "speaker_channels"
private const val KEY_CHANNEL_NAME_1 = "channel_name_1"
private const val KEY_CHANNEL_NAME_2 = "channel_name_2"
private const val KEY_DROPOUT_WARNINGS = "dropout_warnings"

// Stereo doubles what the encoder has to carry; past this it's wasted on speech.
private const val MAX_BIT_RATE = 256_000

/** Container + codec a recording is written in. */
enum class RecordingFormat(
    val extension: String,
    val mimeType: String,
    val labelRes: Int,
    private val minSdk: Int,
) {
    AAC("m4a", "audio/mp4", R.string.format_aac, Build.VERSION_CODES.O),
    OPUS("ogg", "audio/ogg", R.string.format_opus, Build.VERSION_CODES.Q);

    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= minSdk

    /** Sets output format, encoder, sample rate and bitrate; call before setOutputFile/prepare. */
    @SuppressLint("InlinedApi") // OGG/OPUS constants are inlined; the OPUS entry is hidden below API 29.
    fun configure(recorder: MediaRecorder, quality: RecordingQuality, channels: Int = 1) {
        when (this) {
            AAC -> {
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioSamplingRate(quality.aacSampleRate)
                recorder.setAudioEncodingBitRate((quality.aacBitRate * channels).coerceAtMost(MAX_BIT_RATE))
            }
            OPUS -> {
                recorder.setOutputFormat(MediaRecorder.OutputFormat.OGG)
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
                recorder.setAudioSamplingRate(quality.opusSampleRate)
                recorder.setAudioEncodingBitRate((quality.opusBitRate * channels).coerceAtMost(MAX_BIT_RATE))
            }
        }
        recorder.setAudioChannels(channels)
    }

    companion object {
        /** MIME type for a recording file name; unknown extensions are treated as the default AAC. */
        fun mimeTypeOf(fileName: String?): String {
            val extension = fileName?.substringAfterLast('.', "")
            return entries.firstOrNull { it.extension == extension }?.mimeType
                ?: ImportedAudio.extraMimeTypes[extension]
                ?: AAC.mimeType
        }

        fun isRecordingFile(fileName: String): Boolean =
            ImportedAudio.isSupported(fileName.substringAfterLast('.', ""))
    }
}

/** Mono speech-oriented presets; higher quality means bigger files (and bigger Gemini uploads). */
enum class RecordingQuality(
    val labelRes: Int,
    val aacSampleRate: Int,
    val aacBitRate: Int,
    val opusSampleRate: Int,
    val opusBitRate: Int,
) {
    LOW(R.string.quality_low, 16_000, 32_000, 16_000, 24_000),
    STANDARD(R.string.quality_standard, 44_100, 96_000, 48_000, 64_000),
    HIGH(R.string.quality_high, 48_000, 192_000, 48_000, 128_000),
}

/** A selectable microphone: [key] is stable across reconnects, unlike [AudioDeviceInfo.getId]. */
data class MicOption(val key: String, val label: String, val device: AudioDeviceInfo)

/** What sort of microphone a device is; everything but [BUILTIN] counts as external. */
enum class MicKind(val labelRes: Int) {
    BUILTIN(R.string.mic_builtin),
    WIRED(R.string.mic_wired),
    USB(R.string.mic_usb),
    BLUETOOTH(R.string.mic_bluetooth),
    ;

    val isExternal: Boolean get() = this != BUILTIN

    companion object {
        fun of(device: AudioDeviceInfo): MicKind? = when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> BUILTIN
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> WIRED
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> USB
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> BLUETOOTH
            else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            ) BLUETOOTH else null
        }
    }
}

/** Where on the phone one of its own mics sits. */
enum class MicPosition(val labelRes: Int) {
    BOTTOM(R.string.mic_position_bottom),
    TOP(R.string.mic_position_top),
    BACK(R.string.mic_position_back),
}

/**
 * The microphone a recording uses (or, while idle, will use): shown in the app and on the watch.
 * [label] is short ("Blue Yeti", "DJI Mic"): the icon already says what kind of mic it is.
 * [positions] says which of the phone's own mics Android is recording from; it's only known while
 * recording, and stays empty for external mics or when the phone doesn't report positions.
 */
data class ActiveMic(
    val key: String,
    val kind: MicKind,
    val label: String,
    val positions: List<MicPosition> = emptyList(),
    /** A DJI receiver (e.g. DJI Mic Mini): the app shows the DJI logo for it. */
    val dji: Boolean = false,
)

object RecordingSettings {
    fun format(context: Context): RecordingFormat =
        RecordingFormat.entries.firstOrNull { it.name == prefs(context).getString(KEY_FORMAT, null) && it.isSupported }
            ?: RecordingFormat.AAC

    fun setFormat(context: Context, format: RecordingFormat) {
        prefs(context).edit().putString(KEY_FORMAT, format.name).apply()
    }

    fun quality(context: Context): RecordingQuality =
        RecordingQuality.entries.firstOrNull { it.name == prefs(context).getString(KEY_QUALITY, null) }
            ?: RecordingQuality.STANDARD

    fun setQuality(context: Context, quality: RecordingQuality) {
        prefs(context).edit().putString(KEY_QUALITY, quality.name).apply()
    }

    /** Saved microphone key, or null for "Automatic" (whatever Android picks). */
    fun micKey(context: Context): String? = prefs(context).getString(KEY_MIC, null)

    fun setMicKey(context: Context, key: String?) {
        prefs(context).edit().putString(KEY_MIC, key).apply()
    }

    /** Stop a recording by itself after this many minutes; 0 = never. */
    fun maxMinutes(context: Context): Int = prefs(context).getInt(KEY_MAX_MINUTES, 0)

    fun setMaxMinutes(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_MAX_MINUTES, minutes).apply()
    }

    /** Stop a recording by itself after this many minutes of silence; 0 = never. */
    fun silenceMinutes(context: Context): Int = prefs(context).getInt(KEY_SILENCE_MINUTES, 0)

    fun setSilenceMinutes(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_SILENCE_MINUTES, minutes).apply()
    }

    /** Delete delivered recordings after this many calendar days; 0 = never. See [RecordingRetention]. */
    fun autoDeleteDays(context: Context): Int = prefs(context).getInt(KEY_AUTO_DELETE_DAYS, 0)

    fun setAutoDeleteDays(context: Context, days: Int) {
        prefs(context).edit().putInt(KEY_AUTO_DELETE_DAYS, days).apply()
    }

    fun availableMics(context: Context): List<MicOption> =
        context.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { MicKind.of(it) != null }
            .map { MicOption(keyOf(it), micLabel(context, it), it) }

    /** The saved mic if it's connected right now, else null (= let Android choose). */
    fun preferredMic(context: Context): AudioDeviceInfo? {
        val key = micKey(context) ?: return null
        return availableMics(context).firstOrNull { it.key == key }?.device
    }

    /**
     * The mic a recording started now would use: the saved one if connected, else the one Android
     * picks by itself - a plugged-in wired or USB mic wins over the built-in one. Bluetooth is never
     * picked automatically: it only records once we route to it, which needs it chosen in settings.
     */
    fun expectedMic(context: Context): ActiveMic? = recordingDevice(context)?.let { activeMic(context, it) }

    /** Describes [device] for the mic indicator; null if it isn't a microphone we know. */
    fun activeMic(context: Context, device: AudioDeviceInfo): ActiveMic? =
        MicKind.of(device)?.let { kind ->
            val dji = isDji(context, device)
            val name = if (dji) context.getString(R.string.mic_dji) else productName(device)
            ActiveMic(keyOf(device), kind, name ?: context.getString(kind.labelRes), dji = dji)
        }

    /** Stable across reconnects, unlike [AudioDeviceInfo.getId]. */
    fun keyOf(device: AudioDeviceInfo): String = "${device.type}:${addressOf(device)}"

    /**
     * Record each channel of a two-channel receiver (e.g. DJI Mic in stereo mode) separately, so
     * the transcript can say who spoke from which transmitter is louder. See ChannelActivity.
     */
    fun speakerChannels(context: Context): Boolean = prefs(context).getBoolean(KEY_SPEAKER_CHANNELS, false)

    fun setSpeakerChannels(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SPEAKER_CHANNELS, enabled).apply()
    }

    /** What the user typed for the person on channel [channel] (1 = left, 2 = right); blank if nothing. */
    fun channelName(context: Context, channel: Int): String =
        prefs(context).getString(if (channel == 1) KEY_CHANNEL_NAME_1 else KEY_CHANNEL_NAME_2, null).orEmpty()

    fun setChannelName(context: Context, channel: Int, name: String) {
        prefs(context).edit().putString(if (channel == 1) KEY_CHANNEL_NAME_1 else KEY_CHANNEL_NAME_2, name.trim()).apply()
    }

    /** Speaker labels for the left and right channel, "Speaker 1"/"Speaker 2" where none was set. */
    fun channelLabels(context: Context): List<String> =
        (1..2).map { channel -> channelName(context, channel).ifBlank { "Speaker $channel" } }

    /** Buzz the watch and notify when an external mic drops out mid-recording. */
    fun dropoutWarnings(context: Context): Boolean = prefs(context).getBoolean(KEY_DROPOUT_WARNINGS, true)

    fun setDropoutWarnings(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DROPOUT_WARNINGS, enabled).apply()
    }

    /**
     * Channels to record from [mic]: two when speaker channels are on and it's an external mic that
     * can deliver two (an empty channel list means any count), otherwise one.
     */
    fun channelsFor(context: Context, mic: AudioDeviceInfo?): Int {
        if (!speakerChannels(context) || mic == null || MicKind.of(mic)?.isExternal != true) return 1
        // A Bluetooth voice link is mono whatever the headset is.
        if (MicKind.of(mic) == MicKind.BLUETOOTH) return 1
        val counts = mic.channelCounts
        return if (counts.isEmpty() || 2 in counts) 2 else 1
    }

    /** The device a recording started now would capture from: the chosen mic, else Android's own pick. */
    fun recordingDevice(context: Context): AudioDeviceInfo? {
        val mics = availableMics(context)
        val key = micKey(context)
        return mics.firstOrNull { it.key == key }?.device
            ?: mics.firstOrNull { MicKind.of(it.device) == MicKind.USB }?.device
            ?: mics.firstOrNull { MicKind.of(it.device) == MicKind.WIRED }?.device
            ?: mics.firstOrNull { MicKind.of(it.device) == MicKind.BUILTIN }?.device
    }

    /** [AudioDeviceInfo.getAddress] only exists from Android 9; before that mics are told apart by type alone. */
    private fun addressOf(device: AudioDeviceInfo): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) device.address else ""

    /**
     * Which of the phone's own mics [active] (from MediaRecorder.getActiveMicrophones) are.
     * Positions are in metres from the bottom-left corner of the screen, z pointing out of it, so a
     * negative z is the back; top and bottom are relative to the phone's other front mics.
     */
    @RequiresApi(Build.VERSION_CODES.P)
    fun builtInPositions(context: Context, active: List<MicrophoneInfo>): List<MicPosition> {
        fun MicrophoneInfo.known() = type == AudioDeviceInfo.TYPE_BUILTIN_MIC &&
            position != MicrophoneInfo.POSITION_UNKNOWN
        val all = runCatching { context.getSystemService(AudioManager::class.java).microphones }
            .getOrDefault(emptyList()).filter { it.known() && it.position.z >= BACK_Z }
        val low = all.minOfOrNull { it.position.y } ?: 0f
        val high = all.maxOfOrNull { it.position.y } ?: 0f
        return active.filter { it.known() }.mapNotNull {
            when {
                it.position.z < BACK_Z -> MicPosition.BACK
                high - low < MIN_MIC_SPREAD -> null // one front mic, or no usable layout
                it.position.y >= (low + high) / 2 -> MicPosition.TOP
                else -> MicPosition.BOTTOM
            }
        }.distinct().sorted()
    }

    // A mic this far behind the screen plane (metres) is on the back; front mics differing by less
    // than MIN_MIC_SPREAD vertically can't be told apart as top and bottom.
    private const val BACK_Z = -0.002f
    private const val MIN_MIC_SPREAD = 0.02f

    private fun micLabel(context: Context, device: AudioDeviceInfo): String {
        val kind = context.getString(MicKind.of(device)?.labelRes ?: R.string.mic_usb)
        val name = if (isDji(context, device)) context.getString(R.string.mic_dji) else productName(device)
        // The address (a Bluetooth MAC, or "card=1;device=0" for USB) means nothing to the user.
        return if (name == null || name == kind) kind else "$kind ($name)"
    }

    /**
     * The device's own name, without the "USB-Audio - " that Android's USB audio driver puts in
     * front of every USB mic's; null if it has none.
     */
    private fun productName(device: AudioDeviceInfo): String? =
        device.productName?.toString()?.trim()?.removePrefix(USB_AUDIO_PREFIX)?.trim()?.ifBlank { null }

    /**
     * Whether [device] is a DJI receiver. Over USB it calls itself "Wireless Mic Rx", so it's known by
     * DJI's USB vendor id instead (a phone has one USB port, so a DJI device there is the mic);
     * over Bluetooth its name says DJI.
     */
    private fun isDji(context: Context, device: AudioDeviceInfo): Boolean {
        if (device.productName?.contains("DJI", ignoreCase = true) == true) return true
        if (MicKind.of(device) != MicKind.USB) return false
        val usb = context.getSystemService(UsbManager::class.java) ?: return false
        return runCatching { usb.deviceList.values.any { it.vendorId == DJI_USB_VENDOR_ID } }.getOrDefault(false)
    }

    private const val USB_AUDIO_PREFIX = "USB-Audio - "
    private const val DJI_USB_VENDOR_ID = 0x2CA3

    fun registerListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
