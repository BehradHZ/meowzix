package dev.behradhz.meowzix.playback

import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.domain.history.ListeningEventSemantics
import dev.behradhz.meowzix.domain.playback.NowPlayingTrack
import dev.behradhz.meowzix.domain.playback.ModeSwitchCandidates
import dev.behradhz.meowzix.domain.playback.PlaybackCatalog
import dev.behradhz.meowzix.domain.playback.PlaybackController
import dev.behradhz.meowzix.domain.playback.ForwardTimestampSnapshot
import dev.behradhz.meowzix.domain.playback.livePosition
import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.playback.PlaybackState
import dev.behradhz.meowzix.domain.playback.PlaybackStatus
import dev.behradhz.meowzix.domain.playback.PlayableTrack
import dev.behradhz.meowzix.domain.playback.ProgressiveQueue
import dev.behradhz.meowzix.domain.playback.ProgressiveQueueSnapshot
import dev.behradhz.meowzix.domain.playback.PureShuffleEngine
import dev.behradhz.meowzix.domain.playback.ArtistBalancedShuffleEngine
import dev.behradhz.meowzix.domain.playback.ArtistShuffleItem
import dev.behradhz.meowzix.domain.playback.ShuffleCycle
import dev.behradhz.meowzix.domain.playback.SmartShuffleFutureOrder
import dev.behradhz.meowzix.domain.playback.QueueActionFeedbackBus
import dev.behradhz.meowzix.domain.playback.QueueActionKind
import dev.behradhz.meowzix.domain.playback.QueueItem
import dev.behradhz.meowzix.domain.playback.QueueRemovalPlan
import dev.behradhz.meowzix.domain.playback.planQueueRemoval
import dev.behradhz.meowzix.domain.playback.QueueRepository
import dev.behradhz.meowzix.domain.playback.QueueItemOrigin
import dev.behradhz.meowzix.domain.playback.buildLibraryPlaybackQueue
import dev.behradhz.meowzix.domain.playback.QueueState
import dev.behradhz.meowzix.domain.playback.RepeatMode
import dev.behradhz.meowzix.domain.recommendation.RecommendationEngine
import dev.behradhz.meowzix.domain.recommendation.RecommendationDecisionSnapshot
import dev.behradhz.meowzix.domain.recommendation.ResearchDecisionReference
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

