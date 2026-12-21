package com.pebblerecorder.app.transcription

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.pebblerecorder.app.R
import com.pebblerecorder.app.recording.MAX_TEXT
import com.pebblerecorder.app.recording.RecordingBackup
import com.pebblerecorder.app.recording.RecordingEntry
import com.pebblerecorder.app.recording.RecordingFormat
import com.pebblerecorder.app.recording.RecordingLog
import com.pebblerecorder.app.recording.RecordingQuality
import com.pebblerecorder.app.recording.RecordingSettings
import com.pebblerecorder.app.recording.normalizeTags
import com.pebblerecorder.app.recording.RecordingTarget
import com.pebblerecorder.app.recording.TranscriptState
import com.pebblerecorder.app.recording.createRecordingTarget
import com.pebblerecorder.app.recording.transcriptNameFor
import com.pebblerecorder.app.settings.GeminiPrefs
import com.pebblerecorder.app.settings.TranscriptionEngine
import com.pebblerecorder.app.settings.TranscriptionPrefs
import com.pebblerecorder.app.ui.MainActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val TAG = "TranscriptionPipeline"
private const val TRANSCRIPTION_CHANNEL_ID = "transcription"
// Failure notifications are keyed off the recording name (offset from this base) so a repeated
// failure for the same file updates in place while different files each get their own.
private const val TRANSCRIPTION_FAILURE_NOTIFICATION_BASE_ID = 100
private const val TRANSCRIPT_READY_NOTIFICATION_BASE_ID = 100_000
private const val PREVIEW_LENGTH = 160
private const val MAX_SHARE_CHARS = 200_000

/**
 * What happens to a recording once it has stopped: optionally transcribed (Gemini, OpenAI or on-device Whisper), then
 * delivered to the recording folder. Recordings stay in private storage until then, so a
 * folder-watcher sees the audio and its transcript appear together.
 */
class TranscriptionPipeline(private val context: Context, private val scope: CoroutineScope) {

    /**
     * Finished recordings not yet copied to the recording folder (still transcribing, or copying).
     * Tracked so [deliverPending] can still deliver them if the service is torn down mid-transcription.
     */
    private val pending = CopyOnWriteArraySet<RecordingTarget>()

    /** The running transcription of each recording, so [cancel] can stop it. */
    private val jobs = ConcurrentHashMap<String, Job>()

    /** Told (true/false) whenever a transcription finishes or fails, e.g. so the watch can buzz. */
    var onFinished: ((Boolean) -> Unit)? = null

