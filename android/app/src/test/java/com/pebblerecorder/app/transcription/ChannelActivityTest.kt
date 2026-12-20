package com.pebblerecorder.app.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelActivityTest {
    // Per-100 ms power: speech on a person's own lapel mic, and the same speech bleeding into the other's.
    private val loud = 3000f * 3000f
    private val bleed = 600f * 600f // 14 dB down
    private val quiet = 20f * 20f

    /** [pattern]: one char per 100 ms - L or R talking, B both mics the same, . silence. */
    private fun activity(pattern: String): ChannelActivity {
        val left = FloatArray(pattern.length) {
            when (pattern[it]) { 'L' -> loud; 'R' -> bleed; 'B' -> loud; else -> quiet }
        }
        val right = FloatArray(pattern.length) {
            when (pattern[it]) { 'R' -> loud; 'L' -> bleed; 'B' -> loud; else -> quiet }
        }
        return ChannelActivity(left, right)
    }

    @Test
    fun twoLapelMicsAreDistinct() {
        assertTrue(activity("L".repeat(30) + "R".repeat(30)).isDistinct)
    }

    @Test
    fun theSameAudioOnBothChannelsIsNotDistinct() {
        assertFalse(activity("B".repeat(100)).isDistinct)
    }

    @Test
    fun aSafetyTrackSixDbDownIsNotDistinct() {
        // A receiver's mono safety track: the same audio, the second copy 6 dB quieter.
        val left = FloatArray(100) { loud }
        val right = FloatArray(100) { loud / 4 }
        assertFalse(ChannelActivity(left, right).isDistinct)
    }

    @Test
    fun tooLittleSpeechIsNotDistinct() {
        assertFalse(activity("L".repeat(5) + ".".repeat(100)).isDistinct)
    }

    @Test
    fun speakerBetweenPicksTheLouderChannel() {
        val a = activity("L".repeat(20) + "R".repeat(20))
        assertEquals(0, a.speakerBetween(0, 2000))
        assertEquals(1, a.speakerBetween(2000, 4000))
        assertNull(a.speakerBetween(1000, 3000)) // half each: nobody clearly
    }

    @Test
    fun turnsFoldShortInterjectionsAndPausesIn() {
        // L talks, R says "mm-hm" for 0.3 s, L carries on, a pause, then R takes over.
        val a = activity("L".repeat(30) + "RRR" + "L".repeat(20) + ".".repeat(10) + "R".repeat(30))
        assertEquals(
            listOf(ChannelTurn(0, 6300, 0), ChannelTurn(6300, 9300, 1)),
            a.turns(),
        )
    }

    @Test
    fun labelByChannelNamesEachSegmentsSpeaker() {
        val a = activity("L".repeat(20) + "R".repeat(20) + "L".repeat(20))
        val segments = listOf(
            TimedSegment(0, 1000, " Hello there."),
            TimedSegment(1000, 2000, " How are you?"),
            TimedSegment(2000, 4000, " Fine, thanks."),
            TimedSegment(4000, 6000, " Good."),
        )
        assertEquals(
            "**Me:** Hello there. How are you?\n\n**Sam:** Fine, thanks.\n\n**Me:** Good.",
            labelByChannel(segments, a, listOf("Me", "Sam")),
        )
    }

    @Test
    fun unclearSegmentsStayWithThePreviousSpeaker() {
        val a = activity(".".repeat(10) + "R".repeat(20) + ".".repeat(20))
        val segments = listOf(
            TimedSegment(0, 1000, "Um,"), // before anyone clearly speaks: joins the first turn
            TimedSegment(1000, 3000, "yes."),
            TimedSegment(3000, 5000, "Right."), // silence on both: still R
        )
        assertEquals("**Sam:** Um, yes. Right.", labelByChannel(segments, a, listOf("Me", "Sam")))
    }

    @Test
    fun parsesWhisperTimestampedSegments() {
        val segments = parseTimedSegments("[[0 1500]] Hello.\n[[1500 3200]] Hi.\n")
        assertEquals(listOf(0L, 1500L), segments.map { it.startMs })
        assertEquals(listOf(1500L, 3200L), segments.map { it.endMs })
        assertEquals(listOf(" Hello.", " Hi."), segments.map { it.text })
    }

    @Test
    fun timelineIsRelativeToThePiece() {
        val turns = listOf(ChannelTurn(0, 65_000, 0), ChannelTurn(65_000, 130_000, 1), ChannelTurn(130_000, 200_000, 0))
        assertEquals(
            "00:00-00:05 Me\n00:05-01:10 Sam\n01:10-01:20 Me",
            channelTimeline(turns, listOf("Me", "Sam"), fromSec = 60, toSec = 140),
        )
    }

    @Test
    fun meterAveragesPowerPerWindow() {
        val meter = ChannelMeter().apply { sampleRate = 1000 } // 100 frames per window
        repeat(250) {
            meter.add(0, 100.toShort())
            meter.add(1, 10.toShort())
        }
        val a = meter.result()
        assertEquals(3, a.windows)
    }
}
