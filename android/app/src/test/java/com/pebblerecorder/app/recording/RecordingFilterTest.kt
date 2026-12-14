package com.pebblerecorder.app.recording

import com.pebblerecorder.app.transcription.Summarizer
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingFilterTest {
    private fun entry(name: String, at: Long, tags: List<String> = emptyList(), quality: String? = null, place: String? = null) =
        RecordingEntry(name = name, recordedAtMs = at, durationSec = 1, tags = tags, quality = quality, place = place)

    private val a = entry("a", 1, listOf("work"), "LOW", "Paris")
    private val b = entry("b", 2, listOf("idea", "work"), "HIGH", "Berlin")
    private val c = entry("c", 3)
    private val all = listOf(a, b, c)

    private fun names(v: RecordingView) = v.apply(all).map { it.name }

    @Test fun newestFirstByDefault() = assertEquals(listOf("c", "b", "a"), names(RecordingView()))
    @Test fun oldestFirst() = assertEquals(listOf("a", "b", "c"), names(RecordingView(sort = RecordingSort.OLDEST)))
    @Test fun filtersByTag() = assertEquals(listOf("b", "a"), names(RecordingView(tag = "work")))
    @Test fun filtersCombine() = assertEquals(listOf("b"), names(RecordingView(tag = "work", quality = "HIGH")))
    @Test fun filtersByPlace() = assertEquals(listOf("a"), names(RecordingView(place = "Paris")))
    @Test fun sortsByQualityBestFirstUnknownLast() =
        assertEquals(listOf("b", "a", "c"), names(RecordingView(sort = RecordingSort.QUALITY)))
    @Test fun sortsByLocationUnknownLast() =
        assertEquals(listOf("b", "a", "c"), names(RecordingView(sort = RecordingSort.LOCATION)))
    @Test fun sortsByFirstTagAlphabetically() =
        assertEquals(listOf("b", "a", "c"), names(RecordingView(sort = RecordingSort.TAG)))
    @Test fun searchMatchesTagsAndPlace() {
        assertEquals(listOf("b"), names(RecordingView(query = "idea")))
        assertEquals(listOf("a"), names(RecordingView(query = "pari")))
    }

    @Test fun normalizesTags() =
        assertEquals(listOf("big-idea", "work"), normalizeTags(listOf(" #Big Idea ", "WORK", "work", "", "#")))

    @Test fun splitsTagsOffASummary() {
        val s = Summarizer.splitTags("Short summary.\n\n- do a thing\n\nTags: Meeting, #budget ,hiring")
        assertEquals("Short summary.\n\n- do a thing", s.text)
        assertEquals(listOf("meeting", "budget", "hiring"), s.tags)
    }

    @Test fun summaryWithoutTagsLineIsUntouched() {
        val s = Summarizer.splitTags("Just a summary.")
        assertEquals("Just a summary.", s.text)
        assertEquals(emptyList<String>(), s.tags)
    }
}