    init {
        TranscriptionProgressNotification(context).start(scope)
        // IMPORTANCE_LOW: shows in the shade but never makes a sound or a heads-up - the failure
        // notice is informational, not urgent.
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                TRANSCRIPTION_CHANNEL_ID,
                context.getString(R.string.transcription_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    /**
     * If transcription is on, transcribes [target] with the chosen engine (cloud engines retry
     * transient failures - see [withRetries]) and writes the transcript sibling; then finalizes the
     * recording. The recording is finalized even when transcription ultimately fails - a missing
     * transcript shouldn't cost the user their audio. Progress is tracked in [RecordingLog] for the
     * main screen's list.
     */
    fun finish(
        target: RecordingTarget,
        location: Location?,
        bookmarks: List<Int> = emptyList(),
        quality: RecordingQuality? = RecordingSettings.quality(context),
    ) {
        pending.add(target)
        val name = target.displayName
        RecordingLog.load(context)
        // A recording picked up again after an interruption keeps the time it was made.
        val recordedAt = RecordingLog.entries.value.firstOrNull { it.name == name }?.recordedAtMs
            ?: System.currentTimeMillis()
        val enabled = GeminiPrefs.isEnabled(context)
        RecordingLog.add(
            context,
            RecordingEntry(
                name = name,
                recordedAtMs = recordedAt,
                durationSec = durationSeconds(target.file),
                sizeBytes = target.file.length(),
                quality = quality?.name,
                transcript = if (enabled) TranscriptState.PENDING else TranscriptState.NONE,
            ),
        )
        launchTracked(name, undo = { it.copy(transcript = TranscriptState.NONE) }) {
            try {
                if (enabled) {
                    transcribe(target.uri, target.file, bookmarks = bookmarks)
                        .also { ensureActive() }
                        .onSuccess { transcript ->
                            val address = location?.let { runCatching { reverseGeocode(it) }.getOrNull() }
                            val locationTag = address?.getAddressLine(0)
                                ?.filter { it.isLetterOrDigit() }?.takeIf { it.isNotEmpty() }?.let { "#$it" }
                            val place = address?.let { it.locality ?: it.subAdminArea ?: it.adminArea }
                            if (place != null) RecordingLog.update(context, name) { it.copy(place = place) }
                            val markdown = transcriptMarkdown(
                                transcript, recordedAt, location?.latitude, location?.longitude,
                                locationTag, summaryFor(name, transcript)?.text, bookmarks,
                            )
                            target.transcriptFile.writeText(markdown)
                            Log.d(TAG, "Transcribed $name")
                            markTranscribed(name, transcript, markdown)
                        }
                        .onFailure { markFailed(name, it) }
                }
            } finally {
                val totalBytes = target.file.length() +
                    (if (target.transcriptFile.exists()) target.transcriptFile.length() else 0L)
                val delivery = target.finalize(context)
                RecordingLog.update(context, name) {
                    it.copy(
                        sizeBytes = totalBytes.takeIf { b -> b > 0L } ?: it.sizeBytes,
                        audioUri = delivery?.audioUri?.toString(),
                        transcriptUri = delivery?.transcriptUri?.toString(),
                    )
                }
                pending.remove(target)
            }
        }
    }

    /**
     * Runs [block] as the transcription job of [name]. If it is cancelled, [undo] puts the list
     * entry back from "transcribing" - the block's own `finally` still runs, so audio is delivered.
     */
    private fun launchTracked(name: String, undo: (RecordingEntry) -> RecordingEntry, block: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: CancellationException) {
                RecordingLog.update(context, name, undo)
                throw e
            }
        }
        jobs[name] = job
        job.invokeOnCompletion { jobs.remove(name, job) }
    }

    /** Stops the transcription of [name], whether it is running or still waiting its turn. */
    fun cancel(name: String) {
        jobs[name]?.cancel()
        // The on-device engine is native code that only stops when told to. Telling it while a
        // different recording runs would stop the wrong one, so only when this one is running or idle.
        val running = TranscriptionStatus.active.value?.name
        if (running == null || running == name) WhisperTranscriber.cancel()
    }

    /**
     * Transcribes the already-delivered recording [name] again - after a failure, or with a
     * different [engine] - copying its audio back out of the recording folder. An existing
     * transcript is overwritten in place. Fails if a sync tool has since taken the audio away.
     */
    fun retry(name: String, engine: TranscriptionEngine? = null) {
        val entry = RecordingLog.entries.value.firstOrNull { it.name == name } ?: return
        val audioUri = entry.audioUri?.let(Uri::parse)
        val backup = RecordingBackup.audio(context, name)
        if (audioUri == null && !backup.exists()) {
            markFailed(name, IllegalStateException("The audio file isn't in the recording folder"))
            return
        }
        RecordingLog.update(context, name) { it.copy(transcript = TranscriptState.PENDING, error = null, tooLarge = false) }
        // Cancelling puts the entry back as it was: a good transcript stays, a failure stays a failure.
        val undo = { e: RecordingEntry -> e.copy(transcript = entry.transcript, error = entry.error, tooLarge = entry.tooLarge) }
        launchTracked(name, undo) {
            val audio = File(context.cacheDir, name)
            val transcriptFile = File(context.cacheDir, transcriptNameFor(name))
            try {
                // The private backup first: a sync tool may have taken the file out of the folder.
                val copied = runCatching {
                    if (backup.length() > 0L) {
                        backup.copyTo(audio, overwrite = true)
                    } else {
                        context.contentResolver.openInputStream(audioUri!!)!!.use { input ->
                            audio.outputStream().use { input.copyTo(it) }
                        }
                    }
                }
                if (copied.isFailure) {
                    markFailed(name, IllegalStateException("The audio file isn't in the recording folder any more"))
                    return@launchTracked
                }
                transcribe(Uri.fromFile(audio), audio, engine ?: TranscriptionPrefs.engine(context))
                    .also { ensureActive() }
                    .onSuccess { transcript ->
                        val markdown = transcriptMarkdown(
                            transcript, entry.recordedAtMs, null, null, null, summaryFor(name, transcript)?.text, emptyList(),
                        )
                        val existing = entry.transcriptUri?.let(Uri::parse)
                        val written = if (existing != null && TranscriptFiles.write(context, existing, markdown)) {
                            existing
                        } else {
                            transcriptFile.writeText(markdown)
                            createRecordingTarget(context, name)
                                ?.copyToDestination(context, transcriptFile, transcriptFile.name, "text/markdown")
                        }
                        RecordingBackup.keepTranscript(context, name, markdown)
                        RecordingLog.update(context, name) { it.copy(transcriptUri = written?.toString()) }
                        markTranscribed(name, transcript, markdown)
                    }
                    .onFailure { markFailed(name, it) }
            } finally {
                audio.delete()
                transcriptFile.delete()
            }
        }
    }

