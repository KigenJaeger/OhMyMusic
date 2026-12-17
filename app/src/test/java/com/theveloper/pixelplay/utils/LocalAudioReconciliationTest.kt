package com.theveloper.pixelplay.utils

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalAudioReconciliationTest {

    @Test
    fun `unindexed FLAC is kept for direct filesystem import`() {
        val flac = testPath("Library", "Artist", "track.flac")

        assertEquals(
            listOf(LocalAudioReconciliation.normalizePath(flac)),
            LocalAudioReconciliation.pathsWithoutMediaStoreRecord(
                discoveredPaths = listOf(flac),
                mediaStorePaths = emptyList()
            )
        )
    }

    @Test
    fun `MediaStore path does not receive a duplicate fallback`() {
        val flac = testPath("Library", "Artist", "track.flac")

        assertTrue(
            LocalAudioReconciliation.pathsWithoutMediaStoreRecord(
                discoveredPaths = listOf(flac),
                mediaStorePaths = listOf(flac)
            ).isEmpty()
        )
    }

    @Test
    fun `repeated filesystem discovery produces one fallback candidate`() {
        val flac = testPath("Library", "Artist", "track.flac")

        assertTrue(
            LocalAudioReconciliation.pathsWithoutMediaStoreRecord(
                discoveredPaths = listOf(flac, flac),
                mediaStorePaths = emptyList()
            ).isEmpty()
        )
    }

    @Test
    fun `moving a file removes old fallback and gives new path a stable id`() {
        val oldPath = testPath("Library", "Old", "track.flac")
        val newPath = testPath("Library", "New", "track.flac")
        val oldId = LocalAudioReconciliation.fallbackId(oldPath)
        val newId = LocalAudioReconciliation.fallbackId(newPath)

        assertEquals(
            listOf(oldId),
            LocalAudioReconciliation.missingFallbackIds(
                existingFallbackIds = listOf(oldId),
                discoveredPaths = listOf(newPath)
            )
        )
        assertNotEquals(oldId, newId)
        assertEquals(newId, LocalAudioReconciliation.fallbackId(newPath))
    }

    @Test
    fun `normalization ignores a trailing separator`() {
        val base = testPath("Library", "Artist")
        val withTrailingSeparator = base + File.separator

        assertEquals(
            LocalAudioReconciliation.normalizePath(base),
            LocalAudioReconciliation.normalizePath(withTrailingSeparator)
        )
    }

    @Test
    fun `fallback ids always remain in reserved range`() {
        val id = LocalAudioReconciliation.fallbackId(testPath("Library", "Artist", "track.flac"))

        assertTrue(id <= LocalAudioReconciliation.FILESYSTEM_FALLBACK_ID_BOUNDARY)
    }

    private fun testPath(vararg segments: String): String =
        segments.drop(1).fold(File(segments.first())) { parent, child -> File(parent, child) }.path
}
