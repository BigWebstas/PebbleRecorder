package com.pebblerecorder.app.recording

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingExportTest {
    private val tree = "content://com.android.externalstorage.documents/tree/primary%3ANotes"

    @Test
    fun documentsInsideTheChosenFolderAreRecognised() {
        assertTrue(RecordingExport.isInTree("$tree/document/primary%3ANotes%2Fa.m4a", tree))
    }

    @Test
    fun otherFoldersAndSiblingTreesAreNot() {
        assertFalse(RecordingExport.isInTree("content://com.android.externalstorage.documents/tree/primary%3AOld/document/x", tree))
        assertFalse(RecordingExport.isInTree("$tree-2/document/x", tree))
        assertFalse(RecordingExport.isInTree("content://media/external/downloads/12", tree))
    }
}
