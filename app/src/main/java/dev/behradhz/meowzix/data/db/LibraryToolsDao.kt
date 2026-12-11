package dev.behradhz.meowzix.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Group exact identities once; emit a star of candidates, not a quadratic self-join.
 * Keep journal survivors and tracks owning download/send records. Never auto-merge an
 * explicitly undone identity or absorb a previously merged survivor into another track.
 */
private const val EXACT_IDENTITIES = """
WITH exact_identities AS (
    SELECT 'HASH' AS kind, '' AS accountId, s.contentHashSha256 AS contentKey, s.trackId AS trackId
    FROM track_sources s INNER JOIN tracks t ON t.id = s.trackId
    WHERE t.hidden = 0 AND s.availability = 'AVAILABLE_LOCAL'
      AND length(s.contentHashSha256) = 64
    UNION
    SELECT 'TELEGRAM' AS kind, tg.accountId, tg.tdPersistentFileId AS contentKey, s.trackId
    FROM telegram_track_sources tg INNER JOIN track_sources s ON s.id = tg.trackSourceId
    INNER JOIN tracks t ON t.id = s.trackId
    WHERE t.hidden = 0 AND s.availability != 'MISSING'
      AND tg.tdPersistentFileId IS NOT NULL AND tg.tdPersistentFileId != ''
)
"""
private const val AUTOMATIC_DUPLICATE_PAIRS = EXACT_IDENTITIES + """
, eligible AS (
    SELECT e.*, CASE WHEN EXISTS (SELECT 1 FROM track_merge_journal j WHERE j.survivorTrackId = e.trackId AND j.reversedAtEpochMs IS NULL)
        OR EXISTS (SELECT 1 FROM download_records d WHERE d.trackId = e.trackId)
        OR EXISTS (SELECT 1 FROM telegram_send_jobs j WHERE j.trackId = e.trackId)
        THEN 1 ELSE 0 END AS mustKeep
    FROM exact_identities e
    WHERE NOT EXISTS (SELECT 1 FROM track_merge_journal j WHERE j.mergedTrackId = e.trackId)
      AND NOT EXISTS (SELECT 1 FROM track_merge_journal j WHERE j.survivorTrackId = e.trackId AND j.reversedAtEpochMs IS NOT NULL)
), anchors AS (
    SELECT kind, accountId, contentKey,
        COALESCE(MIN(CASE WHEN mustKeep = 1 THEN trackId END), MIN(trackId)) AS survivorTrackId
    FROM eligible GROUP BY kind, accountId, contentKey HAVING COUNT(*) > 1
)
SELECT a.survivorTrackId, e.trackId AS mergedTrackId, a.kind, a.accountId, a.contentKey
FROM anchors a JOIN eligible e ON a.kind = e.kind AND a.accountId = e.accountId AND a.contentKey = e.contentKey
WHERE e.trackId != a.survivorTrackId AND e.mustKeep = 0
ORDER BY CASE a.kind WHEN 'TELEGRAM' THEN 0 ELSE 1 END, a.survivorTrackId, mergedTrackId
"""

data class AutomaticDuplicatePair(
    val survivorTrackId: String,
    val mergedTrackId: String,
    val kind: String,
    val accountId: String,
    val contentKey: String,
)

@Dao
interface LibraryToolsDao {
    @Query(AUTOMATIC_DUPLICATE_PAIRS)
    fun observeAutomaticDuplicatePairs(): Flow<List<AutomaticDuplicatePair>>

    @Query(AUTOMATIC_DUPLICATE_PAIRS)
    suspend fun automaticDuplicatePairs(): List<AutomaticDuplicatePair>

    @Query(EXACT_IDENTITIES + """
        SELECT COUNT(*) FROM (
            SELECT kind, accountId, contentKey FROM exact_identities
            GROUP BY kind, accountId, contentKey HAVING COUNT(*) > 1
        )
    """)
    suspend fun remainingExactDuplicateGroups(): Int

    /** Recheck just these two identities inside the merge transaction, not the entire library. */
    @Query("""
        SELECT (SELECT COUNT(*) FROM tracks WHERE id IN (:survivorId, :mergedId) AND hidden = 0) = 2
          AND NOT EXISTS (SELECT 1 FROM track_merge_journal WHERE mergedTrackId IN (:survivorId, :mergedId))
          AND NOT EXISTS (SELECT 1 FROM track_merge_journal WHERE survivorTrackId = :mergedId
            OR (survivorTrackId = :survivorId AND reversedAtEpochMs IS NOT NULL))
          AND NOT EXISTS (SELECT 1 FROM download_records WHERE trackId = :mergedId)
          AND NOT EXISTS (SELECT 1 FROM telegram_send_jobs WHERE trackId = :mergedId)
          AND (
            (:kind = 'HASH' AND (SELECT COUNT(DISTINCT trackId) FROM track_sources
                WHERE trackId IN (:survivorId, :mergedId) AND availability = 'AVAILABLE_LOCAL'
                AND contentHashSha256 = :contentKey AND length(contentHashSha256) = 64) = 2)
            OR (:kind = 'TELEGRAM' AND (SELECT COUNT(DISTINCT s.trackId)
                FROM telegram_track_sources tg JOIN track_sources s ON s.id = tg.trackSourceId
                WHERE tg.accountId = :accountId AND tg.tdPersistentFileId = :contentKey
                AND tg.tdPersistentFileId != '' AND s.availability != 'MISSING'
                AND s.trackId IN (:survivorId, :mergedId)) = 2)
          )
    """)
    suspend fun automaticPairAllowed(
        survivorId: String, mergedId: String, kind: String, accountId: String, contentKey: String,
    ): Boolean

