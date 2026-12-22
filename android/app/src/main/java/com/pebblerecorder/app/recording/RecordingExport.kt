package com.pebblerecorder.app.recording

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.pebblerecorder.app.settings.RecordingFolderPrefs
import com.pebblerecorder.app.transcription.TranscriptFiles
import java.io.File

/** What a re-export did: files written, recordings with no audio left anywhere, and files that couldn't be written. */
data class ReexportResult(val exported: Int, val skipped: Int, val failed: Int) {
    operator fun plus(o: ReexportResult) = ReexportResult(exported + o.exported, skipped + o.skipped, failed + o.failed)
}

object RecordingExport {

    /**
     * Copies every recording and transcript the list knows about into the current recording
     * folder (or Downloads/PebbleRecorder), e.g. after the folder was changed or a sync tool
     * emptied it. See [reexport] for what each recording gets.
     */
    fun reexportAll(context: Context): ReexportResult {
        RecordingLog.load(context)
        return RecordingLog.entries.value.fold(ReexportResult(0, 0, 0)) { sum, entry -> sum + reexport(context, entry) }
    }

    /**
     * Copies [entry]'s audio and transcript into the current recording folder, from the private
     * backup first, then the delivered file; a transcript with neither is rebuilt from the text the
     * list kept. A file is left alone only if it is still readable inside the current folder, so
     * this never makes a "name (1)" duplicate, but it does fill a folder a sync tool emptied and a
     * newly chosen folder. The list entry is pointed at the new files.
     */
    fun reexport(context: Context, entry: RecordingEntry): ReexportResult {
        var exported = 0
        var skipped = 0
        var failed = 0
        val audio = entry.audioUri?.let(Uri::parse)
        if (audio == null || !alreadyThere(context, audio)) {
            if (audio == null && !RecordingBackup.hasAudio(context, entry.name)) {
                skipped++
            } else {
                when (val uri = copyAudio(context, audio, entry.name)) {
                    null -> failed++
                    else -> { exported++; RecordingLog.update(context, entry.name) { it.copy(audioUri = uri.toString()) } }
                }
            }
        }

        val transcript = entry.transcriptUri?.let(Uri::parse)
        if (transcript == null || !alreadyThere(context, transcript)) {
            transcriptText(context, entry)?.let { text ->
                when (val uri = deliverText(context, entry.name, text)) {
                    null -> failed++
                    else -> { exported++; RecordingLog.update(context, entry.name) { it.copy(transcriptUri = uri.toString()) } }
                }
            }
        }
        return ReexportResult(exported, skipped, failed)
    }

    /** [uri] is in the current destination and can still be read, so copying it again would duplicate it. */
    private fun alreadyThere(context: Context, uri: Uri) = isInDestination(context, uri) && isReadable(context, uri)

    private fun isReadable(context: Context, uri: Uri) = runCatching {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length != 0L } == true
    }.getOrDefault(false)

    /** The transcript's full text: the private backup first, then the delivered file, then the list's cut-down copy. */
    internal fun transcriptText(context: Context, entry: RecordingEntry): String? =
        RecordingBackup.transcript(context, entry.name).takeIf { it.length() > 0L }?.readText()
            ?: entry.transcriptUri?.let { TranscriptFiles.read(context, Uri.parse(it)) }
            ?: entry.text

    /** Opens [entry]'s audio: the private backup first (a sync tool may have emptied the folder), then its delivered Uri. */
    internal fun openAudio(context: Context, name: String, uri: String?): java.io.InputStream? {
        val backup = RecordingBackup.audio(context, name)
        if (backup.length() > 0L) return backup.inputStream()
        return uri?.let { runCatching { context.contentResolver.openInputStream(Uri.parse(it)) }.getOrNull() }
    }

    /** Copies [name]'s audio (backup or [source]) to the destination; the new Uri, or null on failure. */
    private fun copyAudio(context: Context, source: Uri?, name: String): Uri? {
        val temp = File(context.cacheDir, name)
        return try {
            val readable = runCatching {
                openAudio(context, name, source?.toString())?.use { input -> temp.outputStream().use { input.copyTo(it) } }
            }.getOrNull()
            if (readable == null) null else deliver(context, temp, name, RecordingFormat.mimeTypeOf(name))
        } finally {
            temp.delete()
        }
    }

    internal fun deliverText(context: Context, audioName: String, text: String): Uri? {
        val name = transcriptNameFor(audioName)
        val temp = File(context.cacheDir, name)
        return try {
            temp.writeText(text)
            deliver(context, temp, name, "text/markdown")
        } finally {
            temp.delete()
        }
    }

    internal fun deliver(context: Context, source: File, name: String, mimeType: String): Uri? =
        createRecordingTarget(context, name)?.copyToDestination(context, source, name, mimeType)

    /** A SAF document Uri belongs to a tree Uri when it extends it with "/document/...". */
    internal fun isInTree(documentUri: String, treeUri: String) = documentUri.startsWith("$treeUri/document/")

    /** True if [uri] is already a file in the current destination, so copying it would duplicate it. */
    private fun isInDestination(context: Context, uri: Uri): Boolean {
        val folder = RecordingFolderPrefs.get(context)
        if (folder != null) {
            return isInTree(uri.toString(), folder.toString())
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || DocumentsContract.isDocumentUri(context, uri)) return false
        return runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use {
                it.moveToFirst() && it.getString(0)?.startsWith("Download/PebbleRecorder") == true
            }
        }.getOrNull() == true
    }
}
