package dev.behradhz.meowzix.data.db

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteQuery
import dev.behradhz.meowzix.core.model.SourceAvailability
import kotlinx.coroutines.flow.Flow

@Dao
interface LibraryDao {
    @Query("""
        SELECT t.id FROM tracks t
        WHERE t.isUnheardNew = 1 AND t.hidden = 0
          AND EXISTS (SELECT 1 FROM track_sources s WHERE s.trackId = t.id
                      AND s.type = 'LOCAL_MEDIASTORE' AND s.availability = 'AVAILABLE_LOCAL')
    """)
    fun observeUnheardTrackIds(): Flow<List<String>>

    @Query("UPDATE tracks SET isUnheardNew = 0 WHERE id = :trackId AND isUnheardNew = 1")
    suspend fun markNewTrackPlayed(trackId: String)

    /** Home observes only a revision scalar, without loading all tracks. */
    @Query("SELECT COALESCE(MAX(updatedAtEpochMs), 0) FROM tracks")
    fun observeLatestTrackRevision(): Flow<Long>

    @Query("SELECT COALESCE(MAX(updatedAtEpochMs), 0) FROM tracks")
    suspend fun latestTrackRevision(): Long

    @Query("UPDATE track_sources SET contentHashSha256 = :hash WHERE id = :sourceId")
    suspend fun updateContentHash(sourceId: String, hash: String)
    @Query("SELECT DISTINCT t.* FROM tracks t INNER JOIN track_sources s ON s.trackId = t.id WHERE s.type = 'LOCAL_MEDIASTORE' AND s.availability = 'AVAILABLE_LOCAL' AND t.hidden = 0 ORDER BY t.isUnheardNew DESC, t.createdAtEpochMs DESC, t.normalizedTitle")
    fun observeAvailableLocalTracks(): Flow<List<TrackEntity>>
    @Query("SELECT COUNT(*) FROM tracks t WHERE t.hidden = 0 AND EXISTS (SELECT 1 FROM track_sources s WHERE s.trackId = t.id AND s.type = 'LOCAL_MEDIASTORE' AND s.availability = 'AVAILABLE_LOCAL')")
    fun observeAvailableLocalTrackCount(): Flow<Int>

    @Query(
        """
        SELECT DISTINCT t.*
        FROM tracks t
        WHERE t.hidden = 0
          AND EXISTS (
              SELECT 1
              FROM track_sources active
              WHERE active.trackId = t.id
                AND active.availability != 'MISSING'
          )
          AND (
              EXISTS (
                  SELECT 1
                  FROM track_sources local
                  WHERE local.trackId = t.id
                    AND local.type = 'LOCAL_MEDIASTORE'
                    AND local.availability = 'AVAILABLE_LOCAL'
              )
              OR EXISTS (
                  SELECT 1
                  FROM telegram_track_sources tg
                  LEFT JOIN telegram_selected_sources chosen ON chosen.accountId = tg.accountId AND chosen.chatId = tg.chatId
                   INNER JOIN track_sources origin ON origin.id = tg.trackSourceId
                  WHERE origin.trackId = t.id AND origin.availability != 'MISSING' AND (chosen.includeInLibrary = 1 OR t.addedToLibrary = 1)
              )
          )
        ORDER BY t.normalizedTitle
        """,
    )
    fun observeAvailableTracks(): Flow<List<TrackEntity>>

