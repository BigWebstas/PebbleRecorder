package com.pebblerecorder.app.transcription

import kotlin.math.max
import kotlin.math.min

private const val WINDOW_MS = 100L

// A window counts as speech when its louder channel is above about -45 dBFS (power, in 16-bit units squared).
private const val ACTIVE_POWER = 184f * 184f

// For one window to count as one person's, their channel must be 8 dB louder than the other. Each
// person's lapel mic picks the other up well below that, and a receiver's mono "safety track" (the
// same audio 6 dB down on the second channel) never gets there.
private const val WINDOW_DOMINANCE = 6.3f

// Over a whole sentence, averaged, 4 dB is enough to tell.
private const val SPAN_DOMINANCE = 2.5f

// A recording counts as two separate mics once this share of its speech is clearly one-sided;
// identical channels (a mono receiver, an ordinary stereo file) never are.
private const val MIN_DISTINCT_SHARE = 0.25f
private const val MIN_ACTIVE_WINDOWS = 20 // 2 s of speech

// Gemini is told who spoke when, one line per turn; past this many the prompt is just long.
private const val MAX_TIMELINE_TURNS = 400

/** A stretch of the recording in which one channel's person was the one talking: 0 = left, 1 = right. */
internal data class ChannelTurn(val startMs: Long, val endMs: Long, val channel: Int)

/**
 * How loud each channel of a two-channel recording was, per 100 ms. With a two-transmitter receiver
 * such as a DJI Mic in stereo mode, each person wears their own mic on their own channel, so the
 * louder channel says who is speaking - far more reliably than guessing from voices.
 */
internal class ChannelActivity(private val left: FloatArray, private val right: FloatArray) {
    val windows: Int get() = min(left.size, right.size)

    /** Whether the two channels really carry different people, rather than the same audio twice. */
    val isDistinct: Boolean
        get() {
            var active = 0
            var oneSided = 0
            for (i in 0 until windows) {
                if (max(left[i], right[i]) < ACTIVE_POWER) continue
                active++
                if (windowSpeaker(i) != null) oneSided++
            }
            return active >= MIN_ACTIVE_WINDOWS && oneSided >= active * MIN_DISTINCT_SHARE
        }

    /** Whose channel was louder between [startMs] and [endMs]; null if neither clearly was. */
    fun speakerBetween(startMs: Long, endMs: Long): Int? {
        val from = (startMs / WINDOW_MS).toInt().coerceIn(0, windows)
        val to = ((endMs + WINDOW_MS - 1) / WINDOW_MS).toInt().coerceIn(from, windows)
        var l = 0.0
        var r = 0.0
        for (i in from until max(to, min(from + 1, windows))) {
            if (max(left[i], right[i]) < ACTIVE_POWER) continue
            l += left[i]
            r += right[i]
        }
        return when {
            l == 0.0 && r == 0.0 -> null
            l >= r * SPAN_DOMINANCE -> 0
            r >= l * SPAN_DOMINANCE -> 1
            else -> null
        }
    }

    /**
     * Who was talking when, as turns of at least [minTurnMs]: a shorter interjection ("mm-hm") is
     * folded into the turn around it, and pauses belong to whoever spoke last.
     */
    fun turns(minTurnMs: Long = 1_500): List<ChannelTurn> {
        // Raw runs of one-sided windows; anything undecided goes to the run before it.
        val runs = mutableListOf<IntArray>() // channel, startWindow, endWindow (exclusive)
        for (i in 0 until windows) {
            val speaker = windowSpeaker(i)
            val last = runs.lastOrNull()
            when {
                last == null -> if (speaker != null) runs += intArrayOf(speaker, i, i + 1)
                speaker == null || speaker == last[0] -> last[2] = i + 1
                else -> runs += intArrayOf(speaker, i, i + 1)
            }
        }
        val minWindows = (minTurnMs / WINDOW_MS).toInt()
        val merged = mutableListOf<IntArray>()
        for (run in runs) {
            val last = merged.lastOrNull()
            when {
                last == null -> merged += run
                last[0] == run[0] || run[2] - run[1] < minWindows -> last[2] = run[2]
                // The turn before was only a short interjection at the very start: let this one take over.
                merged.size == 1 && last[2] - last[1] < minWindows -> { last[0] = run[0]; last[2] = run[2] }
                else -> merged += run
            }
        }
        return merged.map { ChannelTurn(it[1] * WINDOW_MS, it[2] * WINDOW_MS, it[0]) }
    }

