package com.pebblerecorder.app.settings

import android.content.Context
import android.net.Uri
import com.pebblerecorder.app.recording.RecordingEntry
import com.pebblerecorder.app.recording.RecordingBackup
import com.pebblerecorder.app.recording.RecordingExport
import com.pebblerecorder.app.recording.RecordingFormat
import com.pebblerecorder.app.recording.RecordingLog
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray

private const val SETTINGS = "settings.json"
private const val RECORDINGS = "recordings.json"
private const val TRANSCRIPTS = "transcripts/"
private const val AUDIO = "audio/"

/** What [BackupArchive.restore] put back. [settings] is null if the input wasn't one of our backups. */
data class RestoreResult(val settings: Int?, val recordings: Int)

/**
 * A backup as one zip: settings.json, then recordings.json (the list), the transcripts, and
 * optionally the audio. The first two come first so a restore knows what the rest belongs to.
 */
object BackupArchive {

    fun write(context: Context, out: OutputStream, includeAudio: Boolean) {
        RecordingLog.load(context)
        val entries = RecordingLog.entries.value
        ZipOutputStream(out).use { zip ->
            zip.putText(SETTINGS, SettingsBackup.export(context))
            // The Uris are meaningless on another phone; restore rebuilds them.
            zip.putText(
                RECORDINGS,
                JSONArray(entries.map { RecordingLog.toJson(it.copy(audioUri = null, transcriptUri = null)) }).toString(),
            )
            for (entry in entries) {
                val text = RecordingExport.transcriptText(context, entry)
                if (text != null) zip.putText(TRANSCRIPTS + safe(entry.name), text)
                if (includeAudio) {
                    val input = RecordingExport.openAudio(context, entry.name, entry.audioUri) ?: continue
                    input.use {
                        zip.putNextEntry(ZipEntry(AUDIO + safe(entry.name)))
                        it.copyTo(zip)
                        zip.closeEntry()
                    }
                }
            }
        }
    }

    /**
     * Restores a backup that's either a zip or the older bare settings JSON. Recordings already in
     * the list are left alone; the rest are delivered to the current recording folder.
     */
    fun restore(context: Context, input: InputStream): RestoreResult {
        val bytes = input.buffered()
        bytes.mark(4)
        val isZip = looksLikeZip(bytes.read(), bytes.read())
        bytes.reset()
        if (!isZip) return RestoreResult(SettingsBackup.import(context, bytes.readBytes().toString(Charsets.UTF_8)), 0)

        RecordingLog.load(context)
        var settings: Int? = null
        var listed = emptyList<RecordingEntry>()
        val known = RecordingLog.entries.value.map { it.name }.toSet()
        val restored = linkedMapOf<String, RecordingEntry>()
        ZipInputStream(bytes).use { zip ->
            while (true) {
                val item = zip.nextEntry ?: break
                val name = item.name
                when {
                    name == SETTINGS -> settings = SettingsBackup.import(context, zip.readBytes().toString(Charsets.UTF_8))
                    name == RECORDINGS -> listed = runCatching {
                        val array = JSONArray(zip.readBytes().toString(Charsets.UTF_8))
                        (0 until array.length()).map { RecordingLog.fromJson(array.getJSONObject(it)) }
                    }.getOrDefault(emptyList()).filter { it.name !in known }
                    name.startsWith(TRANSCRIPTS) || name.startsWith(AUDIO) -> {
                        val isAudio = name.startsWith(AUDIO)
                        val file = safe(name.substringAfter('/'))
                        val entry = restored[file] ?: listed.firstOrNull { it.name == file } ?: continue
                        val uri = if (isAudio) deliverAudio(context, zip, file) else {
                            val text = zip.readBytes().toString(Charsets.UTF_8)
                            RecordingBackup.keepTranscript(context, file, text)
                            RecordingExport.deliverText(context, file, text)
                        }
                        restored[file] = if (isAudio) entry.copy(audioUri = uri?.toString()) else entry.copy(transcriptUri = uri?.toString())
                    }
                }
            }
        }
        // Oldest first, so the newest ends up at the top of the list.
        val all = (listed.filter { it.name !in restored } + restored.values).sortedBy { it.recordedAtMs }
        all.forEach { RecordingLog.add(context, it) }
        return RestoreResult(settings, all.size)
    }

    private fun deliverAudio(context: Context, zip: InputStream, name: String): Uri? {
        val temp = File(context.cacheDir, name)
        return try {
            temp.outputStream().use { zip.copyTo(it) }
            val uri = RecordingExport.deliver(context, temp, name, RecordingFormat.mimeTypeOf(name))
            // Keep the private copy too, like any recording, so it can be re-transcribed.
            RecordingBackup.keep(context, temp, name)
            uri
        } finally {
            temp.delete()
        }
    }

    private fun ZipOutputStream.putText(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    /** A bare file name - never a path, so a crafted archive can't write outside the cache. */
    internal fun safe(name: String) = name.substringAfterLast('/').substringAfterLast('\\').ifEmpty { "recording" }

    /** Zip files start with "PK"; the older backup was a bare JSON object. */
    internal fun looksLikeZip(first: Int, second: Int) = first == 'P'.code && second == 'K'.code
}