    /**
     * Scoped Queue status: no full Track/Source entities and no full-library scan.
     * Visibility and source priority match observeAvailableTracks/observeLibraryTracks.
     */
    @Query(
        """
        SELECT t.id AS id, t.favorite AS favorite,
            EXISTS (
                SELECT 1 FROM track_sources offline
                WHERE offline.trackId = t.id AND offline.availability = 'AVAILABLE_LOCAL'
            ) AS hasOfflineSource,
            EXISTS (
                SELECT 1 FROM track_sources remote
                WHERE remote.trackId = t.id AND remote.type = 'TELEGRAM_REMOTE'
                  AND remote.availability = 'REMOTE_ONLY'
            ) AS hasCloudSource
        FROM tracks t
        WHERE t.id IN (:trackIds) AND t.hidden = 0
          AND EXISTS (
              SELECT 1 FROM track_sources active
              WHERE active.trackId = t.id AND active.availability != 'MISSING'
          )
          AND (
              EXISTS (
                  SELECT 1 FROM track_sources independent
                  WHERE independent.trackId = t.id AND independent.type = 'LOCAL_MEDIASTORE'
                    AND independent.availability = 'AVAILABLE_LOCAL'
              )
              OR EXISTS (
                  SELECT 1 FROM telegram_track_sources tg
                  LEFT JOIN telegram_selected_sources chosen
                    ON chosen.accountId = tg.accountId AND chosen.chatId = tg.chatId
                  INNER JOIN track_sources origin ON origin.id = tg.trackSourceId
                  WHERE origin.trackId = t.id AND origin.availability != 'MISSING'
                    AND (chosen.includeInLibrary = 1 OR t.addedToLibrary = 1)
              )
          )
        """,
    )
    fun observeQueueTrackStatuses(trackIds: List<String>): Flow<List<QueueTrackStatusRow>>

    @Query(
        """
        SELECT DISTINCT t.*
        FROM tracks t
        WHERE t.hidden = 0
          AND EXISTS (
              SELECT 1
              FROM track_sources active
              WHERE active.trackId = t.id
                AND active.availability != 'MISSING'
          )
          AND (
              EXISTS (
                  SELECT 1
                  FROM track_sources local
                  WHERE local.trackId = t.id
                    AND local.type = 'LOCAL_MEDIASTORE'
                    AND local.availability = 'AVAILABLE_LOCAL'
              )
              OR EXISTS (
                  SELECT 1
                  FROM telegram_track_sources tg
                  LEFT JOIN telegram_selected_sources chosen ON chosen.accountId = tg.accountId AND chosen.chatId = tg.chatId
                   INNER JOIN track_sources origin ON origin.id = tg.trackSourceId
                  WHERE origin.trackId = t.id AND origin.availability != 'MISSING' AND (chosen.includeInLibrary = 1 OR t.addedToLibrary = 1)
              )
          )
        ORDER BY t.normalizedTitle
        """,
    )
    fun pagingAvailableTracks(): PagingSource<Int, TrackEntity>

    @RawQuery(
        observedEntities = [
            TrackEntity::class,
            TrackSourceEntity::class,
            TelegramTrackSourceEntity::class,
            TelegramSelectedSourceEntity::class,
        ],
    )
    fun pagingLibraryRows(query: SupportSQLiteQuery): PagingSource<Int, LibraryTrackRow>

    @Query(
        """
        SELECT COUNT(*)
        FROM tracks t
        WHERE t.hidden = 0
          AND EXISTS (
              SELECT 1 FROM track_sources active
              WHERE active.trackId = t.id AND active.availability != 'MISSING'
          )
          AND (
              EXISTS (
                  SELECT 1 FROM track_sources local
                  WHERE local.trackId = t.id
                    AND local.type = 'LOCAL_MEDIASTORE'
                    AND local.availability = 'AVAILABLE_LOCAL'
              )
              OR EXISTS (
                  SELECT 1
                  FROM telegram_track_sources tg
                  LEFT JOIN telegram_selected_sources chosen ON chosen.accountId = tg.accountId AND chosen.chatId = tg.chatId
                   INNER JOIN track_sources origin ON origin.id = tg.trackSourceId
                  WHERE origin.trackId = t.id AND origin.availability != 'MISSING' AND (chosen.includeInLibrary = 1 OR t.addedToLibrary = 1)
              )
          )
        """,
    )
    fun observeAvailableTrackCount(): Flow<Int>

    @Query(
        """
        SELECT DISTINCT t.*
        FROM tracks t
        WHERE t.hidden = 0
          AND EXISTS (
              SELECT 1
              FROM track_sources active
              WHERE active.trackId = t.id
                AND active.availability != 'MISSING'
          )
          AND (
              EXISTS (
                  SELECT 1
                  FROM track_sources local
                  WHERE local.trackId = t.id
                    AND local.type = 'LOCAL_MEDIASTORE'
                    AND local.availability = 'AVAILABLE_LOCAL'
              )
              OR EXISTS (
                  SELECT 1
                  FROM telegram_track_sources tg
                  LEFT JOIN telegram_selected_sources chosen ON chosen.accountId = tg.accountId AND chosen.chatId = tg.chatId
                   INNER JOIN track_sources origin ON origin.id = tg.trackSourceId
                  WHERE origin.trackId = t.id AND origin.availability != 'MISSING' AND (chosen.includeInLibrary = 1 OR t.addedToLibrary = 1)
              )
          )
        ORDER BY t.normalizedTitle
        """,
    )
    suspend fun availableTracks(): List<TrackEntity>