@Singleton
class AndroidPlaybackController @Inject constructor(
    @ApplicationContext context: Context,
    private val catalog: PlaybackCatalog,
    private val recommendationEngine: RecommendationEngine,
    private val progressiveQueue: ProgressiveQueue,
    private val queueActionFeedbackBus: QueueActionFeedbackBus,
    private val settings: SettingsRepository,
) : PlaybackController, QueueRepository {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(PlaybackState(status = PlaybackStatus.PREPARING))
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()
    private val _queueState = MutableStateFlow(QueueState())
    override val queueState: StateFlow<QueueState> = _queueState.asStateFlow()
    private val controllerFuture = MediaController.Builder(
        context,
        SessionToken(context, ComponentName(context, PlaybackService::class.java)),
    ).buildAsync()
    private var controller: MediaController? = null
    private var lastPublishedLogicalQueue: ProgressiveQueueSnapshot? = null
    private var playbackOccurrenceId = UUID.randomUUID()
    private var seekRevision = 0L
    private var userSelectedOccurrence = false
    private var userInterruptedPrevious = false
    private var lastRecordedExposureOccurrence: UUID? = null
    private var modeChangeJob: Job? = null
    private var libraryStartupJob: Job? = null

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED ||
                mediaItem?.mediaId != _state.value.currentTrack?.id?.toString()) {
                playbackOccurrenceId = UUID.randomUUID()
                userInterruptedPrevious = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                userSelectedOccurrence = false
            }
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                seekRevision++
                if (oldPosition.mediaItemIndex == newPosition.mediaItemIndex && oldPosition.positionMs > 1_000L && newPosition.positionMs == 0L) {
                    playbackOccurrenceId = UUID.randomUUID()
                    userSelectedOccurrence = true
                    userInterruptedPrevious = true
                }
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            updateState(player)
        }

        override fun onPlayerError(error: PlaybackException) {
            updateState(controller, userFacingPlaybackError(error))
        }
    }

    init {
        // An already-running Smart queue must stop using personalization as soon as the
        // user disables it, including when the change comes from another settings screen.
        scope.launch {
            settings.recommendationPreferenceSettings.collect { policy ->
                if (!policy.smartRecommendationsEnabled) progressiveQueue.clearResearchAttribution()
                if (!policy.smartRecommendationsEnabled &&
                    (_state.value.playbackMode == PlaybackMode.SMART_SHUFFLE ||
                        _queueState.value.playbackMode == PlaybackMode.SMART_SHUFFLE)
                ) setPlaybackMode(PlaybackMode.ORDERED)
            }
        }
        scope.launch {
            settings.networkPlaybackSettings.collect { policy ->
                if (!policy.listeningHistoryEnabled) progressiveQueue.clearResearchAttribution()
            }
        }
        scope.launch {
            runCatching { controllerFuture.await() }
                .onSuccess { connected ->
                    controller = connected
                    connected.addListener(listener)
                    updateState(connected)
                    scope.launch {
                        if (!settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled &&
                            _state.value.playbackMode == PlaybackMode.SMART_SHUFFLE
                        ) setPlaybackMode(PlaybackMode.ORDERED)
                    }
                }
                .onFailure { error ->
                    _state.value = PlaybackState(
                        status = PlaybackStatus.ERROR,
                        errorMessage = error.message ?: "Unable to connect to playback",
                    )
                }
        }
        scope.launch {
            while (isActive) {
                delay(POSITION_UPDATE_INTERVAL_MS)
                controller?.let(::updateState)
            }
        }
    }

    override fun forwardTimestampPosition(snapshot: ForwardTimestampSnapshot, trackId: UUID): Long? {
        val player = controller ?: return null
        val item = player.currentMediaItem ?: return null
        if (item.mediaId != trackId.toString()) return null
        return snapshot.livePosition(
            state.value.copy(
                positionMs = player.currentPosition.coerceAtLeast(0L),
                playbackOccurrenceId = playbackOccurrenceId,
                queueOccurrenceId = item.queueOccurrenceId(),
            ),
            trackId,
        )
    }

    override fun playTrack(trackId: UUID) = playNow(trackId)

    override fun playNow(trackId: UUID) {
        scope.launch {
            val track = runCatching { catalog.playableTrack(trackId) }
                .getOrElse { error ->
                    showError(error.message ?: "Unable to load the track")
                    return@launch
                }
            if (track == null) {
                showError("This track is no longer available")
                return@launch
            }
            val connected = runCatching { controller ?: controllerFuture.await().also { controller = it } }
                .getOrElse { error ->
                    showError(error.message ?: "Playback is unavailable")
                    return@launch
                }
            playTrackNowOnController(connected, track)
        }
    }

    /**
     * A Telegram resolver may return a brand-new stream URI or a just-completed
     * local download. Never discard this result and re-query a stale MediaItem.
     */
    fun playPreparedNow(track: PlayableTrack) = withController { connected ->
        playTrackNowOnController(connected, track)
    }

    private fun playTrackNowOnController(connected: MediaController, track: PlayableTrack) {
        playbackOccurrenceId = UUID.randomUUID()
        val window = progressiveQueue.start(
            orderedTracks = listOf(track),
            requestedStartIndex = 0,
            mode = PlaybackMode.ORDERED,
            repeat = RepeatMode.OFF,
        )
        connected.repeatMode = Player.REPEAT_MODE_OFF
        connected.setMediaItems(
            requireNotNull(progressiveQueue.snapshot()).mediaItems(),
            window.startIndexInWindow,
            0,
        )
        connected.prepare()
        connected.play()
    }

    /**
     * The identity is captured before the asynchronous source resolution. If
     * the queue changed meanwhile, we play the SAME occurrence or do nothing.
     */
    fun playPreparedOccurrence(occurrenceId: UUID, track: PlayableTrack) = withController { connected ->
        val before = progressiveQueue.snapshot()
        val index = before?.occurrenceIds?.indexOf(occurrenceId) ?: -1
        if (index < 0 || before?.tracks?.get(index)?.id != track.id) return@withController
        progressiveQueue.replacePlayableSource(track.id, track)
        playAtOnController(connected, index)
    }

    override fun playAt(index: Int) = withController { connected ->
        playAtOnController(connected, index)
    }

    private fun playAtOnController(connected: MediaController, index: Int) {
        playbackOccurrenceId = UUID.randomUUID()
            val active = progressiveQueue.snapshot()
            if (active != null) {
                // A forward selection in Next is a SEEK inside this session, not
                // a new session. Earlier generated entries become previous/history
                // items, while fixed Queue entries remain pending.
                // Playing a later explicit Queue occurrence must not push earlier fixed
                // entries into history. Move this occurrence to the front and leave
                // the other fixed entries pending in their original relative order.
                if (progressiveQueue.isFixedOccurrence(index) && index > active.currentIndex + 1) {
                    if (progressiveQueue.move(index, active.currentIndex + 1)) {
                        progressiveQueue.jumpTo(active.currentIndex + 1)
                        rebuildProgressiveWindow(connected, preservePosition = false)
                    }
                    return
                }
                val plan = if (
                    index > active.currentIndex &&
                    index in active.tracks.indices &&
                    active.origins[index] ==
                        dev.behradhz.meowzix.domain.playback.QueueItemOrigin.GENERATED
                ) {
                    progressiveQueue.selectUpcomingNext(index)
                } else {
                    progressiveQueue.jumpTo(index)
                } ?: return
                val snapshot = progressiveQueue.snapshot() ?: return
                connected.repeatMode = snapshot.repeatMode.toPlayerRepeatMode(progressive = true)
                connected.setMediaItems(
                    snapshot.mediaItems(),
                    plan.startIndexInWindow,
                    0,
                )
                connected.prepare()
                connected.play()
            } else if (index in 0 until connected.mediaItemCount) {
                connected.seekToDefaultPosition(index)
                if (connected.playbackState == Player.STATE_IDLE) connected.prepare()
                connected.play()
            }
    }

    override fun playNext(trackId: UUID) {
        scope.launch {
            val track = findTrack(trackId) ?: return@launch
            withConnectedController { connected ->
                val active = progressiveQueue.snapshot()
                if (active != null) {
                    syncLogicalCurrentFromPlayer(connected)
                    if (progressiveQueue.insertNext(track)) {
                        // Never replace/prepare the active MediaItem for a manual queue edit. Media3
                        // can reconcile the bounded window in place without interrupting audio.
                        syncProgressiveWindowInPlace(connected)
                        queueActionFeedbackBus.emit(QueueActionKind.PLAY_NEXT, track.title)
                    }
                    return@withConnectedController
                }

                val currentIndex = connected.currentMediaItemIndex
                val insertionIndex = (currentIndex + 1).coerceIn(0, connected.mediaItemCount)
                val currentIsTarget = connected.currentMediaItem?.mediaId == trackId.toString()
                val nextIsTarget = insertionIndex < connected.mediaItemCount &&
                    connected.getMediaItemAt(insertionIndex).mediaId == trackId.toString()

                if (currentIsTarget || nextIsTarget) {
                    // Re-selecting current/already-next means the user explicitly wants another
                    // occurrence to play next, rather than a no-op.
                    connected.addMediaItem(
                        insertionIndex,
                        track.toMediaItem(connected.queuePlaybackMode(), connected.queueRepeatMode()),
                    )
                } else {
                    val existingIndex = connected.indexOfTrack(trackId)
                    if (existingIndex != null) {
                        val destination = if (existingIndex < currentIndex) currentIndex else currentIndex + 1
                        connected.moveMediaItem(
                            existingIndex,
                            destination.coerceIn(0, connected.mediaItemCount - 1),
                        )
                    } else {
                        connected.addMediaItem(
                            insertionIndex,
                            track.toMediaItem(connected.queuePlaybackMode(), connected.queueRepeatMode()),
                        )
                    }
                }
                updateState(connected)
                queueActionFeedbackBus.emit(QueueActionKind.PLAY_NEXT, track.title)
            }
        }
    }

    override fun addToQueue(trackId: UUID) {
        scope.launch {
            val track = findTrack(trackId) ?: return@launch
            withConnectedController { connected ->
                val active = progressiveQueue.snapshot()
                if (active != null) {
                    syncLogicalCurrentFromPlayer(connected)
                    if (progressiveQueue.append(track)) {
                        // Queue priority changes even when the track did not
                        // previously exist in the playback window. Skipping
                        // Media3 reconciliation based on its *old* index caused
                        // the visible Queue to disagree with what actually played.
                        // This compares and updates only non-playing ranges; the
                        // active MediaItem is not reset or prepared.
                        syncProgressiveWindowInPlace(connected)
                        queueActionFeedbackBus.emit(QueueActionKind.ADD_TO_END, track.title)
                    }
                    return@withConnectedController
                }

                val existingIndex = connected.indexOfTrack(trackId)
                if (existingIndex != null) {
                    if (
                        existingIndex == connected.currentMediaItemIndex ||
                        existingIndex == connected.mediaItemCount - 1
                    ) {
                        return@withConnectedController
                    }
                    connected.moveMediaItem(existingIndex, connected.mediaItemCount - 1)
                } else {
                    connected.addMediaItem(
                        track.toMediaItem(connected.queuePlaybackMode(), connected.queueRepeatMode()),
                    )
                }
                updateState(connected)
                queueActionFeedbackBus.emit(QueueActionKind.ADD_TO_END, track.title)
            }
        }
    }

    override fun playNextGroup(
        trackIds: List<UUID>, kind: dev.behradhz.meowzix.domain.playback.QueueGroupKind, title: String,
    ) = queueGroup(trackIds, kind, title, true)

    override fun addGroupToQueue(
        trackIds: List<UUID>, kind: dev.behradhz.meowzix.domain.playback.QueueGroupKind, title: String,
    ) = queueGroup(trackIds, kind, title, false)

    private fun queueGroup(
        trackIds: List<UUID>,
        kind: dev.behradhz.meowzix.domain.playback.QueueGroupKind,
        title: String,
        next: Boolean,
    ) {
        scope.launch {
            val ids = trackIds.distinct()
            val available = runCatching { catalog.availableTracks(ids) }.getOrDefault(emptyList())
            val byId = available.associateBy { it.id }
            val members = ids.mapNotNull(byId::get)
            if (members.isEmpty()) {
                showError("No playable tracks in this collection")
                return@launch
            }
            withConnectedController { connected ->
                if (progressiveQueue.snapshot() == null) {
                    progressiveQueue.start(members.take(1), 0, PlaybackMode.ORDERED, RepeatMode.OFF,
                        sourceIds = members.map { it.id })
                    progressiveQueue.insertGroup(members.drop(1), kind, title, false)
                    val plan = progressiveQueue.resetWindow()
                    connected.setMediaItems(
                        requireNotNull(progressiveQueue.snapshot()).mediaItems(),
                        plan.startIndexInWindow, 0,
                    )
                    connected.prepare()
                    connected.play()
                    queueActionFeedbackBus.emit(
                        if (next) QueueActionKind.PLAY_NEXT else QueueActionKind.ADD_TO_END,
                        title,
                    )
                } else {
                    syncLogicalCurrentFromPlayer(connected)
                    if (progressiveQueue.insertGroup(members, kind, title, next) != null) {
                        syncProgressiveWindowInPlace(connected)
                        queueActionFeedbackBus.emit(
                            if (next) QueueActionKind.PLAY_NEXT else QueueActionKind.ADD_TO_END,
                            title,
                        )
                    }
                }
            }
        }
    }

    override fun removeGroup(groupId: UUID) = withController { connected ->
        val title = progressiveQueue.snapshot()?.groups?.get(groupId)?.title
        if (progressiveQueue.removeGroup(groupId)) {
            syncProgressiveWindowInPlace(connected)
            queueActionFeedbackBus.emit(QueueActionKind.REMOVED, title ?: "Group")
        }
    }

    override fun moveGroup(groupId: UUID, toIndex: Int) = withController { connected ->
        if (progressiveQueue.moveGroup(groupId, toIndex)) syncProgressiveWindowInPlace(connected)
    }

    override fun replaceAndPlay(trackIds: List<UUID>, mode: PlaybackMode) {
        replaceAndPlayInternal(trackIds, null, mode)
    }

    override fun replaceAndPlay(trackIds: List<UUID>, startTrackId: UUID, mode: PlaybackMode) {
        replaceAndPlayInternal(trackIds, startTrackId, mode)
    }

    override fun playLibrarySelection(
        trackId: UUID,
        mode: PlaybackMode,
        repeat: RepeatMode,
        fromSearch: Boolean,
        loadOrderedTrackIds: suspend () -> List<UUID>,
    ) {
        scope.launch {
            val first = catalog.playableTrack(trackId)
            if (first == null) showError("The selected track has no available playback source")
            else replaceAndPlayLibraryPrepared(first, mode, repeat, fromSearch, loadOrderedTrackIds)
        }
    }

    /**
     * Commit one playable track to Media3 first; perform full Library discovery,
     * shuffle ranking and bounded queue hydration in a separate, application-owned job.
     * This job survives navigation away from Library.
     */
    fun replaceAndPlayLibraryPrepared(
        first: PlayableTrack,
        mode: PlaybackMode,
        repeat: RepeatMode,
        fromSearch: Boolean,
        loadOrderedTrackIds: suspend () -> List<UUID>,
    ) {
        libraryStartupJob?.cancel()
        libraryStartupJob = scope.launch {
            val permittedMode = if (mode == PlaybackMode.SMART_SHUFFLE &&
                !settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled
            ) PlaybackMode.ORDERED else mode
            var selectedOccurrence: UUID? = null
            withConnectedController { connected ->
                playbackOccurrenceId = UUID.randomUUID()
                userSelectedOccurrence = true
                val plan = progressiveQueue.start(
                    orderedTracks = listOf(first),
                    requestedStartIndex = 0,
                    mode = permittedMode,
                    repeat = repeat,
                    sourceIds = listOf(first.id),
                )
                selectedOccurrence = progressiveQueue.snapshot()?.occurrenceIds?.firstOrNull()
                connected.setMediaItems(
                    requireNotNull(progressiveQueue.snapshot()).mediaItems(),
                    plan.startIndexInWindow,
                    0,
                )
                connected.repeatMode = repeat.toPlayerRepeatMode(progressive = true)
                connected.prepare()
                connected.play()
            }
            val occurrence = selectedOccurrence ?: return@launch
            // Do not join this work to a ViewModel or block the player startup path.
            scope.launch {
                var ids: List<UUID> = emptyList()
                for (attempt in 1..3) {
                    try {
                        ids = withContext(Dispatchers.IO) { loadOrderedTrackIds() }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Log.w("MeowzixQueue", "Library catalog lookup failed (attempt $attempt)", error)
                    }
                    if (ids.isNotEmpty()) break
                    if (attempt < 3) delay(450L)
                }
                val ordered = buildLibraryPlaybackQueue(ids, first.id, permittedMode, fromSearch)
                if (ordered.size > 1) {
                    attachFutureToSingleTrack(first.id, ordered, permittedMode, occurrence)
                }
            }
        }
    }

    fun replaceAndPlayPrepared(
        trackIds: List<UUID>,
        startTrackId: UUID,
        mode: PlaybackMode,
        prepared: PlayableTrack,
    ) {
        require(prepared.id == startTrackId)
        replaceAndPlayInternal(trackIds, startTrackId, mode, prepared)
    }

    private fun replaceAndPlayInternal(
        trackIds: List<UUID>,
        startTrackId: UUID?,
        mode: PlaybackMode,
        prepared: PlayableTrack? = null,
    ) {
        scope.launch {
            val permittedMode = if (mode == PlaybackMode.SMART_SHUFFLE &&
                !settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled
            ) PlaybackMode.ORDERED else mode
            // Every direct Library selection begins a fresh listening session,
            // even when the selected track belongs to the active collection.
            // Next/Previous navigation continues to use the existing committed order.
            // Starting an ordered queue must not resolve every source in a large library.
            // ProgressiveQueue already supports unresolved future IDs, so hydrate only
            // the initial batch before preparing Media3. Keep all IDs for later refills.
            val distinctIds = trackIds.distinct()
            if (distinctIds.isEmpty()) return@launch showError("No playlist tracks are available")
            if (permittedMode == PlaybackMode.ORDERED) {
                if (startTrackId != null && startTrackId !in distinctIds) {
                    return@launch showError("Selected track is no longer available")
                }
                val rotation = startTrackId?.let(distinctIds::indexOf)?.coerceAtLeast(0) ?: 0
                val orderedIds = distinctIds.drop(rotation) + distinctIds.take(rotation)
                val headIds = orderedIds.take(ProgressiveQueue.GENERATED_BATCH_SIZE)
                val materialized = runCatching { catalog.availableTracks(headIds) }
                    .getOrElse { error ->
                        showError(error.message ?: "Unable to load playlist")
                        return@launch
                    }.associateBy(PlayableTrack::id)
                val initial = headIds.mapNotNull { id ->
                    if (prepared?.id == id) prepared else materialized[id]
                }
                if (initial.isEmpty() || (startTrackId != null && initial.first().id != startTrackId)) {
                    return@launch showError("Selected track is no longer available")
                }
                withConnectedController { connected ->
                    playbackOccurrenceId = UUID.randomUUID()
                    userSelectedOccurrence = true
                    val window = progressiveQueue.start(
                        orderedTracks = initial,
                        requestedStartIndex = 0,
                        mode = permittedMode,
                        repeat = RepeatMode.OFF,
                        sourceIds = distinctIds,
                        pendingIds = orderedIds.drop(headIds.size),
                    )
                    connected.setMediaItems(
                        requireNotNull(progressiveQueue.snapshot()).mediaItems(),
                        window.startIndexInWindow,
                        0,
                    )
                    connected.repeatMode = Player.REPEAT_MODE_OFF
                    connected.prepare()
                    connected.play()
                }
                return@launch
            }

            // Start the requested track without waiting for a whole-catalog hydration
            // or a potentially expensive Smart Shuffle recommendation pass.
            if (startTrackId != null && startTrackId !in distinctIds) {
                return@launch showError("Selected track is no longer available")
            }
            val selectedId = startTrackId ?: when (permittedMode) {
                PlaybackMode.PURE_SHUFFLE -> withContext(Dispatchers.Default) {
                    PureShuffleEngine.newCycle(distinctIds).order.first()
                }
                else -> distinctIds.first()
            }
            val first = prepared?.takeIf { it.id == selectedId }
                ?: runCatching { catalog.playableTrack(selectedId) }
                    .getOrElse { error ->
                        showError(error.message ?: "Unable to load the selected track")
                        return@launch
                    }
            if (first == null) return@launch showError("Selected track is no longer available")

            withConnectedController { connected ->
                playbackOccurrenceId = UUID.randomUUID()
                userSelectedOccurrence = true
                val window = progressiveQueue.start(
                    orderedTracks = listOf(first),
                    requestedStartIndex = 0,
                    mode = permittedMode,
                    repeat = RepeatMode.OFF,
                    // A permittedMode switch during async ranking still needs the full candidate pool.
                    sourceIds = distinctIds,
                )
                connected.setMediaItems(
                    requireNotNull(progressiveQueue.snapshot()).mediaItems(),
                    window.startIndexInWindow,
                    0,
                )
                connected.repeatMode = Player.REPEAT_MODE_OFF
                connected.prepare()
                connected.play()
            }
            // This runs in a separate coroutine and must never re-prepare the current item.
            attachFutureToSingleTrack(selectedId, distinctIds, permittedMode)
        }
    }

    /**
     * Nonblocking Library-first playback: fill only the upcoming materialized batch
     * once the full ID order is known. Never re-prepare or replace the current MediaItem.
     */
    override fun attachFutureToSingleTrack(
        expectedTrackId: UUID,
        fullOrderedTrackIds: List<UUID>,
        mode: PlaybackMode,
    ) = attachFutureToSingleTrack(expectedTrackId, fullOrderedTrackIds, mode, null)

    private fun attachFutureToSingleTrack(
        expectedTrackId: UUID,
        fullOrderedTrackIds: List<UUID>,
        mode: PlaybackMode,
        requiredOccurrenceId: UUID?,
    ) {
        scope.launch {
            val allIds = fullOrderedTrackIds.distinct()
            if (expectedTrackId !in allIds) return@launch
            // A mode change while the catalog/ranker is suspended must not strand a
            // one-song queue. Recompute against the latest requested mode if needed.
            repeat(4) {
                val snapshot = progressiveQueue.snapshot() ?: return@launch
                val activeMode = if (requiredOccurrenceId != null) snapshot.playbackMode else mode
                if ((snapshot.sourceTrackIds != listOf(expectedTrackId) &&
                        snapshot.sourceTrackIds != allIds) ||
                    snapshot.playbackMode != activeMode ||
                    snapshot.currentIndex != 0 ||
                    snapshot.tracks.firstOrNull()?.id != expectedTrackId) return@launch
                val expectedOccurrenceId = snapshot.occurrenceIds.first()
                if (requiredOccurrenceId != null && requiredOccurrenceId != expectedOccurrenceId) return@launch

                val remaining = allIds.filterNot { it == expectedTrackId }
                var researchDecision: ResearchDecisionReference? = null
                var explorationTrackIds: Set<UUID> = emptySet()
                var decisionSnapshots: Map<UUID, RecommendationDecisionSnapshot> = emptyMap()
                val (orderedFuture, shuffleSeed) = runCatching {
                    when (activeMode) {
                        PlaybackMode.ORDERED -> remaining to null
                        PlaybackMode.PURE_SHUFFLE -> {
                            // Artist metadata is optional. Failure must never strand the
                            // single playing track without its generated future.
                            val balanced = try {
                                val prefs = settings.playbackPreferenceSettings.first()
                                if (prefs.artistBalancedShuffle) {
                                    val artists = catalog.shuffleArtists(allIds)
                                    withContext(Dispatchers.Default) {
                                        ArtistBalancedShuffleEngine.newCycleStartingWith(
                                            allIds.map { ArtistShuffleItem(it, artists[it]) },
                                            expectedTrackId,
                                            alpha = prefs.artistShuffleAlpha.toDouble(),
                                        )
                                    }
                                } else null
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Throwable) {
                                Log.w("MeowzixQueue", "Artist shuffle unavailable, using Pure Shuffle", error)
                                null
                            }
                            val cycle = balanced ?: withContext(Dispatchers.Default) {
                                PureShuffleEngine.newCycleStartingWith(allIds, expectedTrackId)
                            }
                            cycle.order.filterNot { it == expectedTrackId } to cycle.seed
                        }
                        PlaybackMode.SMART_SHUFFLE -> {
                            // Ranking is bounded, so it cannot delay playback or queue forever.
                            val recommendation = try {
                                withTimeoutOrNull(2_000L) {
                                    recommendationEngine.generate(
                                        allowedTrackIds = allIds,
                                        currentTrackId = expectedTrackId,
                                        timeBucket = currentTimeBucket(),
                                    )
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Throwable) {
                                Log.w("MeowzixQueue", "Smart ranking unavailable, preserving Library order", error)
                                null
                            }
                            if (recommendation == null) remaining to null else {
                                researchDecision = recommendation.researchDecision
                                explorationTrackIds = recommendation.explorationTrackIds
                                decisionSnapshots = recommendation.decisionSnapshots
                                SmartShuffleFutureOrder.completeLibraryCycle(
                                    remaining, recommendation.trackIds, recommendation.eligibleTrackIds,
                                ) to null
                            }
                        }
                    }
                }.getOrElse { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    return@launch
                }
                val headIds = orderedFuture.take((ProgressiveQueue.GENERATED_BATCH_SIZE - 1).coerceAtLeast(1))
                var loaded: List<PlayableTrack>? = null
                for (attempt in 1..3) {
                    try {
                        loaded = catalog.availableTracks(headIds)
                        break
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Log.w("MeowzixQueue", "Generated queue hydration failed (attempt $attempt)", error)
                        if (attempt < 3) delay(450L)
                    }
                }
                val prepared = loaded?.associateBy(PlayableTrack::id) ?: return@launch
                val initial = headIds.mapNotNull(prepared::get)
                var modeChanged = false
                withConnectedController { connected ->
                    if (connected.currentMediaItem?.mediaId != expectedTrackId.toString()) return@withConnectedController
                    val actualOccurrence = connected.currentMediaItem?.queueOccurrenceId()
                    if (actualOccurrence != null && actualOccurrence != expectedOccurrenceId) return@withConnectedController
                    if (progressiveQueue.snapshot()?.playbackMode != activeMode) {
                        modeChanged = true
                        return@withConnectedController
                    }
                    val accepted = progressiveQueue.attachFutureToSingleTrack(
                        expectedTrackId = expectedTrackId,
                        expectedOccurrenceId = expectedOccurrenceId,
                        future = initial,
                        sourceIds = allIds,
                        pendingIds = orderedFuture.drop(headIds.size),
                        mode = activeMode,
                        seed = shuffleSeed,
                        researchDecision = researchDecision,
                        explorationTrackIds = explorationTrackIds,
                        decisionSnapshots = decisionSnapshots,
                    )
                    if (accepted) {
                        syncProgressiveFutureInPlace(connected)
                        // The first song may have ended while catalog discovery ran.
                        if (connected.playbackState == Player.STATE_ENDED && connected.hasNextMediaItem()) {
                            connected.seekToNextMediaItem()
                            connected.prepare()
                            connected.play()
                        }
                    }
                }
                if (!modeChanged) return@launch
            }
        }
    }

    override fun removeOccurrence(occurrenceId: UUID) = withController { connected ->
        if (progressiveQueue.snapshot() != null) {
            // Read the authoritative, freshly synchronized queue only AFTER the
            // controller is available. The old Compose row index may be stale.
            if (!syncLogicalCurrentFromPlayer(connected)) return@withController
            val current = progressiveQueue.snapshot() ?: return@withController
            val index = current.occurrenceIds.indexOf(occurrenceId)
            if (index < 0) return@withController
            removeResolvedOccurrence(connected, current, index)
        } else {
            // A legacy Media3 timeline does not carry occurrence IDs. Remove only
            // when the canonical media ID identifies exactly ONE MediaItem; two
            // copies of the same track are ambiguous and must not be guessed.
            val matching = (0 until connected.mediaItemCount)
                .filter { connected.getMediaItemAt(it).mediaId == occurrenceId.toString() }
            if (matching.size != 1) return@withController
            removeLegacyAt(connected, matching.single())
        }
    }

    override fun removeAt(index: Int) = withController { connected ->
        if (progressiveQueue.snapshot() != null) {
            if (!syncLogicalCurrentFromPlayer(connected)) return@withController
            val current = progressiveQueue.snapshot() ?: return@withController
            if (index !in current.tracks.indices) return@withController
            removeResolvedOccurrence(connected, current, index)
        } else if (index in 0 until connected.mediaItemCount) {
            removeLegacyAt(connected, index)
        }
    }

    private fun removeResolvedOccurrence(
        connected: MediaController,
        current: ProgressiveQueueSnapshot,
        index: Int,
    ) {
        val removal = planQueueRemoval(current, index) ?: return
        val removedTitle = current.tracks[index].title
        if (!progressiveQueue.removeOccurrence(current.occurrenceIds[index])) return

        if (removal == QueueRemovalPlan.Current) {
            if (progressiveQueue.snapshot() == null) {
                connected.clearMediaItems()
                updateState(connected)
            } else {
                // Removing the active occurrence is the sole case that changes
                // the playing MediaItem.
                rebuildProgressiveWindow(connected, preservePosition = false)
            }
        } else {
            // Never remove by a captured Media3 index. Window trimming, track
            // changes, and duplicate media IDs can make that index refer to a
            // different occurrence. Reconcile only non-current ranges using the
            // fresh authoritative queue; keep the playing song untouched.
            syncProgressiveWindowInPlace(connected)
        }
        queueActionFeedbackBus.emit(QueueActionKind.REMOVED, removedTitle)
    }

    private fun removeLegacyAt(connected: MediaController, index: Int) {
        val removedTitle = connected.getMediaItemAt(index).mediaMetadata.title?.toString()
            ?: "Track"
        connected.removeMediaItem(index)
        updateState(connected)
        queueActionFeedbackBus.emit(QueueActionKind.REMOVED, removedTitle)
    }

    override fun move(fromIndex: Int, toIndex: Int) =
        moveInternal(fromIndex, toIndex, null)

    override fun move(fromIndex: Int, toIndex: Int, destinationOrigin: QueueItemOrigin) =
        moveInternal(fromIndex, toIndex, destinationOrigin)

    private fun moveInternal(
        fromIndex: Int,
        toIndex: Int,
        destinationOrigin: QueueItemOrigin?,
    ) {
        withController { connected ->
            if (progressiveQueue.snapshot() != null) {
                syncLogicalCurrentFromPlayer(connected)
                if (progressiveQueue.move(fromIndex, toIndex, destinationOrigin)) {
                    syncProgressiveWindowInPlace(connected)
                }
            } else if (fromIndex in 0 until connected.mediaItemCount &&
                toIndex in 0 until connected.mediaItemCount && fromIndex != toIndex) {
                connected.moveMediaItem(fromIndex, toIndex)
            }
        }
    }

    override fun clear() = withController { connected ->
        val playerCurrentIndex = connected.currentMediaItemIndex
        val hasCurrentItem = connected.currentMediaItem != null &&
            playerCurrentIndex in 0 until connected.mediaItemCount
        if (!hasCurrentItem) {
            progressiveQueue.clear()
            connected.clearMediaItems()
            return@withController
        }

        val hasLogicalQueue = progressiveQueue.snapshot() != null
        if (hasLogicalQueue) {
            syncLogicalCurrentFromPlayer(connected)
            val snapshot = progressiveQueue.snapshot() ?: return@withController
            val explicitIndices = (snapshot.currentIndex + 1 until snapshot.tracks.size)
                .filter(progressiveQueue::isFixedOccurrence)
            if (explicitIndices.isNotEmpty()) {
                explicitIndices.asReversed().forEach(progressiveQueue::removeAt)
                // Clearing fixed Queue never wipes the independent generated Next list.
                syncProgressiveWindowInPlace(connected)
                queueActionFeedbackBus.emit(QueueActionKind.CLEARED, "")
            }
            return@withController
        }

        if (playerCurrentIndex + 1 < connected.mediaItemCount) {
            connected.removeMediaItems(playerCurrentIndex + 1, connected.mediaItemCount)
        }
        if (playerCurrentIndex > 0) {
            connected.removeMediaItems(0, playerCurrentIndex)
        }
        connected.repeatMode = Player.REPEAT_MODE_OFF
        updateState(connected)
    }

    override fun setPlaybackMode(mode: PlaybackMode) {
        // Latest request wins, including while artist lookup or Smart ranking is suspended.
        modeChangeJob?.cancel()
        modeChangeJob = scope.launch {
            if (mode == PlaybackMode.SMART_SHUFFLE &&
                !settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled) return@launch
            val connected = runCatching { controller ?: controllerFuture.await().also { controller = it } }
                .getOrElse { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    showError(error.message ?: "Playback is unavailable")
                    return@launch
                }
            if (progressiveQueue.snapshot() == null) {
                setLegacyPlaybackMode(connected, mode)
                return@launch
            }
            syncLogicalCurrentFromPlayer(connected)
            val active = progressiveQueue.snapshot() ?: return@launch
            if (active.tracks.isEmpty() || active.playbackMode == mode) return@launch
            val currentTrack = active.tracks[active.currentIndex]
            val expectedOccurrence = active.occurrenceIds[active.currentIndex]
            // Input order is the original Playlist / Library sort order, even after
            // a shuffle. Never query the entire Library to reconstruct ORDERED.
            val sourceIds = active.sourceTrackIds.ifEmpty { active.tracks.map(PlayableTrack::id) }
            val futureIds = ModeSwitchCandidates.eligible(active, sourceIds)

            // Change UI policy immediately; computing a new Next must not interrupt audio.
            progressiveQueue.updatePlaybackMode(mode)
            updateState(connected)

            var researchDecision: ResearchDecisionReference? = null
            var explorationTrackIds: Set<UUID> = emptySet()
            var decisionSnapshots: Map<UUID, RecommendationDecisionSnapshot> = emptyMap()
            val (orderedIds, seed) = try {
                when (mode) {
                    PlaybackMode.ORDERED -> {
                        // Continue from the selected song in the source collection, wrapping
                        // around only to eligible unplayed tracks.
                        ModeSwitchCandidates.orderedAfterCurrent(
                            sourceIds, currentTrack.id, futureIds,
                        ) to null
                    }
                    PlaybackMode.PURE_SHUFFLE -> {
                        val prefs = settings.playbackPreferenceSettings.first()
                        val cycle = if (prefs.artistBalancedShuffle) {
                            val artists = catalog.shuffleArtists(futureIds)
                            val recent = (listOf(currentTrack.id) +
                                settings.recentShuffleTrackIds.first()).distinct()
                            withContext(Dispatchers.Default) {
                                ArtistBalancedShuffleEngine.newCycle(
                                    futureIds.map { ArtistShuffleItem(it, artists[it]) },
                                    recent,
                                    alpha = prefs.artistShuffleAlpha.toDouble(),
                                )
                            }
                        } else withContext(Dispatchers.Default) {
                            PureShuffleEngine.newCycle(futureIds, currentTrack.id)
                        }
                        cycle.order to cycle.seed
                    }
                    PlaybackMode.SMART_SHUFFLE -> {
                        val smart = recommendationEngine.generate(
                            allowedTrackIds = futureIds,
                            currentTrackId = currentTrack.id,
                            timeBucket = currentTimeBucket(),
                        )
                        researchDecision = smart.researchDecision
                        explorationTrackIds = smart.explorationTrackIds
                        decisionSnapshots = smart.decisionSnapshots
                        SmartShuffleFutureOrder.order(
                            futureIds, smart.trackIds, smart.eligibleTrackIds,
                        ) to null
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Recommendation failure must not leave a one-item queue or pause playback.
                researchDecision = null
                explorationTrackIds = emptySet()
                decisionSnapshots = emptyMap()
                futureIds to null
            }

            val headIds = orderedIds.take(ProgressiveQueue.GENERATED_BATCH_SIZE)
            val resolved = try {
                catalog.availableTracks(headIds)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            coroutineContext.ensureActive()
            // A skip, replacement session or another mode change invalidates this result.
            if (connected.currentMediaItem?.mediaId != currentTrack.id.toString()) return@launch
            val mediaOccurrence = connected.currentMediaItem?.queueOccurrenceId()
            if (mediaOccurrence != null && mediaOccurrence != expectedOccurrence) return@launch
            if (progressiveQueue.commitModeSwitch(
                    expectedCurrentOccurrenceId = expectedOccurrence,
                    mode = mode,
                    sourceIds = sourceIds,
                    future = resolved,
                    pendingIds = orderedIds.drop(headIds.size),
                    seed = seed,
                    researchDecision = researchDecision,
                    explorationTrackIds = explorationTrackIds,
                    decisionSnapshots = decisionSnapshots,
                )
            ) {
                syncProgressiveFutureInPlace(connected)
            }
        }
    }

    /** Settings affect only newly generated queues; existing manual Queue entries are untouched. */
    private suspend fun makeShuffleCycle(
        tracks: List<PlayableTrack>,
        selectedTrackId: UUID? = null,
        previousTrackId: UUID? = null,
    ): ShuffleCycle<UUID> {
        val prefs = settings.playbackPreferenceSettings.first()
        val recent = if (prefs.artistBalancedShuffle)
            (listOfNotNull(previousTrackId) + settings.recentShuffleTrackIds.first()).distinct()
        else emptyList()
        return withContext(Dispatchers.Default) {
            if (prefs.artistBalancedShuffle) {
                val items = tracks.map { ArtistShuffleItem(it.id, it.artist) }
                if (selectedTrackId == null) ArtistBalancedShuffleEngine.newCycle(
                    items, recent, alpha = prefs.artistShuffleAlpha.toDouble(),
                ) else ArtistBalancedShuffleEngine.newCycleStartingWith(
                    items, selectedTrackId, recent, alpha = prefs.artistShuffleAlpha.toDouble(),
                )
            } else {
                val ids = tracks.map { it.id }
                if (selectedTrackId == null) PureShuffleEngine.newCycle(ids, previousTrackId)
                else PureShuffleEngine.newCycleStartingWith(ids, selectedTrackId)
            }
        }
    }

    override fun setRepeatMode(mode: RepeatMode) = withController { connected ->
        val progressive = progressiveQueue.snapshot() != null
        progressiveQueue.updateRepeatMode(mode)
        val playbackMode = progressiveQueue.snapshot()?.playbackMode ?: connected.queuePlaybackMode()
        connected.repeatMode = mode.toPlayerRepeatMode(progressive = progressive)
        if (progressive) {
            // The logical queue is authoritative in progressive mode. Replacing the currently
            // playing MediaItem just to update metadata can force ExoPlayer to rebuffer briefly.
            updateState(connected)
        } else {
            updateQueuePolicyMetadata(connected, playbackMode, mode)
        }
    }

    override fun resume() = withController { connected ->
        if (connected.playbackState == Player.STATE_IDLE) connected.prepare()
        connected.play()
    }

    override fun pause() = withController(MediaController::pause)

    override fun togglePlayPause() = withController { connected ->
        if (connected.isPlaying) connected.pause() else {
            if (connected.playbackState == Player.STATE_IDLE) connected.prepare()
            connected.play()
        }
    }

    override fun setPlaybackSpeed(speed: Float) = withController { connected ->
        if (speed.isFinite() && Player.COMMAND_SET_SPEED_AND_PITCH in connected.availableCommands) {
            connected.setPlaybackSpeed(speed.coerceIn(0.5f, 5f))
            updateState(connected)
        }
    }

    override fun seekTo(positionMs: Long) = withController { connected ->
        val upperBound = connected.duration.takeIf { it != C.TIME_UNSET && it >= 0 } ?: Long.MAX_VALUE
        connected.seekTo(positionMs.coerceIn(0, upperBound))
    }

    override fun skipToPrevious() = withController { connected ->
        if (connected.hasPreviousMediaItem()) {
            connected.seekToPrevious()
            if (connected.playbackState == Player.STATE_IDLE) connected.prepare()
            connected.play()
        }
    }

    override fun skipToNext() = withController { connected ->
        if (connected.hasNextMediaItem()) {
            connected.seekToNext()
            if (connected.playbackState == Player.STATE_IDLE) connected.prepare()
            connected.play()
        }
    }

    private fun withController(action: (MediaController) -> Unit) {
        scope.launch {
            runCatching { controller ?: controllerFuture.await().also { controller = it } }
                .onSuccess(action)
                .onFailure { error -> showError(error.message ?: "Playback is unavailable") }
        }
    }

    private suspend fun withConnectedController(action: (MediaController) -> Unit) {
        val connected = runCatching { controller ?: controllerFuture.await().also { controller = it } }
            .getOrElse { error ->
                showError(error.message ?: "Playback is unavailable")
                return
            }
        action(connected)
    }

    private fun MediaItem.queueIdentity(): String =
        queueOccurrenceId()?.toString() ?: mediaId

    private fun syncLogicalCurrentFromPlayer(player: Player): Boolean {
        if (progressiveQueue.snapshot() == null) return false
        val mediaItem = player.currentMediaItem
        val mediaId = mediaItem?.mediaId
        val expectedOccurrence = mediaItem?.queueOccurrenceId()
        if (expectedOccurrence != null) {
            val snapshot = progressiveQueue.snapshot() ?: return false
            val position = snapshot.materializedStartIndex + player.currentMediaItemIndex
            if (snapshot.occurrenceIds.getOrNull(position) != expectedOccurrence) return false
        }
        if (progressiveQueue.updateCurrentFromWindowIndex(player.currentMediaItemIndex, mediaId)) {
            return true
        }
        // An ID-only fallback cannot distinguish multiple occurrences of the same song.
        // Preserve the logical index rather than attaching the player to the wrong occurrence.
        val occurrences = progressiveQueue.snapshot()?.tracks?.count { it.id.toString() == mediaId } ?: 0
        return occurrences == 1 && progressiveQueue.updateCurrent(mediaId)
    }

    /**
     * Applies a progressive mode change without replacing the active MediaItem. Keeping the current
     * item attached to ExoPlayer avoids a prepare/buffer cycle and therefore keeps audio continuous.
     */
    private fun syncProgressiveFutureInPlace(connected: MediaController) {
        val snapshot = progressiveQueue.snapshot() ?: return
        val playerCurrentIndex = connected.currentMediaItemIndex
        if (playerCurrentIndex !in 0 until connected.mediaItemCount) return

        val logicalFutureStart = snapshot.currentIndex + 1
        val logicalFutureEnd = snapshot.materializedEndExclusive
            .coerceIn(logicalFutureStart, snapshot.tracks.size)
        val desiredFuture = snapshot.tracks
            .subList(logicalFutureStart, logicalFutureEnd)
            .mapIndexed { offset, track ->
                track.toMediaItem(
                    snapshot.playbackMode,
                    snapshot.repeatMode,
                    snapshot.occurrenceIds[logicalFutureStart + offset],
                )
            }
        val playerFutureStart = playerCurrentIndex + 1

        if (playerFutureStart < connected.mediaItemCount) {
            connected.removeMediaItems(playerFutureStart, connected.mediaItemCount)
        }
        if (desiredFuture.isNotEmpty()) {
            connected.addMediaItems(desiredFuture)
        }
        connected.repeatMode = snapshot.repeatMode.toPlayerRepeatMode(progressive = true)
        updateState(connected)
    }

    /**
     * Reconcile a bounded logical queue without EVER moving/replacing the playing occurrence.
     * Matching future media IDs by canonical track is unsafe when an explicit Queue occurrence
     * and an automatic Next occurrence both refer to the same song. Replacing only the
     * disjoint history/future ranges also prevents Media3 from emitting a spurious track skip.
     */
    private fun syncProgressiveWindowInPlace(connected: MediaController) {
        val plan = progressiveQueue.resetWindow()
        val snapshot = progressiveQueue.snapshot() ?: return
        val currentPlayerIndex = connected.currentMediaItemIndex
        val currentTrack = plan.tracks.getOrNull(plan.startIndexInWindow) ?: return
        val currentOccurrence = connected.currentMediaItem?.queueOccurrenceId()
        if (currentPlayerIndex !in 0 until connected.mediaItemCount ||
            connected.currentMediaItem?.mediaId != currentTrack.id.toString() ||
            (currentOccurrence != null &&
                currentOccurrence != snapshot.occurrenceIds[snapshot.currentIndex])
        ) {
            // A delayed controller timeline callback can transiently disagree with the
            // logical window. Never reconcile by touching the active MediaItem.
            return
        }
        val desiredHistory = snapshot.mediaItems(
            snapshot.materializedStartIndex, snapshot.currentIndex,
        )
        val actualHistory = (0 until currentPlayerIndex)
            .map { connected.getMediaItemAt(it).queueIdentity() }
        if (actualHistory != desiredHistory.map { it.queueIdentity() }) {
            connected.replaceMediaItems(0, currentPlayerIndex, desiredHistory)
        }
        val playerIndexAfterHistory = connected.currentMediaItemIndex
        val desiredFuture = snapshot.mediaItems(
            snapshot.currentIndex + 1, snapshot.materializedEndExclusive,
        )
        val actualFuture = (playerIndexAfterHistory + 1 until connected.mediaItemCount)
            .map { connected.getMediaItemAt(it).queueIdentity() }
        if (actualFuture != desiredFuture.map { it.queueIdentity() }) {
            connected.replaceMediaItems(
                playerIndexAfterHistory + 1, connected.mediaItemCount, desiredFuture,
            )
        }
        connected.repeatMode = snapshot.repeatMode.toPlayerRepeatMode(progressive = true)
        updateState(connected)
    }

    private fun rebuildProgressiveWindow(
        connected: MediaController,
        preservePosition: Boolean = true,
    ) {
        // The logical queue has already selected the successor of the removed occurrence.
        // Resolving by mediaId here is unsafe when the same track appears more than once.
        val snapshot = progressiveQueue.snapshot() ?: return
        val positionMs = if (preservePosition) connected.currentPosition.coerceAtLeast(0) else 0L
        val shouldPlay = connected.playWhenReady
        val plan = progressiveQueue.resetWindow()
        connected.repeatMode = snapshot.repeatMode.toPlayerRepeatMode(progressive = true)
        connected.setMediaItems(
            snapshot.mediaItems(),
            plan.startIndexInWindow,
            positionMs,
        )
        connected.prepare()
        if (shouldPlay) connected.play()
    }

    private suspend fun setLegacyPlaybackMode(connected: MediaController, mode: PlaybackMode) {
        if (connected.mediaItemCount == 0) return
        val repeatMode = connected.queueRepeatMode()
        val currentIndex = connected.currentMediaItemIndex.coerceAtLeast(0)
        val currentId = connected.currentMediaItem?.mediaId
        val existingIds = (0 until connected.mediaItemCount).map { connected.getMediaItemAt(it).mediaId }
        val futureIds = existingIds.drop(currentIndex + 1)
        val desiredFutureIds = when (mode) {
            // Legacy timelines do not retain a separate source context. Preserve their
            // existing order rather than loading the entire Library and changing scope.
            PlaybackMode.ORDERED -> futureIds
            PlaybackMode.PURE_SHUFFLE -> {
                val prefs = settings.playbackPreferenceSettings.first()
                if (prefs.artistBalancedShuffle) {
                    val uuids = futureIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
                    val artists = catalog.shuffleArtists(uuids)
                    withContext(Dispatchers.Default) {
                        ArtistBalancedShuffleEngine.newCycle(
                            futureIds.mapIndexed { index, id ->
                                ArtistShuffleItem(index, runCatching { UUID.fromString(id) }.getOrNull()?.let(artists::get))
                            },
                            alpha = prefs.artistShuffleAlpha.toDouble(),
                        ).order.map(futureIds::get)
                    }
                } else withContext(Dispatchers.Default) {
                    PureShuffleEngine.newCycle(futureIds.indices.toList()).order.map(futureIds::get)
                }
            }
            PlaybackMode.SMART_SHUFFLE -> {
                val allowed = futureIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
                val smart = recommendationEngine.generate(
                    allowedTrackIds = allowed.distinct(),
                    currentTrackId = currentId?.let { runCatching { UUID.fromString(it) }.getOrNull() },
                    timeBucket = currentTimeBucket(),
                )
                val rank = smart.trackIds.distinct().withIndex().associate { it.value.toString() to it.index }
                futureIds.withIndex()
                    .sortedWith(compareBy({ rank[it.value] ?: Int.MAX_VALUE }, { it.index }))
                    .map { it.value }
            }
        }
        coroutineContext.ensureActive()
        if (connected.currentMediaItemIndex != currentIndex ||
            connected.currentMediaItem?.mediaId != currentId ||
            connected.mediaItemCount != existingIds.size ||
            (0 until connected.mediaItemCount).any { connected.getMediaItemAt(it).mediaId != existingIds[it] }
        ) return
        desiredFutureIds.forEachIndexed { offset, mediaId ->
            val destination = currentIndex + 1 + offset
            val sourceIndex = (destination until connected.mediaItemCount)
                .firstOrNull { connected.getMediaItemAt(it).mediaId == mediaId }
                ?: return@forEachIndexed
            if (sourceIndex != destination) connected.moveMediaItem(sourceIndex, destination)
        }
        updateQueuePolicyMetadata(connected, mode, repeatMode)
    }

    private fun updateState(player: Player?, errorMessage: String? = player?.playerError?.let(::userFacingPlaybackError)) {
        if (player == null) return
        val mediaItem = player.currentMediaItem
        val trackId = mediaItem?.mediaId?.let { mediaId ->
            runCatching { UUID.fromString(mediaId) }.getOrNull()
        }
        syncLogicalCurrentFromPlayer(player)
        val logical = progressiveQueue.snapshot()
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it >= 0 }
            ?: mediaItem?.mediaMetadata?.durationMs?.coerceAtLeast(0)
            ?: 0L
        val playbackMode = logical?.playbackMode ?: player.queuePlaybackMode()
        val repeatMode = logical?.repeatMode ?: player.queueRepeatMode()
        // Track actual Shuffle starts, never pre-generated selections or position updates.
        if (player.isPlaying && trackId != null &&
            (playbackMode == PlaybackMode.PURE_SHUFFLE || playbackMode == PlaybackMode.SMART_SHUFFLE) &&
            lastRecordedExposureOccurrence != playbackOccurrenceId
        ) {
            lastRecordedExposureOccurrence = playbackOccurrenceId
            scope.launch {
                if (settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled)
                    settings.recordShuffleExposure(trackId)
            }
        }
        _state.value = PlaybackState(
            status = when {
                errorMessage != null -> PlaybackStatus.ERROR
                mediaItem == null -> PlaybackStatus.IDLE
                player.playbackState == Player.STATE_BUFFERING -> PlaybackStatus.BUFFERING
                player.playbackState == Player.STATE_IDLE -> PlaybackStatus.PREPARING
                player.isPlaying -> PlaybackStatus.PLAYING
                else -> PlaybackStatus.PAUSED
            },
            currentTrack = trackId?.let { id ->
                NowPlayingTrack(
                    id = id,
                    title = mediaItem.mediaMetadata.title?.toString().orEmpty().ifBlank { "Unknown Track" },
                    artist = mediaItem.mediaMetadata.artist?.toString(),
                    artworkRef = mediaItem.mediaMetadata.artworkUri?.toString(),
                )
            },
            queueIndex = logical?.currentIndex ?: player.currentMediaItemIndex,
            queueSize = logical?.tracks?.size ?: player.mediaItemCount,
            positionMs = player.currentPosition.coerceAtLeast(0),
            playbackSpeed = player.playbackParameters.speed,
            durationMs = duration,
            playbackMode = playbackMode,
            repeatMode = repeatMode,
            canSkipPrevious = logical?.let { it.currentIndex > 0 } ?: player.hasPreviousMediaItem(),
            canSkipNext = logical?.let { it.currentIndex < it.tracks.lastIndex } ?: player.hasNextMediaItem(),
            errorMessage = errorMessage,
            playbackOccurrenceId = playbackOccurrenceId,
            queueOccurrenceId = mediaItem?.queueOccurrenceId(),
            researchOccurrence = if (trackId != null && playbackMode == PlaybackMode.SMART_SHUFFLE &&
                logical != null && mediaItem?.queueOccurrenceId() == logical.occurrenceIds.getOrNull(logical.currentIndex))
                progressiveQueue.researchOccurrence(mediaItem?.queueOccurrenceId(), trackId) else null,
            seekRevision = seekRevision,
            userSelectedOccurrence = userSelectedOccurrence,
            userInterruptedPrevious = userInterruptedPrevious,
        )

        if (logical != null) {
            // ProgressiveQueue caches its immutable snapshot until queue structure/policy/current
            // index changes. Position/buffer ticks therefore keep the same reference and must not
            // remap a 10k logical queue into QueueItems twice per second.
            if (logical !== lastPublishedLogicalQueue) {
                _queueState.value = QueueState(
                    items = logical.tracks.mapIndexed { index, track ->
                        track.toQueueItem().copy(
                            occurrenceId = logical.occurrenceIds[index],
                            origin = logical.origins[index],
                            groupId = logical.groupIds[index],
                            selectedForExploration = logical.occurrenceIds[index] in logical.explorationOccurrences,
                        )
                    },
                    groups = logical.groups,
                    currentIndex = logical.currentIndex,
                    playbackMode = logical.playbackMode,
                    repeatMode = logical.repeatMode,
                )
                lastPublishedLogicalQueue = logical
                // QueueRoute and the widget must consume the same revision, including
                // manual/Next changes beyond Media3's short physical timeline.
                dev.behradhz.meowzix.widget.PlaybackWidgetProvider.requestAppearanceRefresh(appContext)
            }
        } else {
            lastPublishedLogicalQueue = null
            _queueState.value = QueueState(
                items = (0 until player.mediaItemCount).mapNotNull { index ->
                    val item = player.getMediaItemAt(index)
                    runCatching { UUID.fromString(item.mediaId) }.getOrNull()?.let { id ->
                        QueueItem(
                            id = id,
                            title = item.mediaMetadata.title?.toString().orEmpty().ifBlank { "Unknown Track" },
                            artist = item.mediaMetadata.artist?.toString(),
                            artworkRef = item.mediaMetadata.artworkUri?.toString(),
                        )
                    }
                },
                currentIndex = player.currentMediaItemIndex,
                playbackMode = playbackMode,
                repeatMode = repeatMode,
            )
        }
    }

    private suspend fun findTrack(trackId: UUID) = runCatching { catalog.playableTrack(trackId) }
        .onFailure { error -> showError(error.message ?: "Unable to load the track") }
        .getOrNull()
        .also { if (it == null) showError("This track is no longer available") }

    private fun showError(message: String) {
        _state.value = _state.value.copy(status = PlaybackStatus.ERROR, errorMessage = message)
    }

    private companion object {
        const val POSITION_UPDATE_INTERVAL_MS = 500L
    }
}

private fun PlayableTrack.toQueueItem() = QueueItem(
    id = id,
    title = title,
    artist = artist,
    artworkRef = artworkRef,
)

private fun Player.queuePlaybackMode(): PlaybackMode =
    if (mediaItemCount == 0) PlaybackMode.ORDERED else getMediaItemAt(0).playbackMode()

private fun Player.queueRepeatMode(): RepeatMode =
    if (mediaItemCount == 0) RepeatMode.OFF else getMediaItemAt(0).repeatMode()

private fun Player.indexOfTrack(trackId: UUID): Int? =
    (0 until mediaItemCount)
        .firstOrNull { index -> getMediaItemAt(index).mediaId == trackId.toString() }

private fun Player.containsTrack(trackId: UUID): Boolean = indexOfTrack(trackId) != null

private fun updateQueuePolicyMetadata(player: MediaController, playbackMode: PlaybackMode, repeatMode: RepeatMode) {
    for (index in 0 until player.mediaItemCount) {
        val current = player.getMediaItemAt(index)
        player.replaceMediaItem(index, current.withQueuePolicy(playbackMode, repeatMode))
    }
}


private fun currentTimeBucket() = ListeningEventSemantics.timeContext(Instant.now(), ZoneId.systemDefault()).bucket
