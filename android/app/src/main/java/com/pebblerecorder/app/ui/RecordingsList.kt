package com.pebblerecorder.app.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.media.MediaPlayer
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.pebblerecorder.app.R
import com.pebblerecorder.app.connectivity.PebbleListenerService
import com.pebblerecorder.app.recording.RecordingBackup
import com.pebblerecorder.app.recording.RecordingEntry
import com.pebblerecorder.app.recording.RecordingLog
import com.pebblerecorder.app.recording.RecordingQuality
import com.pebblerecorder.app.recording.RecordingSort
import com.pebblerecorder.app.recording.RecordingView
import com.pebblerecorder.app.recording.allPlaces
import com.pebblerecorder.app.recording.allTags
import com.pebblerecorder.app.recording.normalizeTags
import com.pebblerecorder.app.recording.TranscriptState
import com.pebblerecorder.app.recording.createRecordingTarget
import com.pebblerecorder.app.recording.transcriptNameFor
import com.pebblerecorder.app.settings.TranscriptionEngine
import com.pebblerecorder.app.transcription.TranscriptFiles
import com.pebblerecorder.app.transcription.renameSpeakers
import com.pebblerecorder.app.transcription.speakersIn
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SHOWN = 10
private const val MENU_RENAME = 100
private const val MENU_DELETE = 101
private const val MENU_TAGS = 102
private const val MENU_CANCEL = 103
private const val MENU_RE_EXPORT = 104
// Menu order values must fit in 16 bits; this is above every other item so Delete is always last.
private const val MENU_DELETE_ORDER = 1000

/**
 * The "Recent recordings" list on the main screen: when, how long, a transcript preview and its
 * status, with play, share and retry. Rows are rebuilt whenever [RecordingLog] changes - there are
 * only a handful.
 */
