package com.theveloper.pixelplay.data.worker

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.os.Trace // Import Trace
import android.provider.MediaStore
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.theveloper.pixelplay.data.database.AlbumEntity
import com.theveloper.pixelplay.data.database.ArtistEntity
import com.theveloper.pixelplay.data.database.MusicDao
import com.theveloper.pixelplay.data.database.SongArtistCrossRef
import com.theveloper.pixelplay.data.database.SongEntity
import com.theveloper.pixelplay.data.database.serializeArtistRefs
import com.theveloper.pixelplay.data.model.ArtistRef
import com.theveloper.pixelplay.data.media.AudioMetadataReader
import com.theveloper.pixelplay.data.model.Song
import com.theveloper.pixelplay.data.preferences.UserPreferencesRepository
import com.theveloper.pixelplay.data.repository.LyricsRepository
import com.theveloper.pixelplay.data.service.PlaybackActivityTracker
import com.theveloper.pixelplay.utils.AlbumArtCacheManager
import com.theveloper.pixelplay.utils.AlbumArtUtils
import com.theveloper.pixelplay.utils.AudioMetaUtils.getAudioMetadata
import com.theveloper.pixelplay.utils.DirectoryRuleResolver
import com.theveloper.pixelplay.utils.LocalAudioReconciliation
import com.theveloper.pixelplay.utils.MediaStoreAudioScanner
import com.theveloper.pixelplay.utils.buildLocalAudioSelection
import com.theveloper.pixelplay.utils.normalizeMetadataTextOrEmpty
import com.theveloper.pixelplay.utils.splitArtistsByDelimiters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import timber.log.Timber

enum class SyncMode {
    INCREMENTAL,
    FULL,
    REBUILD
}

