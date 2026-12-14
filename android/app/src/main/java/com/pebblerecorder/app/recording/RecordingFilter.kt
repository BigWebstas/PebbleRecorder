package com.pebblerecorder.app.recording

private const val MAX_TAGS = 8
private const val MAX_TAG_LENGTH = 30

/**
 * Cleans up tags typed by a person or written by a model: lowercase, no leading '#', spaces become
 * '-', duplicates and empties dropped, each cut to [MAX_TAG_LENGTH] and the list to [MAX_TAGS].
 */
fun normalizeTags(raw: Collection<String>): List<String> =
    raw.map { it.trim().trimStart('#').trim().lowercase().replace(Regex("\\s+"), "-").take(MAX_TAG_LENGTH) }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(MAX_TAGS)

enum class RecordingSort { NEWEST, OLDEST, QUALITY, LOCATION, TAG }

/** What the main screen's list is narrowed and ordered by. A null filter means "any". */
data class RecordingView(
    val query: String = "",
    val sort: RecordingSort = RecordingSort.NEWEST,
    val tag: String? = null,
    val quality: String? = null,
    val place: String? = null,
) {
    /** True when something narrows the list, so it should search everything instead of the newest few. */
    val isFiltering get() = query.isNotEmpty() || tag != null || quality != null || place != null

    fun apply(entries: List<RecordingEntry>): List<RecordingEntry> {
        val kept = entries.filter {
            (tag == null || tag in it.tags) &&
                (quality == null || it.quality == quality) &&
                (place == null || it.place == place) &&
                (query.isEmpty() || matches(it))
        }
        val newestFirst = kept.sortedByDescending { it.recordedAtMs }
        // Entries missing the sorted-by field go last; ties keep newest first (sortedBy is stable).
        return when (sort) {
            RecordingSort.NEWEST -> newestFirst
            RecordingSort.OLDEST -> kept.sortedBy { it.recordedAtMs }
            RecordingSort.QUALITY -> newestFirst.sortedBy { qualityRank(it.quality) }
            RecordingSort.LOCATION -> newestFirst.sortedWith(compareBy(nullsLast(String.CASE_INSENSITIVE_ORDER)) { it.place })
            RecordingSort.TAG -> newestFirst.sortedWith(
                compareBy(nullsLast(String.CASE_INSENSITIVE_ORDER)) { it.tags.minOrNull() },
            )
        }
    }

    private fun matches(entry: RecordingEntry) =
        (listOfNotNull(entry.name, entry.text ?: entry.preview, entry.place) + entry.tags)
            .any { it.contains(query, ignoreCase = true) }

    /** Best quality first; unknown last. */
    private fun qualityRank(name: String?) =
        RecordingQuality.entries.indexOfFirst { it.name == name }.let { if (it < 0) Int.MAX_VALUE else -it }
}

/** The values the filter pickers offer, alphabetical. */
fun List<RecordingEntry>.allTags(): List<String> = flatMap { it.tags }.distinct().sorted()
fun List<RecordingEntry>.allPlaces(): List<String> = mapNotNull { it.place }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