    /**
     * The summary to put above the transcript, or null if summaries are off or the provider
     * failed. The outcome is recorded on the list entry so a failure shows on the row, and the
     * tags the model chose are added to the entry's own.
     */
    private suspend fun summaryFor(name: String, transcript: String, force: Boolean = false): Summarizer.Summary? {
        if (!force && !TranscriptionPrefs.summaryEnabled(context)) {
            RecordingLog.update(context, name) { it.copy(summaryError = null) }
            return null
        }
        val result = Summarizer.summarize(context, transcript)
        result.onFailure { Log.w(TAG, "Summary failed", it) }
        RecordingLog.update(context, name) {
            it.copy(
                summaryError = result.exceptionOrNull()?.let { e -> e.message ?: e.javaClass.simpleName },
                tags = normalizeTags(it.tags + result.getOrNull()?.tags.orEmpty()),
            )
        }
        return result.getOrNull()
    }

    /** The saved transcript file of [name]: the private backup copy, else the delivered file. */
    private fun savedTranscript(name: String, uri: Uri?): String? =
        RecordingBackup.transcript(context, name).takeIf { it.length() > 0L }?.readText()
            ?: uri?.let { TranscriptFiles.read(context, it) }

    /** Has the summary provider choose tags for the saved transcript of [name]; they are added to its own. */
    fun autoTag(name: String) {
        val entry = RecordingLog.entries.value.firstOrNull { it.name == name } ?: return
        scope.launch(Dispatchers.IO) {
            val saved = savedTranscript(name, entry.transcriptUri?.let(Uri::parse))
                ?: return@launch toast(context.getString(R.string.auto_tag_failed_toast, "no transcript"))
            toast(context.getString(R.string.auto_tagging_toast))
            val inUse = RecordingLog.entries.value.flatMap { it.tags }.distinct().sorted()
            Summarizer.suggestTags(context, splitTranscriptMarkdown(saved).transcript, inUse)
                .onSuccess { tags ->
                    RecordingLog.update(context, name) { it.copy(tags = normalizeTags(it.tags + tags)) }
                    toast(context.getString(R.string.auto_tag_done_toast))
                }
                .onFailure {
                    Log.w(TAG, "Auto tag failed", it)
                    toast(context.getString(R.string.auto_tag_failed_toast, it.message ?: it.javaClass.simpleName))
                }
        }
    }

    /**
     * Writes a summary into the already-saved transcript of [name], without transcribing again.
     * Works from the private backup copy, falling back to the delivered file.
     */
    fun retrySummary(name: String) {
        val entry = RecordingLog.entries.value.firstOrNull { it.name == name } ?: return
        scope.launch(Dispatchers.IO) {
            val uri = entry.transcriptUri?.let(Uri::parse)
            val saved = savedTranscript(name, uri)
            if (saved == null) {
                RecordingLog.update(context, name) {
                    it.copy(summaryError = "The transcript file isn't in the recording folder any more")
                }
                return@launch
            }
            RecordingLog.update(context, name) { it.copy(summaryError = null) }
            val parts = splitTranscriptMarkdown(saved)
            toast(context.getString(R.string.summarizing_toast))
            // Asked for by hand, so it runs even with summaries off for new recordings.
            val summary = summaryFor(name, parts.transcript, force = true)?.text
            if (summary == null) {
                val why = RecordingLog.entries.value.firstOrNull { it.name == name }?.summaryError ?: ""
                toast(context.getString(R.string.summary_failed_toast, why))
                return@launch
            }
            val markdown = TranscriptParts(parts.head, summary, parts.transcript, parts.bookmarks).markdown()
            if (uri != null) TranscriptFiles.write(context, uri, markdown)
            RecordingBackup.keepTranscript(context, name, markdown)
            RecordingLog.update(context, name) { it.copy(text = markdown.take(MAX_TEXT)) }
            toast(context.getString(R.string.summary_added_toast))
        }
    }

