package com.theveloper.pixelplay.utils

import android.content.Context
import android.media.MediaScannerConnection
import android.util.Log
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Makes a user-requested library scan discover files that Android's media provider has not
 * indexed yet. This is needed after a file manager moves music into a new directory: querying
 * MediaStore alone cannot return a path until the provider has scanned that directory.
 */
object MediaStoreAudioScanner {
    private const val TAG = "MediaStoreAudioScanner"
    private const val BATCH_SIZE = 64
    private const val BATCH_TIMEOUT_MS = 30_000L

    private val AUDIO_EXTENSIONS = setOf(
        "aac", "aif", "aiff", "alac", "ape", "amr", "flac", "m4a", "mid", "midi",
        "mka", "mp3", "mp4", "oga", "ogg", "opus", "wav", "wma"
    )

    data class DiscoveredAudioFile(
        val path: String,
        val mimeType: String
    )

    /**
     * Recursively asks MediaScanner to index audio files which are not already known to the
     * application. Returns the number of files submitted to the scanner. Directory filtering is
     * applied before scanning, and hidden/.nomedia trees are skipped to match MediaStore behavior.
     *
     * The returned list deliberately includes files already known to the app. Callers need the
     * complete filesystem snapshot to reconcile moved files and to import formats which a device
     * scanner never adds to MediaStore.Audio (a common FLAC issue on OEM ROMs).
     */
    suspend fun scanAndDiscoverAudioFiles(
        context: Context,
        directoryResolver: DirectoryRuleResolver,
        knownPaths: Set<String>
    ): List<DiscoveredAudioFile> = withContext(Dispatchers.IO) {
        val normalizedKnownPaths = knownPaths.mapTo(HashSet(knownPaths.size), ::normalizePath)
        val candidates = LinkedHashSet<String>()

        val roots = try {
            StorageUtils.getAvailableStorages(context).map { it.path }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to enumerate mounted storage volumes", error)
            emptyList()
        }

        roots.forEach { root ->
            try {
                collectCandidates(root, directoryResolver, candidates)
            } catch (error: Exception) {
                // One inaccessible removable volume must not make a user-requested scan fail for
                // all other mounted storage.
                Log.w(TAG, "Unable to enumerate storage root ${root.path}", error)
            }
        }

        if (candidates.isEmpty()) {
            Log.i(TAG, "No audio files found during user-requested scan")
            return@withContext emptyList()
        }

        val discovered = candidates.map { path ->
            DiscoveredAudioFile(path = path, mimeType = mimeTypeFor(path))
        }
        val unindexedPaths = discovered
            .map { it.path }
            .filterNot { it in normalizedKnownPaths }
        var submitted = 0
        unindexedPaths.chunked(BATCH_SIZE).forEach { batch ->
            submitted += scanBatch(context, batch)
        }
        Log.i(
            TAG,
            "Discovered ${discovered.size} audio files; submitted $submitted unindexed files to MediaScanner"
        )
        discovered
    }

    private fun collectCandidates(
        root: File,
        directoryResolver: DirectoryRuleResolver,
        candidates: MutableSet<String>
    ) {
        val rootPath = normalizePath(root.path)
        if (!root.exists() || !root.isDirectory || shouldSkipDirectory(root, rootPath, directoryResolver)) {
            return
        }

        val pending = ArrayDeque<File>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val directory = pending.removeLast()
            val directoryPath = normalizePath(directory.path)
            if (directory != root && shouldSkipDirectory(directory, directoryPath, directoryResolver)) {
                continue
            }

            val children = try {
                directory.listFiles()
            } catch (error: Exception) {
                Log.w(TAG, "Unable to read directory $directoryPath", error)
                null
            } ?: continue

            children.forEach { child ->
                if (child.isDirectory) {
                    pending.add(child)
                } else if (!child.isDirectory && isAudioFile(child)) {
                    val path = normalizePath(child.path)
                    candidates.add(path)
                }
            }
        }
    }

    private fun shouldSkipDirectory(
        directory: File,
        normalizedPath: String,
        directoryResolver: DirectoryRuleResolver
    ): Boolean {
        return directory.name.startsWith(".") ||
            File(directory, ".nomedia").isFile ||
            directoryResolver.isBlocked(normalizedPath)
    }

    private fun isAudioFile(file: File): Boolean =
        file.extension.lowercase() in AUDIO_EXTENSIONS

    private suspend fun scanBatch(context: Context, paths: List<String>): Int {
        if (paths.isEmpty()) return 0
        val scanned = AtomicInteger(0)
        val completed = withTimeoutOrNull(BATCH_TIMEOUT_MS) {
            suspendCancellableCoroutine<Int> { continuation ->
                val callbacks = AtomicInteger(0)
                val countingListener = MediaScannerConnection.OnScanCompletedListener { _, uri ->
                    if (uri != null) scanned.incrementAndGet()
                    if (callbacks.incrementAndGet() >= paths.size && continuation.isActive) {
                        continuation.resume(scanned.get())
                    }
                }
                try {
                    MediaScannerConnection.scanFile(
                        context.applicationContext,
                        paths.toTypedArray(),
                        null,
                        countingListener
                    )
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resume(0)
                }
                continuation.invokeOnCancellation { /* scan request cannot be cancelled */ }
            }
        }
        return completed ?: scanned.get()
    }

    private fun mimeTypeFor(path: String): String = when (File(path).extension.lowercase()) {
        "flac" -> "audio/flac"
        "mp3" -> "audio/mpeg"
        "m4a", "mp4", "alac" -> "audio/mp4"
        "wav" -> "audio/wav"
        "ogg", "oga", "opus" -> "audio/ogg"
        "aac" -> "audio/aac"
        "aif", "aiff" -> "audio/aiff"
        "mid", "midi" -> "audio/midi"
        "amr" -> "audio/amr"
        "wma" -> "audio/x-ms-wma"
        "ape" -> "audio/ape"
        "mka" -> "audio/x-matroska"
        else -> "audio/*"
    }

    private fun normalizePath(path: String): String =
        File(path).absoluteFile.path.let { absolute ->
            if (absolute.length > 1) absolute.trimEnd(File.separatorChar) else absolute
        }
}
