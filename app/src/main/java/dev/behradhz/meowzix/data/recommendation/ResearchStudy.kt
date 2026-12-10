package dev.behradhz.meowzix.data.recommendation

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.Preferences
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.BuildConfig
import dev.behradhz.meowzix.data.db.MeowzixDatabase
import dev.behradhz.meowzix.domain.recommendation.*
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcousticSchema
import org.json.JSONArray
import org.json.JSONObject

/** Deliberately separate from portable backups, account identifiers and network transports. */
@Singleton
class ResearchStudy internal constructor(
    private val database: MeowzixDatabase,
    private val settings: SettingsRepository,
    private val store: DataStore<Preferences>,
    private val decisions: File,
) {
    @Inject constructor(@ApplicationContext context: Context, database: MeowzixDatabase,
        settings: SettingsRepository) : this(
        database, settings,
        PreferenceDataStoreFactory.create { File(context.noBackupFilesDir, "research.preferences_pb") },
        File(context.noBackupFilesDir, "research-decisions.ndjson"),
    )
    private val lock = Mutex()
    private val idKey = stringPreferencesKey("participant")
    private val secretKey = stringPreferencesKey("secret")
    private val floorKey = longPreferencesKey("floor")
    private val timeKey = longPreferencesKey("consented_at")
    private val assignmentKey = stringPreferencesKey("assigned_arm")
    private val submissionKey = stringPreferencesKey("submission")
    private val decisionLimitKey = androidx.datastore.preferences.core.booleanPreferencesKey("decision_limit_reached")
    val enrollment = store.data.map(::decode)
    val assignedArm = store.data.map { assignedArm(it) }
    val submission = store.data.map { it[submissionKey] }

    private fun assignedArm(p: Preferences): ResearchArm? =
        ResearchArm.entries.firstOrNull { it.name == p[assignmentKey] }
            ?: p[idKey]?.let { runCatching { ResearchExperiment.assignment(UUID.fromString(it)) }.getOrNull() }

    suspend fun prepareAssignment() = lock.withLock {
        store.edit { p ->
            p[assignmentKey] = (assignedArm(p) ?: ResearchExperiment.assignment(UUID.randomUUID())).name
        }
    }

    suspend fun beginSubmission(expected: ResearchEnrollment): Boolean = lock.withLock {
        if (!collectionAllowed() || !settings.appearanceSettings.first().spermerModeEnabled) return@withLock false
        var reserved = false
        store.edit { p ->
            if (decode(p) == expected && p[submissionKey] == null) {
                p[submissionKey] = "pending"
                reserved = true
            }
        }
        reserved
    }

    suspend fun finishSubmission(expected: ResearchEnrollment, confirmed: Boolean, rejected: Boolean) = lock.withLock {
        store.edit { p ->
            if (decode(p) == expected && p[submissionKey] == "pending") {
                if (confirmed) p[submissionKey] = "confirmed"
                else if (rejected) p.remove(submissionKey)
            }
        }
    }

    private fun decode(p: Preferences): ResearchEnrollment? {
        val id = p[idKey]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return null
        val floor = p[floorKey] ?: return null
        val time = p[timeKey] ?: return null
        if (p[secretKey].isNullOrBlank()) return null
        return ResearchEnrollment(id, floor, time, assignedArm(p) ?: ResearchExperiment.assignment(id),
            ResearchOverride.AUTO)
    }

    suspend fun collectionAllowed(): Boolean =
        settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled &&
            settings.networkPlaybackSettings.first().listeningHistoryEnabled

    suspend fun enroll(): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            require(collectionAllowed()) { "Enable Smart recommendations and listening history first." }
            if (decode(store.data.first()) != null) return@withLock
            val floor = database.historyDao().latestEventSequence()
            val now = System.currentTimeMillis()
            val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
            // Clear orphaned records before a new enrollment can become visible.
            if (decisions.exists()) check(decisions.delete()) { "Unable to clear previous study records." }
            store.edit {
                val participant = UUID.randomUUID()
                it[assignmentKey] = (assignedArm(it) ?: ResearchExperiment.assignment(participant)).name
                it[idKey] = participant.toString()
                it[secretKey] = secret.joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
                it[floorKey] = floor
                it[timeKey] = now
            }
        }
    }

    suspend fun withdraw(): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            // Revoke first, even if cleanup fails. A later enrollment refuses to reuse the old log.
            store.edit { p ->
                val arm = assignedArm(p)
                p.clear()
                arm?.let { p[assignmentKey] = it.name }
            }
            if (decisions.exists()) check(decisions.delete()) { "Unable to clear local study log." }
        }
    }

    private fun key(p: Preferences): ByteArray =
        requireNotNull(p[secretKey]).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** Records recommendation outputs, NOT proof of playback/exposure. No raw track IDs persist. */
    suspend fun recordDecision(
        expected: ResearchEnrollment,
        selection: ResearchEngineSelection,
        version: String,
        surface: String,
        items: List<UUID>,
        eligibleCount: Int?,
        scores: Map<UUID, Double> = emptyMap(),
    ): ResearchDecisionReference? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!collectionAllowed()) return@withLock null
            val p = store.data.first()
            val current = decode(p) ?: return@withLock null
            if (current != expected) return@withLock null
            val secret = key(p)
            val decisionId = UUID.randomUUID()
            val row = JSONObject().put("decision_id", decisionId.toString()).put("sequence_time_seconds",
                ((System.currentTimeMillis() - current.consentedAtMs).coerceAtLeast(0L) / 1000L))
                .put("surface", surface)
                .put("actual_engine", selection.arm.name)
                .put("engine_version", version)
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("pilot", selection.pilot)
                .put("qa_override", selection.overridden)
                .put("returned_count", items.size)
                .put("eligible_count", eligibleCount ?: JSONObject.NULL)
                .put("items", JSONArray(items.take(MAX_DECISION_ITEMS).map {
                    ResearchExperiment.pseudonym(secret, "track", it.toString())
                }))
                .put("items_truncated", items.size > MAX_DECISION_ITEMS)
                .put("scores", JSONArray(items.take(MAX_DECISION_ITEMS).map { id ->
                    scores[id]?.takeIf(Double::isFinite) ?: JSONObject.NULL
                }))
            if (!appendRecord(row)) return@withLock null
            ResearchDecisionReference(current.participantId, decisionId,
                items.take(MAX_DECISION_ITEMS).withIndex().associate { it.value to it.index + 1 })
        }
    }

    // The log is shared with decisions so the existing size bound and withdrawal apply to both.
    private suspend fun appendRecord(row: JSONObject): Boolean {
        if (!collectionAllowed()) return false
        val bytes = (row.toString() + "\n").toByteArray(Charsets.UTF_8)
        if (decisions.length() + bytes.size > MAX_DECISION_BYTES) {
            store.edit { it[decisionLimitKey] = true }
            return false
        }
        // A torn final record must not consume the next valid line.
        if (decisions.exists() && decisions.length() > 0) {
            java.io.RandomAccessFile(decisions, "r").use { file ->
                file.seek(file.length() - 1)
                if (file.read() != '\n'.code) decisions.appendText("\n")
            }
        }
        decisions.appendBytes(bytes)
        return true
    }

    /** A recorded PLAY_STARTED, not a queued candidate or an inferred timestamp match. */
    suspend fun recordExposure(reference: ResearchOccurrence, queueOccurrenceId: UUID,
        playbackId: UUID): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!collectionAllowed()) return@withLock
            val p = store.data.first()
            val current = decode(p) ?: return@withLock
            if (current.participantId != reference.participantId) return@withLock
            val start = database.historyDao().eventsForPlayback(playbackId.toString())
                .firstOrNull { it.type == "PLAY_STARTED" } ?: return@withLock
            if (start.trackId != reference.trackId.toString() || start.eventSequence <= current.floor ||
                start.occurredAtEpochMs < current.consentedAtMs ||
                start.initiatedBy != "SMART_SHUFFLE" || start.playbackMode != "SMART_SHUFFLE") return@withLock
            val secret = key(p)
            appendRecord(JSONObject().put("record_kind", "exposure")
                .put("decision_id", reference.decisionId.toString())
                .put("rank", reference.rank)
                .put("queue_occurrence", ResearchExperiment.pseudonym(secret, "queue_occurrence", queueOccurrenceId.toString()))
                .put("playback", ResearchExperiment.pseudonym(secret, "playback", playbackId.toString()))
                .put("track", ResearchExperiment.pseudonym(secret, "track", start.trackId))
                .put("start_sequence", start.eventSequence - current.floor))
        }
    }

    /** Explicit, user-invoked export. No network/upload, no pre-enrollment history or raw identifiers.
     * The catalog is a current metadata snapshot, not a historical decision-time snapshot.
     */
    suspend fun exportJson(): ByteArray = withContext(Dispatchers.IO) {
        lock.withLock {
            val p = store.data.first()
            val study = requireNotNull(decode(p)) { "Join the study before exporting." }
            val secret = key(p)
            fun token(namespace: String, value: String) = ResearchExperiment.pseudonym(secret, namespace, value)
            val (events, catalog, acoustics) = database.withTransaction {
                val rows = database.historyDao().researchEvents(study.floor, study.consentedAtMs, MAX_EVENTS + 1)
                val tracks = database.recommendationDao().researchCatalog(MAX_CATALOG + 1)
                val schema = FullTrackAcousticSchema
                val acoustic = database.audioFeatureDao().acousticExportRows(schema.EXTRACTOR, schema.REVISION, schema.VERSION,
                    study.consentedAtMs, MAX_ACOUSTIC_EXPORT + 1)
                Triple(rows, tracks, acoustic)
            }
            val catalogIds = catalog.take(MAX_CATALOG).mapTo(HashSet()) { it.id }
            val acousticRows = JSONArray()
            var acousticExcluded = 0
            for (record in acoustics.take(MAX_ACOUSTIC_EXPORT)) {
                val value = FullTrackAcousticRecord.payload(record)
                if (value == null || record.trackId !in catalogIds) acousticExcluded++
                else acousticRows.put(value
                    .put("track", token("track", record.trackId))
                    .put("acoustic_schema", record.schemaVersion)
                    .put("extractor_version", record.extractorVersion)
                    .put("extracted_elapsed_ms", record.generatedAtEpochMs - study.consentedAtMs))
            }
            val selectedEvents = events.take(MAX_EVENTS)
            val eventRows = JSONArray()
            selectedEvents.forEach { e ->
                eventRows.put(JSONObject()
                    .put("sequence", e.eventSequence - study.floor)
                    .put("playback", token("playback", e.playbackInstanceId))
                    .put("track", token("track", e.trackId))
                    .put("session", token("session", e.sessionId))
                    .put("type", e.type)
                    .put("elapsed_seconds", (e.occurredAtEpochMs - study.consentedAtMs).coerceAtLeast(0L) / 1000L)
                    .put("local_hour", e.localHour).put("day_of_week", e.dayOfWeek)
                    .put("time_bucket", e.timeBucket).put("weekend", e.isWeekend)
                    .put("position_ms", e.positionMs ?: JSONObject.NULL)
                    .put("duration_ms", e.durationMs ?: JSONObject.NULL)
                    .put("completion_ratio", e.completionRatio?.takeIf(Double::isFinite) ?: JSONObject.NULL)
                    .put("initiator", e.initiatedBy).put("playback_mode", e.playbackMode)
                    .put("output_class", e.outputClass ?: JSONObject.NULL)
                    .put("offline_only", e.offlineOnly ?: JSONObject.NULL))
            }
            val catalogRows = JSONArray()
            catalog.take(MAX_CATALOG).forEach { t ->
                val item = CanonicalTrackMetadata.fromLibrary(UUID.fromString(t.id), t.normalizedTitle,
                    t.normalizedArtist, t.album, t.durationMs, t.createdAtEpochMs)
                catalogRows.put(JSONObject().put("track", token("track", t.id))
                    .put("title_tokens", JSONArray(item.titleTokens.map { token("title_token", it) }))
                    .put("artist_tokens", JSONArray(item.artistTokens.map { token("artist_token", it) }))
                    .put("album_tokens", JSONArray(item.albumTokens.map { token("album_token", it) }))
                    .put("duration_ms", item.durationMs ?: JSONObject.NULL)
                    .put("library_age_days", item.addedAt?.let {
                        ((System.currentTimeMillis() - it.toEpochMilli()).coerceAtLeast(0L) / 86_400_000L)
                    } ?: JSONObject.NULL))
            }
            val decisionRows = JSONArray()
            val possibleExposures = mutableListOf<JSONObject>()
            var invalidLogRecords = 0
            if (decisions.exists()) {
                decisions.useLines { lines -> lines.forEachIndexed { index, line ->
                    // Stable legacy IDs allow deduplication across overlapping full snapshots.
                    val row = runCatching { JSONObject(line) }.getOrNull()
                    if (row == null) {
                        if (line.isNotBlank()) invalidLogRecords++
                    } else if (row.optString("record_kind") == "exposure") {
                        possibleExposures += row
                    } else {
                        if (!row.has("decision_id")) row.put("decision_id",
                            token("legacy_decision", index.toString() + ":" + line))
                        decisionRows.put(row)
                    }
                } }
            }
            // Never export dangling links, including when a track was deleted or the snapshot is capped.
            val startRows = (0 until eventRows.length()).map { eventRows.getJSONObject(it) }
                .filter { it.optString("type") == "PLAY_STARTED" }.associateBy { it.getString("playback") }
            val decisionById = (0 until decisionRows.length()).map { decisionRows.getJSONObject(it) }
                .associateBy { it.getString("decision_id") }
            val exposureRows = JSONArray()
            val seenPlaybacks = hashSetOf<String>()
            for (row in possibleExposures) {
                val playback = row.optString("playback")
                val start = startRows[playback] ?: continue
                val decision = decisionById[row.optString("decision_id")] ?: continue
                val rank = row.optInt("rank", 0)
                val items = decision.optJSONArray("items") ?: continue
                if (rank !in 1..items.length() ||
                    items.optString(rank - 1) != row.optString("track") ||
                    start.optString("track") != row.optString("track") ||
                    start.optLong("sequence") != row.optLong("start_sequence") ||
                    start.optString("initiator") != "SMART_SHUFFLE" ||
                    start.optString("playback_mode") != "SMART_SHUFFLE" ||
                    !seenPlaybacks.add(playback)) continue
                exposureRows.put(row)
            }
            // Derive observed reward only for finalized instances inside this export. These are
            // labels, not causal feature vectors or claims about which decision was exposed.
            val rewards = JSONArray()
            selectedEvents.groupBy { it.playbackInstanceId }.forEach { (id, rows) ->
                val terminal = rows.firstOrNull { it.type in CausalTrainingDataset.finalTypes }
                if (terminal != null) {
                    val preceding = rows.takeWhile { it.eventSequence <= terminal.eventSequence }
                    val types = preceding.mapTo(linkedSetOf()) { it.type }
                    val favorite = preceding.lastOrNull { it.type == "FAVORITED" || it.type == "UNFAVORITED" }
                    val reward = PersonalizationRewardBuilder.reward(PlaybackOutcome(UUID(0, 0),
                        types, terminal.completionRatio, favorite?.let { it.type == "FAVORITED" }))
                    rewards.put(JSONObject().put("playback", token("playback", id))
                        .put("track", token("track", terminal.trackId)).put("reward", reward)
                        .put("terminal_sequence", terminal.eventSequence - study.floor))
                }
            }
            JSONObject()
                .put("schema_version", ResearchExperiment.EXPORT_SCHEMA)
                .put("protocol", ResearchExperiment.PROTOCOL)
                .put("participant", study.participantId.toString())
                .put("assigned_arm", study.assignedArm.name)
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("feature_schema", PersonalizationFeatureVectorizer.SCHEMA_VERSION)
                .put("feature_names", JSONArray(RecommendationFeatureSchemaV3.names))
                .put("reward_schema", PersonalizationRewardBuilder.VERSION)
                .put("events_truncated", events.size > MAX_EVENTS)
                .put("catalog_truncated", catalog.size > MAX_CATALOG)
                .put("decision_log_byte_limit", MAX_DECISION_BYTES)
                .put("decision_log_limit_reached", p[decisionLimitKey] == true)
                .put("decision_log_best_effort", true)
                .put("catalog_is_export_time_snapshot", true)
                .put("acoustics_are_export_time_snapshots", true)
                .put("acoustic_features_truncated", acoustics.size > MAX_ACOUSTIC_EXPORT)
                .put("acoustic_records_excluded", acousticExcluded)
                .put("acoustic_features", acousticRows)
                .put("decisions_are_not_playback_exposures", true)
                .put("exposure_scope", "confirmed_smart_queue_starts")
                .put("exposure_records_excluded", possibleExposures.size - exposureRows.length())
                .put("invalid_log_records", invalidLogRecords)
                .put("events", eventRows).put("catalog", catalogRows)
                .put("rewards", rewards).put("decisions", decisionRows).put("exposures", exposureRows)
                .toString().toByteArray(Charsets.UTF_8)
        }
    }

    private val MAX_ACOUSTIC_EXPORT = 2_000

    suspend fun exportPackage(): ByteArray = withContext(Dispatchers.IO) {
        ResearchDatasetPackage.encode(exportJson())
    }

    companion object {
        private const val MAX_EVENTS = 20_000
        private const val MAX_CATALOG = 10_000
        private const val MAX_DECISION_ITEMS = 100
        private const val MAX_DECISION_BYTES = 4L * 1024 * 1024
    }
}