class RecordingsList(
    private val activity: AppCompatActivity,
    private val container: LinearLayout,
    private val empty: TextView,
    private val searchLayout: View,
    searchInput: EditText,
    private val filters: View,
    private val sortChip: Chip,
    private val tagChip: Chip,
    private val qualityChip: Chip,
    private val placeChip: Chip,
    private val storageBar: LinearProgressIndicator,
    private val storageText: TextView,
) {
    private var entries: List<RecordingEntry> = emptyList()
    private var filter = RecordingView()
    private var player: MediaPlayer? = null
    private var playing: String? = null

    init {
        searchInput.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    filter = filter.copy(query = s?.toString().orEmpty().trim())
                    render()
                }
            },
        )
        sortChip.setOnClickListener { pickSort() }
        tagChip.setOnClickListener {
            pick(R.string.filter_tag, entries.allTags(), filter.tag, { it }) { filter = filter.copy(tag = it) }
        }
        qualityChip.setOnClickListener {
            val used = RecordingQuality.entries.map { it.name }.filter { q -> entries.any { it.quality == q } }
            pick(R.string.filter_quality, used, filter.quality, ::qualityLabel) { filter = filter.copy(quality = it) }
        }
        placeChip.setOnClickListener {
            pick(R.string.filter_location, entries.allPlaces(), filter.place, { it }) { filter = filter.copy(place = it) }
        }
    }

    private fun qualityLabel(name: String) = name.lowercase().replaceFirstChar { it.uppercase() }

    private fun pickSort() {
        val sorts = RecordingSort.entries
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.sort_title)
            .setSingleChoiceItems(sorts.map { sortLabel(it) }.toTypedArray(), sorts.indexOf(filter.sort)) { dialog, which ->
                filter = filter.copy(sort = sorts[which])
                dialog.dismiss()
                render()
            }
            .show()
    }

    private fun sortLabel(sort: RecordingSort) = activity.getString(
        when (sort) {
            RecordingSort.NEWEST -> R.string.sort_newest
            RecordingSort.OLDEST -> R.string.sort_oldest
            RecordingSort.QUALITY -> R.string.sort_quality
            RecordingSort.LOCATION -> R.string.sort_location
            RecordingSort.TAG -> R.string.sort_tag
        },
    )

    /** A one-choice list of [values] (plus "Any") for a filter; [apply] stores the pick and the list redraws. */
    private fun pick(title: Int, values: List<String>, current: String?, label: (String) -> String, apply: (String?) -> Unit) {
        if (values.isEmpty()) {
            Toast.makeText(activity, R.string.filter_none_yet, Toast.LENGTH_SHORT).show()
            return
        }
        val items = listOf<String?>(null) + values
        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setSingleChoiceItems(
                items.map { it?.let(label) ?: activity.getString(R.string.filter_any) }.toTypedArray(),
                items.indexOf(current).coerceAtLeast(0),
            ) { dialog, which ->
                apply(items[which])
                dialog.dismiss()
                render()
            }
            .show()
    }

    fun show(newEntries: List<RecordingEntry>) {
        entries = newEntries
        render()
    }

    /** Stops playback; call when the screen goes away. */
    fun release() {
        stopPlayback()
    }

    private fun render() {
        searchLayout.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        filters.visibility = searchLayout.visibility
        bindFilterChips()
        // Searching or filtering looks through everything kept; otherwise just the newest few.
        val ordered = filter.apply(entries)
        val shown = if (filter.isFiltering || filter.sort != RecordingSort.NEWEST) ordered else ordered.take(SHOWN)
        empty.setText(if (entries.isEmpty()) R.string.recordings_empty else R.string.recordings_no_match)
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        container.removeAllViews()
        val inflater = LayoutInflater.from(activity)
        shown.forEach { entry -> container.addView(row(inflater, entry)) }
        updateStorageBar()
    }

    private fun updateStorageBar() {
        val currentEntries = entries
        activity.lifecycleScope.launch {
            val (recordingsBytes, usedBytes, freeBytes, totalBytes) = withContext(Dispatchers.IO) {
                val stat = StatFs(Environment.getExternalStorageDirectory().path)
                val total = stat.totalBytes
                val free = stat.availableBytes
                val used = (total - free).coerceAtLeast(0L)
                val recBytes = currentEntries.sumOf { entry ->
                    val onDisk = listOfNotNull(entry.audioUri, entry.transcriptUri).sumOf { uriStr ->
                        runCatching {
                            activity.contentResolver.openAssetFileDescriptor(Uri.parse(uriStr), "r")?.use {
                                it.length.coerceAtLeast(0L)
                            } ?: 0L
                        }.getOrDefault(0L)
                    }
                    when {
                        onDisk > 0L -> onDisk
                        entry.sizeBytes > 0L -> entry.sizeBytes
                        else -> entry.durationSec * 4_000L + (entry.text?.length ?: 0)
                    }
                }
                longArrayOf(recBytes, used, free, total)
            }
            val progress = ((usedBytes * 1000L) / totalBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 1000)
            storageBar.setProgressCompat(progress, true)
            storageText.text = activity.getString(
                R.string.recordings_storage_summary,
                Formatter.formatShortFileSize(activity, recordingsBytes),
                Formatter.formatShortFileSize(activity, usedBytes),
                Formatter.formatShortFileSize(activity, freeBytes),
            )
        }
    }

    /** Each chip shows its current choice, and is highlighted while it narrows the list. */
    private fun bindFilterChips() {
        sortChip.text = activity.getString(R.string.sort_chip, sortLabel(filter.sort))
        fun bind(chip: Chip, title: Int, value: String?) {
            chip.text = if (value == null) activity.getString(title) else "${activity.getString(title)}: $value"
            chip.isChecked = value != null
        }
        bind(tagChip, R.string.filter_tag, filter.tag)
        bind(qualityChip, R.string.filter_quality, filter.quality?.let(::qualityLabel))
        bind(placeChip, R.string.filter_location, filter.place)
    }

    private fun row(inflater: LayoutInflater, entry: RecordingEntry): View {
        val view = inflater.inflate(R.layout.item_recording, container, false)
        view.findViewById<TextView>(R.id.recording_title).text =
            "${whenText(entry.recordedAtMs)} · ${clock(entry.durationSec)}"
        val meta = view.findViewById<TextView>(R.id.recording_meta)
        val details = listOfNotNull(entry.quality?.let(::qualityLabel), entry.place)
        meta.text = details.joinToString(" · ")
        meta.visibility = if (details.isEmpty()) View.GONE else View.VISIBLE

        val preview = view.findViewById<TextView>(R.id.recording_preview)
        val failure = entry.error.takeIf { entry.transcript == TranscriptState.FAILED }
        preview.visibility = if (entry.preview == null && failure == null) View.GONE else View.VISIBLE
        if (failure != null) {
            // A failed transcript shows why, in place, rather than only on a long-press.
            preview.text = failure
            preview.setTextColor(MaterialColors.getColor(preview, com.google.android.material.R.attr.colorError))
        } else {
            preview.text = entry.preview
            preview.setTextColor(MaterialColors.getColor(preview, com.google.android.material.R.attr.colorOnSurface))
        }
        // Tapping the row opens what there is to read: the transcript, or why it failed.
        (view as MaterialCardView).apply {
            isClickable = true
            setOnClickListener {
                when (entry.transcript) {
                    TranscriptState.DONE -> showTranscriptDialog(entry)
                    TranscriptState.FAILED -> showErrorDialog(entry)
                    else -> Unit
                }
            }
        }

        val play = view.findViewById<ImageButton>(R.id.play_button)
        play.visibility =
            if (entry.audioUri == null && !RecordingBackup.hasAudio(activity, entry.name)) View.INVISIBLE else View.VISIBLE
        play.setImageResource(if (playing == entry.name) R.drawable.ic_pause else R.drawable.ic_play)
        play.setOnClickListener { togglePlayback(entry) }

        val share = view.findViewById<ImageButton>(R.id.share_button)
        share.visibility = if (entry.transcript == TranscriptState.DONE) View.VISIBLE else View.GONE
        share.setOnClickListener { shareTranscript(entry) }

        view.findViewById<ImageButton>(R.id.more_button).setOnClickListener { showMenu(it, entry) }

        bindSummaryFailure(view, entry)
        bindStatus(view.findViewById(R.id.recording_status_chip), entry)
        bindTags(view.findViewById(R.id.recording_chips), entry.tags, inflater)
        return view
    }

    /** A finished transcript whose summary failed says so, with a button to try just the summary again. */
    private fun bindSummaryFailure(view: View, entry: RecordingEntry) {
        val note = view.findViewById<TextView>(R.id.recording_summary_error)
        val retry = view.findViewById<View>(R.id.retry_summary_button)
        val failure = entry.summaryError.takeIf { entry.transcript == TranscriptState.DONE }
        note.visibility = if (failure != null) View.VISIBLE else View.GONE
        retry.visibility = note.visibility
        if (failure == null) return
        note.text = activity.getString(R.string.summary_failed_note, failure)
        note.setTextColor(MaterialColors.getColor(note, com.google.android.material.R.attr.colorError))
        note.setOnClickListener {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.retry_summary_button)
                .setMessage(failure)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
        retry.setOnClickListener {
            retry.isEnabled = false
            PebbleListenerService.retrySummary(activity, entry.name)
        }
    }

    /** One muted-colour chip per tag, after the status chip; tapping one filters the list to it. */
    private fun bindTags(group: ViewGroup, tags: List<String>, inflater: LayoutInflater) {
        val night = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        tags.forEach { tag ->
            val colors = tagColors(tag, night)
            val chip = inflater.inflate(R.layout.item_tag_chip, group, false) as Chip
            chip.text = tag
            chip.chipBackgroundColor = ColorStateList.valueOf(colors.background)
            chip.chipStrokeWidth = 0f
            chip.setTextColor(colors.text)
            chip.isClickable = true
            chip.setOnClickListener { filter = filter.copy(tag = tag); render() }
            group.addView(chip)
        }
    }

    private fun showErrorDialog(entry: RecordingEntry) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.transcription_failed_notification_title)
            .setMessage(entry.error ?: "")
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun bindStatus(chip: Chip, entry: RecordingEntry) {
        chip.isClickable = false
        chip.setOnClickListener(null)
        when (entry.transcript) {
            TranscriptState.NONE -> chip.visibility = View.GONE
            TranscriptState.PENDING -> {
                chip.visibility = View.VISIBLE
                chip.setText(R.string.chip_transcribing)
                chip.setChipIconResource(R.drawable.ic_expand_more)
                chip.isChipIconVisible = false
            }
            TranscriptState.DONE -> {
                chip.visibility = View.VISIBLE
                chip.setText(R.string.chip_transcribed)
                chip.setChipIconResource(R.drawable.ic_check)
                chip.isChipIconVisible = true
                chip.isClickable = true
                chip.setOnClickListener { showTranscriptDialog(entry) }
            }
            TranscriptState.FAILED -> {
                chip.visibility = View.VISIBLE
                chip.setText(if (entry.tooLarge) R.string.chip_too_large else R.string.chip_failed)
                chip.setChipIconResource(R.drawable.ic_warning)
                chip.isChipIconVisible = true
                // Retrying a too-large recording with the same engine would just fail again, so
                // the chip explains instead; the row's menu has "Transcribe again with ...".
                chip.setOnClickListener {
                    if (entry.tooLarge) showErrorDialog(entry)
                    else PebbleListenerService.retryTranscription(activity, entry.name)
                }
                // The reason is a long-press away.
                chip.setOnLongClickListener {
                    Toast.makeText(activity, entry.error ?: "", Toast.LENGTH_LONG).show()
                    true
                }
            }
        }
    }

    // ---- Row menu: transcribe again, rename speakers, delete ---------------------------------------

    private fun showMenu(anchor: View, entry: RecordingEntry) {
        val menu = PopupMenu(activity, anchor)
        val engines = TranscriptionEngine.entries
        val canRetranscribe = (entry.audioUri != null || RecordingBackup.hasAudio(activity, entry.name)) &&
            entry.transcript != TranscriptState.PENDING
        if (canRetranscribe) {
            engines.forEachIndexed { i, engine ->
                menu.menu.add(0, i, i, activity.getString(R.string.menu_retranscribe, engineName(engine)))
            }
        }
        if (entry.transcript == TranscriptState.PENDING) {
            menu.menu.add(0, MENU_CANCEL, MENU_CANCEL, R.string.menu_cancel_transcription)
        }
        if (entry.transcript == TranscriptState.DONE && (entry.transcriptUri != null || entry.text != null)) {
            menu.menu.add(0, MENU_RENAME, MENU_RENAME, R.string.menu_rename_speakers)
        }
        menu.menu.add(0, MENU_TAGS, MENU_TAGS, R.string.menu_edit_tags)
        if (entry.audioUri != null || RecordingBackup.hasAudio(activity, entry.name)) {
            menu.menu.add(0, MENU_RE_EXPORT, MENU_RE_EXPORT, R.string.menu_re_export)
        }
        // Last, whatever else the menu holds: the destructive item stays at the bottom.
        menu.menu.add(0, MENU_DELETE, MENU_DELETE_ORDER, R.string.menu_delete)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_RENAME -> renameSpeakers(entry)
                MENU_CANCEL -> PebbleListenerService.cancelTranscription(activity, entry.name)
                MENU_TAGS -> editTags(entry)
                MENU_RE_EXPORT -> PebbleListenerService.reExport(activity, entry.name)
                MENU_DELETE -> confirmDelete(entry)
                else -> PebbleListenerService.retryTranscription(activity, entry.name, engines[item.itemId])
            }
            true
        }
        menu.show()
    }

    private fun engineName(engine: TranscriptionEngine) = activity.getString(
        when (engine) {
            TranscriptionEngine.GEMINI -> R.string.engine_gemini_short
            TranscriptionEngine.OPENAI -> R.string.engine_openai_short
            TranscriptionEngine.WHISPER -> R.string.engine_whisper_short
        },
    )

    /**
     * Ticks tags on or off from the ones already in use; "New tag…" adds one to the choices (ticked)
     * and comes back here. With no tags anywhere yet it goes straight to naming the first.
     */
    private fun editTags(
        entry: RecordingEntry,
        available: List<String> = (entries.allTags() + entry.tags).distinct().sorted(),
        selected: Set<String> = entry.tags.toSet(),
    ) {
        if (available.isEmpty()) return newTag(entry, available, selected)
        val chosen = selected.toMutableSet()
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.edit_tags_title)
            .setMultiChoiceItems(available.toTypedArray(), BooleanArray(available.size) { available[it] in chosen }) { _, which, on ->
                if (on) chosen += available[which] else chosen -= available[which]
            }
            .setPositiveButton(R.string.ok) { _, _ ->
                val tags = normalizeTags(available.filter { it in chosen })
                RecordingLog.update(activity, entry.name) { it.copy(tags = tags) }
            }
            .setNeutralButton(R.string.new_tag_button) { _, _ -> newTag(entry, available, chosen) }
            .setNegativeButton(R.string.cancel, null)
            .show()
        // Long-press a tag to remove it from every recording.
        dialog.listView.setOnItemLongClickListener { _, _, position, _ ->
            val tag = available[position]
            MaterialAlertDialogBuilder(activity)
                .setMessage(activity.getString(R.string.delete_tag_confirm, tag))
                .setPositiveButton(R.string.delete) { _, _ ->
                    RecordingLog.removeTag(activity, tag)
                    if (filter.tag == tag) filter = filter.copy(tag = null)
                    dialog.dismiss()
                    editTags(entry, available - tag, chosen - tag)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            true
        }
    }

    private fun newTag(entry: RecordingEntry, available: List<String>, selected: Set<String>) {
        val padding = (20 * activity.resources.displayMetrics.density).toInt()
        val field = EditText(activity).apply {
            hint = activity.getString(R.string.new_tag_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        val box = LinearLayout(activity).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(field, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.new_tag_button)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                val tag = normalizeTags(listOf(field.text.toString())).firstOrNull()
                if (tag != null) editTags(entry, (available + tag).distinct().sorted(), selected + tag)
                else editTags(entry, available, selected)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> if (available.isNotEmpty()) editTags(entry, available, selected) }
            .show()
    }

    private fun renameSpeakers(entry: RecordingEntry) {
        val uri = entry.transcriptUri?.let(Uri::parse)
        activity.lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                uri?.let { TranscriptFiles.read(activity, it) }
            } ?: entry.text ?: entry.preview
            val speakers = text?.let(::speakersIn).orEmpty()
            if (text == null || speakers.isEmpty()) {
                Toast.makeText(activity, R.string.no_speakers, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val padding = (20 * activity.resources.displayMetrics.density).toInt()
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padding, padding / 2, padding, 0)
            }
            val fields = speakers.map { speaker ->
                EditText(activity).apply { setText(speaker); setSelectAllOnFocus(true); box.addView(this) }
            }
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.rename_speakers_title)
                .setView(box)
                .setPositiveButton(R.string.ok) { _, _ ->
                    val names = speakers.zip(fields.map { it.text.toString().trim() })
                        .filter { (old, new) -> new.isNotEmpty() && new != old }.toMap()
                    if (names.isNotEmpty()) applyRename(entry, uri, text, names)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun applyRename(entry: RecordingEntry, uri: Uri?, text: String, names: Map<String, String>) {
        val renamed = renameSpeakers(text, names)
        activity.lifecycleScope.launch {
            val writtenUri = withContext(Dispatchers.IO) {
                if (uri != null && TranscriptFiles.write(activity, uri, renamed)) {
                    uri
                } else {
                    val temp = File(activity.cacheDir, transcriptNameFor(entry.name))
                    try {
                        temp.writeText(renamed)
                        createRecordingTarget(activity, entry.name)
                            ?.copyToDestination(activity, temp, temp.name, "text/markdown")
                    } finally {
                        temp.delete()
                    }
                }
            }
            RecordingLog.update(activity, entry.name) { current ->
                current.copy(
                    transcriptUri = (writtenUri ?: uri)?.toString(),
                    text = (current.text ?: text).let { renameSpeakers(it, names) },
                    preview = names.entries.fold(current.preview) { preview, (old, new) ->
                        preview?.replace(Regex("\\b${Regex.escape(old)}\\b"), new)
                    },
                )
            }
        }
    }

    private fun confirmDelete(entry: RecordingEntry) {
        MaterialAlertDialogBuilder(activity)
            .setMessage(R.string.delete_confirm)
            .setPositiveButton(R.string.delete) { _, _ -> delete(listOf(entry)) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun delete(toDelete: List<RecordingEntry>) {
        if (playing in toDelete.map { it.name }) stopPlayback()
        activity.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                toDelete.forEach { entry ->
                    listOfNotNull(entry.audioUri, entry.transcriptUri).forEach { TranscriptFiles.delete(activity, Uri.parse(it)) }
                    RecordingBackup.delete(activity, entry.name)
                }
            }
            RecordingLog.remove(activity, toDelete.map { it.name }.toSet())
            Toast.makeText(activity, R.string.deleted_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun togglePlayback(entry: RecordingEntry) {
        val wasPlaying = playing == entry.name
        stopPlayback()
        if (wasPlaying) return render()
        // The private backup first: a sync tool may have taken the file out of the folder.
        val backup = RecordingBackup.audio(activity, entry.name)
        val uri = if (backup.length() > 0L) Uri.fromFile(backup) else entry.audioUri?.let(Uri::parse) ?: return
        try {
            player = MediaPlayer().apply {
                setDataSource(activity, uri)
                setOnCompletionListener { stopPlayback(); render() }
                prepare()
                start()
            }
            playing = entry.name
        } catch (e: Exception) {
            // Most likely a sync tool has already taken the file out of the folder.
            stopPlayback()
            Toast.makeText(activity, R.string.recording_gone, Toast.LENGTH_SHORT).show()
        }
        render()
    }

    private fun stopPlayback() {
        player?.release()
        player = null
        playing = null
    }

    private fun showTranscriptDialog(entry: RecordingEntry) {
        val uri = entry.transcriptUri?.let(Uri::parse)
        activity.lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                uri?.let { TranscriptFiles.read(activity, it) }
            } ?: entry.text ?: entry.preview
            if (text == null) {
                Toast.makeText(activity, R.string.transcript_unavailable, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val view = LayoutInflater.from(activity).inflate(R.layout.dialog_transcript, null)
            view.findViewById<TextView>(R.id.transcript_full_text).text = text
            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle("${whenText(entry.recordedAtMs)} · ${clock(entry.durationSec)}")
                .setView(view)
                .show()
            view.findViewById<View>(R.id.transcript_summarize_button).setOnClickListener {
                dialog.dismiss()
                PebbleListenerService.retrySummary(activity, entry.name)
            }
            view.findViewById<View>(R.id.transcript_auto_tag_button).setOnClickListener {
                dialog.dismiss()
                PebbleListenerService.autoTag(activity, entry.name)
            }
            view.findViewById<View>(R.id.transcript_share_button).setOnClickListener {
                dialog.dismiss()
                shareTranscript(entry)
            }
            view.findViewById<View>(R.id.transcript_ok_button).setOnClickListener {
                dialog.dismiss()
            }
            dialog.window?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
        }
    }

    private fun shareTranscript(entry: RecordingEntry) {
        val uri = entry.transcriptUri?.let(Uri::parse)
        activity.lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                uri?.let { TranscriptFiles.read(activity, it) }
            } ?: entry.text ?: entry.preview
            if (text == null) {
                Toast.makeText(activity, R.string.transcript_unavailable, Toast.LENGTH_SHORT).show()
                return@launch
            }
            activity.startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text.take(200_000)),
                    null,
                ),
            )
        }
    }

    private fun whenText(ms: Long): String {
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
        val day = if (DateUtils.isToday(ms)) {
            activity.getString(R.string.today)
        } else {
            DateUtils.formatDateTime(activity, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
        }
        return "$day $time"
    }

    private fun clock(seconds: Int): String =
        if (seconds >= 3600) {
            String.format(Locale.US, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
        } else {
            String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
        }
}

/** Convenience for observing the log from an activity. */
fun AppCompatActivity.bindRecordingLog(list: RecordingsList) {
    RecordingLog.load(this)
    lifecycleScope.launch { RecordingLog.entries.collect { list.show(it) } }
}
