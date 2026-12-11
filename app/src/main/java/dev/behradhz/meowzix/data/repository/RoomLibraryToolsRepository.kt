package dev.behradhz.meowzix.data.repository

import androidx.room.withTransaction
import dev.behradhz.meowzix.core.model.Track
import dev.behradhz.meowzix.data.db.LibraryDao
import dev.behradhz.meowzix.data.db.AutomaticDuplicatePair
import dev.behradhz.meowzix.data.db.LibraryToolsDao
import dev.behradhz.meowzix.data.db.MeowzixDatabase
import dev.behradhz.meowzix.data.db.TrackEntity
import dev.behradhz.meowzix.data.db.TrackMergeJournalEntity
import dev.behradhz.meowzix.data.db.TrackMetadataOverrideEntity
import dev.behradhz.meowzix.data.recommendation.PersonalizationTrainer
import dev.behradhz.meowzix.domain.library.DuplicateCandidate
import dev.behradhz.meowzix.domain.library.DuplicateEvidence
import dev.behradhz.meowzix.domain.library.LibraryToolsRepository
import dev.behradhz.meowzix.domain.library.TrackMergeJournal
import dev.behradhz.meowzix.domain.library.TrackMergeResult
import dev.behradhz.meowzix.domain.library.TrackMetadataOverride
import dev.behradhz.meowzix.domain.recommendation.RecommendationFeedback
import dev.behradhz.meowzix.domain.recommendation.RecommendationFeedbackAction
import dev.behradhz.meowzix.domain.recommendation.RecommendationFeedbackRepository
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Singleton
class RoomLibraryToolsRepository @Inject constructor(
    private val toolsDao: LibraryToolsDao,
    private val libraryDao: LibraryDao,
    private val database: MeowzixDatabase,
    private val feedbackRepository: RecommendationFeedbackRepository,
    private val personalizationTrainer: PersonalizationTrainer,
    private val searchIndexer: EffectiveTrackSearchIndexer,
    private val clock: LibraryToolsClock,
) : LibraryToolsRepository {
    private val mergeMutex = Mutex()

    override fun observeMetadataOverrides(): Flow<Map<UUID, TrackMetadataOverride>> =
        toolsDao.observeMetadataOverrides().map { rows ->
            rows.associate { entity -> UUID.fromString(entity.trackId) to entity.toDomain() }
        }

    override suspend fun metadataOverride(trackId: UUID): TrackMetadataOverride? =
        toolsDao.metadataOverride(trackId.toString())?.toDomain()

    override suspend fun setMetadataOverride(value: TrackMetadataOverride?) {
        if (value == null) return
        val trackId = value.trackId.toString()
        if (value.isEmpty) {
            toolsDao.deleteMetadataOverride(trackId)
            searchIndexer.refreshTrack(trackId)
            return
        }
        toolsDao.upsertMetadataOverride(
            TrackMetadataOverrideEntity(
                trackId = trackId,
                title = value.title.cleaned(),
                artist = value.artist.cleaned(),
                album = value.album.cleaned(),
                artworkRef = value.artworkRef.cleaned(maxLength = 4_096),
                updatedAtEpochMs = value.updatedAtEpochMs,
            ),
        )
        searchIndexer.refreshTrack(trackId)
    }

    override suspend fun duplicateCandidates(trackId: UUID): List<DuplicateCandidate> {
        val id = trackId.toString()
        val track = libraryDao.trackById(id) ?: return emptyList()
        val exactIds = toolsDao.exactFileMatchIds(id).toSet()

        // Same normalized title and artist, even if recordings have different durations.
        val metadataIds = track.normalizedArtist?.takeIf(String::isNotBlank)?.let { artist ->
            libraryDao.matchingTracks(track.normalizedTitle, artist)
                .filter { !it.hidden && it.id != id }
                .mapTo(mutableSetOf()) { it.id }
        }.orEmpty()

        return (exactIds + metadataIds).mapNotNull { candidateId ->
            libraryDao.trackById(candidateId)?.takeUnless { it.hidden }?.let { entity ->
                DuplicateCandidate(
                    track = entity.toDomain(),
                    evidence = if (candidateId in exactIds) DuplicateEvidence.EXACT_CONTENT else DuplicateEvidence.SAME_TITLE_AND_ARTIST,
                    sourceLabels = libraryDao.sourcesForTrack(candidateId)
                        .map { source -> "${source.type.name.lowercase()} · ${source.availability.name.lowercase()}" }
                        .distinct()
                        .sorted(),
                )
            }
        }.sortedWith(compareBy({ it.evidence != DuplicateEvidence.EXACT_CONTENT }, { it.track.normalizedTitle }))
    }

    override suspend fun mergeTracks(
        survivorTrackId: UUID,
        mergedTrackId: UUID,
        confirmMetadataOnly: Boolean,
    ): TrackMergeResult = mergeMutex.withLock {
        requireNotNull(mergeTracksLocked(survivorTrackId, mergedTrackId, confirmMetadataOnly))
    }

    /** Caller verifies readable hashes; Room rechecks exact identity and safety inside the transaction. */
    internal suspend fun mergeAutomatically(
        pair: AutomaticDuplicatePair,
        playbackIdle: () -> Boolean,
    ): TrackMergeResult? = mergeMutex.withLock {
        if (!playbackIdle()) return@withLock null
        mergeTracksLocked(UUID.fromString(pair.survivorTrackId), UUID.fromString(pair.mergedTrackId),
            confirmMetadataOnly = false, automatic = pair, playbackIdle = playbackIdle)
    }

    private data class CommittedTrackMerge(val snapshot: TrackMergeSnapshot, val result: TrackMergeResult)

    private suspend fun mergeTracksLocked(
        survivorTrackId: UUID,
        mergedTrackId: UUID,
        confirmMetadataOnly: Boolean,
        automatic: AutomaticDuplicatePair? = null,
        playbackIdle: () -> Boolean = { true },
    ): TrackMergeResult? {
        val committed = database.withTransaction {
            if (automatic != null &&
                (!playbackIdle() || !toolsDao.automaticPairAllowed(
                    automatic.survivorTrackId, automatic.mergedTrackId, automatic.kind,
                    automatic.accountId, automatic.contentKey,
                ))) return@withTransaction null
            require(survivorTrackId != mergedTrackId) { "A track cannot be merged into itself" }
            val survivorId = survivorTrackId.toString()
            val mergedId = mergedTrackId.toString()
            val survivor = requireNotNull(libraryDao.trackById(survivorId)) { "Survivor track does not exist" }
            val merged = requireNotNull(libraryDao.trackById(mergedId)) { "Merged track does not exist" }
            require(!survivor.hidden && !merged.hidden) { "Only visible canonical tracks can be merged" }
            // A canonical survivor may absorb several independent duplicates. Never create
            // an alias chain or absorb a survivor that still owns earlier undo snapshots.
            val latestSurvivorMerge = toolsDao.latestActiveMergeForSurvivor(survivorId)
            require(toolsDao.activeMergeForMerged(survivorId) == null &&
                toolsDao.activeMergeForMerged(mergedId) == null &&
                toolsDao.latestActiveMergeForSurvivor(mergedId) == null
            ) { "Undo nested merges before merging these tracks" }

            val evidence = if (automatic != null) DuplicateEvidence.EXACT_CONTENT else
                duplicateCandidates(survivorTrackId).firstOrNull { it.track.id == mergedTrackId }?.evidence
                    ?: duplicateCandidates(mergedTrackId).firstOrNull { it.track.id == survivorTrackId }?.evidence
                    ?: error("Tracks are not a duplicate candidate pair")
            require(evidence != DuplicateEvidence.SAME_TITLE_AND_ARTIST || confirmMetadataOnly) {
                "Metadata-only duplicate merges require explicit confirmation"
            }

            val playlistDao = database.playlistDao()
            val lyricsDao = database.lyricsDao()
            val mergeDao = database.trackMergeDao()
            val survivorOverride = toolsDao.metadataOverride(survivorId)
            val mergedOverride = toolsDao.metadataOverride(mergedId)
            val mergedPlaylistEntries = playlistDao.entriesForTrack(mergedId)
            val mergedFeedback = feedbackRepository.snapshot().filter { it.trackId == mergedTrackId }
            val survivorFeedback = feedbackRepository.snapshot().filter { it.trackId == survivorTrackId }
            val snapshot = TrackMergeSnapshot(
                survivorFavorite = survivor.favorite,
                survivorHidden = survivor.hidden,
                mergedFavorite = merged.favorite,
                mergedHidden = merged.hidden,
                survivorAddedToLibrary = survivor.addedToLibrary,
                mergedAddedToLibrary = merged.addedToLibrary,
                survivorOverride = survivorOverride,
                sourceIds = libraryDao.sourcesForTrack(mergedId).map { it.id },
                playlistEntries = mergedPlaylistEntries.map { entry ->
                    PlaylistSnapshotEntry(entry, playlistDao.entry(entry.playlistId, survivorId) != null)
                },
                lyricIds = lyricsDao.versionsForTrack(mergedId).map { it.id },
                historyEventIds = mergeDao.eventIdsForTrack(mergedId),
                survivorFeedback = survivorFeedback,
                mergedFeedback = mergedFeedback,
            )
            val now = clock.millis()
            val journalId = UUID.randomUUID()

            if (automatic != null) check(playbackIdle()) { "Playback started; defer automatic merge" }
            toolsDao.upsertMergeJournal(
                TrackMergeJournalEntity(
                    id = journalId.toString(),
                    survivorTrackId = survivorId,
                    mergedTrackId = mergedId,
                    snapshotJson = TrackMergeSnapshotCodec.encode(snapshot),
                    // Strict ordering even when several merges share the same millisecond.
                    createdAtEpochMs = maxOf(now, (latestSurvivorMerge?.createdAtEpochMs ?: 0L) + 1L),
                    reversedAtEpochMs = null,
                ),
            )

            snapshot.sourceIds.forEach { sourceId ->
                libraryDao.sourceById(sourceId)?.takeIf { it.trackId == mergedId }?.let {
                    libraryDao.moveSource(sourceId, survivorId)
                }
            }

            snapshot.playlistEntries.forEach { row ->
                playlistDao.removeTrack(row.entry.playlistId, mergedId)
                if (!row.survivorWasAlreadyPresent) {
                    playlistDao.insertTrack(row.entry.copy(trackId = survivorId))
                }
                playlistDao.touchPlaylist(row.entry.playlistId, now)
            }

            snapshot.lyricIds.forEach { lyricsDao.moveVersion(it, mergedId, survivorId) }
            snapshot.historyEventIds.forEach { mergeDao.moveEvent(it, mergedId, survivorId) }

            libraryDao.upsertTrack(survivor.copy(
                favorite = survivor.favorite || merged.favorite,
                addedToLibrary = survivor.addedToLibrary || merged.addedToLibrary,
                updatedAtEpochMs = now,
            ))
            libraryDao.upsertTrack(merged.copy(hidden = true, updatedAtEpochMs = now))

            val combinedOverride = combineOverrides(survivorId, survivorOverride, mergedOverride, now)
            if (combinedOverride != null) toolsDao.upsertMetadataOverride(combinedOverride)

            // Audio features remain attached to their original logical Track row. While the merge
            // is active, TrainingDatasetBuilder canonicalizes the merged ID to the survivor; after
            // unmerge the same vectors become valid for the restored identity again.
            database.historyDao().rebuildPreferenceStats(0L)
            if (automatic != null) check(playbackIdle()) { "Playback started; defer automatic merge" }
            CommittedTrackMerge(snapshot, TrackMergeResult(journalId, survivorTrackId, mergedTrackId, evidence))
        } ?: return null
        mergeFeedback(survivorTrackId, mergedTrackId, committed.snapshot.survivorFeedback, committed.snapshot.mergedFeedback)
        searchIndexer.refreshTracks(listOf(survivorTrackId.toString(), mergedTrackId.toString()))
        personalizationTrainer.rebuildFromStoredHistory()
        return committed.result
    }

    override suspend fun unmerge(journalId: UUID): Boolean = mergeMutex.withLock { unmergeLocked(journalId) }

    private suspend fun unmergeLocked(journalId: UUID): Boolean {
        val journal = toolsDao.mergeJournal(journalId.toString()) ?: return false
        if (journal.reversedAtEpochMs != null) return false
        // Snapshots restore survivor-level metadata and preferences; undo in reverse order.
        if (toolsDao.latestActiveMergeForSurvivor(journal.survivorTrackId)?.id != journal.id) return false
        val snapshot = runCatching { TrackMergeSnapshotCodec.decode(journal.snapshotJson) }.getOrElse { return false }
        val survivorId = journal.survivorTrackId
        val mergedId = journal.mergedTrackId
        val survivor = libraryDao.trackById(survivorId) ?: return false
        val merged = libraryDao.trackById(mergedId) ?: return false
        val playlistDao = database.playlistDao()
        val lyricsDao = database.lyricsDao()
        val mergeDao = database.trackMergeDao()
        val now = clock.millis()

        database.withTransaction {
            snapshot.sourceIds.forEach { sourceId ->
                libraryDao.sourceById(sourceId)?.takeIf { it.trackId == survivorId }?.let {
                    libraryDao.moveSource(sourceId, mergedId)
                }
            }

            snapshot.playlistEntries.forEach { row ->
                val currentSurvivor = playlistDao.entry(row.entry.playlistId, survivorId)
                if (!row.survivorWasAlreadyPresent && currentSurvivor?.addedAtEpochMs == row.entry.addedAtEpochMs) {
                    playlistDao.removeTrack(row.entry.playlistId, survivorId)
                }
                if (playlistDao.entry(row.entry.playlistId, mergedId) == null) {
                    val current = playlistDao.entries(row.entry.playlistId)
                    val occupied = current.map { it.position }.toSet()
                    val restoredPosition = if (row.entry.position !in occupied) row.entry.position else nextFreePosition(occupied, row.entry.position)
                    playlistDao.insertTrack(row.entry.copy(trackId = mergedId, position = restoredPosition))
                }
                playlistDao.touchPlaylist(row.entry.playlistId, now)
            }

            snapshot.lyricIds.forEach { id ->
                lyricsDao.byId(id)?.takeIf { it.trackId == survivorId }?.let { lyricsDao.moveVersion(id, survivorId, mergedId) }
            }
            snapshot.historyEventIds.forEach { mergeDao.moveEvent(it, survivorId, mergedId) }

            libraryDao.upsertTrack(
                survivor.copy(
                    favorite = snapshot.survivorFavorite,
                    hidden = snapshot.survivorHidden,
                    addedToLibrary = snapshot.survivorAddedToLibrary ?: survivor.addedToLibrary,
                    updatedAtEpochMs = now,
                ),
            )
            libraryDao.upsertTrack(
                merged.copy(
                    favorite = snapshot.mergedFavorite,
                    hidden = snapshot.mergedHidden,
                    addedToLibrary = snapshot.mergedAddedToLibrary ?: merged.addedToLibrary,
                    updatedAtEpochMs = now,
                ),
            )

            toolsDao.deleteMetadataOverride(survivorId)
            snapshot.survivorOverride?.let { toolsDao.upsertMetadataOverride(it) }
            database.historyDao().rebuildPreferenceStats(0L)
            check(toolsDao.markMergeReversed(journal.id, now) == 1) { "Merge was already reversed" }
        }

        restoreFeedback(UUID.fromString(survivorId), snapshot.survivorFeedback)
        restoreFeedback(UUID.fromString(mergedId), snapshot.mergedFeedback)
        searchIndexer.refreshTracks(listOf(survivorId, mergedId))
        personalizationTrainer.rebuildFromStoredHistory()
        return true
    }

    override suspend fun activeMerges(): List<TrackMergeJournal> = toolsDao.activeMergeJournal().mapNotNull { row ->
        runCatching {
            TrackMergeJournal(
                id = UUID.fromString(row.id),
                survivorTrackId = UUID.fromString(row.survivorTrackId),
                mergedTrackId = UUID.fromString(row.mergedTrackId),
                createdAtEpochMs = row.createdAtEpochMs,
            )
        }.getOrNull()
    }

    private suspend fun mergeFeedback(
        survivorId: UUID,
        mergedId: UUID,
        survivorRows: List<RecommendationFeedback>,
        mergedRows: List<RecommendationFeedback>,
    ) {
        val survivorPreference = survivorRows.filter { it.action != RecommendationFeedbackAction.SNOOZE }.maxByOrNull { it.createdAt }
        val mergedPreference = mergedRows.filter { it.action != RecommendationFeedbackAction.SNOOZE }.maxByOrNull { it.createdAt }
        val preference = survivorPreference ?: mergedPreference
        val snooze = (survivorRows + mergedRows)
            .filter { it.action == RecommendationFeedbackAction.SNOOZE }
            .maxByOrNull { it.expiresAt ?: it.createdAt }
        feedbackRepository.undo(survivorId)
        feedbackRepository.undo(mergedId)
        preference?.let { putFeedback(survivorId, it) }
        snooze?.let { putFeedback(survivorId, it) }
    }

    private suspend fun restoreFeedback(trackId: UUID, rows: List<RecommendationFeedback>) {
        feedbackRepository.undo(trackId)
        rows.sortedBy { it.createdAt }.forEach { putFeedback(trackId, it) }
    }

    private suspend fun putFeedback(trackId: UUID, row: RecommendationFeedback) {
        val duration = row.expiresAt?.let { Duration.between(row.createdAt, it) }
            ?.coerceAtLeast(Duration.ofMinutes(1)) ?: RecommendationFeedback.DEFAULT_SNOOZE
        feedbackRepository.set(trackId, row.action, row.createdAt, duration)
    }

    private fun combineOverrides(
        survivorId: String,
        survivor: TrackMetadataOverrideEntity?,
        merged: TrackMetadataOverrideEntity?,
        now: Long,
    ): TrackMetadataOverrideEntity? {
        if (survivor == null && merged == null) return null
        return TrackMetadataOverrideEntity(
            trackId = survivorId,
            title = survivor?.title ?: merged?.title,
            artist = survivor?.artist ?: merged?.artist,
            album = survivor?.album ?: merged?.album,
            artworkRef = survivor?.artworkRef ?: merged?.artworkRef,
            updatedAtEpochMs = now,
        )
    }

}

private fun nextFreePosition(occupied: Set<Int>, preferred: Int): Int {
    var candidate = preferred.coerceAtLeast(0)
    while (candidate in occupied) candidate++
    return candidate
}

private fun String?.cleaned(maxLength: Int = 512): String? = this?.trim()?.take(maxLength)?.takeIf(String::isNotBlank)

private fun TrackMetadataOverrideEntity.toDomain() = TrackMetadataOverride(
    trackId = UUID.fromString(trackId),
    title = title,
    artist = artist,
    album = album,
    artworkRef = artworkRef,
    updatedAtEpochMs = updatedAtEpochMs,
)