    /**
     * Puts the recording [name] and its transcript back into the recording folder from the private
     * backup, e.g. after a sync tool took them away or the copy failed. A file still at its
     * delivered location is left alone, so this never makes a "name (1)" duplicate of it.
     */
    fun reExport(name: String) {
        val entry = RecordingLog.entries.value.firstOrNull { it.name == name } ?: return
        scope.launch(Dispatchers.IO) {
            val audio = RecordingBackup.audio(context, name)
            if (audio.length() == 0L) return@launch toast(context.getString(R.string.re_export_no_backup_toast))
            val target = createRecordingTarget(context, name)
                ?: return@launch toast(context.getString(R.string.re_export_failed_toast))
            fun stillThere(uri: String?) = uri != null && runCatching {
                context.contentResolver.openAssetFileDescriptor(Uri.parse(uri), "r")?.use { it.length != 0L } == true
            }.getOrDefault(false)

            var audioUri = entry.audioUri
            var transcriptUri = entry.transcriptUri
            var copied = 0
            var failed = false
            if (!stillThere(audioUri)) {
                val uri = target.copyToDestination(context, audio, name, RecordingFormat.mimeTypeOf(name))
                if (uri != null) { audioUri = uri.toString(); copied++ } else failed = true
            }
            val transcript = RecordingBackup.transcript(context, name)
            if (transcript.length() > 0L && !stillThere(transcriptUri)) {
                val uri = target.copyToDestination(context, transcript, transcript.name, "text/markdown")
                if (uri != null) { transcriptUri = uri.toString(); copied++ } else failed = true
            }
            RecordingLog.update(context, name) { it.copy(audioUri = audioUri, transcriptUri = transcriptUri) }
            toast(
                when {
                    failed -> context.getString(R.string.re_export_failed_toast)
                    copied == 0 -> context.getString(R.string.re_export_already_there_toast)
                    else -> context.getString(R.string.re_export_done_toast)
                },
            )
        }
    }

    private suspend fun toast(message: String) = withContext(Dispatchers.Main) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private suspend fun transcribe(
        uri: Uri,
        file: File,
        engine: TranscriptionEngine = TranscriptionPrefs.engine(context),
        bookmarks: List<Int> = emptyList(),
    ): Result<String> {
        val channels = if (engine == TranscriptionEngine.OPENAI) null else speakerChannels(file)
        val labels = RecordingSettings.channelLabels(context)
        return when (engine) {
            TranscriptionEngine.GEMINI -> tracked(file, "Gemini") {
                GeminiTranscriber.transcribe(context, uri, bookmarks, channels?.let { SpeakerTimeline(it.turns(), labels) })
            }
            // OpenAI's transcription models don't label speakers at all, so there's nothing to steer.
            TranscriptionEngine.OPENAI -> tracked(file, "OpenAI") { OpenAiTranscriber.transcribe(context, uri) }
            TranscriptionEngine.WHISPER -> WhisperTranscriber.transcribe(context, file, channels, labels)
        }
    }

    /**
     * How loud each channel is over time, if speaker channels are on and [file] holds two genuinely
     * different channels (one person per mic); null otherwise, and the engine labels speakers its own way.
     */
    private suspend fun speakerChannels(file: File): ChannelActivity? {
        if (!RecordingSettings.speakerChannels(context) || AudioDecoder.channelCount(file) != 2) return null
        return withContext(Dispatchers.Default) {
            runCatching { AudioDecoder.meterChannels(file).result() }
                .onFailure { Log.w(TAG, "Couldn't measure the channels of ${file.name}", it) }
                .getOrNull()
                ?.takeIf { it.isDistinct }
                .also { Log.d(TAG, "Speaker channels for ${file.name}: ${if (it != null) "two mics" else "not usable"}") }
        }
    }

    /** Shows [file] as in progress with a cloud engine for as long as [block] runs. */
    private suspend fun tracked(file: File, engine: String, block: suspend () -> Result<String>): Result<String> {
        TranscriptionStatus.begin(file.name, engine)
        try {
            return block()
        } finally {
            TranscriptionStatus.end(file.name)
        }
    }

