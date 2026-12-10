package dev.behradhz.meowzix.data.history

import androidx.room.withTransaction
import dev.behradhz.meowzix.data.db.HistoryDao
import dev.behradhz.meowzix.data.db.ListeningEventEntity
import dev.behradhz.meowzix.data.db.ListeningSessionEntity
import dev.behradhz.meowzix.data.db.MeowzixDatabase
import dev.behradhz.meowzix.data.db.TrackPreferenceStatsEntity
import dev.behradhz.meowzix.data.db.TrackTimePreferenceEntity
import dev.behradhz.meowzix.data.recommendation.AndroidAudioOutputContext
import dev.behradhz.meowzix.data.recommendation.PersonalizationTrainer
import dev.behradhz.meowzix.data.recommendation.ResearchStudy
import dev.behradhz.meowzix.domain.history.ListeningEvent
import dev.behradhz.meowzix.domain.history.ListeningEventSemantics
import dev.behradhz.meowzix.domain.history.ListeningEventType
import dev.behradhz.meowzix.domain.history.ListeningHistoryDisplayEvent
import dev.behradhz.meowzix.domain.history.ListeningHistoryRepository
import dev.behradhz.meowzix.domain.history.PlaybackInitiator
import dev.behradhz.meowzix.domain.history.TrackPreferenceStats
import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import kotlinx.coroutines.flow.first
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Singleton
class RoomListeningHistoryRepository @Inject constructor(
    private val database: MeowzixDatabase,
    private val dao: HistoryDao,
    private val personalizationTrainer: PersonalizationTrainer,
    private val settings: SettingsRepository,
    private val audioOutputContext: AndroidAudioOutputContext? = null,
    private val research: ResearchStudy? = null,
) : ListeningHistoryRepository {
    private val mutex = Mutex()
    private val active = mutableMapOf<UUID, ActivePlayback>()
    private var currentSession: Session? = null
    private var lastFinalized: ActivePlayback? = null
    private var lastCompletion: Pair<UUID, Instant>? = null
    private var lastDirectionalSeek: RecentSeek? = null

    // Both controls must allow profiling; basic library playback remains unaffected.
    private suspend fun shouldRecord(): Boolean =
        settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled &&
            settings.networkPlaybackSettings.first().listeningHistoryEnabled

    override fun observeEvents(): Flow<List<ListeningEvent>> = dao.observeEvents().map { rows ->
        rows.map { row ->
            ListeningEvent(
                id = UUID.fromString(row.id),
                trackId = UUID.fromString(row.trackId),
                type = ListeningEventType.valueOf(row.type),
                occurredAt = Instant.ofEpochMilli(row.occurredAtEpochMs),
                localHour = row.localHour,
                dayOfWeek = DayOfWeek.of(row.dayOfWeek),
                timeBucket = dev.behradhz.meowzix.domain.history.TimeBucket.valueOf(row.timeBucket),
                positionMs = row.positionMs,
                durationMs = row.durationMs,
                completionRatio = row.completionRatio,
                initiatedBy = PlaybackInitiator.valueOf(row.initiatedBy),
                playbackMode = PlaybackMode.valueOf(row.playbackMode),
                playbackInstanceId = UUID.fromString(row.playbackInstanceId),
                sessionId = UUID.fromString(row.sessionId),
                outputClass = row.outputClass,
                offlineOnly = row.offlineOnly,
            )
        }
    }

    override fun observeRecentDisplayEvents(limit: Int): Flow<List<ListeningHistoryDisplayEvent>> =
        dao.observeRecentDisplayEvents(limit.coerceIn(1, MAX_UI_HISTORY_ROWS)).map { rows ->
            rows.map { row ->
                ListeningHistoryDisplayEvent(
                    trackId = UUID.fromString(row.trackId),
                    title = row.title,
                    type = ListeningEventType.valueOf(row.type),
                    occurredAt = Instant.ofEpochMilli(row.occurredAtEpochMs),
                )
            }
        }

    override fun observeTrackStats(): Flow<List<TrackPreferenceStats>> = dao.observeTrackStats().map { rows ->
        rows.map { row ->
            TrackPreferenceStats(
                UUID.fromString(row.trackId), row.totalStarts, row.totalCompletions,
                row.earlySkips, row.lateSkips, row.manualSelections, row.replays,
                row.lastPlayedAtEpochMs?.let(Instant::ofEpochMilli),
            )
        }
    }

    override suspend fun startPlayback(trackId: UUID, initiatedBy: PlaybackInitiator, mode: PlaybackMode): UUID = mutex.withLock {
        val playbackId = UUID.randomUUID()
        // A manual play is an explicit interaction even when listening history is disabled.
        if (initiatedBy == PlaybackInitiator.USER) {
            database.telegramDao().markTrackSeen(trackId.toString())
        }
        if (!shouldRecord()) return@withLock playbackId
        // Restored Media3 state can outlive its canonical library row (for example after a source
        // was removed while the app was closed). History has a foreign key to Track, so recording
        // such a stale queue item must be a no-op rather than a process-fatal constraint error.
        if (database.libraryDao().trackById(trackId.toString()) == null) return@withLock playbackId

        val now = Instant.now()
        val session = session(now, mode)
        val context = ActivePlayback(playbackId, trackId, session.id, initiatedBy, mode,
            ListeningEventSemantics.timeContext(now, ZoneId.systemDefault()).bucket,
            audioOutputContext?.currentClass()?.name, settings.networkPlaybackSettings.first().offlineMode)
        database.withTransaction {
            if (initiatedBy == PlaybackInitiator.USER) insert(context, ListeningEventType.MANUAL_SELECTED, now, null, null)
            else insert(context, ListeningEventType.AUTO_SELECTED, now, null, null)
            if (initiatedBy == PlaybackInitiator.USER && lastCompletion?.let { it.first == trackId && now.epochSecond - it.second.epochSecond in 0..600 } == true) {
                insert(context, ListeningEventType.REPLAYED, now, null, null)
            }
            insert(context, ListeningEventType.PLAY_STARTED, now, 0L, null)
        }
        // Only mark the playback active once both required history rows have committed. This avoids
        // retaining a phantom active record if Room rejects the transaction for any reason.
        active[playbackId] = context
        playbackId
    }

    override suspend fun finalizePlayback(
        playbackInstanceId: UUID,
        positionMs: Long,
        durationMs: Long,
        intentionalSkip: Boolean,
    ) = mutex.withLock {
        val context = active[playbackInstanceId] ?: return@withLock
        if (!shouldRecord()) {
            active.remove(playbackInstanceId)
            return@withLock
        }
        val type = ListeningEventSemantics.outcome(positionMs, durationMs, intentionalSkip)
        database.withTransaction {
            insert(context, type, Instant.now(), positionMs, durationMs)
        }
        active.remove(playbackInstanceId)
        lastFinalized = context
        if (type == ListeningEventType.PLAY_COMPLETED) lastCompletion = context.trackId to Instant.now()
        personalizationTrainer.onPlaybackFinalized(playbackInstanceId)
    }

    override suspend fun recordSeek(playbackInstanceId: UUID, positionMs: Long, durationMs: Long) = mutex.withLock {
        if (!shouldRecord()) return@withLock
        val context = active[playbackInstanceId] ?: return@withLock
        database.withTransaction { insert(context, ListeningEventType.SEEKED, Instant.now(), positionMs, durationMs) }
    }

    override suspend fun recordDirectionalSeek(
        playbackInstanceId: UUID,
        fromPositionMs: Long,
        toPositionMs: Long,
        durationMs: Long,
    ) = mutex.withLock {
        val delta = toPositionMs - fromPositionMs
        if (delta in -999L..999L) return@withLock
        val context = active[playbackInstanceId] ?: return@withLock
        if (!shouldRecord()) return@withLock
        val now = System.currentTimeMillis()
        val forward = delta > 0L
        val previous = lastDirectionalSeek
        // Continuous scrubbing should not write an event for every position discontinuity.
        if (previous != null && previous.playbackId == playbackInstanceId &&
            previous.forward == forward && now - previous.atEpochMs in 0L..500L) return@withLock
        val type = if (forward) ListeningEventType.SEEKED_FORWARD else ListeningEventType.SEEKED_BACKWARD
        database.withTransaction { insert(context, type, Instant.ofEpochMilli(now), toPositionMs, durationMs) }
        lastDirectionalSeek = RecentSeek(playbackInstanceId, forward, now)
    }

    override suspend fun recordPlaybackPause(playbackInstanceId: UUID) =
        recordPlaybackState(playbackInstanceId, ListeningEventType.PLAYBACK_PAUSED)

    override suspend fun recordPlaybackResume(playbackInstanceId: UUID) =
        recordPlaybackState(playbackInstanceId, ListeningEventType.PLAYBACK_RESUMED)

    private suspend fun recordPlaybackState(playbackInstanceId: UUID, type: ListeningEventType) = mutex.withLock {
        val context = active[playbackInstanceId] ?: return@withLock
        if (!shouldRecord()) return@withLock
        database.withTransaction { insert(context, type, Instant.now(), null, null) }
    }

    override suspend fun recordQueueRequest(trackId: UUID, mode: PlaybackMode, playNext: Boolean) = mutex.withLock {
        if (!shouldRecord()) return@withLock
        recordStandalone(
            trackId,
            if (playNext) ListeningEventType.PLAY_NEXT_REQUESTED else ListeningEventType.QUEUE_ADD_REQUESTED,
            mode,
        )
    }

    override suspend fun recordFavorite(trackId: UUID, favorite: Boolean) = mutex.withLock {
        if (!shouldRecord()) return@withLock
        val type = if (favorite) ListeningEventType.FAVORITED else ListeningEventType.UNFAVORITED
        val running = active.values.lastOrNull { it.trackId == trackId }
        if (running != null) database.withTransaction { insert(running, type, Instant.now(), null, null) }
        else recordStandalone(trackId, type, PlaybackMode.ORDERED)
    }

    override suspend fun recordQueueRemoval(trackId: UUID, mode: PlaybackMode) = mutex.withLock {
        if (!shouldRecord()) return@withLock
        recordStandalone(trackId, ListeningEventType.QUEUE_REMOVED, mode)
    }

    override suspend fun recordQueueOverride(playbackInstanceId: UUID) = mutex.withLock {
        if (!shouldRecord()) return@withLock
        val context = active[playbackInstanceId] ?: lastFinalized?.takeIf { it.id == playbackInstanceId } ?: return@withLock
        database.withTransaction { insert(context, ListeningEventType.QUEUE_OVERRIDDEN, Instant.now(), null, null) }
    }

    private suspend fun recordStandalone(trackId: UUID, type: ListeningEventType, mode: PlaybackMode) {
        if (database.libraryDao().trackById(trackId.toString()) == null) return
        val now = Instant.now()
        val session = session(now, mode)
        val context = ActivePlayback(UUID.randomUUID(), trackId, session.id, PlaybackInitiator.USER, mode,
            ListeningEventSemantics.timeContext(now, ZoneId.systemDefault()).bucket,
            audioOutputContext?.currentClass()?.name, settings.networkPlaybackSettings.first().offlineMode)
        database.withTransaction {
            insert(context, type, now, 0L, null)
            if (type == ListeningEventType.FAVORITED || type == ListeningEventType.UNFAVORITED) {
                insert(context, ListeningEventType.PLAY_STOPPED, now, 0L, null)
            }
        }
        // Queue intent is not a completed playback; it must not schedule training.
        if (type == ListeningEventType.FAVORITED || type == ListeningEventType.UNFAVORITED ||
            type == ListeningEventType.QUEUE_REMOVED) {
            personalizationTrainer.onPlaybackFinalized(context.id)
        }
    }

    override suspend fun discardActiveTracking() = mutex.withLock {
        active.clear()
        currentSession = null
        lastCompletion = null
        lastFinalized = null
        lastDirectionalSeek = null
    }

    override suspend fun clear() = mutex.withLock {
        research?.withdraw()
        active.clear()
        currentSession = null
        lastCompletion = null
        lastFinalized = null
        lastDirectionalSeek = null
        database.withTransaction {
            dao.clearEvents()
            dao.clearTimeStats()
            dao.clearTrackStats()
            dao.clearSessions()
        }
        personalizationTrainer.resetAfterHistoryClear()
    }

    override suspend fun resetPersonalization() = mutex.withLock {
        research?.withdraw()
        active.clear()
        // The trainer clears aggregates and the model under the same lock used by rebuilds.
        lastCompletion = null
        lastFinalized = null
        lastDirectionalSeek = null
        personalizationTrainer.resetLearningKeepHistory()
    }

    private suspend fun session(now: Instant, mode: PlaybackMode): Session {
        val existing = currentSession
        if (existing != null && now.toEpochMilli() - existing.lastActivityEpochMs <= ListeningEventSemantics.SESSION_TIMEOUT_MS) {
            existing.lastActivityEpochMs = now.toEpochMilli()
            return existing
        }
        existing?.let {
            dao.upsertSession(ListeningSessionEntity(it.id.toString(), it.startedAtEpochMs, now.toEpochMilli(), it.initialMode.name))
        }
        return Session(UUID.randomUUID(), now.toEpochMilli(), now.toEpochMilli(), mode).also {
            currentSession = it
            dao.upsertSession(ListeningSessionEntity(it.id.toString(), it.startedAtEpochMs, null, mode.name))
        }
    }

    private suspend fun insert(
        context: ActivePlayback,
        type: ListeningEventType,
        now: Instant,
        positionMs: Long?,
        durationMs: Long?,
    ) {
        val time = ListeningEventSemantics.timeContext(now, ZoneId.systemDefault())
        val ratio = if (positionMs != null && durationMs != null && durationMs > 0L) positionMs.toDouble() / durationMs else null
        val inserted = dao.insertEvent(
            ListeningEventEntity(
                id = UUID.randomUUID().toString(),
                playbackInstanceId = context.id.toString(),
                trackId = context.trackId.toString(),
                sessionId = context.sessionId.toString(),
                type = type.name,
                occurredAtEpochMs = now.toEpochMilli(),
                localHour = time.localHour,
                dayOfWeek = time.dayOfWeek.value,
                timeBucket = time.bucket.name,
                isWeekend = time.isWeekend,
                positionMs = positionMs,
                durationMs = durationMs,
                completionRatio = ratio,
                initiatedBy = context.initiatedBy.name,
                playbackMode = context.mode.name,
                outputClass = context.outputClass,
                offlineOnly = context.offlineOnly,
            ),
        )
        if (inserted == -1L) return
        // Neutral events do not need two aggregate reads and writes.
        if (type in AGGREGATED_EVENT_TYPES) {
            updateStats(context.trackId, context.timeBucket.name, type, now.toEpochMilli())
        }
        currentSession?.takeIf { it.id == context.sessionId }?.lastActivityEpochMs = now.toEpochMilli()
    }

    private suspend fun updateStats(trackId: UUID, bucket: String, type: ListeningEventType, now: Long) {
        val id = trackId.toString()
        val track = dao.trackStats(id) ?: TrackPreferenceStatsEntity(id, 0, 0, 0, 0, 0, 0, null)
        dao.upsertTrackStats(
            track.copy(
                totalStarts = track.totalStarts + if (type == ListeningEventType.PLAY_STARTED) 1 else 0,
                totalCompletions = track.totalCompletions + if (type == ListeningEventType.PLAY_COMPLETED) 1 else 0,
                earlySkips = track.earlySkips + if (type == ListeningEventType.SKIPPED_EARLY) 1 else 0,
                lateSkips = track.lateSkips + if (type == ListeningEventType.SKIPPED_LATE) 1 else 0,
                manualSelections = track.manualSelections + if (type == ListeningEventType.MANUAL_SELECTED) 1 else 0,
                replays = track.replays + if (type == ListeningEventType.REPLAYED) 1 else 0,
                lastPlayedAtEpochMs = if (type == ListeningEventType.PLAY_STARTED) now else track.lastPlayedAtEpochMs,
            ),
        )
        val time = dao.timeStats(id, bucket) ?: TrackTimePreferenceEntity(id, bucket, 0, 0, 0, 0, null)
        dao.upsertTimeStats(
            time.copy(
                starts = time.starts + if (type == ListeningEventType.PLAY_STARTED) 1 else 0,
                completions = time.completions + if (type == ListeningEventType.PLAY_COMPLETED) 1 else 0,
                earlySkips = time.earlySkips + if (type == ListeningEventType.SKIPPED_EARLY) 1 else 0,
                manualSelections = time.manualSelections + if (type == ListeningEventType.MANUAL_SELECTED) 1 else 0,
                lastInteractionAtEpochMs = now,
            ),
        )
    }

    private data class RecentSeek(val playbackId: UUID, val forward: Boolean, val atEpochMs: Long)
    private data class ActivePlayback(
        val id: UUID,
        val trackId: UUID,
        val sessionId: UUID,
        val initiatedBy: PlaybackInitiator,
        val mode: PlaybackMode,
        val timeBucket: dev.behradhz.meowzix.domain.history.TimeBucket,
        val outputClass: String?,
        val offlineOnly: Boolean?,
    )
    private data class Session(val id: UUID, val startedAtEpochMs: Long, var lastActivityEpochMs: Long, val initialMode: PlaybackMode)

    private companion object {
        const val MAX_UI_HISTORY_ROWS = 500
        val AGGREGATED_EVENT_TYPES = setOf(
            ListeningEventType.PLAY_STARTED, ListeningEventType.PLAY_COMPLETED,
            ListeningEventType.SKIPPED_EARLY, ListeningEventType.SKIPPED_LATE,
            ListeningEventType.MANUAL_SELECTED, ListeningEventType.REPLAYED,
        )
    }
}
