package dev.behradhz.meowzix.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query


private const val PENDING_ACOUSTIC_TRACK = """
    SELECT t.id FROM tracks t
    LEFT JOIN audio_feature_vectors a ON a.trackId = t.id AND a.extractorName = :name
      AND a.extractorVersion = :version AND a.schemaVersion = :schema
    WHERE t.hidden = 0 AND EXISTS (
        SELECT 1 FROM track_sources s WHERE s.trackId = t.id AND s.trainingEligible = 1
          AND s.availability = 'AVAILABLE_LOCAL' AND (s.contentUri IS NOT NULL OR s.localPath IS NOT NULL)
    ) AND (
        a.id IS NULL OR (a.retryAtEpochMs IS NOT NULL AND a.retryAtEpochMs <= :now)
        OR (a.retryAtEpochMs IS NOT NULL AND EXISTS (
            SELECT 1 FROM track_sources ready WHERE ready.trackId = t.id AND ready.trainingEligible = 1
              AND ready.availability = 'AVAILABLE_LOCAL'
              AND COALESCE(ready.lastVerifiedAtEpochMs, ready.createdAtEpochMs) > COALESCE(a.sourceVerifiedAtEpochMs, 0)
        ))
        OR (a.retryAtEpochMs IS NULL AND NOT EXISTS (
            SELECT 1 FROM track_sources s WHERE s.id = a.sourceIdUsed AND s.trackId = t.id
              AND s.trainingEligible = 1 AND s.availability = 'AVAILABLE_LOCAL'
              AND COALESCE(s.lastVerifiedAtEpochMs, s.createdAtEpochMs) = a.sourceVerifiedAtEpochMs
              AND (s.contentHashSha256 IS NULL OR s.contentHashSha256 = a.sourceContentHash)
        ))
    )
    ORDER BY t.createdAtEpochMs, t.id LIMIT 1
"""

@Dao
interface AudioFeatureDao {
    @Query(PENDING_ACOUSTIC_TRACK)
    fun observePendingAcousticTrack(name: String, version: String, schema: Int, now: Long): kotlinx.coroutines.flow.Flow<String?>

    @Query("SELECT MIN(retryAtEpochMs) FROM audio_feature_vectors WHERE extractorName = :name AND extractorVersion = :version AND schemaVersion = :schema AND retryAtEpochMs > :now")
    suspend fun nextAcousticRetry(name: String, version: String, schema: Int, now: Long): Long?

    @Query("SELECT * FROM audio_feature_vectors WHERE trackId = :trackId AND extractorName = :name AND extractorVersion = :version AND schemaVersion = :schema AND retryAtEpochMs IS NULL LIMIT 1")
    suspend fun acousticRecord(trackId: String, name: String, version: String, schema: Int): AudioFeatureVectorEntity?

    @Query("""
        SELECT a.* FROM audio_feature_vectors a JOIN track_sources s ON s.id = a.sourceIdUsed AND s.trackId = a.trackId
        JOIN tracks t ON t.id = a.trackId
        WHERE a.extractorName = :name AND a.extractorVersion = :version AND a.schemaVersion = :schema
          AND a.vectorFormat = 'ACOUSTIC_JSON' AND a.retryAtEpochMs IS NULL AND a.generatedAtEpochMs >= :since
          AND s.trainingEligible = 1 AND s.availability = 'AVAILABLE_LOCAL'
          AND (s.contentHashSha256 IS NULL OR s.contentHashSha256 = a.sourceContentHash)
          AND a.sourceVerifiedAtEpochMs = COALESCE(s.lastVerifiedAtEpochMs, s.createdAtEpochMs)
          AND t.hidden = 0
        ORDER BY t.createdAtEpochMs, t.id LIMIT :count
    """)
    suspend fun acousticExportRows(name: String, version: String, schema: Int, since: Long, count: Int): List<AudioFeatureVectorEntity>

    @Query("SELECT * FROM audio_feature_vectors WHERE sourceContentHash = :hash AND extractorName = :name AND extractorVersion = :version AND schemaVersion = :schema AND retryAtEpochMs IS NULL LIMIT 1")
    suspend fun matchingContent(hash: String, name: String, version: String, schema: Int): AudioFeatureVectorEntity?
    @Query(
        """
        SELECT a.* FROM audio_feature_vectors a
        JOIN track_sources s ON s.id = a.sourceIdUsed
        WHERE a.trackId = :trackId AND (s.contentHashSha256 IS NULL OR s.contentHashSha256 = a.sourceContentHash)
          AND extractorName = :extractorName
          AND extractorVersion = :extractorVersion
          AND schemaVersion = :schemaVersion
        LIMIT 1
        """,
    )
    suspend fun compatibleVector(
        trackId: String,
        extractorName: String,
        extractorVersion: String,
        schemaVersion: Int,
    ): AudioFeatureVectorEntity?

    @Query(
        """
        SELECT a.* FROM audio_feature_vectors a
        JOIN track_sources s ON s.id = a.sourceIdUsed
        WHERE (s.contentHashSha256 IS NULL OR s.contentHashSha256 = a.sourceContentHash) AND extractorName = :extractorName
          AND extractorVersion = :extractorVersion
          AND schemaVersion = :schemaVersion
        """,
    )
    suspend fun compatibleVectors(
        extractorName: String,
        extractorVersion: String,
        schemaVersion: Int,
    ): List<AudioFeatureVectorEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(vector: AudioFeatureVectorEntity)

    @Query("SELECT MAX(generatedAtEpochMs) FROM audio_feature_vectors")
    suspend fun latestGeneratedAt(): Long?

    @Query("DELETE FROM audio_feature_vectors WHERE trackId = :trackId")
    suspend fun deleteForTrack(trackId: String)
}