    private fun markTranscribed(name: String, transcript: String, markdown: String = transcript) {
        RecordingLog.update(context, name) {
            it.copy(
                transcript = TranscriptState.DONE,
                preview = previewOf(transcript),
                text = markdown.take(MAX_TEXT),
                error = null,
                tooLarge = false,
            )
        }
        notifyReady(name, transcript)
        onFinished?.invoke(true)
    }

    private fun markFailed(name: String, error: Throwable) {
        Log.e(TAG, "Gave up transcribing $name", error)
        RecordingLog.update(context, name) {
            it.copy(
                transcript = TranscriptState.FAILED,
                error = error.message ?: error.javaClass.simpleName,
                tooLarge = error is RecordingTooLargeException,
            )
        }
        notifyFailed(name, error)
        onFinished?.invoke(false)
    }

    private fun durationSeconds(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L).div(1000).toInt()
        } catch (e: Exception) {
            0
        } finally {
            retriever.release()
        }
    }

    /** The first line or so of the transcript, minus speaker markup, for the list. */
    private fun previewOf(transcript: String): String =
        transcript.replace("**", "").replace(Regex("\\s+"), " ").trim().take(PREVIEW_LENGTH)

    /** Delivers recordings still waiting on a transcript - they won't get one now, but the audio shouldn't stay stuck in private storage. */
    fun deliverPending() {
        pending.forEach { runCatching { it.finalize(context) } }
        pending.clear()
    }

    private suspend fun reverseGeocode(location: Location): Address? {
        if (!Geocoder.isPresent()) {
            return null
        }
        return getFirstAddress(Geocoder(context, Locale.getDefault()), location)
    }

    private suspend fun getFirstAddress(geocoder: Geocoder, location: Location): Address? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return suspendCancellableCoroutine { continuation ->
                geocoder.getFromLocation(location.latitude, location.longitude, 1) { addresses ->
                    continuation.resume(addresses.firstOrNull())
                }
            }
        }
        @Suppress("DEPRECATION")
        return withContext(Dispatchers.IO) {
            runCatching { geocoder.getFromLocation(location.latitude, location.longitude, 1)?.firstOrNull() }
                .getOrNull()
        }
    }

    private fun canNotify() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

    /** Posts a silent "transcript ready" notification whose Share action sends the text on. */
    private fun notifyReady(recordingName: String, transcript: String) {
        if (!canNotify()) return
        val notificationId = TRANSCRIPT_READY_NOTIFICATION_BASE_ID + (recordingName.hashCode() and 0xFFFF)
        val share = PendingIntent.getActivity(
            context,
            notificationId,
            Intent.createChooser(
                Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    // Intent extras travel through binder, which has a ~1 MB cap.
                    .putExtra(Intent.EXTRA_TEXT, transcript.take(MAX_SHARE_CHARS)),
                null,
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, TRANSCRIPTION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.transcript_ready_notification_title))
            .setContentText(previewOf(transcript))
            .setStyle(NotificationCompat.BigTextStyle().bigText(previewOf(transcript)))
            .addAction(0, context.getString(R.string.share_button), share)
            .setAutoCancel(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(
                PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
        context.getSystemService(NotificationManager::class.java).notify(notificationId, notification)
    }

    /** Posts a silent notification with the error after transcription has exhausted its retries. */
    private fun notifyFailed(recordingName: String, error: Throwable) {
        if (!canNotify()) return
        val detail = error.message ?: error.javaClass.simpleName
        val fullMessage = "$recordingName\n\n$detail"
        val notificationId = TRANSCRIPTION_FAILURE_NOTIFICATION_BASE_ID + (recordingName.hashCode() and 0xFFFF)
        // Tapping the notification opens MainActivity, which shows this text in a dialog. The
        // per-notification request code + FLAG_UPDATE_CURRENT keep each recording's error distinct.
        val contentIntent = PendingIntent.getActivity(
            context,
            notificationId,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_TRANSCRIPTION_ERROR, fullMessage)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, TRANSCRIPTION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.transcription_failed_notification_title))
            .setContentText(recordingName)
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullMessage))
            .setAutoCancel(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(notificationId, notification)
    }
}
