package com.pebblerecorder.app.transcription

import android.content.Context
import com.pebblerecorder.app.settings.TranscriptionPrefs
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

// 16 kHz samples in 30 minutes.
private const val LONG_RECORDING_SAMPLES = 30 * 60 * 16_000

/** Transcribes a recording on the device with whisper.cpp - no network, nothing leaves the phone. */
object WhisperTranscriber {
    // One transcription at a time: each loads a model and uses every fast core.
    private val lock = Any()

    /**
     * Long recordings fall back to Tiny (if downloaded and the user allows it) - a bigger model
     * could take longer than the recording itself. A speaker-labelling model is kept: the user
     * picked it for the labels.
     */
    private fun modelFor(context: Context, selected: WhisperModel, sampleCount: Int): WhisperModel =
        if (TranscriptionPrefs.tinyForLongRecordings(context) &&
            !selected.diarizes && selected != WhisperModel.TINY &&
            sampleCount > LONG_RECORDING_SAMPLES &&
            WhisperModels.isDownloaded(context, WhisperModel.TINY)
        ) WhisperModel.TINY else selected

    /** Stops the run in progress, if any; the cancelled job then ends at its next check. */
    fun cancel() = WhisperLib.setCancelled(true)

    /**
     * With [channels] (a two-mic recording - see [ChannelActivity]) each sentence is labelled with
     * whoever's mic was louder, named by [labels]; whisper's own speaker guessing is then skipped.
     */
    internal suspend fun transcribe(
        context: Context,
        audio: File,
        channels: ChannelActivity? = null,
        labels: List<String> = emptyList(),
    ): Result<String> =
        withContext(Dispatchers.Default) {
            runCatching {
                val selected = TranscriptionPrefs.whisperModel(context)
                check(WhisperModels.isDownloaded(context, selected)) {
                    "The ${selected.label} Whisper model isn't downloaded"
                }
                synchronized(lock) {
                    // A cancel that arrived while this was waiting for its turn left the flag set.
                    WhisperLib.setCancelled(false)
                    ensureActive()
                    TranscriptionStatus.begin(audio.name)
                    try {
                        val pcm = AudioDecoder.decode(audio)
                        ensureActive()
                        val cuts = SilenceTrimmer.TrimCuts()
                        val length = SilenceTrimmer.trim(pcm.data, pcm.size, cuts)
                        val model = modelFor(context, selected, length)
                        val modelFile = WhisperModels.file(context, model)
                        val handle = WhisperLib.init(modelFile.path)
                        check(handle != 0L) { "Could not load the ${model.label} Whisper model" }
                        try {
                            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                            val byChannel = channels != null
                            val diarize = model.diarizes && !byChannel
                            val text = WhisperLib.transcribe(
                                handle, pcm.data, length, threads, diarize, byChannel, TranscriptionStatus::progress,
                            ) ?: error("Whisper failed to transcribe the recording")
                            when {
                                channels != null -> {
                                    // Whisper's times are in the trimmed audio; the channel levels are in the original.
                                    val segments = parseTimedSegments(text).map {
                                        TimedSegment(cuts.toOriginalMs(it.startMs), cuts.toOriginalMs(it.endMs), it.text)
                                    }
                                    labelByChannel(segments, channels, labels)
                                }
                                diarize -> labelSpeakers(text)
                                else -> text.trim()
                            }
                        } finally {
                            WhisperLib.free(handle)
                        }
                    } finally {
                        TranscriptionStatus.end(audio.name)
                    }
                }
            }
        }
}
