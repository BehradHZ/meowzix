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
    private val overrideKey = stringPreferencesKey("override")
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
            ResearchOverride.entries.firstOrNull { it.name == p[overrideKey] } ?: ResearchOverride.AUTO)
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
                it[overrideKey] = ResearchOverride.AUTO.name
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

    suspend fun setOverride(value: ResearchOverride): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!settings.appearanceSettings.first().spermerModeEnabled) return@withLock
            if (decode(store.data.first()) == null) return@withLock
            store.edit { it[overrideKey] = value.name }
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
    ): Unit = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!collectionAllowed()) return@withLock
            val p = store.data.first()
            val current = decode(p) ?: return@withLock
            if (current != expected) return@withLock
            val secret = key(p)
            val row = JSONObject().put("decision_id", UUID.randomUUID().toString()).put("sequence_time_seconds",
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
            val bytes = (row.toString() + "\n").toByteArray(Charsets.UTF_8)
            if (decisions.length() + bytes.size <= MAX_DECISION_BYTES) {
                decisions.appendBytes(bytes)
            } else {
                store.edit { it[decisionLimitKey] = true }
            }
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
            val (events, catalog) = database.withTransaction {
                val rows = database.historyDao().researchEvents(study.floor, study.consentedAtMs, MAX_EVENTS + 1)
                val tracks = database.recommendationDao().researchCatalog(MAX_CATALOG + 1)
                rows to tracks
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
            if (decisions.exists()) {
                decisions.useLines { lines -> lines.forEachIndexed { index, line ->
                    // Stable legacy IDs allow deduplication across overlapping full snapshots.
                    runCatching { JSONObject(line) }.getOrNull()?.let { row ->
                        if (!row.has("decision_id")) row.put("decision_id",
                            token("legacy_decision", index.toString() + ":" + line))
                        decisionRows.put(row)
                    }
                } }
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
                .put("decisions_are_not_playback_exposures", true)
                .put("events", eventRows).put("catalog", catalogRows)
                .put("rewards", rewards).put("decisions", decisionRows)
                .toString().toByteArray(Charsets.UTF_8)
        }
    }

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