@HiltWorker
class SyncWorker
@AssistedInject
constructor(
        @Assisted appContext: Context,
        @Assisted workerParams: WorkerParameters,
        private val musicDao: MusicDao,
        private val userPreferencesRepository: UserPreferencesRepository,
        private val lyricsRepository: LyricsRepository
) : CoroutineWorker(appContext, workerParams) {

    private val contentResolver: ContentResolver = appContext.contentResolver
    private var minSongDurationMs: Int = 10000
    private var minTracksPerAlbum: Int = 1

    override suspend fun doWork(): Result =
            withContext(Dispatchers.IO) {
                Trace.beginSection("SyncWorker.doWork")
                try {
                    val syncModeName =
                            inputData.getString(INPUT_SYNC_MODE) ?: SyncMode.INCREMENTAL.name
                    val syncMode = SyncMode.valueOf(syncModeName)
                    val forceMetadata = inputData.getBoolean(INPUT_FORCE_METADATA, false)
                    // A user-requested refresh must reconcile every MediaStore row. Android's
                    // media provider may keep the same _ID and timestamps when a file is moved,
                    // so a timestamp-only incremental query otherwise leaves the old path in
                    // Room and the track appears unavailable.
                    val forceReconcile = inputData.getBoolean(INPUT_FORCE_RECONCILE, false)
                    val scanFilesystem = inputData.getBoolean(INPUT_SCAN_FILESYSTEM, false)
                    val allowDuringPlayback = inputData.getBoolean(INPUT_ALLOW_DURING_PLAYBACK, false)
                    val runMaintenance = inputData.getBoolean(INPUT_RUN_MAINTENANCE, true)
                    val workerStartedAt = System.currentTimeMillis()

                    // Battery / thermal: defer background INCREMENTAL syncs while
                    // music is playing. FULL and REBUILD are skipped from this
                    // gate because they're either user-initiated from settings
                    // (user is waiting for the result) or required for first-run
                    // population. Event-driven incremental syncs (MediaStore change /
                    // foreground catch-up) opt out via allowDuringPlayback so library
                    // updates still land promptly while listening.
                    if (
                        syncMode == SyncMode.INCREMENTAL &&
                        !allowDuringPlayback &&
                        PlaybackActivityTracker.isPlaybackActive &&
                        runAttemptCount < MAX_PLAYBACK_DEFERRALS
                    ) {
                        Timber.tag(TAG).d(
                            "SyncWorker deferring INCREMENTAL sync (playback active, attempt=$runAttemptCount)"
                        )

                        return@withContext Result.retry()
                    }

                    Timber.tag(TAG)
                        .i("Starting MediaStore synchronization (Mode: $syncMode, ForceMetadata: $forceMetadata)...")
                    val startTime = workerStartedAt

                    val artistDelimiters = userPreferencesRepository.artistDelimitersFlow.first()
                    val artistWordDelimiters = userPreferencesRepository.artistWordDelimitersFlow.first()
                    val extractArtistsFromTitle = userPreferencesRepository.extractArtistsFromTitleFlow.first()
                    val groupByAlbumArtist =
                            userPreferencesRepository.groupByAlbumArtistFlow.first()
                    val rescanRequired =
                            userPreferencesRepository.artistSettingsRescanRequiredFlow.first()
                    val directoryRulesVersion =
                        userPreferencesRepository.getDirectoryRulesVersion()
                    val lastAppliedDirectoryRulesVersion =
                        userPreferencesRepository.getLastAppliedDirectoryRulesVersion()
                    val directoryRulesChanged =
                        directoryRulesVersion != lastAppliedDirectoryRulesVersion

                    // Feature: Directory Filtering
                    val allowedDirs = userPreferencesRepository.allowedDirectoriesFlow.first()
                    val blockedDirs = userPreferencesRepository.blockedDirectoriesFlow.first()
                    val directoryResolver = DirectoryRuleResolver(allowedDirs, blockedDirs)
                    // A cleared app database must behave like an explicit library refresh.
                    // Otherwise startup performs only a MediaStore query and can never discover
                    // files that the device has not indexed yet.
                    val isFreshInstall = musicDao.getSongCount().first() == 0

                    // A file manager move can place music in a directory that Android has not
                    // indexed yet. MediaStore queries cannot discover that file until the media
                    // scanner runs, so only explicit user refreshes (and full/rebuild syncs)
                    // reconcile the filesystem before comparing IDs and paths. Background
                    // reconciliation (foreground catch-up, MediaStore observer) must stay cheap
                    // and relies on MediaStore only; running the scanner there fed a
                    // MediaStore-change -> auto sync -> scan -> MediaStore-change loop.
                    val shouldScanUnindexedAudio =
                        scanFilesystem ||
                            syncMode == SyncMode.FULL ||
                            syncMode == SyncMode.REBUILD
                    val discoveredAudioFiles = if (shouldScanUnindexedAudio) {
                        val knownPaths = buildSet {
                            if (syncMode != SyncMode.REBUILD) {
                                musicDao.getAllMediaStoreSongPaths().forEach { add(it.filePath) }
                            }
                            // Files already indexed by MediaStore must never be submitted to
                            // MediaScanner again, otherwise every scan rewrites provider rows
                            // and re-triggers the observer.
                            addAll(collectMediaStoreIndexedPaths())
                        }
                        val discovered = MediaStoreAudioScanner.scanAndDiscoverAudioFiles(
                            context = applicationContext,
                            directoryResolver = directoryResolver,
                            knownPaths = knownPaths
                        )
                        Timber.tag(TAG).i(
                            "User-requested filesystem scan discovered ${discovered.size} audio files"
                        )
                        discovered
                    } else {
                        emptyList()
                    }
                    
                    var lastSyncTimestamp = userPreferencesRepository.getLastSyncTimestamp()

                    // Smart Duration Filtering
                    minSongDurationMs = userPreferencesRepository.getMinSongDuration()
                    minTracksPerAlbum = userPreferencesRepository.minTracksPerAlbumFlow.first()

                    Timber.tag(TAG)
                        .d(
                            "Artist delimiters=$artistDelimiters, groupByAlbumArtist=$groupByAlbumArtist, " +
                                "rescanRequired=$rescanRequired, directoryRulesChanged=$directoryRulesChanged " +
                                "(current=$directoryRulesVersion, applied=$lastAppliedDirectoryRulesVersion)"
                        )

                    // --- DELETION PHASE ---
                    // Detect and remove deleted songs efficiently using ID comparison
                    // We do this for INCREMENTAL and FULL modes. REBUILD clears everything anyway.
                    var mediaStoreSongPaths: Map<Long, String> = emptyMap()
                    var mediaStorePathsChanged = false
                    // Deletions are applied together with the upsert in one Room transaction
                    // below, so a cancelled/replaced worker cannot leave the library half-updated.
                    val pendingDeletedIds = mutableListOf<Long>()
                    val pendingDeletedSongs = mutableListOf<SongEntity>()
                    var addedMediaStoreIds: Set<Long> = emptySet()
                    if (syncMode != SyncMode.REBUILD) {
                        // Only compare MediaStore-backed songs.
                        val localSongIds = musicDao.getAllMediaStoreSongIds().toHashSet()
                        mediaStoreSongPaths = fetchMediaStoreSongPaths(directoryResolver)
                        val mediaStoreIds = mediaStoreSongPaths.keys

                        // A move can preserve both _ID and DATE_MODIFIED on some media
                        // providers. Compare paths as part of the cheap reconciliation query so
                        // an automatic incremental sync cannot leave a stale, greyed-out entry.
                        val localSongPaths = musicDao.getAllMediaStoreSongPaths()
                            .associate { it.id to it.filePath }
                        // A move is also reported by some providers as a delete + insert. In
                        // that case the new row can keep its original DATE_ADDED/DATE_MODIFIED,
                        // so a timestamp-only incremental query would miss it entirely. Treat
                        // any MediaStore ID that is not in Room as a change as well; the full
                        // reconciliation query then imports the row and removes the old one.
                        addedMediaStoreIds = mediaStoreSongPaths.keys - localSongIds
                        val movedMediaStoreRows = localSongPaths.any { (id, oldPath) ->
                            mediaStoreSongPaths[id]?.let { newPath -> newPath != oldPath } == true
                        }
                        mediaStorePathsChanged = movedMediaStoreRows || addedMediaStoreIds.isNotEmpty()
                        if (mediaStorePathsChanged) {
                            Timber.tag(TAG).i(
                                "Detected MediaStore path/ID changes " +
                                    "(moved=$movedMediaStoreRows, added=${addedMediaStoreIds.size}); " +
                                    "forcing full reconciliation"
                            )
                        }

                        // Identify IDs that are in local DB but not in MediaStore
                        val deletedIds = localSongIds - mediaStoreIds

                        if (deletedIds.isNotEmpty()) {
                            Timber.tag(TAG)
                                .i("Found ${deletedIds.size} deleted songs. Scheduling removal from database...")
                            pendingDeletedIds.addAll(deletedIds)
                            if (addedMediaStoreIds.isNotEmpty()) {
                                // Snapshot the old rows so a delete+insert move can be matched
                                // against the newly imported rows and user data can be migrated.
                                deletedIds.toList().chunked(500).forEach { chunk ->
                                    pendingDeletedSongs.addAll(musicDao.getSongsByIdsListSimple(chunk))
                                }
                            }
                        } else {
                            Timber.tag(TAG).d("No deleted songs found.")
                        }

                        // Filesystem fallback rows are intentionally outside the MediaStore ID
                        // set. Reconcile them only when this run performed a real filesystem
                        // walk; background observer updates must not delete them blindly.
                        if (shouldScanUnindexedAudio) {
                            val missingFallbackIds = LocalAudioReconciliation.missingFallbackIds(
                                existingFallbackIds = musicDao.getFilesystemFallbackSongIds(),
                                discoveredPaths = discoveredAudioFiles.map { it.path }
                            )
                            if (missingFallbackIds.isNotEmpty()) {
                                musicDao.deleteSongsAndRelatedData(missingFallbackIds)
                            }

                            // A previous refresh may have imported a file through the direct
                            // filesystem fallback. If Android has since added the exact same
                            // path to MediaStore, the normal MediaStore row is authoritative;
                            // delete only the fallback copy to prevent duplicate list entries.
                            mediaStoreSongPaths.values
                                .distinct()
                                .chunked(500)
                                .forEach { paths ->
                                    val duplicateFallbackIds =
                                        musicDao.getFilesystemFallbackSongIdsAtPaths(paths)
                                    if (duplicateFallbackIds.isNotEmpty()) {
                                        musicDao.deleteSongsAndRelatedData(duplicateFallbackIds)
                                    }
                                }
                        }
                    }

                    // --- FETCH PHASE ---
                    // Determine what to fetch based on mode
                    // If REBUILD or FULL or RescanRequired or Fresh Install -> Fetch EVERYTHING
                    // (timestamp = 0)
                    // If INCREMENTAL -> Fetch only changes since lastSyncTimestamp
                    val fetchTimestamp =
                            if (!forceReconcile && !mediaStorePathsChanged && syncMode == SyncMode.INCREMENTAL &&
                                            !rescanRequired &&
                                            !directoryRulesChanged &&
                                            !isFreshInstall
                            ) {
                                lastSyncTimestamp /
                                        1000 // Convert to seconds for MediaStore comparison
                            } else {
                                0L
                            }

                    Timber.tag(TAG)
                        .i("Fetching music from MediaStore (since: $fetchTimestamp seconds)...")

                    // Update every 50 songs or ~5% of library
                    val progressBatchSize = 50

                    val songsToInsert =
                            fetchMusicFromMediaStore(
                                    fetchTimestamp,
                                    forceMetadata,
                                    directoryResolver,
                                    discoveredAudioFiles,
                                    syncMode == SyncMode.REBUILD,
                                    // Artist/album parsing settings changed: every song must be
                                    // re-derived, not just the ones whose file changed.
                                    rescanRequired,
                                    progressBatchSize
                            ) { current, total, phaseOrdinal ->
                                setProgress(
                                        workDataOf(
                                                PROGRESS_CURRENT to current,
                                                PROGRESS_TOTAL to total,
                                                PROGRESS_PHASE to phaseOrdinal
                                        )
                                )
                            }

                    Timber.tag(TAG)
                        .i("Fetched ${songsToInsert.size} new/modified songs from MediaStore.")

                    // Detect moves/renames that MediaStore reported as delete + insert with a
                    // new _ID, so favorites/lyrics/playlists/play counts can follow the song.
                    val movedSongMappings = if (
                        pendingDeletedSongs.isNotEmpty() && addedMediaStoreIds.isNotEmpty()
                    ) {
                        findMovedSongMappings(
                            oldSongs = pendingDeletedSongs,
                            newSongs = songsToInsert.filter { it.id in addedMediaStoreIds },
                            currentMediaStorePaths = mediaStoreSongPaths.values
                        )
                    } else {
                        emptyList()
                    }
                    if (movedSongMappings.isNotEmpty()) {
                        Timber.tag(TAG).i(
                            "Detected ${movedSongMappings.size} moved/renamed song(s); " +
                                "migrating user data to their new MediaStore IDs"
                        )
                    }

                    // --- PROCESSING PHASE ---
                    val anySongsFetched = songsToInsert.isNotEmpty()
                    if (anySongsFetched) {

                        val allExistingArtists =
                                if (syncMode == SyncMode.REBUILD) {
                                    emptyList()
                                } else {
                                    musicDao.getAllArtistsListRaw()
                                }
                        val allExistingAlbums =
                                if (syncMode == SyncMode.REBUILD) {
                                    emptyList()
                                } else {
                                    musicDao.getAllAlbumsList(emptyList(), false, 0)
                                }

                        val existingArtistMetadata =
                                allExistingArtists.associate { it.id to (it.imageUrl to it.customImageUri) }
                        val existingArtistTrackCounts =
                                allExistingArtists.associate { it.id to it.trackCount }
                        
                        // Load all existing artist IDs to ensure stability across incremental syncs
                        val existingArtistIdMap = allExistingArtists.associate { it.name to it.id }.toMutableMap()
                        val maxArtistId = musicDao.getMaxArtistId() ?: 0L

                        Timber.tag(TAG)
                            .i("Processing ${songsToInsert.size} songs for upsert. Hash: ${songsToInsert.hashCode()}")

                        val (correctedSongs, albums, artists, crossRefs) =
                                preProcessAndDeduplicateWithMultiArtist(
                                        songs = songsToInsert,
                                        artistDelimiters = artistDelimiters,
                                        wordDelimiters = artistWordDelimiters,
                                        extractFromTitle = extractArtistsFromTitle,
                                        groupByAlbumArtist = groupByAlbumArtist,
                                        existingArtistMetadata = existingArtistMetadata,
                                        existingArtistTrackCounts = existingArtistTrackCounts,
                                        existingAlbums = allExistingAlbums,
                                        existingArtistIdMap = existingArtistIdMap,
                                        initialMaxArtistId = maxArtistId,
                                        isRebuild = syncMode == SyncMode.REBUILD
                                )

                        // Use incrementalSyncMusicData for all modes except REBUILD
                        // Even for FULL sync, we can just upsert the values
                        if (syncMode == SyncMode.REBUILD) {
                            // Keep clear + insert in one transaction to avoid partial clears
                            // if this worker gets cancelled/replaced mid-rebuild.
                            musicDao.rebuildMusicDataWithCrossRefs(
                                    correctedSongs,
                                    albums,
                                    artists,
                                    crossRefs
                            )
                        } else {
                            // incrementalSyncMusicData applies the deletions collected in the
                            // deletion phase together with the upserts in one transaction.
                            musicDao.incrementalSyncMusicData(
                                    songs = correctedSongs,
                                    albums = albums,
                                    artists = artists,
                                    crossRefs = crossRefs,
                                    deletedSongIds = pendingDeletedIds.toList(),
                                    movedSongIds = movedSongMappings
                            )
                        }
                    } else if (pendingDeletedIds.isNotEmpty()) {
                        // Only deletions: still remove favorites/lyrics/cross-refs and prune
                        // orphaned albums/artists in a single transaction.
                        musicDao.deleteSongsAndRelatedData(pendingDeletedIds.toList())
                    } else if (syncMode == SyncMode.REBUILD) {
                        // Rebuild with an empty MediaStore result must still clear stale rows.
                        musicDao.rebuildMusicDataWithCrossRefs(
                            emptyList(),
                            emptyList(),
                            emptyList(),
                            emptyList()
                        )
                    }

                    // Clear the rescan required flag
                    userPreferencesRepository.clearArtistSettingsRescanRequired()

                    userPreferencesRepository.markDirectoryRulesVersionApplied(
                        directoryRulesVersion
                    )

                    // Persist the timestamp captured at the START of this run (not "now"): any file
                    // MediaStore indexes while the worker is still running is then re-detected by the
                    // next incremental query instead of being skipped. Always updated on success, even
                    // with no new songs, so we don't re-sync on every launch.
                    userPreferencesRepository.setLastSyncTimestamp(startTime)

                    val endTime = System.currentTimeMillis()
                    Timber.tag(TAG)
                        .i("Synchronization finished successfully in ${endTime - startTime}ms.")


                    // Count total songs for the output
                    val totalSongs = musicDao.getSongCount().first()
                    if (!runMaintenance) {
                        Timber.tag(TAG).d("Skipping library maintenance phases for local-only sync.")
                        return@withContext Result.success(
                            workDataOf(OUTPUT_TOTAL_SONGS to totalSongs.toLong())
                        )
                    }

                    // --- LRC SCANNING PHASE ---
                    val autoScanLrc = userPreferencesRepository.autoScanLrcFilesFlow.first()
                    if (autoScanLrc) {
                        Timber.tag(TAG)
                            .i("Auto-scan LRC files enabled. Starting scan phase in chunks...")

                        // Get ALL media store song IDs to scan in manageable chunks
                        val mediaStoreSongIds = musicDao.getAllMediaStoreSongIds()
                        val totalToScan = mediaStoreSongIds.size
                        var totalScannedCount = 0

                        mediaStoreSongIds.chunked(1000).forEach { idBatch ->
                            val batchEntities = musicDao.getSongsByIdsListSimple(idBatch)
                            val batchSongs =
                                    batchEntities.map { entity ->
                                        Song(
                                                id = entity.id.toString(),
                                                title = entity.title,
                                                artist = entity.artistName,
                                                artistId = entity.artistId,
                                                album = entity.albumName,
                                                albumId = entity.albumId,
                                                path = entity.filePath,
                                                contentUriString = entity.contentUriString,
                                                albumArtUriString = entity.albumArtUriString,
                                                duration = entity.duration,
                                                lyrics = entity.lyrics,
                                                dateAdded = entity.dateAdded,
                                                trackNumber = entity.trackNumber,
                                                year = entity.year,
                                                mimeType = entity.mimeType,
                                                bitrate = entity.bitrate,
                                                sampleRate = entity.sampleRate
                                        )
                                    }

                            val batchScannedCount =
                                    lyricsRepository.scanAndAssignLocalLrcFiles(batchSongs) {
                                            current,
                                            total ->
                                        // Progress within the current batch
                                        val overallCurrent = totalScannedCount + current
                                        setProgress(
                                                workDataOf(
                                                        PROGRESS_CURRENT to overallCurrent,
                                                        PROGRESS_TOTAL to totalToScan,
                                                        PROGRESS_PHASE to
                                                                SyncProgress.SyncPhase.SCANNING_LRC
                                                                        .ordinal
                                                )
                                        )
                                    }
                            totalScannedCount += idBatch.size
                            Log.d(
                                    TAG,
                                    "LRC Scan: Processed batch of ${idBatch.size}, total assigned so far: $batchScannedCount"
                            )
                        }

                        Log.i(TAG, "LRC Scan finished for $totalToScan songs.")
                    }

                    // Clean orphaned album art cache files
                    setProgress(
                        workDataOf(
                            PROGRESS_PHASE to SyncProgress.SyncPhase.CLEANING_CACHE.ordinal
                        )
                    )
                    val allSongIds = musicDao.getAllSongIds().toSet()
                    AlbumArtCacheManager.cleanOrphanedCacheFiles(applicationContext, allSongIds)

                    // Recalculate total
                    val finalTotalSongs = musicDao.getSongCount().first()

                    Result.success(workDataOf(OUTPUT_TOTAL_SONGS to finalTotalSongs.toLong()))
                } catch (e: Exception) {
                    Log.e(TAG, "Error during MediaStore synchronization", e)
                    Result.failure()
                } finally {
                    Trace.endSection() // End SyncWorker.doWork
                }
            }

    /** Data class to hold the result of multi-artist preprocessing. */
    private data class MultiArtistProcessResult(
        val songs: List<SongEntity>,
        val albums: List<AlbumEntity>,
        val artists: List<ArtistEntity>,
        val crossRefs: List<SongArtistCrossRef>
    )

    /**
     * Process songs with multi-artist support. Splits artist names by delimiters and creates proper
     * cross-references.
     */
    private suspend fun preProcessAndDeduplicateWithMultiArtist(
            songs: List<SongEntity>,
            artistDelimiters: List<String>,
            wordDelimiters: List<String> = emptyList(),
            extractFromTitle: Boolean = true,
            groupByAlbumArtist: Boolean,
            existingArtistMetadata: Map<Long, Pair<String?, String?>>,
            existingArtistTrackCounts: Map<Long, Int> = emptyMap(),
            existingAlbums: List<AlbumEntity>,
            existingArtistIdMap: MutableMap<String, Long>,
            initialMaxArtistId: Long,
            isRebuild: Boolean = false
    ): MultiArtistProcessResult {
        
        val nextArtistId = AtomicLong(initialMaxArtistId + 1)
        val artistNameToId = existingArtistIdMap // Re-use the map passed in
        
        val allCrossRefs = mutableListOf<SongArtistCrossRef>()
        val artistTrackCounts = mutableMapOf<Long, Int>()
        val albumMap = mutableMapOf<AlbumGroupingKey, Long>()
        val artistSplitCache = mutableMapOf<String, List<String>>()
        val correctedSongs = ArrayList<SongEntity>(songs.size)

        existingAlbums
            .sortedBy { it.id }
            .forEach { album ->
                buildAlbumGroupingKeys(album).forEach { key ->
                    albumMap.putIfAbsent(key, album.id)
                }
            }

        songs.forEach { song ->
            val rawArtistName = song.artistName
            val songArtistNameTrimmed = rawArtistName.trim()

            // Split artist field by character + word delimiters
            val allArtistsForSong =
                    artistSplitCache.getOrPut("$rawArtistName\u0000${song.title}\u0000$extractFromTitle") {
                        collectArtistNames(
                            rawArtistName = rawArtistName,
                            title = song.title,
                            artistDelimiters = artistDelimiters,
                            wordDelimiters = wordDelimiters,
                            extractFromTitle = extractFromTitle
                        )
                    }

            allArtistsForSong.forEach { artistName ->
                val normalizedName = artistName.trim()
                if (normalizedName.isNotEmpty() && !artistNameToId.containsKey(normalizedName)) {
                     val id = nextArtistId.getAndIncrement()
                     artistNameToId[normalizedName] = id
                }
            }

            val primaryArtistName =
                    allArtistsForSong.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                            ?: songArtistNameTrimmed
            val primaryArtistId = artistNameToId[primaryArtistName] ?: song.artistId

            allArtistsForSong.forEachIndexed { index, artistName ->
                val normalizedName = artistName.trim()
                val artistId = artistNameToId[normalizedName]
                if (artistId != null) {
                    val isPrimary = (index == 0) // First artist is primary
                    allCrossRefs.add(
                            SongArtistCrossRef(
                                    songId = song.id,
                                    artistId = artistId,
                                    isPrimary = isPrimary
                            )
                    )
                    artistTrackCounts[artistId] = (artistTrackCounts[artistId] ?: 0) + 1
                }
            }

            // --- Album Logic ---
            val albumKey = buildAlbumGroupingKey(song)
            val finalAlbumId = albumMap.getOrPut(albumKey) { song.albumId }

            // Build serialized artists JSON for efficient loading without JOINs
            val artistRefsForJson = allArtistsForSong.mapIndexed { index, name ->
                val normalizedName = name.trim()
                val artistId = artistNameToId[normalizedName] ?: 0L
                ArtistRef(id = artistId, name = normalizedName, isPrimary = index == 0)
            }.filter { it.name.isNotEmpty() }

            correctedSongs.add(
                    song.copy(
                            artistId = primaryArtistId,
                            artistName = rawArtistName, // Preserving full artist string for display
                            albumId = finalAlbumId,
                            artistsJson = serializeArtistRefs(artistRefsForJson)
                    )
            )
        }

        // Build Entities. Only artists that appear in this batch are emitted: re-upserting
        // every existing artist would reset track_count to 0 for artists whose songs were
        // not part of this sync.
        val artistEntities = artistNameToId.mapNotNull { (name, id) ->
            val count = artistTrackCounts[id] ?: return@mapNotNull null
            val metadata = existingArtistMetadata[id]
            val existingCount = existingArtistTrackCounts[id]
            ArtistEntity(
                id = id,
                name = name,
                trackCount = existingCount ?: count,
                imageUrl = metadata?.first,
                customImageUri = metadata?.second
            )
        }

        // Album rows are aggregates over every song in the album. A partial sync only sees the
        // songs that changed, so merge them with the songs already stored for that album before
        // computing title/artist/art/song count; otherwise a single-track update overwrites
        // album-level metadata with partial data.
        val existingAlbumsById = existingAlbums.associateBy { it.id }
        val albumEntities = correctedSongs.groupBy { it.albumId }.map { (catAlbumId, songsInAlbum) ->
             val existingAlbum = existingAlbumsById[catAlbumId]
             val incomingIds = songsInAlbum.mapTo(HashSet(songsInAlbum.size)) { it.id }
             val storedAlbumSongs = if (isRebuild || existingAlbum == null) {
                 emptyList()
             } else {
                 musicDao.getSongsByAlbumIdOnce(catAlbumId).filter { it.id !in incomingIds }
             }
             val albumSongs = songsInAlbum + storedAlbumSongs
             val firstSong = songsInAlbum.first()
             val representativeAlbumArt = albumSongs.firstNotNullOfOrNull { it.albumArtUriString }
                 ?: existingAlbum?.albumArtUriString
             val determinedAlbumArtist = chooseAlbumDisplayArtist(
                 songs = albumSongs,
                 preferAlbumArtist = groupByAlbumArtist,
                 artistDelimiters = artistDelimiters,
                 wordDelimiters = wordDelimiters
             )
             val determinedAlbumArtistId = resolveAlbumDisplayArtistId(
                 displayArtist = determinedAlbumArtist,
                 songs = albumSongs,
                 artistNameToId = artistNameToId,
                 artistDelimiters = artistDelimiters,
                 wordDelimiters = wordDelimiters
             )
             val metadataAlbumArtist = albumSongs
                 .mapNotNull { song ->
                     song.albumArtist?.takeIf { it.isNotBlank() }
                 }
                 .groupingBy { it }
                 .eachCount()
                 .maxByOrNull { it.value }
                 ?.key

             AlbumEntity(
                 id = catAlbumId,
                 title = firstSong.albumName,
                 artistName = determinedAlbumArtist,
                 artistId = determinedAlbumArtistId,
                 albumArtUriString = representativeAlbumArt,
                 songCount = albumSongs.size,
                 dateAdded = albumSongs.minOfOrNull { it.dateAdded }
                     ?: existingAlbum?.dateAdded
                     ?: firstSong.dateAdded,
                 year = firstSong.year.takeIf { it > 0 }
                     ?: albumSongs.firstOrNull { it.year > 0 }?.year
                     ?: existingAlbum?.year
                     ?: 0,
                 albumArtist = metadataAlbumArtist ?: existingAlbum?.albumArtist
             )
        }

        return MultiArtistProcessResult(
                songs = correctedSongs, // Corrected songs have the right Album IDs now
                albums = albumEntities,
                artists = artistEntities,
                crossRefs = allCrossRefs
        )
    }

    /**
     * Fetches a map of Song ID -> Genre Name using the MediaStore.Audio.Genres table. This is
     * necessary because the GENRE column in MediaStore.Audio.Media is not reliably available or
     * populated on all Android versions (especially pre-API 30).
     * 
     * Optimized: 
     * 1. Caches results for 1 hour to avoid refetching on incremental syncs
     * 2. Fetches all genres first, then queries members in parallel with controlled concurrency
     */
    private suspend fun fetchGenreMap(forceRefresh: Boolean = false): Map<Long, String> = coroutineScope {
        // Optimization: Skip genre map on Android 11+ because we can query GENRE directly.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return@coroutineScope emptyMap()
        }

        // Check cache first (valid for 1 hour)
        val now = System.currentTimeMillis()
        val cacheAge = now - genreMapCacheTimestamp
        if (!forceRefresh && genreMapCache.isNotEmpty() && cacheAge < GENRE_CACHE_TTL_MS) {
            Log.d(TAG, "Using cached genre map (${genreMapCache.size} entries, age: ${cacheAge/1000}s)")
            return@coroutineScope genreMapCache
        }
        
        val genreMap = ConcurrentHashMap<Long, String>()
        val genreProjection = arrayOf(MediaStore.Audio.Genres._ID, MediaStore.Audio.Genres.NAME)
        
        // Semaphore to limit concurrent queries (avoid overwhelming ContentResolver)
        val querySemaphore = Semaphore(4)

        try {
            // Step 1: Fetch all genres (single query)
            val genres = mutableListOf<Pair<Long, String>>()
            
            contentResolver.query(
                            MediaStore.Audio.Genres.EXTERNAL_CONTENT_URI,
                            genreProjection,
                            null,
                            null,
                            null
                    )
                    ?.use { cursor ->
                        val idCol = cursor.getColumnIndex(MediaStore.Audio.Genres._ID)
                        val nameCol = cursor.getColumnIndex(MediaStore.Audio.Genres.NAME)

                        if (idCol >= 0 && nameCol >= 0) {
                            while (cursor.moveToNext()) {
                                val genreId = cursor.getLong(idCol)
                                val genreName = cursor.getString(nameCol)

                                if (!genreName.isNullOrBlank() &&
                                                !genreName.equals("unknown", ignoreCase = true)
                                ) {
                                    genres.add(genreId to genreName)
                                }
                            }
                        }
                    }
            
            // Step 2: Fetch members for each genre in parallel (controlled concurrency)
            genres.map { (genreId, genreName) ->
                async(Dispatchers.IO) {
                    querySemaphore.withPermit {
                        val membersUri =
                                MediaStore.Audio.Genres.Members.getContentUri(
                                        "external",
                                        genreId
                                )
                        val membersProjection =
                                arrayOf(MediaStore.Audio.Genres.Members.AUDIO_ID)

                        contentResolver.query(
                                        membersUri,
                                        membersProjection,
                                        null,
                                        null,
                                        null
                                )
                                ?.use { membersCursor ->
                                    val audioIdCol =
                                            membersCursor.getColumnIndex(
                                                    MediaStore.Audio.Genres.Members.AUDIO_ID
                                            )
                                    if (audioIdCol >= 0) {
                                        while (membersCursor.moveToNext()) {
                                            val audioId = membersCursor.getLong(audioIdCol)
                                            // If a song has multiple genres, the last one processed wins.
                                            // This is acceptable as a primary genre for display.
                                            genreMap[audioId] = genreName
                                        }
                                    }
                                }
                    }
                }
            }.awaitAll()
            
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching genre map", e)
        }
        
        // Update cache
        if (genreMap.isNotEmpty()) {
            genreMapCache = genreMap.toMap()
            genreMapCacheTimestamp = System.currentTimeMillis()
            Log.d(TAG, "Genre map cache updated with ${genreMap.size} entries")
        }
        
        genreMap
    }

    /** Raw data extracted from cursor - lightweight class for fast iteration */
    private data class RawSongData(
            val id: Long,
            val contentUriString: String,
            val albumId: Long,
            val artistId: Long,
            val filePath: String,
            val mimeType: String?,
            val title: String,
            val artist: String,
            val album: String,
            val albumArtist: String?,
            val duration: Long,
            val trackNumber: Int,
            val discNumber: Int?,
            val year: Int,
            val dateAdded: Long,
            val dateModified: Long,
            val genre: String?,
            // Generic Files rows do not carry the Audio table's tag columns reliably.
            val metadataIncomplete: Boolean = false
    )

    private fun isSongUnchanged(raw: RawSongData, existing: SongEntity?): Boolean {
        if (existing == null) return false

        val parentDir = File(raw.filePath).parent ?: ""
        val existingDateModified = if (existing.dateModified > 0L) {
            existing.dateModified
        } else {
            // Rows written before the date_modified column existed stored DATE_MODIFIED in
            // date_added. Fall back to that so they are reprocessed once and backfilled.
            TimeUnit.MILLISECONDS.toSeconds(existing.dateAdded)
        }

        val pathAndTimestampMatch = existing.filePath == raw.filePath &&
            existing.parentDirectoryPath == parentDir &&
            existingDateModified == raw.dateModified
        if (raw.metadataIncomplete) {
            return pathAndTimestampMatch
        }

        // Only compare fields that come straight from MediaStore. artist_id and album_id are
        // replaced with app-assigned IDs during preprocessing, so comparing them with the raw
        // MediaStore IDs made every song look "changed" and forced a full reprocessing on
        // every reconciliation sync.
        return pathAndTimestampMatch &&
            existing.title == raw.title &&
            existing.artistName == raw.artist &&
            existing.albumName == raw.album &&
            existing.duration == raw.duration &&
            existing.trackNumber == raw.trackNumber &&
            existing.discNumber == raw.discNumber &&
            existing.year == raw.year
    }

    /**
     * Matches rows that disappeared from MediaStore with newly added rows that are very likely
     * the same file after a move/rename (some providers assign a brand-new _ID on move).
     * Returns old-id -> new-id pairs. Only confident, unambiguous matches are accepted so user
     * data is never attached to an unrelated song.
     */
    private fun findMovedSongMappings(
        oldSongs: List<SongEntity>,
        newSongs: List<SongEntity>,
        currentMediaStorePaths: Collection<String>
    ): List<Pair<Long, Long>> {
        if (oldSongs.isEmpty() || newSongs.isEmpty()) return emptyList()
        val presentPaths = currentMediaStorePaths.mapTo(HashSet()) { normalizeLocalPath(it) }
        val oldCandidates = oldSongs.filter { normalizeLocalPath(it.filePath) !in presentPaths }
        if (oldCandidates.isEmpty()) return emptyList()

        val scored = mutableListOf<Triple<Int, SongEntity, SongEntity>>()
        oldCandidates.forEach { old ->
            newSongs.forEach { new ->
                val score = scoreMovedSongMatch(old, new)
                if (score > 0) scored += Triple(score, old, new)
            }
        }
        if (scored.isEmpty()) return emptyList()
        scored.sortByDescending { it.first }

        val usedOld = HashSet<Long>()
        val usedNew = HashSet<Long>()
        val mappings = mutableListOf<Pair<Long, Long>>()
        scored.forEach { (score, old, new) ->
            if (old.id in usedOld || new.id in usedNew) return@forEach
            val ambiguous = scored.any { (otherScore, otherOld, otherNew) ->
                otherScore == score && (
                    (otherOld.id == old.id && otherNew.id != new.id && otherNew.id !in usedNew) ||
                        (otherNew.id == new.id && otherOld.id != old.id && otherOld.id !in usedOld)
                    )
            }
            if (!ambiguous) {
                usedOld += old.id
                usedNew += new.id
                mappings += old.id to new.id
            }
        }
        return mappings
    }

    private fun scoreMovedSongMatch(old: SongEntity, new: SongEntity): Int {
        val oldFile = File(old.filePath)
        val newFile = File(new.filePath)
        val sameName = oldFile.name.equals(newFile.name, ignoreCase = true)
        val sameDir = oldFile.parent?.equals(newFile.parent, ignoreCase = true) == true
        val oldModified = if (old.dateModified > 0L) {
            old.dateModified
        } else {
            TimeUnit.MILLISECONDS.toSeconds(old.dateAdded)
        }
        val sameModified = oldModified > 0L && oldModified == new.dateModified
        val sameDuration = old.duration > 0L && new.duration > 0L &&
            kotlin.math.abs(old.duration - new.duration) <= 1500L
        val sameTitle = old.title.equals(new.title, ignoreCase = true)
        return when {
            sameName && sameDuration && sameModified -> 4
            sameName && sameDuration -> 3
            sameDir && sameModified && sameDuration -> 3
            sameModified && sameDuration && sameTitle -> 2
            sameName && sameModified -> 2
            else -> 0
        }
    }

    private suspend fun fetchMusicFromMediaStore(
            sinceTimestamp: Long, // Seconds
            forceMetadata: Boolean,
            directoryResolver: DirectoryRuleResolver,
            discoveredAudioFiles: List<MediaStoreAudioScanner.DiscoveredAudioFile>,
            isRebuild: Boolean,
            forceReprocess: Boolean,
            progressBatchSize: Int,
            onProgress: suspend (current: Int, total: Int, phaseOrdinal: Int) -> Unit
    ): List<SongEntity> {
        Trace.beginSection("SyncWorker.fetchMusicFromMediaStore")

        val deepScan = forceMetadata
        val genreMap = fetchGenreMap() // Load genres upfront

        val projectionList = mutableListOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ARTIST_ID,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.ALBUM_ID,
                MediaStore.Audio.Media.ALBUM_ARTIST,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.MIME_TYPE,
                MediaStore.Audio.Media.TRACK,
                MediaStore.Audio.Media.YEAR,
                MediaStore.Audio.Media.DATE_ADDED,
                MediaStore.Audio.Media.DATE_MODIFIED
        )

        // API 30+ supports GENRE in the main audio table
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            projectionList.add(MediaStore.Audio.Media.GENRE)
        }

        val projection = projectionList.toTypedArray()

        val (baseSelection, baseArgs) = buildLocalAudioSelection(minSongDurationMs)
        val selectionBuilder = StringBuilder(baseSelection)
        val selectionArgsList = baseArgs.toMutableList()

        // Incremental selection
        if (sinceTimestamp > 0) {
            selectionBuilder.append(
                    " AND (${MediaStore.Audio.Media.DATE_MODIFIED} > ? OR ${MediaStore.Audio.Media.DATE_ADDED} > ?)"
            )
            selectionArgsList.add(sinceTimestamp.toString())
            selectionArgsList.add(sinceTimestamp.toString())
        }

        val selection = selectionBuilder.toString()
        val selectionArgs = selectionArgsList.toTypedArray()

        // Phase 1: Fast cursor iteration to collect raw data
        val rawDataList = mutableListOf<RawSongData>()

        contentResolver.query(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        projection,
                        selection,
                        selectionArgs,
                        null
                )
                ?.use { cursor ->
                    val totalCount = cursor.count
                    onProgress(0, totalCount, SyncProgress.SyncPhase.FETCHING_MEDIASTORE.ordinal)

                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                    val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                    val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                    val artistIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST_ID)
                    val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                    val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                    val albumArtistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ARTIST)
                    val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                    val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                    val mimeTypeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                    val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                    val yearCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR)
                    val dateAddedCol =
                            cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                    val dateModifiedCol =
                            cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                    val genreCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        cursor.getColumnIndex(MediaStore.Audio.Media.GENRE)
                    } else -1

                    while (cursor.moveToNext()) {
                        try {
                            val data = cursor.getString(dataCol) ?: continue
                            // Some file managers leave a stale MediaStore row behind after a
                            // move. Treat the filesystem as authoritative here: otherwise the
                            // stale row is inserted again after clearing app data and keeps
                            // showing the old path as a permanent "source error".
                            if (!File(data).isFile) {
                                Log.d(TAG, "Skipping stale MediaStore row for missing file: $data")
                                continue
                            }
                            val lastSlash = data.lastIndexOf('/')
                            if (lastSlash > 0) {
                                val normalizedParent = data.substring(0, lastSlash)
                                if (directoryResolver.isBlocked(normalizedParent)) {
                                    continue
                                }
                            }
                        } catch (e: Exception) {
                            // Proceed on error
                        }

                        rawDataList.add(
                                RawSongData(
                                        id = cursor.getLong(idCol),
                                        contentUriString = ContentUris.withAppendedId(
                                                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                                                cursor.getLong(idCol)
                                        ).toString(),
                                        albumId = cursor.getLong(albumIdCol),
                                        artistId = cursor.getLong(artistIdCol),
                                        filePath = cursor.getString(dataCol) ?: "",
                                        mimeType = if (mimeTypeCol >= 0) cursor.getString(mimeTypeCol) else null,
                                        title =
                                                cursor.getString(titleCol)
                                                        .normalizeMetadataTextOrEmpty()
                                                        .ifEmpty { "Unknown Title" },
                                        artist =
                                                cursor.getString(artistCol)
                                                        .normalizeMetadataTextOrEmpty()
                                                        .ifEmpty { "Unknown Artist" },
                                        album =
                                                cursor.getString(albumCol)
                                                        .normalizeMetadataTextOrEmpty()
                                                        .ifEmpty { "Unknown Album" },
                                        albumArtist =
                                                if (albumArtistCol >= 0)
                                                        cursor.getString(albumArtistCol)
                                                                ?.normalizeMetadataTextOrEmpty()
                                                                ?.takeIf { it.isNotBlank() }
                                                else null,
                                        duration = cursor.getLong(durationCol),
                                        trackNumber = cursor.getInt(trackCol) % 1000,
                                        discNumber = (cursor.getInt(trackCol) / 1000).takeIf { it > 0 },
                                        year = cursor.getInt(yearCol),
                                        dateAdded = cursor.getLong(dateAddedCol),
                                        dateModified = cursor.getLong(dateModifiedCol),
                                        genre = if (genreCol >= 0) cursor.getString(genreCol) else null
                                )
                        )
                    }
                }

        // Some OEM media providers index a valid .flac file in the generic Files
        // collection but never expose it through MediaStore.Audio. Query that collection
        // explicitly as a narrow fallback. Without this, re-scanning the file succeeds but
        // the normal Audio query still returns no row, so the library appears to ignore FLAC.
        appendUnclassifiedFlacFiles(rawDataList, directoryResolver)
        appendFilesystemAudioFallbacks(rawDataList, discoveredAudioFiles)

        if (rawDataList.isEmpty()) {
            Log.i(TAG, "MediaStore cursor produced 0 raw songs after directory filtering")
            Trace.endSection()
            return emptyList()
        }

        // Phase 2: Identify changed songs and merge with existing data in chunks
        val artistDelimiters = userPreferencesRepository.artistDelimitersFlow.first()
        val artistWordDelimiters = userPreferencesRepository.artistWordDelimitersFlow.first()
        val rawSongCount = rawDataList.size
        val songsToProcess = if (isRebuild || forceReprocess) {
             rawDataList.toList()
        } else {
            // Find existing data for these songs to avoid unnecessary reprocessing
            // and to preserve user edits.
            val results = mutableListOf<RawSongData>()
            
            rawDataList.chunked(500).forEach { batch ->
                val ids = batch.map { it.id }
                val existingMap = musicDao.getSongsByIdsListSimple(ids).associateBy { it.id }
                
                batch.forEach { raw ->
                    val existing = existingMap[raw.id]
                    if (!isSongUnchanged(raw, existing)) {
                        results.add(raw)
                    }
                }
            }
            results
        }

        // rawDataList is no longer needed 鈥?release its memory before the processing phase,
        // which may allocate large existingMap objects and metadata ByteArrays.
        rawDataList.clear()

        val totalCount = songsToProcess.size
        Log.i(
            TAG,
            "MediaStore raw=$rawSongCount, songsToProcess=$totalCount, isRebuild=$isRebuild"
        )
        if (totalCount == 0) {
            Trace.endSection()
            return emptyList()
        }

        // Phase 3: Parallel processing of songs with metadata merging
        onProgress(0, totalCount, SyncProgress.SyncPhase.PROCESSING_FILES.ordinal)
        val processedCount = AtomicInteger(0)
        val concurrencyLimit = 4 // Reduced concurrency to save memory
        val semaphore = Semaphore(concurrencyLimit)

        // Process batches sequentially so each batch's existingMap can be GC'd before the next
        // batch is loaded. The semaphore still limits concurrency within each batch.
        val songs = mutableListOf<SongEntity>()
        for (batch in songsToProcess.chunked(200)) {
            val ids = batch.map { it.id }
            val existingMap = if (isRebuild) emptyMap() else musicDao.getSongsByIdsListSimple(ids).associateBy { it.id }
            val batchResults = coroutineScope {
                batch.map { raw ->
                    async {
                        semaphore.withPermit {
                            val localSong = existingMap[raw.id]
                            val mediaStoreSong =
                                processSongData(
                                    raw = raw,
                                    genreMap = genreMap,
                                    deepScan = deepScan,
                                    forceAlbumArtRefresh = deepScan || localSong != null
                                )

                            val song = if (localSong != null) {
                                // Preserve user-edited fields. Favorite/lyrics/bitrate/sampleRate
                                // are merged from the existing row inside incrementalSyncMusicData.
                                mediaStoreSong.copy(
                                    dateAdded = localSong.dateAdded,
                                    title = if (localSong.title.isNotBlank() && localSong.title != mediaStoreSong.title) localSong.title else mediaStoreSong.title,
                                    artistName = choosePreferredArtistName(
                                        localArtistName = localSong.artistName,
                                        mediaStoreArtistName = mediaStoreSong.artistName,
                                        artistDelimiters = artistDelimiters,
                                        wordDelimiters = artistWordDelimiters
                                    ),
                                    albumName = if (localSong.albumName.isNotBlank() && localSong.albumName != mediaStoreSong.albumName) localSong.albumName else mediaStoreSong.albumName,
                                    genre = localSong.genre ?: mediaStoreSong.genre,
                                    trackNumber = if (localSong.trackNumber != 0) localSong.trackNumber else mediaStoreSong.trackNumber,
                                    discNumber = localSong.discNumber ?: mediaStoreSong.discNumber,
                                    albumArtUriString = mediaStoreSong.albumArtUriString
                                )
                            } else {
                                mediaStoreSong
                            }

                            val count = processedCount.incrementAndGet()
                            if (count % progressBatchSize == 0 || count == totalCount) {
                                onProgress(count, totalCount, SyncProgress.SyncPhase.PROCESSING_FILES.ordinal)
                            }
                            song
                        }
                    }
                }.awaitAll()
            }
            songs.addAll(batchResults)
        }

        // Filesystem fallback rows bypass MediaStore's selection (which enforces the minimum
        // duration), so apply the same rule once their real duration has been read from tags.
        val eligibleSongs = songs.filter { song ->
            song.id > LocalAudioReconciliation.FILESYSTEM_FALLBACK_ID_BOUNDARY ||
                isDurationEligibleForLibrary(song)
        }

        Trace.endSection()
        return eligibleSongs
    }

    private fun isDurationEligibleForLibrary(song: SongEntity): Boolean {
        val extension = song.filePath.substringAfterLast('.', "").lowercase()
        if (extension in FLAC_OR_MIDI_EXTENSIONS) return true
        val mime = song.mimeType?.lowercase().orEmpty()
        if (mime.contains("flac") || mime.contains("midi")) return true
        if (song.duration <= 0L) return false
        return song.duration >= minSongDurationMs
    }

    /**
     * Adds FLAC files which an OEM indexed as generic files instead of audio. The generic Files
     * table does not guarantee audio metadata columns, so tags and duration are read from the
     * file later in [processSongData].
     */
    private fun appendUnclassifiedFlacFiles(
        rawSongs: MutableList<RawSongData>,
        directoryResolver: DirectoryRuleResolver
    ) {
        val knownIds = rawSongs.asSequence().mapTo(HashSet()) { it.id }
        val knownPaths = rawSongs.asSequence()
            .mapTo(HashSet()) { normalizeLocalPath(it.filePath) }
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.TITLE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val filesUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

        try {
            contentResolver.query(
                filesUri,
                projection,
                "LOWER(${MediaStore.MediaColumns.DATA}) LIKE ?",
                arrayOf("%.flac"),
                null
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                val titleColumn = cursor.getColumnIndex(MediaStore.MediaColumns.TITLE)
                val mimeTypeColumn = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val addedColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val modifiedColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)

                while (cursor.moveToNext()) {
                    val filePath = cursor.getString(dataColumn)?.takeIf { it.isNotBlank() } ?: continue
                    val id = cursor.getLong(idColumn)
                    if (!knownIds.add(id) || !knownPaths.add(normalizeLocalPath(filePath))) continue
                    if (!File(filePath).isFile) continue
                    val parentPath = File(filePath).parent ?: continue
                    if (directoryResolver.isBlocked(parentPath)) continue

                    val fallbackTitle = File(filePath).nameWithoutExtension.ifBlank { "Unknown Title" }
                    val title = if (titleColumn >= 0) {
                        cursor.getString(titleColumn).normalizeMetadataTextOrEmpty().ifEmpty { fallbackTitle }
                    } else {
                        fallbackTitle
                    }
                    val reportedMimeType = if (mimeTypeColumn >= 0) cursor.getString(mimeTypeColumn) else null
                    rawSongs.add(
                        RawSongData(
                            id = id,
                            contentUriString = ContentUris.withAppendedId(filesUri, id).toString(),
                            albumId = 0L,
                            artistId = 0L,
                            filePath = filePath,
                            mimeType = reportedMimeType?.takeIf { it.startsWith("audio/", true) } ?: "audio/flac",
                            title = title,
                            artist = "Unknown Artist",
                            album = "Unknown Album",
                            albumArtist = null,
                            duration = 0L,
                            trackNumber = 0,
                            discNumber = null,
                            year = 0,
                            dateAdded = if (addedColumn >= 0) cursor.getLong(addedColumn) else 0L,
                            dateModified = if (modifiedColumn >= 0) cursor.getLong(modifiedColumn) else 0L,
                            genre = null,
                            metadataIncomplete = true
                        )
                    )
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to query generic MediaStore FLAC files", error)
        }
    }

    /**
     * Imports files found by the app's own scan when the device declined to expose them through
     * MediaStore. This is intentionally path-based: MediaStore remains useful when available,
     * but it is no longer the sole authority for discovering local audio.
     */
    private suspend fun appendFilesystemAudioFallbacks(
        rawSongs: MutableList<RawSongData>,
        discoveredFiles: List<MediaStoreAudioScanner.DiscoveredAudioFile>
    ) {
        if (discoveredFiles.isEmpty()) return

        val discoveredByPath = discoveredFiles.associateBy { normalizeLocalPath(it.path) }
        val existingFallbackPaths = musicDao.getFilesystemFallbackSongPaths()
            .map { normalizeLocalPath(it.filePath) }
        val missingPaths = LocalAudioReconciliation.pathsWithoutMediaStoreRecord(
            discoveredPaths = discoveredByPath.keys,
            mediaStorePaths = rawSongs.map { it.filePath }
        )
        missingPaths.forEach { normalizedPath ->
            val discovered = discoveredByPath.getValue(normalizedPath)
            val file = File(normalizedPath)
            if (!file.isFile) return@forEach

            rawSongs.add(
                RawSongData(
                    id = LocalAudioReconciliation.fallbackId(normalizedPath),
                    contentUriString = android.net.Uri.fromFile(file).toString(),
                    albumId = 0L,
                    artistId = 0L,
                    filePath = normalizedPath,
                    mimeType = discovered.mimeType,
                    title = file.nameWithoutExtension.ifBlank { "Unknown Title" },
                    artist = "Unknown Artist",
                    album = "Unknown Album",
                    albumArtist = null,
                    duration = 0L,
                    trackNumber = 0,
                    discNumber = null,
                    year = 0,
                    dateAdded = file.lastModified() / 1000L,
                    dateModified = file.lastModified() / 1000L,
                    genre = null,
                    metadataIncomplete = true
                )
            )
        }
    }

    private fun normalizeLocalPath(path: String): String =
        LocalAudioReconciliation.normalizePath(path)

    /**
     * Paths that MediaStore already knows about (audio rows plus generic-file FLAC rows).
     * Passed to [MediaStoreAudioScanner] as "known" so the media scanner is only asked to
     * index files the provider has never seen.
     */
    private fun collectMediaStoreIndexedPaths(): Set<String> {
        val paths = HashSet<String>()
        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                if (dataCol >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(dataCol)?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
                    }
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to collect indexed audio paths", error)
        }
        try {
            contentResolver.query(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
                arrayOf(MediaStore.MediaColumns.DATA),
                "LOWER(${MediaStore.MediaColumns.DATA}) LIKE ?",
                arrayOf("%.flac"),
                null
            )?.use { cursor ->
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                if (dataCol >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(dataCol)?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
                    }
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to collect indexed generic file paths", error)
        }
        return paths
    }

    /**
     * Checks if a metadata field from MediaStore is a default/unknown placeholder.
     * MediaStore uses `<unknown>` for unreadable fields, and our normalization
     * may fall back to `"Unknown Artist"` / `"Unknown Album"` etc.
     */
    private fun isDefaultMetadata(value: String): Boolean {
        val lower = value.trim().lowercase()
        return lower.isEmpty() ||
            lower == "<unknown>" ||
            lower == "unknown" ||
            lower == "unknown artist" ||
            lower == "unknown album"
    }

    /**
     * Process a single song's raw data into a SongEntity. This is the CPU/IO intensive work that
     * benefits from parallelization.
     */
    private suspend fun processSongData(
            raw: RawSongData,
            genreMap: Map<Long, String>,
            deepScan: Boolean,
            forceAlbumArtRefresh: Boolean
    ): SongEntity {
        val parentDir = java.io.File(raw.filePath).parent ?: ""
        val contentUriString = raw.contentUriString

        var albumArtUriString =
                if (raw.id <= LocalAudioReconciliation.FILESYSTEM_FALLBACK_ID_BOUNDARY) {
                    null
                } else {
                    AlbumArtUtils.getAlbumArtUriForLibraryScan(
                        applicationContext,
                        raw.id,
                        forceAlbumArtRefresh
                    )
                }
        val audioMetadata =
                if (deepScan) getAudioMetadata(musicDao, raw.id, raw.filePath, true) else null

        var title = raw.title
        var artist = raw.artist
        var album = raw.album
        var albumArtist = resolveAlbumArtist(
            rawAlbumArtist = raw.albumArtist,
            metadataAlbumArtist = null
        )
        var trackNumber = raw.trackNumber
        var discNumber = raw.discNumber
        var year = raw.year
        var duration = raw.duration
        var genre: String? = genreMap[raw.id] ?: raw.genre // Use mapped genre as default, or direct genre from main cursor

        val shouldAugmentMetadata =
                deepScan ||
                        raw.metadataIncomplete ||
                        raw.filePath.endsWith(".flac", true) ||
                        raw.filePath.endsWith(".wav", true) ||
                        raw.filePath.endsWith(".opus", true) ||
                        raw.filePath.endsWith(".ogg", true) ||
                        raw.filePath.endsWith(".oga", true) ||
                        raw.filePath.endsWith(".aiff", true) ||
                        // Fallback: if MediaStore returned default/missing metadata,
                        // try TagLib+JAudioTagger to read actual tags from the file.
                        // MediaStore uses "<unknown>" for unreadable fields;
                        // our normalization may produce "Unknown Artist"/"Unknown Album".
                        isDefaultMetadata(raw.artist) ||
                        isDefaultMetadata(raw.album)

        if (shouldAugmentMetadata) {
            val file = java.io.File(raw.filePath)
            if (file.exists()) {
                try {
                    AudioMetadataReader.read(file, readArtwork = false)?.let { meta ->
                        if (!meta.title.isNullOrBlank()) title = meta.title
                        if (!meta.artist.isNullOrBlank()) artist = meta.artist
                        if (!meta.album.isNullOrBlank()) album = meta.album
                        albumArtist = resolveAlbumArtist(
                            rawAlbumArtist = albumArtist,
                            metadataAlbumArtist = meta.albumArtist
                        )
                        if (!meta.genre.isNullOrBlank()) genre = meta.genre
                        if (meta.trackNumber != null) trackNumber = meta.trackNumber
                        if (meta.discNumber != null) discNumber = meta.discNumber
                        if (meta.year != null) year = meta.year
                        if (meta.durationMs != null && (duration <= 0L || raw.filePath.endsWith(".flac", true))) {
                            duration = meta.durationMs
                        }

                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read metadata via TagLib for ${raw.filePath}", e)
                }
            }
        }

        return SongEntity(
                id = raw.id,
                title = title,
                artistName = artist,
                artistId = raw.artistId,
                albumArtist = albumArtist,
                albumName = album,
                albumId = raw.albumId,
                contentUriString = contentUriString,
                albumArtUriString = albumArtUriString,
                duration = duration,
                genre = genre,
                filePath = raw.filePath,
                parentDirectoryPath = parentDir,
                trackNumber = trackNumber,
                discNumber = discNumber,
                year = year,
                dateAdded = when {
                    raw.dateAdded > 0L -> TimeUnit.SECONDS.toMillis(raw.dateAdded)
                    raw.dateModified > 0L -> TimeUnit.SECONDS.toMillis(raw.dateModified)
                    else -> System.currentTimeMillis()
                },
                dateModified = raw.dateModified,
                mimeType = audioMetadata?.mimeType ?: raw.mimeType,
                sampleRate = audioMetadata?.sampleRate,
                bitrate = audioMetadata?.bitrate,
                sourceType = 0
        )
    }

    /**
     * Fetches all IDs currently available in MediaStore to identify deleted songs.
     */
    private fun fetchMediaStoreSongPaths(directoryResolver: DirectoryRuleResolver): Map<Long, String> {
        val songs = mutableMapOf<Long, String>()
        val projection = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATA)
        val (selection, selectionArgs) = buildLocalAudioSelection(minSongDurationMs)

        contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
            while (cursor.moveToNext()) {
                val data = cursor.getString(dataCol) ?: continue
                if (!File(data).isFile) {
                    Log.d(TAG, "Ignoring stale MediaStore path during reconciliation: $data")
                    continue
                }
                val parentPath = File(data).parent
                if (parentPath != null && directoryResolver.isBlocked(File(parentPath).absolutePath)) {
                    continue
                }
                songs[cursor.getLong(idCol)] = data
            }
        }

        // Keep generic-file FLAC rows in the reconciliation map as well. Otherwise a
        // successfully imported fallback row would be mistaken for a deleted song on the
        // following sync because it is absent from MediaStore.Audio.
        try {
            contentResolver.query(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
                arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.MediaColumns.DATA),
                "LOWER(${MediaStore.MediaColumns.DATA}) LIKE ?",
                arrayOf("%.flac"),
                null
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val dataColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                while (cursor.moveToNext()) {
                    val data = cursor.getString(dataColumn) ?: continue
                    if (!File(data).isFile) continue
                    val parentPath = File(data).parent ?: continue
                    if (!directoryResolver.isBlocked(parentPath)) {
                        songs[cursor.getLong(idColumn)] = data
                    }
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to reconcile generic MediaStore FLAC files", error)
        }
        return songs
    }

    companion object {
        const val WORK_NAME = "com.theveloper.pixelplay.data.worker.SyncWorker"
        // Distinct unique name so background maintenance never feeds the WORK_NAME-bound
        // isSyncing/syncProgress flows 鈥?the loading indicator stays silent for it.
        const val PERIODIC_MAINTENANCE_WORK_NAME =
            "com.theveloper.pixelplay.data.worker.SyncWorker.PeriodicMaintenance"
        private const val TAG = "SyncWorker"
        const val INPUT_FORCE_METADATA = "input_force_metadata"
        const val INPUT_FORCE_RECONCILE = "input_force_reconcile"
        const val INPUT_SCAN_FILESYSTEM = "input_scan_filesystem"
        const val INPUT_ALLOW_DURING_PLAYBACK = "input_allow_during_playback"
        const val INPUT_RUN_MAINTENANCE = "input_run_maintenance"
        const val INPUT_SYNC_MODE = "input_sync_mode"

        // INCREMENTAL syncs back off this many times while playback is active
        // before running anyway. With WorkManager's exponential backoff
        // (30s -> 60s -> 2m -> 4m -> 8m -> ...), 5 retries cover ~16 minutes.
        private const val MAX_PLAYBACK_DEFERRALS = 5
        private val FLAC_OR_MIDI_EXTENSIONS = setOf("flac", "mid", "midi")

        // Progress reporting constants
        const val PROGRESS_CURRENT = "progress_current"
        const val PROGRESS_TOTAL = "progress_total"
        const val PROGRESS_PHASE = "progress_phase"
        const val OUTPUT_TOTAL_SONGS = "output_total_songs"
        // Genre cache - shared across worker instances to avoid refetching on incremental syncs
        private const val GENRE_CACHE_TTL_MS = 60 * 60 * 1000L // 1 hour
        @Volatile private var genreMapCache: Map<Long, String> = emptyMap()
        @Volatile private var genreMapCacheTimestamp: Long = 0L
        
        fun invalidateGenreCache() {
            genreMapCache = emptyMap()
            genreMapCacheTimestamp = 0L
            Log.d(TAG, "Genre cache invalidated")
        }

        fun startUpSyncWork(deepScan: Boolean = false) =
                OneTimeWorkRequestBuilder<SyncWorker>()
                        .setInputData(
                                workDataOf(
                                        INPUT_FORCE_METADATA to deepScan,
                                        INPUT_RUN_MAINTENANCE to true,
                                        INPUT_SYNC_MODE to SyncMode.INCREMENTAL.name
                                )
                        )
                        .build()

        fun incrementalSyncWork(
            runMaintenance: Boolean = true,
            forceReconcile: Boolean = false,
            scanFilesystem: Boolean = false,
            allowDuringPlayback: Boolean = false
        ) =
                OneTimeWorkRequestBuilder<SyncWorker>()
                        .setInputData(
                                workDataOf(
                                        INPUT_SYNC_MODE to SyncMode.INCREMENTAL.name,
                                        INPUT_RUN_MAINTENANCE to runMaintenance,
                                        INPUT_FORCE_RECONCILE to forceReconcile,
                                        INPUT_SCAN_FILESYSTEM to scanFilesystem,
                                        INPUT_ALLOW_DURING_PLAYBACK to allowDuringPlayback
                                )
                        )
                        .build()

        // Full rescans and rebuilds do heavy bulk writes to Room + the album art cache.
        // Requiring non-critical storage prevents partial/corrupt syncs when the device is
        // nearly full. Not applied to incremental/startup sync so the library still appears
        // immediately when the user opens the app.
        private val heavySyncConstraints: Constraints =
                Constraints.Builder()
                        .setRequiresStorageNotLow(true)
                        .build()

        fun fullSyncWork(
            deepScan: Boolean = false
        ) =
                OneTimeWorkRequestBuilder<SyncWorker>()
                        .setInputData(
                                workDataOf(
                                        INPUT_SYNC_MODE to SyncMode.FULL.name,
                                        INPUT_FORCE_METADATA to deepScan,
                                        INPUT_RUN_MAINTENANCE to true
                                )
                        )
                        .setConstraints(heavySyncConstraints)
                        .build()

        fun rebuildDatabaseWork() =
                OneTimeWorkRequestBuilder<SyncWorker>()
                        .setInputData(
                                workDataOf(
                                        INPUT_SYNC_MODE to SyncMode.REBUILD.name,
                                        INPUT_RUN_MAINTENANCE to true
                                )
                        )
                        .setConstraints(heavySyncConstraints)
                        .build()

        // Daily heavy cleanup (LRC scan and album-art cache). Runs a FULL sync
        // with maintenance on, but only while charging on an unmetered network so it stays
        // invisible to the user.
        fun periodicMaintenanceWork(): PeriodicWorkRequest {
            val constraints = Constraints.Builder()
                .setRequiresCharging(true)
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresStorageNotLow(true)
                .build()
            return PeriodicWorkRequestBuilder<SyncWorker>(24, TimeUnit.HOURS)
                .setInputData(
                    workDataOf(
                        INPUT_SYNC_MODE to SyncMode.FULL.name,
                        INPUT_RUN_MAINTENANCE to true
                    )
                )
                .setConstraints(constraints)
                .build()
        }
    }
    
}
