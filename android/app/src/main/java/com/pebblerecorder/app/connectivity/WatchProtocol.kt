package com.pebblerecorder.app.connectivity

import java.util.UUID

/**
 * Mirrors the watch side of the protocol in watch/src/c/watch.c and the message key IDs
 * that pebble-tool auto-assigns from watch/package.json's `messageKeys` list (COMMAND=10000,
 * STATUS=10001, ELAPSED=10002, LEVEL=10003, TOUCH_ENABLED=10004, NOTICE=10005, LEVELS=10006, MIC=10007 as of this writing — re-check watch/build/js/message_keys.json if that list changes).
 */
object WatchProtocol {
    val APP_UUID: UUID = UUID.fromString("252148a0-e241-4bc2-a9d5-07004df158e9")

    const val KEY_COMMAND: UInt = 10000u
    const val KEY_STATUS: UInt = 10001u

    /** Seconds the current recording has run, pauses excluded; sent with RECORDING/PAUSED. */
    const val KEY_ELAPSED: UInt = 10002u

    /** Peak mic level 0..100 (dB scale) of the latest batch; kept for watch apps older than [KEY_LEVELS]. */
    const val KEY_LEVEL: UInt = 10003u
    const val KEY_TOUCH_ENABLED: UInt = 10004u

    /** A one-off message for the watch to flash: one of the NOTICE_* values. */
    const val KEY_NOTICE: UInt = 10005u

    /** The latest batch of mic levels, one byte (0..100) per [WatchLevels.SAMPLE_MS] sample, oldest first. */
    const val KEY_LEVELS: UInt = 10006u

    /** Which mic is recording (or would record): one of the MIC_* values; sent with every STATUS and on change. */
    const val KEY_MIC: UInt = 10007u

    const val MIC_BUILTIN = 0
    const val MIC_WIRED = 1
    const val MIC_USB = 2
    const val MIC_BLUETOOTH = 3

    const val COMMAND_STOP = 0
    const val COMMAND_START = 1
    const val COMMAND_PAUSE = 2
    const val COMMAND_RESUME = 3

    /** Drops a bookmark at the current point of the running recording. */
    const val COMMAND_BOOKMARK = 4

    /** Queries the current recording state without changing it (watch startup/reconnect probe). */
    const val COMMAND_STATUS = 5

    const val NOTICE_TRANSCRIBED = 1
    const val NOTICE_TRANSCRIPTION_FAILED = 2

    /** The recording's external mic was unplugged or lost its link; it carries on with the phone's mic. */
    const val NOTICE_MIC_LOST = 3

    /** The external mic is connected but has sent nothing but silence for a while (e.g. a transmitter out of range). */
    const val NOTICE_MIC_SILENT = 4

    /** The external mic is back after [NOTICE_MIC_LOST] or [NOTICE_MIC_SILENT]. */
    const val NOTICE_MIC_BACK = 5

    const val STATUS_IDLE = 0
    const val STATUS_RECORDING = 1
    const val STATUS_ERROR = 2
    const val STATUS_PAUSED = 3
}
