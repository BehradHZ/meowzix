package dev.behradhz.meowzix.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Auto-merge only unambiguous exact pairs, never an identity that the user previously unmerged.
 * Downloads/send jobs are keyed by Track ID; keep those pairs manual until their state can be migrated safely.
 */
private const val AUTOMATIC_DUPLICATE_PAIRS = """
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
), exact_pairs AS (
    SELECT MIN(trackId) AS survivorTrackId, MAX(trackId) AS mergedTrackId, kind, accountId, contentKey
    FROM exact_identities GROUP BY kind, accountId, contentKey HAVING COUNT(*) = 2
)
SELECT survivorTrackId, mergedTrackId, kind, accountId, contentKey FROM exact_pairs p
WHERE NOT EXISTS (
    SELECT 1 FROM track_merge_journal j
    WHERE j.survivorTrackId IN (p.survivorTrackId, p.mergedTrackId)
       OR j.mergedTrackId IN (p.survivorTrackId, p.mergedTrackId)
)
AND NOT EXISTS (
    SELECT 1 FROM download_records d WHERE d.trackId IN (p.survivorTrackId, p.mergedTrackId)
)
AND NOT EXISTS (
    SELECT 1 FROM telegram_send_jobs j WHERE j.trackId IN (p.survivorTrackId, p.mergedTrackId)
)
ORDER BY CASE kind WHEN 'TELEGRAM' THEN 0 ELSE 1 END, survivorTrackId, mergedTrackId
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