    @Query(
        """
        SELECT * FROM tracks
        WHERE normalizedTitle = :normalizedTitle
          AND normalizedArtist = :normalizedArtist
        """,
    )
    suspend fun matchingTracks(normalizedTitle: String, normalizedArtist: String): List<TrackEntity>

    @Query(
        """
        SELECT id, normalizedTitle, normalizedArtist, durationMs
        FROM tracks
        WHERE normalizedTitle = :normalizedTitle
          AND normalizedArtist = :normalizedArtist
          AND durationMs BETWEEN :minDurationMs AND :maxDurationMs
        LIMIT :limit
        """,
    )
    suspend fun matchingTrackCandidates(
        normalizedTitle: String,
        normalizedArtist: String,
        minDurationMs: Long,
        maxDurationMs: Long,
        limit: Int = 32,
    ): List<TrackMatchRow>

    @Query(
        """
        SELECT t.id AS trackId, t.normalizedTitle, t.normalizedArtist, t.durationMs,
               s.contentHashSha256
        FROM track_sources s
        INNER JOIN tracks t ON t.id = s.trackId
        WHERE s.contentHashSha256 = :contentHashSha256
        LIMIT :limit
        """,
    )
    suspend fun matchingTracksByContentHash(
        contentHashSha256: String,
        limit: Int = 8,
    ): List<TrackHashMatchRow>

    @Query("SELECT * FROM track_sources WHERE availability != 'MISSING'")
    fun observeActiveSources(): Flow<List<TrackSourceEntity>>

    @Query("""
        SELECT DISTINCT trackId FROM track_sources
        WHERE type IN ('APP_OFFLINE_COPY', 'TDLIB_LOCAL')
          AND availability = 'AVAILABLE_LOCAL'
    """)
    fun observeManagedOfflineTrackIds(): Flow<List<String>>

    @Query("""
        SELECT t.id, t.title, t.artist, t.album, t.durationMs, t.artworkRef, CASE WHEN s.contentUri IS NOT NULL THEN s.contentUri ELSE 'file://' || s.localPath END AS contentUri FROM tracks t INNER JOIN track_sources s ON s.trackId = t.id WHERE s.availability = 'AVAILABLE_LOCAL' AND (s.contentUri IS NOT NULL OR s.localPath IS NOT NULL) AND t.hidden = 0 AND (
        EXISTS (SELECT 1 FROM track_sources independent
                WHERE independent.trackId = t.id AND independent.type = 'LOCAL_MEDIASTORE'
                  AND independent.availability = 'AVAILABLE_LOCAL')
        OR EXISTS (SELECT 1 FROM telegram_track_sources tg
                   LEFT JOIN telegram_selected_sources chosen ON chosen.accountId = tg.accountId AND chosen.chatId = tg.chatId
                   INNER JOIN track_sources origin ON origin.id = tg.trackSourceId
                   WHERE origin.trackId = t.id AND origin.availability != 'MISSING' AND (chosen.includeInLibrary = 1 OR t.addedToLibrary = 1))
      ) ORDER BY t.normalizedTitle, CASE s.type WHEN 'LOCAL_MEDIASTORE' THEN 0 WHEN 'APP_OFFLINE_COPY' THEN 1 WHEN 'TDLIB_LOCAL' THEN 2 ELSE 3 END, s.createdAtEpochMs
        """)
    suspend fun availableLocalPlaybackRows(): List<LocalPlaybackRow>

