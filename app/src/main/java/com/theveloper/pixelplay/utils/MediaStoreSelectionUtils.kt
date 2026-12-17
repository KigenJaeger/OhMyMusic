package com.theveloper.pixelplay.utils

import android.provider.MediaStore

private val MIDI_MIME_SELECTION_ARGS = arrayOf(
    "audio/midi",
    "audio/x-midi",
    "audio/sp-midi",
    "audio/x-mid"
)
private val MIDI_EXTENSION_SELECTION_ARGS = arrayOf(
    "%.mid",
    "%.midi"
)
// Some Android media scanners report a zero/unknown duration for FLAC files.
// Keep those files eligible for import and let the playback/metadata pipeline
// validate their actual content instead of dropping them at the MediaStore
// query stage.
private val FLAC_MIME_SELECTION_ARGS = arrayOf(
    "audio/flac",
    "audio/x-flac"
)
private val FLAC_EXTENSION_SELECTION_ARGS = arrayOf("%.flac")

/**
 * Builds the baseline MediaStore selection for user-facing local audio.
 *
 * We intentionally do not rely on [MediaStore.Audio.Media.IS_MUSIC] here because some devices
 * and scanners leave valid songs flagged as non-music, which makes library sync and folder
 * browsing appear to "cap out" below the real file count for specific users.
 *
 * MIDI files may be indexed with incomplete duration metadata, so explicit MIDI MIME/path
 * matches bypass the duration floor and are left to playback capability checks.
 */
fun buildLocalAudioSelection(minDurationMs: Int): Pair<String, Array<String>> {
    val clampedMinDurationMs = minDurationMs.coerceAtLeast(0)
    val midiMimePlaceholders = MIDI_MIME_SELECTION_ARGS.joinToString(",") { "?" }
    val midiExtensionSelection = MIDI_EXTENSION_SELECTION_ARGS.joinToString(" OR ") {
        "LOWER(${MediaStore.Audio.Media.DATA}) LIKE ?"
    }
    val flacMimePlaceholders = FLAC_MIME_SELECTION_ARGS.joinToString(",") { "?" }
    val flacExtensionSelection = FLAC_EXTENSION_SELECTION_ARGS.joinToString(" OR ") {
        "LOWER(${MediaStore.Audio.Media.DATA}) LIKE ?"
    }
    val selection = buildString {
        append("(")
        append("${MediaStore.Audio.Media.DURATION} >= ?")
        append(" OR LOWER(COALESCE(${MediaStore.Audio.Media.MIME_TYPE}, '')) IN ($midiMimePlaceholders)")
        append(" OR $midiExtensionSelection")
        append(" OR LOWER(COALESCE(${MediaStore.Audio.Media.MIME_TYPE}, '')) IN ($flacMimePlaceholders)")
        append(" OR $flacExtensionSelection")
        append(")")
        // Some scanners fail to extract a title from FLAC metadata (leaving TITLE empty) even
        // though the file is a valid playable track. The sync pipeline supplies an
        // "Unknown Title" fallback, so do not discard those FLAC rows at query time.
        append(" AND (COALESCE(${MediaStore.Audio.Media.TITLE}, '') != ''")
        append(" OR LOWER(COALESCE(${MediaStore.Audio.Media.MIME_TYPE}, '')) IN ('audio/flac', 'audio/x-flac')")
        append(" OR LOWER(${MediaStore.Audio.Media.DATA}) LIKE '%.flac')")
        append(" AND ${MediaStore.Audio.Media.DATA} IS NOT NULL")
    }
    return selection to arrayOf(clampedMinDurationMs.toString()) +
        MIDI_MIME_SELECTION_ARGS +
        MIDI_EXTENSION_SELECTION_ARGS +
        FLAC_MIME_SELECTION_ARGS +
        FLAC_EXTENSION_SELECTION_ARGS
}