    @Query("""
        SELECT DISTINCT other.trackId
        FROM track_sources source JOIN track_sources other
          ON source.contentHashSha256 = other.contentHashSha256
        WHERE source.trackId = :trackId AND other.trackId != :trackId
          AND source.contentHashSha256 IS NOT NULL AND source.contentHashSha256 != ''
        UNION
        SELECT DISTINCT other.trackId
        FROM track_sources source JOIN telegram_track_sources tg ON tg.trackSourceId = source.id
        JOIN telegram_track_sources matching ON matching.accountId = tg.accountId
            AND matching.tdPersistentFileId = tg.tdPersistentFileId
        JOIN track_sources other ON other.id = matching.trackSourceId
        WHERE source.trackId = :trackId AND other.trackId != :trackId
          AND source.availability != 'MISSING' AND other.availability != 'MISSING'
          AND tg.tdPersistentFileId IS NOT NULL AND tg.tdPersistentFileId != ''
    """)
    suspend fun exactFileMatchIds(trackId: String): List<String>

    @Query("SELECT * FROM track_metadata_overrides WHERE trackId = :trackId LIMIT 1")
    suspend fun metadataOverride(trackId: String): TrackMetadataOverrideEntity?
    @Query("SELECT * FROM track_metadata_overrides ORDER BY trackId")
    suspend fun allMetadataOverrides(): List<TrackMetadataOverrideEntity>
    @Query("SELECT * FROM track_metadata_overrides ORDER BY trackId")
    fun observeMetadataOverrides(): Flow<List<TrackMetadataOverrideEntity>>
    @Upsert suspend fun upsertMetadataOverride(value: TrackMetadataOverrideEntity)
    @Query("DELETE FROM track_metadata_overrides WHERE trackId = :trackId") suspend fun deleteMetadataOverride(trackId: String)

    @Query("SELECT * FROM track_merge_journal WHERE survivorTrackId = :trackId AND reversedAtEpochMs IS NULL ORDER BY createdAtEpochMs DESC, id DESC LIMIT 1")
    suspend fun latestActiveMergeForSurvivor(trackId: String): TrackMergeJournalEntity?

    @Query("SELECT * FROM track_merge_journal WHERE id = :id LIMIT 1") suspend fun mergeJournal(id: String): TrackMergeJournalEntity?
    @Query("SELECT * FROM track_merge_journal WHERE reversedAtEpochMs IS NULL ORDER BY createdAtEpochMs DESC") suspend fun activeMergeJournal(): List<TrackMergeJournalEntity>
    @Query("SELECT survivorTrackId FROM track_merge_journal WHERE mergedTrackId = :mergedTrackId AND reversedAtEpochMs IS NULL ORDER BY createdAtEpochMs DESC LIMIT 1")
    suspend fun activeSurvivorForMerged(mergedTrackId: String): String?
    @Query("SELECT * FROM track_merge_journal WHERE mergedTrackId = :trackId AND reversedAtEpochMs IS NULL ORDER BY createdAtEpochMs DESC LIMIT 1")
    suspend fun activeMergeForMerged(trackId: String): TrackMergeJournalEntity?
    @Upsert suspend fun upsertMergeJournal(value: TrackMergeJournalEntity)
    @Query("UPDATE track_merge_journal SET reversedAtEpochMs = :reversedAtEpochMs WHERE id = :id AND reversedAtEpochMs IS NULL")
    suspend fun markMergeReversed(id: String, reversedAtEpochMs: Long): Int

    // Keep the old records readable for existing local backups; no live rule evaluation.
    @Query("SELECT * FROM rule_playlists ORDER BY playlistId")
    suspend fun allRulePlaylists(): List<RulePlaylistEntity>
    @Upsert suspend fun upsertRulePlaylist(value: RulePlaylistEntity)

    @Query("SELECT * FROM backup_unresolved_references WHERE backupId = :backupId AND resolvedTrackId IS NULL ORDER BY createdAtEpochMs")
    suspend fun unresolvedBackupReferences(backupId: String): List<BackupUnresolvedReferenceEntity>
    @Upsert suspend fun upsertUnresolvedBackupReference(value: BackupUnresolvedReferenceEntity)
    @Query("UPDATE backup_unresolved_references SET resolvedTrackId = :trackId WHERE id = :id") suspend fun markBackupReferenceResolved(id: String, trackId: String)
}