    private fun windowSpeaker(i: Int): Int? {
        val l = left[i]
        val r = right[i]
        return when {
            max(l, r) < ACTIVE_POWER -> null
            l >= r * WINDOW_DOMINANCE -> 0
            r >= l * WINDOW_DOMINANCE -> 1
            else -> null
        }
    }
}

/** Collects per-window channel power while a two-channel recording is decoded (see [AudioDecoder.meterChannels]). */
internal class ChannelMeter {
    /** Set by the decoder once it knows; windows are measured in frames at this rate. */
    var sampleRate = 48_000

    private var left = FloatArray(1024)
    private var right = FloatArray(1024)
    private var size = 0
    private var sumLeft = 0.0
    private var sumRight = 0.0
    private var frames = 0

    /** One sample of [channel] (0 or 1); frames arrive left then right. */
    fun add(channel: Int, sample: Short) {
        val power = sample.toDouble() * sample
        if (channel == 0) {
            sumLeft += power
            return
        }
        sumRight += power
        if (++frames >= sampleRate * WINDOW_MS / 1000) flush()
    }

    fun result(): ChannelActivity {
        if (frames > 0) flush()
        return ChannelActivity(left.copyOf(size), right.copyOf(size))
    }

    private fun flush() {
        if (size == left.size) {
            left = left.copyOf(size * 2)
            right = right.copyOf(size * 2)
        }
        left[size] = (sumLeft / frames).toFloat()
        right[size] = (sumRight / frames).toFloat()
        size++
        sumLeft = 0.0
        sumRight = 0.0
        frames = 0
    }
}

/** A stretch of whisper output with its time in the recording. */
internal class TimedSegment(val startMs: Long, val endMs: Long, val text: String)

private val SEGMENT = Regex("""\[\[(\d+) (\d+)]]([^\n]*)""")

/** Reads whisper's timestamped output (see whisper_jni.cpp): one `[[startMs endMs]]text` per line. */
internal fun parseTimedSegments(raw: String): List<TimedSegment> =
    SEGMENT.findAll(raw).map { TimedSegment(it.groupValues[1].toLong(), it.groupValues[2].toLong(), it.groupValues[3]) }.toList()

/**
 * Joins whisper's segments into "**Name:** ..." turns, each segment going to whoever's channel was
 * louder while it was said ([labels] = left, right). A segment nobody clearly owns stays with the
 * speaker before it.
 */
internal fun labelByChannel(segments: List<TimedSegment>, activity: ChannelActivity, labels: List<String>): String {
    val turns = mutableListOf<Pair<Int, StringBuilder>>()
    val leading = StringBuilder()
    for (segment in segments) {
        val text = segment.text.trim()
        if (text.isEmpty()) continue
        val speaker = activity.speakerBetween(segment.startMs, segment.endMs) ?: turns.lastOrNull()?.first
        if (speaker == null) {
            leading.append(' ').append(text)
            continue
        }
        if (turns.lastOrNull()?.first != speaker) turns += speaker to StringBuilder(if (turns.isEmpty()) leading else "")
        turns.last().second.append(' ').append(text)
    }
    if (turns.isEmpty()) return leading.toString().trim()
    return turns.joinToString("\n\n") { (speaker, text) -> "**${labels[speaker]}:** ${text.toString().trim()}" }
}

/**
 * The turns between [fromSec] and [toSec] as "M:SS-M:SS Name" lines, with times relative to
 * [fromSec] - for telling Gemini who spoke when in the piece of audio it's given.
 */
internal fun channelTimeline(turns: List<ChannelTurn>, labels: List<String>, fromSec: Int = 0, toSec: Int = Int.MAX_VALUE): String {
    val fromMs = fromSec * 1000L
    val toMs = if (toSec == Int.MAX_VALUE) Long.MAX_VALUE else toSec * 1000L
    val inRange = turns.filter { it.endMs > fromMs && it.startMs < toMs }
    val lines = inRange.take(MAX_TIMELINE_TURNS).joinToString("\n") {
        val start = ((max(it.startMs, fromMs) - fromMs) / 1000).toInt()
        val end = ((min(it.endMs, toMs) - fromMs) / 1000).toInt()
        "${clockText(start)}-${clockText(end)} ${labels[it.channel]}"
    }
    return if (inRange.size > MAX_TIMELINE_TURNS) "$lines\n(and so on)" else lines
}
