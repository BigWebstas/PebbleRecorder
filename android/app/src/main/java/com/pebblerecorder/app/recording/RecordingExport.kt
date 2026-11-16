package com.pebblerecorder.app.recording

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.pebblerecorder.app.settings.RecordingFolderPrefs
import com.pebblerecorder.app.transcription.TranscriptFiles
import java.io.File

/** What a re-export did: files written, and files that couldn't be (their source is gone). */
data class ReexportResult(val exported: Int, val skipped: Int, val failed: Int)

object RecordingExport {

    /**
     * Copies every recording and transcript the list knows about into the current recording
     * folder (or Downloads/PebbleRecorder), e.g. after the folder was changed or a sync tool
     * emptied it. Files already in the destination are left alone; audio that's no longer
     * readable is skipped; a transcript whose file is gone is rebuilt from the text the list kept.
     */
    fun reexportAll(context: Context): ReexportResult {
        RecordingLog.load(context)
        var exported = 0
        var skipped = 0
        var failed = 0
        for (entry in RecordingLog.entries.value) {
            val audio = entry.audioUri?.let(Uri::parse)
            if (audio != null && !isInDestination(context, audio)) {
                when (val uri = copyAudio(context, audio, entry.name)) {
                    null -> failed++
                    else -> { exported++; RecordingLog.update(context, entry.name) { it.copy(audioUri = uri.toString()) } }
                }
            } else if (audio == null) {
                skipped++
            }

            val transcript = entry.transcriptUri?.let(Uri::parse)
            if (transcript != null && isInDestination(context, transcript)) continue
            val text = transcript?.let { TranscriptFiles.read(context, it) } ?: entry.text ?: continue
            when (val uri = deliverText(context, entry.name, text)) {
                null -> failed++
                else -> { exported++; RecordingLog.update(context, entry.name) { it.copy(transcriptUri = uri.toString()) } }
            }
        }
        return ReexportResult(exported, skipped, failed)
    }

    /** Copies [name]'s audio from [source] to the destination; the new Uri, or null on failure. */
    private fun copyAudio(context: Context, source: Uri, name: String): Uri? {
        val temp = File(context.cacheDir, name)
        return try {
            val readable = runCatching {
                context.contentResolver.openInputStream(source)?.use { input -> temp.outputStream().use { input.copyTo(it) } }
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