    /** Match the visibility predicate of ordinary user playlists, including selected chat-only music. */
    @Query("""
        SELECT t.* FROM tracks t
        WHERE t.hidden = 0 AND (
            EXISTS (
                SELECT 1 FROM track_sources s WHERE s.trackId = t.id
                AND s.type = 'LOCAL_MEDIASTORE' AND s.availability = 'AVAILABLE_LOCAL'
            ) OR EXISTS (
                SELECT 1 FROM telegram_track_sources tg
                INNER JOIN telegram_selected_sources chosen ON chosen.accountId = tg.accountId AND chosen.chatId = tg.chatId
                INNER JOIN track_sources origin ON origin.id = tg.trackSourceId
                WHERE origin.trackId = t.id AND origin.availability != 'MISSING'
            ) OR (
                t.addedToLibrary = 1 AND EXISTS (
                    SELECT 1 FROM track_sources pinned WHERE pinned.trackId = t.id AND pinned.availability != 'MISSING'
                )
            )
        )
        ORDER BY t.normalizedTitle, t.normalizedArtist, t.id
    """)
    suspend fun playlistExchangeTracks(): List<TrackEntity>

    @Query("SELECT * FROM tracks")
    suspend fun allTracks(): List<TrackEntity>

    @Query("SELECT * FROM track_sources")
    suspend fun allSources(): List<TrackSourceEntity>

    @Query("SELECT * FROM track_sources WHERE trackId = :trackId ORDER BY createdAtEpochMs")
    suspend fun sourcesForTrack(trackId: String): List<TrackSourceEntity>

    /** Emits when a local copy becomes available, including a completed Telegram download. */
    @Query("""
        SELECT * FROM track_sources
        WHERE trackId = :trackId AND availability = 'AVAILABLE_LOCAL'
          AND (contentUri IS NOT NULL OR localPath IS NOT NULL)
        ORDER BY CASE type WHEN 'LOCAL_MEDIASTORE' THEN 0 WHEN 'APP_OFFLINE_COPY' THEN 1
                  WHEN 'TDLIB_LOCAL' THEN 2 ELSE 3 END, createdAtEpochMs
    """)
    fun observeReadableSources(trackId: String): Flow<List<TrackSourceEntity>>

    @Query(
        """
        SELECT t.id FROM tracks t WHERE t.id IN (:trackIds) AND t.hidden = 0
          AND (
              EXISTS (SELECT 1 FROM track_sources independent WHERE independent.trackId = t.id AND independent.type = 'LOCAL_MEDIASTORE' AND independent.availability = 'AVAILABLE_LOCAL')
              OR EXISTS (SELECT 1 FROM telegram_track_sources tg
                         LEFT JOIN telegram_selected_sources chosen ON chosen.accountId = tg.accountId AND chosen.chatId = tg.chatId
                         INNER JOIN track_sources origin ON origin.id = tg.trackSourceId
                         WHERE origin.trackId = t.id AND origin.availability != 'MISSING' AND (chosen.includeInLibrary = 1 OR t.addedToLibrary = 1))
          )
        """,
    )
    suspend fun visibleTrackIds(trackIds: List<String>): List<String>

    // A previously removed song can be explicitly added again from a chat/playlist.
    @Query("UPDATE tracks SET addedToLibrary = 1, hidden = 0 WHERE id = :trackId")
    suspend fun addToLibrary(trackId: String)

    /** Hide this logical track without removing sources, favorites or user-owned media. */
    @Query("UPDATE tracks SET addedToLibrary = 0, hidden = 1 WHERE id = :trackId")
    suspend fun removeFromLibrary(trackId: String)
    @Query("UPDATE tracks SET addedToLibrary = 0, hidden = 1 WHERE id IN (:trackIds) AND (addedToLibrary != 0 OR hidden != 1)")
    suspend fun removeTracksFromLibrary(trackIds: List<String>): Int

    @Query("UPDATE tracks SET addedToLibrary = 1, hidden = 0 WHERE id IN (:trackIds) AND (addedToLibrary != 1 OR hidden != 0)")
    suspend fun addTracksToLibrary(trackIds: List<String>): Int

    @Query("SELECT * FROM tracks WHERE id = :id LIMIT 1")
    suspend fun trackById(id: String): TrackEntity?

    /** Balanced shuffle needs only artist labels, not TrackSources or full Track rows. */
    @Query("SELECT id, artist FROM tracks WHERE id IN (:trackIds) AND hidden = 0")
    suspend fun shuffleArtists(trackIds: List<String>): List<ShuffleArtistRow>

