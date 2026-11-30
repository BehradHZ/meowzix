package dev.behradhz.meowzix.playback

import dev.behradhz.meowzix.data.recommendation.ResearchStudy
import dev.behradhz.meowzix.domain.history.ListeningProgressCounter
import dev.behradhz.meowzix.domain.history.ListeningEventSemantics
import dev.behradhz.meowzix.domain.history.ListeningEventType
import dev.behradhz.meowzix.domain.history.ListeningHistoryRepository
import dev.behradhz.meowzix.domain.history.PlaybackInitiator
import dev.behradhz.meowzix.domain.playback.PlaybackCatalog
import dev.behradhz.meowzix.domain.playback.PlaybackController
import dev.behradhz.meowzix.domain.playback.ForwardTimestampSnapshot
import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.playback.PlaybackState
import dev.behradhz.meowzix.domain.playback.PlaybackStatus
import dev.behradhz.meowzix.domain.playback.QueueRepository
import dev.behradhz.meowzix.domain.playback.QueueItemOrigin
import dev.behradhz.meowzix.domain.playback.QueueGroupKind
import dev.behradhz.meowzix.domain.playback.QueueState
import dev.behradhz.meowzix.domain.playback.RemoteTrackPlaybackResolver
import dev.behradhz.meowzix.domain.playback.RepeatMode
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Singleton
class ResolvingPlaybackController @Inject constructor(
    private val delegate: AndroidPlaybackController,
    private val catalog: PlaybackCatalog,
    private val remoteResolver: RemoteTrackPlaybackResolver,
    private val history: ListeningHistoryRepository,
    private val settingsRepository: SettingsRepository,
    private val sleepTimer: SleepTimerManager,
    private val research: ResearchStudy? = null,
) : PlaybackController, QueueRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var librarySelectionJob: Job? = null
    private val _state = MutableStateFlow(delegate.state.value)
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()
    override val queueState: StateFlow<QueueState> = delegate.queueState

    @Volatile private var resolvingRemote = false
    @Volatile private var activeHistoryId: UUID? = null
    @Volatile private var lastHistoryInstanceId: UUID? = null
    @Volatile private var historyTrackId: UUID? = null
    @Volatile private var lastPlaybackState = PlaybackState()
    @Volatile private var nextInitiator: PlaybackInitiator? = null
    @Volatile private var intentionalSkip = false
    private var listenedMs = 0L
    @Volatile private var seekPending = false

    init {
        scope.launch {
            delegate.state.collect { playback ->
                recordHistoryTransition(playback)
                if (!resolvingRemote) _state.value = playback
            }
        }
        scope.launch {
            sleepTimer.terminations.collect { termination ->
                val playbackId = activeHistoryId ?: return@collect
                historySafely {
                    history.finalizePlayback(
                        playbackId,
                        listenedMs,
                        termination.durationMs.takeIf { it > 0L } ?: lastPlaybackState.durationMs,
                        false,
                    )
                }
                activeHistoryId = null
                lastHistoryInstanceId = null
                listenedMs = 0L
                intentionalSkip = false
            }
        }
        scope.launch {
            delegate.queueState
                .map { queue -> queue.items.getOrNull(queue.currentIndex + 1)?.id }
                .distinctUntilChanged()
                .collect { nextTrackId ->
                    remoteResolver.cancelPrefetch()
                    if (nextTrackId != null && !isLocal(nextTrackId)) {
                        remoteResolver.prefetch(nextTrackId)
                    }
                }
        }
        scope.launch {
            delegate.state
                .map { it.currentTrack?.id }
                .distinctUntilChanged()
                .collect { currentTrackId ->
                    if (currentTrackId != null && !isLocal(currentTrackId)) {
                        runCatching { remoteResolver.prepareForPlayback(currentTrackId) }
                    }
                }
        }
    }

    override fun forwardTimestampPosition(snapshot: ForwardTimestampSnapshot, trackId: UUID): Long? =
        delegate.forwardTimestampPosition(snapshot, trackId)

    override fun playTrack(trackId: UUID) {
        neutralizeTimerFadeForManualPlayback()
        nextInitiator = PlaybackInitiator.USER
        intentionalSkip = historyTrackId != null
        resolveAndPlayNow(trackId)
    }

    override fun playNow(trackId: UUID) {
        neutralizeTimerFadeForManualPlayback()
        nextInitiator = PlaybackInitiator.USER
        intentionalSkip = historyTrackId != null
        resolveAndPlayNow(trackId)
    }

    override fun playAt(index: Int) {
        neutralizeTimerFadeForManualPlayback()
        val selected = queueState.value.items.getOrNull(index) ?: return
        nextInitiator = PlaybackInitiator.USER
        intentionalSkip = historyTrackId != null
        scope.launch {
            if (resolvingRemote) return@launch
            resolvingRemote = true
            _state.value = delegate.state.value.copy(
                status = PlaybackStatus.DOWNLOADING,
                errorMessage = null,
            )
            try {
                // A track downloaded after this queue was built may still have
                // a stale TDLib URI in its original MediaItem. Resolve the
                // current source whether it is local or remote.
                val prepared = if (isLocal(selected.id)) {
                    catalog.playableTrack(selected.id)
                } else {
                    remoteResolver.prepareForPlayback(selected.id)
                }
                if (prepared == null) {
                    _state.value = delegate.state.value.copy(
                        status = PlaybackStatus.ERROR,
                        errorMessage = "This track has no available playback source.",
                    )
                    clearPendingSelection()
                } else {
                    delegate.playPreparedOccurrence(selected.occurrenceId, prepared)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                clearPendingSelection()
                _state.value = delegate.state.value.copy(
                    status = PlaybackStatus.ERROR,
                    errorMessage = error.message?.takeIf(String::isNotBlank)
                        ?: "Unable to prepare this track for playback.",
                )
            } finally {
                resolvingRemote = false
            }
        }
    }

    override fun playNext(trackId: UUID) {
        delegate.playNext(trackId)
        scope.launch { historySafely { history.recordQueueRequest(trackId, queueState.value.playbackMode, true) } }
    }

    override fun addToQueue(trackId: UUID) {
        delegate.addToQueue(trackId)
        scope.launch { historySafely { history.recordQueueRequest(trackId, queueState.value.playbackMode, false) } }
    }

    override fun playNextGroup(trackIds: List<UUID>, kind: QueueGroupKind, title: String) =
        delegate.playNextGroup(trackIds, kind, title)

    override fun addGroupToQueue(trackIds: List<UUID>, kind: QueueGroupKind, title: String) =
        delegate.addGroupToQueue(trackIds, kind, title)

    override fun removeGroup(groupId: UUID) = delegate.removeGroup(groupId)

    override fun moveGroup(groupId: UUID, toIndex: Int) = delegate.moveGroup(groupId, toIndex)

    override fun replaceAndPlay(trackIds: List<UUID>, mode: PlaybackMode) {
        val start = trackIds.firstOrNull()
        if (start == null) return
        replaceAndPlay(trackIds, start, mode)
    }

    override fun replaceAndPlay(trackIds: List<UUID>, startTrackId: UUID, mode: PlaybackMode) {
        neutralizeTimerFadeForManualPlayback()
        nextInitiator = PlaybackInitiator.USER
        intentionalSkip = historyTrackId != null
        scope.launch {
            resolvingRemote = true
            _state.value = delegate.state.value.copy(status = PlaybackStatus.PREPARING, errorMessage = null)
            runCatching {
                val prepared = if (isLocal(startTrackId)) {
                    catalog.playableTrack(startTrackId)
                } else {
                    remoteResolver.prepareForPlayback(startTrackId)
                } ?: error("The selected track has no available playback source.")
                delegate.replaceAndPlayPrepared(trackIds, startTrackId, mode, prepared)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                clearPendingSelection()
                _state.value = delegate.state.value.copy(
                    status = PlaybackStatus.ERROR,
                    errorMessage = error.message ?: "Unable to prepare queue.",
                )
            }
            resolvingRemote = false
        }
    }

    override fun playLibrarySelection(
        trackId: UUID,
        mode: PlaybackMode,
        repeat: RepeatMode,
        fromSearch: Boolean,
        loadOrderedTrackIds: suspend () -> List<UUID>,
    ) {
        neutralizeTimerFadeForManualPlayback()
        nextInitiator = PlaybackInitiator.USER
        intentionalSkip = historyTrackId != null
        // Resolving a remote song may suspend. A later Library tap wins.
        librarySelectionJob?.cancel()
        librarySelectionJob = scope.launch {
            resolvingRemote = true
            _state.value = delegate.state.value.copy(status = PlaybackStatus.PREPARING, errorMessage = null)
            try {
                val first = if (isLocal(trackId)) catalog.playableTrack(trackId)
                    else remoteResolver.prepareForPlayback(trackId)
                if (first == null) error("The selected track has no available playback source.")
                // The controller owns catalog discovery after starting the selected song;
                // leaving Library cannot cancel the queue continuation.
                delegate.replaceAndPlayLibraryPrepared(first, mode, repeat, fromSearch, loadOrderedTrackIds)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                clearPendingSelection()
                _state.value = delegate.state.value.copy(
                    status = PlaybackStatus.ERROR,
                    errorMessage = error.message ?: "Unable to prepare Library playback.",
                )
            } finally {
                resolvingRemote = false
            }
        }
    }

    override fun attachFutureToSingleTrack(
        expectedTrackId: UUID,
        fullOrderedTrackIds: List<UUID>,
        mode: PlaybackMode,
    ) = delegate.attachFutureToSingleTrack(expectedTrackId, fullOrderedTrackIds, mode)

    override fun removeAt(index: Int) {
        val occurrenceId = queueState.value.items.getOrNull(index)?.occurrenceId ?: return
        removeOccurrence(occurrenceId)
    }

    override fun removeOccurrence(occurrenceId: UUID) {
        val queue = queueState.value
        val index = queue.items.indexOfFirst { it.occurrenceId == occurrenceId }
        if (index < 0) return
        if (index == queue.currentIndex) intentionalSkip = true
        if (index > queue.currentIndex) queue.items[index].id.let { trackId ->
            scope.launch { historySafely { history.recordQueueRemoval(trackId, queue.playbackMode) } }
        }
        delegate.removeOccurrence(occurrenceId)
    }

    override fun move(fromIndex: Int, toIndex: Int) = delegate.move(fromIndex, toIndex)

    override fun move(fromIndex: Int, toIndex: Int, destinationOrigin: QueueItemOrigin) =
        delegate.move(fromIndex, toIndex, destinationOrigin)

    override fun clear() = delegate.clear()

    override fun setPlaybackMode(mode: PlaybackMode) = delegate.setPlaybackMode(mode)

    override fun setRepeatMode(mode: RepeatMode) = delegate.setRepeatMode(mode)

    override fun resume() = delegate.resume()

    override fun pause() = delegate.pause()

    override fun togglePlayPause() = delegate.togglePlayPause()

    override fun seekTo(positionMs: Long) {
        seekPending = true
        if (positionMs == 0L && lastPlaybackState.positionMs > 1_000L) nextInitiator = PlaybackInitiator.USER
        delegate.seekTo(positionMs)
    }

    override fun skipToPrevious() {
        neutralizeTimerFadeForManualPlayback()
        intentionalSkip = true
        delegate.skipToPrevious()
    }

    override fun skipToNext() {
        neutralizeTimerFadeForManualPlayback()
        intentionalSkip = true
        // The next queue item already carries a Media3-playable TDLib URI and is prefetched while
        // the current track is playing. Do not synchronously resolve/download it again here: doing
        // so makes an otherwise ready queue skip wait on the network before Media3 can advance.
        // If a remote track still needs bytes, TdLibStreamingDataSource will consume the prefetched
        // prefix first and continue the download while playback starts.
        delegate.skipToNext()
    }

    private suspend fun recordHistoryTransition(playback: PlaybackState) {
        val newTrackId = playback.currentTrack?.id
        val seekChanged = playback.seekRevision != lastPlaybackState.seekRevision
        if (seekChanged) activeHistoryId?.let { id ->
            historySafely {
                history.recordDirectionalSeek(
                    id, lastPlaybackState.positionMs, playback.positionMs, lastPlaybackState.durationMs,
                )
            }
        }
        val occurrenceChanged = playback.playbackOccurrenceId != null && playback.playbackOccurrenceId != lastPlaybackState.playbackOccurrenceId
        if (!occurrenceChanged && newTrackId != null && newTrackId == historyTrackId) {
            activeHistoryId?.let { id ->
                if (lastPlaybackState.status == PlaybackStatus.PLAYING && playback.status == PlaybackStatus.PAUSED) {
                    historySafely { history.recordPlaybackPause(id) }
                } else if (lastPlaybackState.status == PlaybackStatus.PAUSED && playback.status == PlaybackStatus.PLAYING) {
                    historySafely { history.recordPlaybackResume(id) }
                }
            }
        }
        if (newTrackId != historyTrackId || occurrenceChanged) {
            if (intentionalSkip || nextInitiator == PlaybackInitiator.USER || (occurrenceChanged && (playback.userInterruptedPrevious || playback.userSelectedOccurrence))) {
                lastHistoryInstanceId?.let { id -> historySafely { history.recordQueueOverride(id) } }
            }
            lastHistoryInstanceId = null
            activeHistoryId?.let { playbackId ->
                historySafely {
                    history.finalizePlayback(
                        playbackId,
                        listenedMs,
                        lastPlaybackState.durationMs,
                        intentionalSkip || playback.userInterruptedPrevious,
                    )
                }
            }
            activeHistoryId = null
            listenedMs = 0L
            historyTrackId = newTrackId
            intentionalSkip = false
            if (newTrackId != null && playback.status == PlaybackStatus.PLAYING) {
                val initiator = nextInitiator ?: if (playback.userSelectedOccurrence) PlaybackInitiator.USER else when (playback.playbackMode) {
                    PlaybackMode.PURE_SHUFFLE -> PlaybackInitiator.PURE_SHUFFLE
                    PlaybackMode.SMART_SHUFFLE -> PlaybackInitiator.SMART_SHUFFLE
                    PlaybackMode.ORDERED -> PlaybackInitiator.QUEUE
                }
                activeHistoryId = historySafely {
                    startTrackedPlayback(newTrackId, initiator, playback).also { lastHistoryInstanceId = it }
                }
                nextInitiator = null
            }
        }
        // Preparing/buffering states do not start a listening occurrence.
        if (activeHistoryId == null && newTrackId != null && playback.status == PlaybackStatus.PLAYING &&
            lastPlaybackState.status != PlaybackStatus.PLAYING && listenedMs == 0L) {
            val initiator = nextInitiator ?: if (playback.userSelectedOccurrence) PlaybackInitiator.USER else when (playback.playbackMode) {
                PlaybackMode.PURE_SHUFFLE -> PlaybackInitiator.PURE_SHUFFLE
                PlaybackMode.SMART_SHUFFLE -> PlaybackInitiator.SMART_SHUFFLE
                PlaybackMode.ORDERED -> PlaybackInitiator.QUEUE
            }
            activeHistoryId = historySafely { startTrackedPlayback(newTrackId, initiator, playback).also { lastHistoryInstanceId = it } }
            nextInitiator = null
        }
        if (!occurrenceChanged && newTrackId == lastPlaybackState.currentTrack?.id && lastPlaybackState.status == PlaybackStatus.PLAYING) {
            listenedMs += ListeningProgressCounter.delta(lastPlaybackState, playback, seekPending || seekChanged)
        }
        seekPending = false
        val playbackId = activeHistoryId
        if (
            playbackId != null && playback.durationMs > 0L &&
            ListeningEventSemantics.outcome(
                listenedMs,
                playback.durationMs,
                false,
            ) == ListeningEventType.PLAY_COMPLETED
        ) {
            historySafely {
                history.finalizePlayback(playbackId, listenedMs, playback.durationMs, false)
            }
            activeHistoryId = null
        }
        if (playback.status == PlaybackStatus.ERROR) clearPendingSelection()
        lastPlaybackState = playback
    }

    private suspend fun startTrackedPlayback(trackId: UUID, initiator: PlaybackInitiator, playback: PlaybackState): UUID {
        val id = history.startPlayback(trackId, initiator, playback.playbackMode)
        val attribution = playback.researchOccurrence
        val occurrence = playback.queueOccurrenceId
        if (attribution != null && occurrence != null &&
            initiator == PlaybackInitiator.SMART_SHUFFLE && !playback.userSelectedOccurrence) {
            // Best-effort attribution cannot turn a successfully recorded playback into a failure.
            historySafely { research?.recordExposure(attribution, occurrence, id) }
        }
        return id
    }

    private fun neutralizeTimerFadeForManualPlayback() {
        scope.launch { sleepTimer.neutralizeFadeForManualPlayback() }
    }

    private fun clearPendingSelection() { nextInitiator = null; intentionalSkip = false }

    private suspend fun <T> historySafely(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        null
    }

    private fun resolveAndPlayNow(trackId: UUID) {
        scope.launch {
            if (resolvingRemote) return@launch
            if (isLocal(trackId)) {
                delegate.playNow(trackId)
                return@launch
            }

            resolvingRemote = true
            _state.value = delegate.state.value.copy(
                status = PlaybackStatus.DOWNLOADING,
                errorMessage = null,
            )
            runCatching { remoteResolver.prepareForPlayback(trackId) }
                .onSuccess { prepared ->
                    resolvingRemote = false
                    if (prepared == null) {
                        clearPendingSelection()
                        _state.value = delegate.state.value.copy(
                            status = PlaybackStatus.ERROR,
                            errorMessage = "This Telegram track is no longer available.",
                        )
                    } else {
                        delegate.playPreparedNow(prepared)
                    }
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    clearPendingSelection()
                    resolvingRemote = false
                    _state.value = delegate.state.value.copy(
                        status = PlaybackStatus.ERROR,
                        errorMessage = error.message?.takeIf(String::isNotBlank)
                            ?: "Unable to buffer this Telegram track.",
                    )
                }
        }
    }

    private suspend fun isLocal(trackId: UUID): Boolean = runCatching {
        catalog.isTrackLocallyPlayable(trackId)
    }.getOrDefault(false)
}
