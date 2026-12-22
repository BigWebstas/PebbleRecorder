package com.pebblerecorder.app.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupArchiveTest {
    @Test
    fun entryNamesAreReducedToABareFileName() {
        assertEquals("a.m4a", BackupArchive.safe("../../etc/a.m4a"))
        assertEquals("a.m4a", BackupArchive.safe("C:\\x\\a.m4a"))
        assertEquals("a.m4a", BackupArchive.safe("a.m4a"))
        assertEquals("recording", BackupArchive.safe("audio/"))
    }

    @Test
    fun zipAndLegacyJsonAreToldApart() {
        assertTrue(BackupArchive.looksLikeZip('P'.code, 'K'.code))
        assertFalse(BackupArchive.looksLikeZip('{'.code, '\n'.code))
        assertFalse(BackupArchive.looksLikeZip(-1, -1))
    }
}
