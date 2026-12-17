package com.theveloper.pixelplay.utils

import java.io.File

/**
 * Pure path reconciliation rules shared by the filesystem scan and library sync.
 *
 * MediaStore is eventually consistent, especially after files are moved. These helpers make the
 * filesystem snapshot authoritative for discovery without coupling the decision to Android APIs,
 * which also makes the important edge cases unit-testable.
 */
object LocalAudioReconciliation {
    const val FILESYSTEM_FALLBACK_ID_BOUNDARY = -4611686018427387904L

    fun normalizePath(path: String): String =
        File(path).absoluteFile.path.trimEnd(File.separatorChar)

    fun fallbackId(path: String): Long {
        var hash = 1125899906842597L
        normalizePath(path).lowercase().forEach { character ->
            hash = 31L * hash + character.code
        }
        return Long.MIN_VALUE + ((hash and Long.MAX_VALUE) ushr 1)
    }

    fun pathsWithoutMediaStoreRecord(
        discoveredPaths: Iterable<String>,
        mediaStorePaths: Iterable<String>
    ): List<String> {
        val indexed = mediaStorePaths.mapTo(HashSet()) { normalizePath(it) }
        return discoveredPaths
            .map(::normalizePath)
            .distinct()
            .filterNot { it in indexed }
    }

    fun missingFallbackIds(
        existingFallbackIds: Iterable<Long>,
        discoveredPaths: Iterable<String>
    ): List<Long> {
        val current = discoveredPaths.mapTo(HashSet()) { fallbackId(it) }
        return existingFallbackIds.filterNot { it in current }
    }
}