    @Query("SELECT * FROM tracks WHERE id = :id LIMIT 1")
    fun observeTrackById(id: String): Flow<TrackEntity?>

    @Query("SELECT * FROM track_sources WHERE id = :id LIMIT 1")
    suspend fun sourceById(id: String): TrackSourceEntity?

    @Query("SELECT * FROM track_sources WHERE type = 'LOCAL_MEDIASTORE'")
    suspend fun allLocalSources(): List<TrackSourceEntity>

    @Query("SELECT * FROM local_media_sources")
    suspend fun allLocalMediaSources(): List<LocalMediaSourceEntity>

    @Query("SELECT DISTINCT t.* FROM tracks t INNER JOIN track_sources s ON s.trackId = t.id WHERE s.type = 'LOCAL_MEDIASTORE'")
    suspend fun allTracksWithLocalSources(): List<TrackEntity>

    @Query("SELECT MAX(lastVerifiedAtEpochMs) FROM track_sources WHERE type = 'LOCAL_MEDIASTORE'")
    suspend fun latestLocalVerificationEpochMs(): Long?

    @Upsert
    suspend fun upsertTrack(track: TrackEntity)

    @Upsert
    fun upsertTracks(tracks: List<TrackEntity>)

    @Upsert
    suspend fun upsertSource(source: TrackSourceEntity)

    @Upsert
    fun upsertSources(sources: List<TrackSourceEntity>)

    @Upsert
    suspend fun upsertLocalMediaSource(source: LocalMediaSourceEntity)

    @Upsert
    fun upsertLocalMediaSources(sources: List<LocalMediaSourceEntity>)

    @Query("UPDATE track_sources SET availability = :availability, lastVerifiedAtEpochMs = :verifiedAt WHERE id = :sourceId")
    suspend fun updateAvailability(sourceId: String, availability: SourceAvailability, verifiedAt: Long)

    @Query("UPDATE track_sources SET availability = :availability, lastVerifiedAtEpochMs = :verifiedAt WHERE id IN (:sourceIds)")
    suspend fun updateAvailability(sourceIds: List<String>, availability: SourceAvailability, verifiedAt: Long)

    @Query("UPDATE track_sources SET trackId = :trackId WHERE id = :sourceId")
    suspend fun moveSource(sourceId: String, trackId: String)

    @Query("DELETE FROM tracks WHERE id = :trackId AND NOT EXISTS (SELECT 1 FROM track_sources WHERE trackId = :trackId)")
    suspend fun deleteTrackIfOrphaned(trackId: String)

    @Query("DELETE FROM track_sources WHERE id = :sourceId AND type = 'APP_OFFLINE_COPY'")
    suspend fun deleteOfflineSource(sourceId: String)

    @Query("UPDATE tracks SET favorite = :favorite, updatedAtEpochMs = :updatedAt WHERE id = :trackId")
    suspend fun setFavorite(trackId: String, favorite: Boolean, updatedAt: Long)

    @Query("UPDATE tracks SET artworkRef = :artworkRef, updatedAtEpochMs = :updatedAt WHERE id = :trackId")
    suspend fun setArtworkRef(trackId: String, artworkRef: String?, updatedAt: Long)
}

data class QueueTrackStatusRow(
    val id: String,
    val favorite: Boolean,
    val hasOfflineSource: Boolean,
    val hasCloudSource: Boolean,
)

data class ShuffleArtistRow(val id: String, val artist: String?)

data class LibraryTrackRow(
    val id: String,
    val title: String,
    val normalizedTitle: String,
    val artist: String?,
    val normalizedArtist: String?,
    val album: String?,
    val durationMs: Long,
    val trackNumber: Int?,
    val year: Int?,
    val artworkRef: String?,
    val favorite: Boolean,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val hasOfflineSource: Boolean,
    val hasCloudSource: Boolean,
)

data class TrackMatchRow(
    val id: String,
    val normalizedTitle: String,
    val normalizedArtist: String?,
    val durationMs: Long,
)

data class TrackHashMatchRow(
    val trackId: String,
    val normalizedTitle: String,
    val normalizedArtist: String?,
    val durationMs: Long,
    val contentHashSha256: String,
)

data class LocalPlaybackRow(
    val id: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val durationMs: Long,
    val artworkRef: String?,
    val contentUri: String,
)
