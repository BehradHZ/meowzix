package dev.behradhz.meowzix.playback

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ConnectionResult
import androidx.media3.session.MediaSession.ConnectionResult.AcceptedResultBuilder
import androidx.media3.session.MediaSession.ControllerInfo
import androidx.media3.session.SessionError
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import dagger.hilt.android.AndroidEntryPoint
import dev.behradhz.meowzix.MainActivity
import dev.behradhz.meowzix.LockScreenPlayerActivity
import dev.behradhz.meowzix.LockScreenPlayerPreferences
import dev.behradhz.meowzix.shouldOpenLockScreenPlayer
import dev.behradhz.meowzix.R
import dev.behradhz.meowzix.data.recommendation.AudioFeatureExtractionCoordinator
import dev.behradhz.meowzix.data.downloads.MainDownloadTask
import dev.behradhz.meowzix.data.downloads.ResilientDownloadRepository
import dev.behradhz.meowzix.data.repository.LibraryQueryRepository
import dev.behradhz.meowzix.domain.library.MusicLibraryRepository
import dev.behradhz.meowzix.domain.playback.AudioVisualizerRepository
import dev.behradhz.meowzix.domain.settings.LiveSongCardStyle
import dev.behradhz.meowzix.domain.settings.LiveSongSideAction
import dev.behradhz.meowzix.domain.playback.CrossfadePolicy
import dev.behradhz.meowzix.domain.playback.EqualizerRepository
import dev.behradhz.meowzix.domain.playback.LoudnessNormalizationRepository
import dev.behradhz.meowzix.domain.playback.PlaybackCatalog
import dev.behradhz.meowzix.domain.playback.PlaybackGainCoordinator
import dev.behradhz.meowzix.domain.playback.PlaybackGainState
import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.playback.PlayableTrack
import dev.behradhz.meowzix.domain.playback.ProgressiveQueue
import dev.behradhz.meowzix.domain.playback.QueueActionFeedbackBus
import dev.behradhz.meowzix.domain.playback.QueueActionKind
import dev.behradhz.meowzix.domain.playback.DeletedTelegramSourceEvents
import dev.behradhz.meowzix.domain.playback.mayBeginAnotherCycle
import dev.behradhz.meowzix.domain.playback.PureShuffleEngine
import dev.behradhz.meowzix.domain.playback.RepeatMode
import dev.behradhz.meowzix.domain.playback.RemoteTrackPlaybackResolver
import dev.behradhz.meowzix.domain.playback.SleepTimerMode
import dev.behradhz.meowzix.domain.playback.SleepTimerPolicy
import dev.behradhz.meowzix.domain.playback.SleepTimerTerminationReason
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.feature.telegram.TelegramForwardActivity
import dev.behradhz.meowzix.playback.persistence.PersistedPlaybackSession
import dev.behradhz.meowzix.playback.persistence.withoutConsumedQueueHistory
import dev.behradhz.meowzix.domain.playback.ProgressiveQueueSnapshot
import dev.behradhz.meowzix.playback.persistence.PlaybackStateStore
import dev.behradhz.meowzix.widget.PlaybackWidgetProvider
import dev.behradhz.meowzix.widget.PlaybackWidgetSnapshotStore
import dev.behradhz.meowzix.widget.PlaybackWidgetState
import dev.behradhz.meowzix.widget.VinylWidgetProvider
import java.util.UUID
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@OptIn(markerClass = [UnstableApi::class])
@AndroidEntryPoint
class PlaybackService : MediaLibraryService() {
    @Inject lateinit var stateStore: PlaybackStateStore
    @Inject lateinit var taskDownloads: ResilientDownloadRepository
    @Inject lateinit var playbackCatalog: PlaybackCatalog
    @Inject lateinit var remotePlaybackResolver: RemoteTrackPlaybackResolver
    @Inject lateinit var audioVisualizer: AudioVisualizerRepository
    @Inject lateinit var audioFeatureCoordinator: AudioFeatureExtractionCoordinator
    @Inject lateinit var libraryRepository: MusicLibraryRepository
    @Inject lateinit var progressiveQueue: ProgressiveQueue
    @Inject lateinit var queueActionFeedbackBus: QueueActionFeedbackBus
    @Inject lateinit var deletedSources: DeletedTelegramSourceEvents
    @Inject lateinit var sleepTimer: SleepTimerManager
    @Inject lateinit var equalizer: EqualizerRepository
    @Inject lateinit var loudnessNormalization: LoudnessNormalizationRepository
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var mediaLibrary: MeowzixMediaLibrary
    @Inject lateinit var libraryQueryRepository: LibraryQueryRepository
    @Inject lateinit var playlistRepository: dev.behradhz.meowzix.domain.library.PlaylistRepository

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var acousticResolutionCount = 0
    private val liveSongTransitionRetry = LiveSongTransitionRetry(
        scope = serviceScope,
        retryDelayMs = LIVE_SONG_TRANSITION_RETRY_MS,
    ) { expectedMediaId ->
        // Only retry for the still-current track. Android may defer actual AOD rendering.
        if (liveSongCardEnabled && player.playWhenReady &&
            player.playbackState != Player.STATE_IDLE &&
            player.playbackState != Player.STATE_ENDED &&
            player.currentMediaItem?.mediaId == expectedMediaId
        ) {
            updateLiveSongCard(forceRefresh = true)
        }
    }
    private lateinit var player: ExoPlayer
    private lateinit var mediaSession: MediaLibrarySession
    // SCREEN_ON is a protected, runtime-only broadcast. This receiver lives only as
    // long as MediaLibraryService does and does not start another background service.
    private val lockScreenWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_SCREEN_ON) return
            val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (!shouldOpenLockScreenPlayer(
                    enabled = LockScreenPlayerPreferences.isEnabled(this@PlaybackService),
                    overlayPermission = Settings.canDrawOverlays(this@PlaybackService),
                    keyguardLocked = keyguard.isKeyguardLocked,
                    activelyPlaying = player.isPlaying && player.currentMediaItem != null,
                )
            ) return

            // No keyguard dismissal, no screen wakeup and no persistent overlay.
            // Android permits a background Activity launch with user-granted SAW access;
            // OEMs can still restrict this, so failures must leave playback unaffected.
            runCatching {
                startActivity(Intent(this@PlaybackService, LockScreenPlayerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                })
            }.onFailure { Log.w("MeowzixLockScreen", "Lock screen player could not open", it) }
        }
    }
    private lateinit var playbackAudioAttributes: AudioAttributes
    private lateinit var audioManager: AudioManager
    private var resumeAfterExternalAudioEnabled = false
    private var pauseOnMicrophoneRecordingEnabled = false
    private var microphoneWasRecording = false
    private var otherAppPlayingMedia = false
    private var wasPlayingBeforeAudioFocusLoss = false
    private var focusLossAwaitingExternal = false
    // Tags our own automatic pause and resume. Media3's USER_REQUEST reason
    // alone cannot distinguish a service pause from a user's Pause.
    private var internalInterruptionPausePending = false
    private var internalAutoResumePlayPending = false
    private var interruptedMediaId: String? = null
    private var interruptedOccurrenceId: UUID? = null
    private val interruptionPolicy = AudioInterruptionResumePolicy()
    private val externalMediaStartDetector = ExternalMediaStartDetector()
    private var externalResumeJob: Job? = null

    private val microphoneObserver = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
            val recording = configs.isNotEmpty()
            val started = recording && !microphoneWasRecording
            val stopped = !recording && microphoneWasRecording
            microphoneWasRecording = recording
            if (!pauseOnMicrophoneRecordingEnabled) return
            if (started) {
                val effect = interruptionPolicy.interrupted(
                    AudioInterruptionResumePolicy.Source.MICROPHONE,
                    player.playWhenReady,
                )
                if (effect == AudioInterruptionResumePolicy.Effect.PAUSE) {
                    pauseForInterruption("microphone recording started")
                }
            } else if (stopped) {
                requestAutoResume(interruptionPolicy.interruptionEnded(
                    AudioInterruptionResumePolicy.Source.MICROPHONE
                ))
            }
        }
    }

    private var liveSongCardEnabled = false
    private var liveSongCardStyle = LiveSongCardStyle.MINIMAL
    private var liveSongLeftAction = LiveSongSideAction.PREVIOUS
    private var liveSongRightAction = LiveSongSideAction.NEXT
    private var liveSongCard: NowPlayingLiveCard? = null

    private val externalAudioObserver = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            onExternalPlaybackConfigurations(configs)
        }
    }

    private fun onExternalPlaybackConfigurations(configs: List<AudioPlaybackConfiguration>) {
        // Android anonymizes players from other apps. Counts relative to our own
        // active/crossfade players are a best-effort signal, not a package list.
        val newlyStarted = externalMediaStartDetector.observe(
            activeMediaPlayers = mediaPlaybackCount(configs),
            audibleLocalPlayers = meowzixPlayerCount(includePendingStart = true),
            playbackRequested = player.playWhenReady,
        )
        otherAppPlayingMedia = externalMediaStartDetector.externalCount > 0
        if (otherAppPlayingMedia) {
            externalResumeJob?.cancel()
            val interruptedByFocus = focusLossAwaitingExternal && wasPlayingBeforeAudioFocusLoss
            val needsAdditionalBlocker = interruptionPolicy.isResumeArmed() ||
                interruptionPolicy.isResumeRequested()
            if (!interruptionPolicy.isInterruptedBy(
                    AudioInterruptionResumePolicy.Source.EXTERNAL_PLAYBACK
                ) && (newlyStarted || interruptedByFocus || needsAdditionalBlocker)
            ) {
                val wasPlaying = player.playWhenReady || interruptedByFocus
                val mayResume = (resumeAfterExternalAudioEnabled && wasPlaying) ||
                    needsAdditionalBlocker
                interruptionPolicy.interrupted(
                    AudioInterruptionResumePolicy.Source.EXTERNAL_PLAYBACK,
                    mayResume,
                )
                if (newlyStarted && player.playWhenReady) {
                    // Pausing for new external MEDIA/GAME audio is unconditional;
                    // only restarting afterwards is controlled by the preference.
                    pauseForInterruption("external media started")
                } else if (interruptedByFocus && interruptionPolicy.isResumeArmed()) {
                    rememberInterruptedMedia()
                }
            }
            focusLossAwaitingExternal = false
        } else if (interruptionPolicy.isInterruptedBy(
                AudioInterruptionResumePolicy.Source.EXTERNAL_PLAYBACK
            )
        ) {
            scheduleExternalAudioResume()
        }
    }

    private fun mediaPlaybackCount(configs: List<AudioPlaybackConfiguration>): Int =
        configs.count { it.audioAttributes.usage == android.media.AudioAttributes.USAGE_MEDIA ||
            it.audioAttributes.usage == android.media.AudioAttributes.USAGE_GAME }

    private fun meowzixPlayerCount(includePendingStart: Boolean): Int =
        listOfNotNull(player, activeCrossfade?.outgoing, activeCrossfade?.incoming)
            .distinct().count { local ->
                local.isPlaying || (includePendingStart && local.playWhenReady &&
                    local.currentMediaItem != null)
            }

    private fun baselineExternalMedia() {
        externalMediaStartDetector.baseline(
            mediaPlaybackCount(audioManager.activePlaybackConfigurations),
            meowzixPlayerCount(includePendingStart = false),
        )
        otherAppPlayingMedia = externalMediaStartDetector.externalCount > 0
    }
    private var persistJob: Job? = null
    private var widgetRefreshJob: Job? = null
    private var vinylAnimationJob: Job? = null
    private var widgetTitleScrollJob: Job? = null
    private var playbackRetryJob: Job? = null
    private var missingSourceCheckJob: Job? = null
    private var missingSourceMediaId: String? = null
    private var retryMediaId: String? = null
    private var retryOccurrenceId: UUID? = null
    private var remoteFallbackMediaId: String? = null
    private var retryCount = 0
    private var isRestoring = true
    // Keep the complete saved logical queue durable until background hydration commits.
    private var pendingDeferredQueueRestore: PersistedPlaybackSession? = null
    private var deferredQueueRestoreJob: Job? = null
    private var isChangingQueueCycle = false
    private var isExpandingWindow = false
    private var skipPlayedQueueHistory = false
    private var currentFavorite = false
    private var lastTransitionOccurrenceId: UUID? = null
    private var normalizationEnabled = false
    private var localAudioAnalysisEnabled = true
    private var normalizationGainDb = 0f
    private var equalizerPeakBoostDb = 0f
    private var sleepTimerGain = 1f
    private var normalizationRefreshJob: Job? = null
    private var crossfadeDurationSeconds = 0
    private var activeCrossfade: CrossfadeRuntime? = null

    private val forwardCommand = SessionCommand(ACTION_OPEN_TELEGRAM_FORWARD, Bundle.EMPTY)
    private val shuffleCommand = SessionCommand(ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY)
    private val repeatCommand = SessionCommand(ACTION_CYCLE_REPEAT, Bundle.EMPTY)
    private val favoriteCommand = SessionCommand(ACTION_TOGGLE_FAVORITE, Bundle.EMPTY)
    private var resumeOnNextItemTransition = false

    private val sessionCallback = object : MediaLibrarySession.Callback {
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onPlayerCommandRequest(
            session: MediaSession,
            controller: ControllerInfo,
            playerCommand: Int,
        ): Int {
            // MediaController.pause() can arrive while the focus loss has already paused the
            // underlying player; no second onPlayWhenReadyChanged(false) is guaranteed.
            if (playerCommand == Player.COMMAND_PLAY_PAUSE || playerCommand == Player.COMMAND_STOP) {
                // An explicit Pause must revoke resume even if an earlier
                // system interruption has already set playWhenReady=false.
                // A subsequent explicit Play will re-establish user intent.
                cancelAutoResumeForUserIntent()
            }
            if (playerCommand == Player.COMMAND_SEEK_TO_NEXT ||
                playerCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
            ) {
                // MediaSession transport commands seek without changing playWhenReady.
                // Resume only after the requested item actually becomes current.
                resumeOnNextItemTransition = !player.playWhenReady && player.hasNextMediaItem()
            }
            return super.onPlayerCommandRequest(session, controller, playerCommand)
        }

        override fun onConnectAsync(
            session: MediaSession,
            controller: ControllerInfo,
        ): ListenableFuture<ConnectionResult> {
            val defaultResult = AcceptedResultBuilder(session, controller).build()
            // Android Auto/Automotive hosts must never receive the phone-only Telegram
            // forwarding action, even as an overflow media-session command.
            val isCarClient = session.isAutoCompanionController(controller) ||
                session.isAutomotiveController(controller)
            val sessionCommands = defaultResult.availableSessionCommands.buildUpon()
                .apply { if (!isCarClient) add(forwardCommand) }
                .add(shuffleCommand)
                .add(repeatCommand)
                .add(favoriteCommand)
                .build()
            val playerCommands = defaultResult.availablePlayerCommands.buildUpon()
                .addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_PREPARE,
                    Player.COMMAND_STOP,
                    Player.COMMAND_SET_MEDIA_ITEM,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                )
                .build()
            return Futures.immediateFuture(
                AcceptedResultBuilder(session, controller)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(playerCommands)
                    .setMediaButtonPreferences(mediaButtons(includeForward = !isCarClient))
                    .build(),
            )
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(mediaLibrary.root(), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            val job = serviceScope.launch(Dispatchers.IO) {
                try {
                    val carClient = session.isAutoCompanionController(browser) ||
                        session.isAutomotiveController(browser)
                    val items = mediaLibrary.children(parentId, page, pageSize, forCar = carClient)
                    future.set(
                        if (items == null) {
                            LibraryResult.ofError(SessionError.ERROR_BAD_VALUE, params)
                        } else {
                            LibraryResult.ofItemList(items, params)
                        },
                    )
                } catch (cancelled: CancellationException) {
                    future.cancel(false)
                    throw cancelled
                } catch (_: Throwable) {
                    future.set(LibraryResult.ofError(SessionError.ERROR_IO, params))
                }
            }
            future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
            return future
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val future = SettableFuture.create<LibraryResult<MediaItem>>()
            val job = serviceScope.launch(Dispatchers.IO) {
                try {
                    val item = mediaLibrary.item(mediaId)
                    future.set(
                        if (item == null) {
                            LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                        } else {
                            LibraryResult.ofItem(item, null)
                        },
                    )
                } catch (cancelled: CancellationException) {
                    future.cancel(false)
                    throw cancelled
                } catch (_: Throwable) {
                    future.set(LibraryResult.ofError(SessionError.ERROR_IO))
                }
            }
            future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
            return future
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            val future = SettableFuture.create<LibraryResult<Void>>()
            val job = serviceScope.launch(Dispatchers.IO) {
                try {
                    // Notify clients with an accurate, bounded result count. The actual paginated
                    // projection is fetched in onGetSearchResult; no unbounded library scan.
                    val count = libraryQueryRepository.search(query, limit = MAX_CAR_SEARCH_RESULTS).size
                    session.notifySearchResultChanged(browser, query, count, params)
                    future.set(LibraryResult.ofVoid(params))
                } catch (cancelled: CancellationException) {
                    future.cancel(false)
                    throw cancelled
                } catch (_: Throwable) {
                    future.set(LibraryResult.ofError(SessionError.ERROR_IO, params))
                }
            }
            future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
            return future
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            val job = serviceScope.launch(Dispatchers.IO) {
                try {
                    val offset = (page.coerceAtLeast(0).toLong() * pageSize.coerceAtLeast(1).toLong())
                        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val limit = pageSize.coerceIn(1, MeowzixMediaLibrary.MAX_PAGE_SIZE)
                    val ids = libraryQueryRepository.search(query, limit = MAX_CAR_SEARCH_RESULTS)
                        .drop(offset).take(limit).map { it.id }
                    future.set(LibraryResult.ofItemList(mediaLibrary.searchResults(ids), params))
                } catch (cancelled: CancellationException) {
                    future.cancel(false)
                    throw cancelled
                } catch (_: Throwable) {
                    future.set(LibraryResult.ofError(SessionError.ERROR_IO, params))
                }
            }
            future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
            return future
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> = resolveRequestedMediaItems(mediaItems)

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            val resolvedFuture = resolveRequestedMediaItems(mediaItems)
            val job = serviceScope.launch(Dispatchers.IO) {
                try {
                    val resolved = resolvedFuture.get()
                    future.set(
                        MediaSession.MediaItemsWithStartPosition(
                            resolved,
                            startIndex,
                            startPositionMs,
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    future.cancel(false)
                    throw cancelled
                } catch (error: Throwable) {
                    future.setException(error)
                }
            }
            future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
            return future
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            serviceScope.launch(Dispatchers.IO) {
                try {
                    val saved = stateStore.load()
                    if (saved.items.isEmpty()) {
                        future.setException(IllegalStateException("No saved playback session"))
                        return@launch
                    }
                    val currentIndex = saved.currentIndex.coerceIn(saved.items.indices)
                    val restoredItems = saved.items.map { it.toMediaItem(saved.playbackMode, saved.repeatMode) }
                    val resumption = if (isForPlayback) {
                        MediaSession.MediaItemsWithStartPosition(
                            restoredItems,
                            currentIndex,
                            saved.positionMs.coerceAtLeast(0),
                        )
                    } else {
                        MediaSession.MediaItemsWithStartPosition(
                            listOf(restoredItems[currentIndex]),
                            0,
                            C.TIME_UNSET,
                        )
                    }
                    future.set(resumption)
                } catch (cancelled: CancellationException) {
                    future.cancel(false)
                    throw cancelled
                } catch (error: Throwable) {
                    future.setException(error)
                }
            }
            return future
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                ACTION_OPEN_TELEGRAM_FORWARD -> {
                    val result = when {
                        player.currentMediaItem == null -> SessionResult.RESULT_ERROR_INVALID_STATE
                        openTelegramForwardPicker() -> SessionResult.RESULT_SUCCESS
                        else -> SessionResult.RESULT_ERROR_UNKNOWN
                    }
                    return Futures.immediateFuture(SessionResult(result))
                }
                ACTION_TOGGLE_SHUFFLE -> toggleSystemShuffle()
                ACTION_CYCLE_REPEAT -> cycleSystemRepeat()
                ACTION_TOGGLE_FAVORITE -> toggleSystemFavorite()
                else -> return super.onCustomCommand(session, controller, customCommand, args)
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    /** Media3 confirms playback even when the queue advances automatically. */
    private fun acknowledgeAudibleTrack(mediaId: String?) {
        val id = mediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return
        serviceScope.launch(Dispatchers.IO) {
            runCatching { playlistRepository.markNewTrackSeen(id) }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            val resumeForNext = resumeOnNextItemTransition
            resumeOnNextItemTransition = false
            if (resumeForNext && reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
            if (mediaItem?.mediaId != missingSourceMediaId) {
                missingSourceCheckJob?.cancel()
                missingSourceCheckJob = null
                missingSourceMediaId = null
            }
            // A process restart may restore an old Media3 timeline after a
            // confirmed Telegram deletion. Events are ephemeral; persisted
            // SourceAvailability.MISSING is not. Stop that stream on selection.
            val restoredUri = mediaItem?.localConfiguration?.uri
            val restoredId = mediaItem?.mediaId
            if (restoredUri?.scheme == TDLIB_SCHEME && restoredId != null) {
                val trackId = runCatching { UUID.fromString(restoredId) }.getOrNull()
                if (trackId != null) serviceScope.launch {
                    val missing = withContext(Dispatchers.IO) {
                        remotePlaybackResolver.isPreviouslyConfirmedMissing(trackId)
                    }
                    if (missing && player.currentMediaItem?.mediaId == restoredId &&
                        player.currentMediaItem?.localConfiguration?.uri == restoredUri
                    ) {
                        investigateDeletedTelegramSource(
                            restoredId, restoredUri, alreadyConfirmed = true,
                        )
                    }
                }
            }
            if (!isRestoring && (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
            ) {
                // A new user selection must not later be resumed as the song
                // that was interrupted before this transition.
                interruptionPolicy.newPlaybackSelection()
                externalResumeJob?.cancel()
                internalAutoResumePlayPending = false
                clearInterruptedMedia()
            }
            // Only a genuine automatic end consumes an explicit Queue occurrence.
            // Library selection/replacement must never consume the fixed list.
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            ) {
                progressiveQueue.consumeFixedOccurrence(lastTransitionOccurrenceId)
            }
            syncLogicalCurrentFromPlayer()
            lastTransitionOccurrenceId = progressiveQueue.snapshot()?.let { snapshot ->
                snapshot.occurrenceIds.getOrNull(snapshot.currentIndex)
            }
            if (remoteFallbackMediaId != mediaItem?.mediaId) remoteFallbackMediaId = null
            if (activeCrossfade != null) cancelCrossfade("active media item changed")
            // Publish the new song before onEvents() runs its queue, audio-analysis,
            // favorite and persistence work. No polling delay on actual transitions.
            publishLiveSongTransition()
            if (player.isPlaying) acknowledgeAudibleTrack(mediaItem?.mediaId)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) updateAcousticOpportunity(player, disrupted = true)
            if (reason == Player.DISCONTINUITY_REASON_SEEK && activeCrossfade != null) {
                cancelCrossfade("active player seek")
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_TIMELINE_CHANGED) && player.mediaItemCount == 0) {
                progressiveQueue.clear()
            }
            if (
                events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) &&
                player.playbackState == Player.STATE_READY &&
                player.playerError == null
            ) {
                clearPlaybackRetry()
            }
            if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) && player.playbackState == Player.STATE_ENDED) {
                startNextQueueCycle()
            }
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                // Replacing a stale URI for the SAME queue occurrence isn't a new
                // selection: retain its bounded retry budget until audio is ready.
                if (!keepTelegramPlaybackRetryForOccurrence(
                        retryMediaId, retryOccurrenceId,
                        player.currentMediaItem?.mediaId,
                        player.currentMediaItem?.queueOccurrenceId(),
                    )
                ) clearPlaybackRetry()
                syncLogicalCurrentFromPlayer()
                expandProgressiveWindow()
                runCatching { audioVisualizer.analyze(player.currentMediaItem?.localConfiguration?.uri?.toString()) }
                currentFavorite = false
                refreshFavoriteState()
                refreshNormalizationGain()
                if (sleepTimer.state.value.mode == SleepTimerMode.END_OF_TRACK) {
                    serviceScope.launch { sleepTimer.rearmEndOfTrack(player.currentMediaItem?.mediaId) }
                }
            } else if (events.contains(Player.EVENT_TIMELINE_CHANGED)) {
                expandProgressiveWindow()
            }
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                )
            ) updateAcousticOpportunity(player, disrupted = events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION))
            // Once a manually queued occurrence actually starts playing, it is
            // consumed from the fixed Queue. Keep its occurrence in the session
            // history, but never resurrect it when another playlist starts.
            // Selecting a track that never starts (e.g. network failure) does
            // not prematurely consume the user's manual Queue entry.
            if (player.isPlaying && events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                ) && syncLogicalCurrentFromPlayer()
            ) {
                if (progressiveQueue.consumeCurrentFixed()) schedulePersist()
            }
            if (events.contains(Player.EVENT_TRACKS_CHANGED)) {
                refreshNormalizationGain()
            }
            if (
                events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                )
            ) {
                refreshMediaButtons()
                schedulePersist()
            }
            if (
                events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_AVAILABLE_COMMANDS_CHANGED,
                )
            ) {
                // Update after metadata, output suppression and queue mutations as well
                // as play/pause. Otherwise the home-screen widget can remain stale.
                refreshPlaybackWidget()
            }
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_AVAILABLE_COMMANDS_CHANGED,
                )
            ) {
                updateLiveSongCard()
            }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            runCatching { audioVisualizer.attachToAudioSession(audioSessionId) }
            runCatching { equalizer.attachToAudioSession(audioSessionId) }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            when {
                playWhenReady -> {
                    wasPlayingBeforeAudioFocusLoss = true
                    focusLossAwaitingExternal = false
                    if (internalAutoResumePlayPending) {
                        // Service-issued automatic Play is NOT a new user
                        // command. Retain its token until audio is actually
                        // playing, not merely until playWhenReady flips.
                        internalAutoResumePlayPending = false
                    } else {
                        interruptionPolicy.userPlayed()
                        externalResumeJob?.cancel()
                        clearInterruptedMedia()
                        baselineExternalMedia()
                    }
                }
                internalInterruptionPausePending -> {
                    // The service called player.pause() to yield to external
                    // playback/microphone. Do not mistake it for a user Pause.
                    internalInterruptionPausePending = false
                    wasPlayingBeforeAudioFocusLoss = false
                }
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS &&
                    wasPlayingBeforeAudioFocusLoss && !isRestoring -> {
                    // Media3 owns focus arbitration. Its focus-loss callback
                    // can precede AudioPlaybackCallback; permit one delayed
                    // snapshot to identify the app that took over. Do not
                    // invent a focus-gain event after permanent loss.
                    internalAutoResumePlayPending = false
                    focusLossAwaitingExternal = true
                    serviceScope.launch {
                        delay(150L)
                        if (focusLossAwaitingExternal && !player.playWhenReady) {
                            onExternalPlaybackConfigurations(
                                audioManager.activePlaybackConfigurations
                            )
                        }
                        delay(1_000L)
                        focusLossAwaitingExternal = false
                    }
                }
                else -> {
                    // User Pause, STOP, end-of-track timer, disconnected audio
                    // route and all other explicit stops must remain stopped.
                    cancelAutoResumeForUserIntent()
                }
            }
            // Crossfade's second player must never claim ownership of focus.
            val crossfade = activeCrossfade
            if (!playWhenReady && crossfade != null &&
                !(crossfade.identitySwitched && crossfade.focusPausedIncoming)
            ) {
                cancelCrossfade("active player paused")
            }
            if (!playWhenReady &&
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM &&
                sleepTimer.state.value.mode == SleepTimerMode.END_OF_TRACK
            ) {
                serviceScope.launch {
                    completeSleepTimer(SleepTimerTerminationReason.END_OF_TRACK_REACHED)
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) volumeKeyPlayback = Any()
            if (isPlaying) {
                acknowledgeAudibleTrack(player.currentMediaItem?.mediaId)
                // Media3 may accept playWhenReady=true while focus is still
                // suppressed. Only actual playback acknowledges auto-resume.
                interruptionPolicy.playbackStarted()
                internalAutoResumePlayPending = false
                clearInterruptedMedia()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // Playback errors are not an external-audio interruption. A later
            // video-stop callback must never restart a failed media item.
            cancelAutoResumeForUserIntent()
            handlePlaybackFailure(error)
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        playbackAudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        player = buildPlayer(handleAudioFocus = true)
            .also { it.addListener(playerListener) }
        registerReceiver(lockScreenWakeReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))

        val openPlayerIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                action = MainActivity.ACTION_OPEN_NOW_PLAYING
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        liveSongCard = NowPlayingLiveCard(this, openPlayerIntent)
        mediaSession = MediaLibrarySession.Builder(this, player, sessionCallback)
            .setSessionActivity(openPlayerIntent)
            .setMediaButtonPreferences(mediaButtons())
            .build()
        PlaybackServiceBridge.register(this)

        // Download validation may discover a deleted message while Media3 is
        // silently buffering its cached TDLib URI (without onPlayerError).
        // The database marks the source missing; this event closes that stale
        // streaming session immediately instead of letting it retry forever.
        serviceScope.launch {
            deletedSources.deleted.collect { id ->
                try {
                    handleConfirmedDeletedTelegramSource(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "Unable to reconcile deleted Telegram source with Media3", failure)
                }
            }
        }

        // Always monitor for the first frame of another app's MEDIA/GAME playback.
        // Automatic restart remains opt-in, but the early pause is unconditional.
        baselineExternalMedia()
        audioManager.registerAudioPlaybackCallback(
            externalAudioObserver, Handler(Looper.getMainLooper())
        )

        // Observe the lightweight favorite-count invalidation so in-app likes update
        // the Live Update and Media3 favorite button immediately, not only on track changes.
        serviceScope.launch {
            libraryQueryRepository.invalidations().collect {
                if (player.currentMediaItem != null) refreshFavoriteState()
            }
        }

        serviceScope.launch {
            settingsRepository.playbackPreferenceSettings.collect { preferences ->
                if (skipPlayedQueueHistory != preferences.skipPlayedQueueHistory) {
                    skipPlayedQueueHistory = preferences.skipPlayedQueueHistory
                    if (skipPlayedQueueHistory) expandProgressiveWindow()
                }
                if (liveSongCardEnabled != preferences.liveSongCardEnabled) {
                    liveSongCardEnabled = preferences.liveSongCardEnabled
                    if (!liveSongCardEnabled) liveSongTransitionRetry.cancel()
                    updateLiveSongCard()
                }
                if (liveSongCardStyle != preferences.liveSongCardStyle ||
                    liveSongLeftAction != preferences.liveSongLeftAction ||
                    liveSongRightAction != preferences.liveSongRightAction
                ) {
                    liveSongCardStyle = preferences.liveSongCardStyle
                    liveSongLeftAction = preferences.liveSongLeftAction
                    liveSongRightAction = preferences.liveSongRightAction
                    updateLiveSongCard()
                }
                val speed = preferences.playbackSpeed.coerceIn(0.5f, 5f)
                if (player.playbackParameters.speed != speed) {
                    if (activeCrossfade != null) cancelCrossfade("playback speed changed")
                    player.setPlaybackSpeed(speed)
                }
                if (pauseOnMicrophoneRecordingEnabled != preferences.pauseOnMicrophoneRecording) {
                    pauseOnMicrophoneRecordingEnabled = preferences.pauseOnMicrophoneRecording
                    if (pauseOnMicrophoneRecordingEnabled) {
                        microphoneWasRecording = audioManager.activeRecordingConfigurations.isNotEmpty()
                        audioManager.registerAudioRecordingCallback(microphoneObserver, Handler(Looper.getMainLooper()))
                    } else {
                        audioManager.unregisterAudioRecordingCallback(microphoneObserver)
                        microphoneWasRecording = false
                        if (interruptionPolicy.isInterruptedBy(
                                AudioInterruptionResumePolicy.Source.MICROPHONE
                            )
                        ) {
                            interruptionPolicy.disableAutoResume()
                            interruptionPolicy.interruptionEnded(
                                AudioInterruptionResumePolicy.Source.MICROPHONE
                            )
                            clearInterruptedMedia()
                        }
                    }
                }
                val nextNormalization = preferences.loudnessNormalizationEnabled
                if (resumeAfterExternalAudioEnabled != preferences.resumeAfterExternalAudio) {
                    resumeAfterExternalAudioEnabled = preferences.resumeAfterExternalAudio
                    if (!resumeAfterExternalAudioEnabled) {
                        externalResumeJob?.cancel()
                        // Preserve a separately armed microphone interruption,
                        // but never restart solely for a disabled external setting.
                        if (!interruptionPolicy.isInterruptedBy(
                                AudioInterruptionResumePolicy.Source.MICROPHONE
                            )
                        ) interruptionPolicy.disableAutoResume()
                    }
                }
                val nextCrossfadeSeconds = CrossfadePolicy.sanitizeSeconds(preferences.crossfadeDurationSeconds)
                if (
                    activeCrossfade != null &&
                    (normalizationEnabled != nextNormalization || crossfadeDurationSeconds != nextCrossfadeSeconds)
                ) {
                    cancelCrossfade("playback enhancement setting changed")
                }
                normalizationEnabled = nextNormalization
                crossfadeDurationSeconds = nextCrossfadeSeconds
                if (!normalizationEnabled) {
                    normalizationRefreshJob?.cancel()
                    normalizationGainDb = 0f
                    applyGain()
                } else refreshNormalizationGain()
            }
        }
        serviceScope.launch {
            settingsRepository.recommendationPreferenceSettings.collect { preferences ->
                localAudioAnalysisEnabled = preferences.audioAnalysisEnabled
                if (normalizationEnabled) refreshNormalizationGain()
            }
        }
        serviceScope.launch {
            equalizer.state.collect { state ->
                if (state.enabled && activeCrossfade != null) {
                    cancelCrossfade("equalizer enabled")
                }
                equalizerPeakBoostDb = if (state.enabled) {
                    state.bands.maxOfOrNull { it.levelDb.coerceAtLeast(0f) } ?: 0f
                } else 0f
                applyGain()
            }
        }
        serviceScope.launch {
            sleepTimer.state.collect { timer ->
                if (timer.active && activeCrossfade != null) {
                    cancelCrossfade("sleep timer armed")
                }
                player.setPauseAtEndOfMediaItems(timer.mode == SleepTimerMode.END_OF_TRACK)
                if (timer.mode == SleepTimerMode.OFF) {
                    sleepTimerGain = 1f
                    applyGain()
                }
                if (timer.mode == SleepTimerMode.END_OF_TRACK && timer.armedMediaId == null) {
                    sleepTimer.rearmEndOfTrack(player.currentMediaItem?.mediaId)
                }
            }
        }
        serviceScope.launch {
            sleepTimer.restore()
            while (isActive) {
                val timer = sleepTimer.refresh()
                sleepTimerGain = when (timer.mode) {
                    SleepTimerMode.DURATION -> SleepTimerPolicy.fadeGain(timer)
                    SleepTimerMode.END_OF_TRACK -> SleepTimerPolicy.endOfTrackFadeGain(
                        timer,
                        player.currentMediaItem?.mediaId,
                        player.currentPosition.coerceAtLeast(0L),
                        player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L,
                    )
                    SleepTimerMode.OFF -> 1f
                }
                applyGain()
                if (timer.mode == SleepTimerMode.DURATION && timer.remainingMs <= 0L) {
                    completeSleepTimer(SleepTimerTerminationReason.DURATION_EXPIRED)
                }
                delay(SLEEP_TIMER_TICK_MS)
            }
        }

        serviceScope.launch {
            while (isActive) {
                tickCrossfade()
                delay(CROSSFADE_TICK_MS)
            }
        }

        serviceScope.launch {
            try {
                try {
                    restoreSession()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    isRestoring = false
                    progressiveQueue.clear()
                    player.clearMediaItems()
                }
                runCatching {
                    audioVisualizer.analyze(player.currentMediaItem?.localConfiguration?.uri?.toString())
                }
                refreshFavoriteState()
                refreshNormalizationGain()
                while (isActive) {
                    delay(POSITION_SAVE_INTERVAL_MS)
                    if (player.isPlaying) {
                        // Keep UI updates independent of possibly slow disk persistence.
                        if (liveSongCardEnabled) updateLiveSongCard()
                        persistPositionSafely()
                    }
                }
            } finally {
                isRestoring = false
            }
        }
    }

    private fun updateAcousticOpportunity(target: Player, disrupted: Boolean = false) {
        val track = if (acousticResolutionCount == 0 && target.isPlaying && target.playbackState == Player.STATE_READY) {
            target.currentMediaItem?.mediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        } else null
        audioFeatureCoordinator.updatePlayback(track, disrupted)
    }

    override fun onGetSession(controllerInfo: ControllerInfo): MediaLibrarySession = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (MainDownloadTask.isMainComponent(rootIntent?.component?.className)) {
            MainDownloadTask.markRemoved()
            taskDownloads.pauseOnTaskRemoval()
            remotePlaybackResolver.cancelPrefetch()
        }
        // Keep Media3's normal background playback policy.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        audioFeatureCoordinator.updatePlayback(null)
        unregisterReceiver(lockScreenWakeReceiver)
        PlaybackServiceBridge.unregister(this)
        liveSongTransitionRetry.cancel()
        liveSongCard?.cancel()
        audioManager.unregisterAudioPlaybackCallback(externalAudioObserver)
        if (pauseOnMicrophoneRecordingEnabled) audioManager.unregisterAudioRecordingCallback(microphoneObserver)
        interruptionPolicy.reset()
        externalResumeJob?.cancel()
        clearInterruptedMedia()
        clearPlaybackRetry()
        cancelCrossfade("service destroyed")
        player.removeListener(playerListener)
        audioVisualizer.release()
        equalizer.release()
        normalizationRefreshJob?.cancel()
        widgetRefreshJob?.cancel()
        vinylAnimationJob?.cancel()
        widgetTitleScrollJob?.cancel()
        mediaSession.release()
        player.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun rememberInterruptedMedia() {
        if (interruptedMediaId == null) {
            interruptedMediaId = player.currentMediaItem?.mediaId
            interruptedOccurrenceId = player.currentMediaItem?.queueOccurrenceId()
        }
    }

    private fun clearInterruptedMedia() {
        interruptedMediaId = null
        interruptedOccurrenceId = null
    }

    private fun pauseForInterruption(reason: String) {
        if (!player.playWhenReady) return
        if (interruptionPolicy.isResumeArmed()) rememberInterruptedMedia()
        cancelCrossfade(reason)
        internalInterruptionPausePending = true
        player.pause()
    }

    private fun cancelAutoResumeForUserIntent() {
        externalResumeJob?.cancel()
        externalResumeJob = null
        interruptionPolicy.userPaused()
        internalAutoResumePlayPending = false
        focusLossAwaitingExternal = false
        wasPlayingBeforeAudioFocusLoss = false
        clearInterruptedMedia()
    }

    private fun scheduleExternalAudioResume() {
        if (!interruptionPolicy.isInterruptedBy(
                AudioInterruptionResumePolicy.Source.EXTERNAL_PLAYBACK
            )
        ) return
        externalResumeJob?.cancel()
        externalResumeJob = serviceScope.launch {
            // One-shot debounce of the END event: adjacent clips often have a
            // short silence. No polling and no repeating timer.
            delay(450L)
            val activeCount = mediaPlaybackCount(audioManager.activePlaybackConfigurations)
            val localCount = meowzixPlayerCount(includePendingStart = false)
            if (activeCount > localCount) {
                otherAppPlayingMedia = true
                return@launch
            }
            otherAppPlayingMedia = false
            requestAutoResume(interruptionPolicy.interruptionEnded(
                AudioInterruptionResumePolicy.Source.EXTERNAL_PLAYBACK
            ))
        }
    }

    private fun requestAutoResume(effect: AudioInterruptionResumePolicy.Effect) {
        if (effect != AudioInterruptionResumePolicy.Effect.REQUEST_RESUME) return
        if (!resumeAfterExternalAudioEnabled && !pauseOnMicrophoneRecordingEnabled) {
            interruptionPolicy.resumeRejected()
            clearInterruptedMedia()
            return
        }
        val currentItem = player.currentMediaItem
        val isSameSelection = currentItem?.mediaId == interruptedMediaId &&
            currentItem?.queueOccurrenceId() == interruptedOccurrenceId
        val timerHasExpired = sleepTimer.state.value.let { timer ->
            timer.mode == SleepTimerMode.DURATION && timer.remainingMs <= 0L
        }
        if (!isSameSelection || currentItem == null ||
            isRestoring || player.playWhenReady ||
            player.playerError != null ||
            player.playbackState == Player.STATE_IDLE ||
            player.playbackState == Player.STATE_ENDED ||
            timerHasExpired
        ) {
            interruptionPolicy.resumeRejected()
            clearInterruptedMedia()
            return
        }
        // Re-read device state at the decision boundary, not from an old
        // callback. Do not steal audio focus while another player/recorder runs.
        val activeCount = mediaPlaybackCount(audioManager.activePlaybackConfigurations)
        val localCount = meowzixPlayerCount(includePendingStart = false)
        if (activeCount > localCount) {
            otherAppPlayingMedia = true
            interruptionPolicy.interrupted(
                AudioInterruptionResumePolicy.Source.EXTERNAL_PLAYBACK, true
            )
            return
        }
        if (pauseOnMicrophoneRecordingEnabled &&
            audioManager.activeRecordingConfigurations.isNotEmpty()
        ) {
            interruptionPolicy.interrupted(
                AudioInterruptionResumePolicy.Source.MICROPHONE, true
            )
            return
        }
        internalAutoResumePlayPending = true
        // Media3 remains the only Audio Focus owner. A rejected focus request
        // must not trigger an independent retry loop in this service.
        player.play()
        if (!player.playWhenReady) {
            // A device can reject focus immediately. Don't leave a pending
            // internal-resume marker to misclassify the next user Play.
            internalAutoResumePlayPending = false
            interruptionPolicy.resumeRejected()
            clearInterruptedMedia()
        }
    }

    private fun publishLiveSongTransition() {
        currentFavorite = false
        updateLiveSongCard()
        // A second deliberate post after 10 seconds, cancelled/replaced on every track
        // transition. Ordinary progress ticks continue to use snapshot deduplication.
        liveSongTransitionRetry.schedule(
            if (liveSongCardEnabled && player.playWhenReady) player.currentMediaItem?.mediaId else null
        )
    }

    private fun updateLiveSongCard(forceRefresh: Boolean = false) {
        liveSongCard?.update(
            player, liveSongCardEnabled, liveSongCardStyle, liveSongLeftAction,
            liveSongRightAction, currentFavorite, forceRefresh = forceRefresh,
        )
    }

    private var volumeKeyPlayback = Any()
    internal val activeVolumeKeyPlayback: Any?
        get() = volumeKeyPlayback.takeIf { player.isPlaying }

    internal fun skipWithVolumeKey(next: Boolean) {
        if (next) {
            if (player.hasNextMediaItem()) player.seekToNext()
        } else if (player.hasPreviousMediaItem()) {
            player.seekToPrevious()
        }
    }

    /**
     * Single in-process control entry point for the two widgets and the Live Song card.
     * Always runs on the application's main looper; uses the same authoritative
     * ExoPlayer and business actions as the MediaSession.
     */
    internal fun executeExternalPlaybackAction(action: ExternalPlaybackAction) {
        check(Looper.myLooper() == Looper.getMainLooper())
        when (action) {
            ExternalPlaybackAction.TogglePlayPause -> {
                if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) {
                    player.pause()
                } else if (player.currentMediaItem != null) {
                    if (player.playbackState == Player.STATE_IDLE) player.prepare()
                    player.play()
                }
            }
            ExternalPlaybackAction.Pause -> player.pause()
            ExternalPlaybackAction.Previous -> {
                if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem()
            }
            ExternalPlaybackAction.Next -> {
                if (player.hasNextMediaItem()) {
                    player.seekToNextMediaItem()
                    if (player.playbackState == Player.STATE_IDLE) player.prepare()
                    player.play()
                }
            }
            is ExternalPlaybackAction.QueueSelection -> playWidgetQueueOccurrence(action)
            ExternalPlaybackAction.Favorite ->
                if (player.currentMediaItem != null) toggleSystemFavorite()
            ExternalPlaybackAction.Shuffle ->
                if (player.currentMediaItem != null) toggleSystemShuffle()
            ExternalPlaybackAction.Repeat ->
                if (player.currentMediaItem != null) cycleSystemRepeat()
            ExternalPlaybackAction.Forward ->
                if (player.currentMediaItem != null && !openTelegramForwardPicker()) {
                    Log.w(TAG, "Forward control could not open Telegram picker")
                }
        }
    }

    private fun playWidgetQueueOccurrence(action: ExternalPlaybackAction.QueueSelection) {
        val logical = progressiveQueue.snapshot()
        if (logical != null) {
            val index = action.index
            if (index !in logical.tracks.indices ||
                logical.tracks[index].id.toString() != action.mediaId ||
                logical.occurrenceIds.getOrNull(index)?.toString() != action.occurrenceId
            ) return
            if (activeCrossfade != null) cancelCrossfade("widget queue selection")
            // Mirror QueueRepository.playAt: selecting a later manual Queue entry
            // moves it to the next slot and preserves other pending manual songs.
            val selectedIndex = if (
                index > logical.currentIndex + 1 && progressiveQueue.isFixedOccurrence(index)
            ) {
                if (!progressiveQueue.move(index, logical.currentIndex + 1)) return
                logical.currentIndex + 1
            } else index
            val plan = if (
                selectedIndex > logical.currentIndex &&
                logical.origins.getOrNull(index) ==
                    dev.behradhz.meowzix.domain.playback.QueueItemOrigin.GENERATED
            ) {
                progressiveQueue.selectUpcomingNext(selectedIndex)
            } else progressiveQueue.jumpTo(selectedIndex)
            val now = progressiveQueue.snapshot() ?: return
            if (plan == null) return
            player.repeatMode = now.repeatMode.toPlayerRepeatMode(progressive = true)
            player.setMediaItems(now.mediaItems(), plan.startIndexInWindow, 0L)
            player.prepare()
            player.play()
            schedulePersist()
            refreshPlaybackWidget()
            return
        }
        // Non-progressive queues use direct Media3 positions only.
        if (action.index in 0 until player.mediaItemCount &&
            player.getMediaItemAt(action.index).mediaId == action.mediaId &&
            action.occurrenceId == null
        ) {
            player.seekTo(action.index, 0L)
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }

    private fun refreshPlaybackWidget() {
        val logical = progressiveQueue.snapshot()
        val state = PlaybackWidgetState.fromPlayer(player).copy(
            isFavorite = currentFavorite,
            // QueueRoute uses this same logical snapshot. Media3 only exposes a
            // small physical window and cannot serve as the widget's Queue source.
            queueIndex = logical?.currentIndex ?: player.currentMediaItemIndex,
            queueTotal = logical?.let { (it.tracks.size - it.currentIndex - 1).coerceAtLeast(0) }
                ?: (player.mediaItemCount - player.currentMediaItemIndex.coerceAtLeast(0) - 1).coerceAtLeast(0),
        )
        widgetRefreshJob?.cancel()
        widgetRefreshJob = serviceScope.launch(Dispatchers.IO) {
            PlaybackWidgetSnapshotStore.saveLastPlayed(this@PlaybackService.applicationContext, state)
            runCatching { PlaybackWidgetProvider.updateAll(this@PlaybackService.applicationContext, state) }
            runCatching { VinylWidgetProvider.updateAll(this@PlaybackService.applicationContext, state) }
        }
        refreshVinylAnimation()
        refreshWidgetTitleTicker()
    }

    private fun refreshWidgetTitleTicker() {
        val context = applicationContext
        if (!player.isPlaying || !PlaybackWidgetProvider.hasWidgets(context)) {
            widgetTitleScrollJob?.cancel()
            widgetTitleScrollJob = null
            return
        }
        if (widgetTitleScrollJob?.isActive == true) return
        widgetTitleScrollJob = serviceScope.launch {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            while (isActive && player.isPlaying && PlaybackWidgetProvider.hasWidgets(context)) {
                delay(3_800L)
                if (power.isInteractive) {
                    withContext(Dispatchers.Default) {
                        runCatching { PlaybackWidgetProvider.advanceTitle(context) }
                    }
                }
            }
        }
    }

    /** Low-resolution rotation only while a visible screen can display an active widget. */
    private fun refreshVinylAnimation() {
        val context = applicationContext
        if (!player.isPlaying || !VinylWidgetProvider.hasWidgets(context)) {
            vinylAnimationJob?.cancel()
            vinylAnimationJob = null
            return
        }
        if (vinylAnimationJob?.isActive == true) return
        vinylAnimationJob = serviceScope.launch {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            while (isActive && player.isPlaying && VinylWidgetProvider.hasWidgets(context)) {
                delay(if (power.isInteractive) 750L else 3_000L)
                if (power.isInteractive) {
                    withContext(Dispatchers.Default) {
                        runCatching { VinylWidgetProvider.advanceRotation(context) }
                    }
                }
            }
        }
    }

    private fun resolveRequestedMediaItems(mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> {
        if (mediaItems.all { it.localConfiguration != null }) {
            return Futures.immediateFuture(mediaItems)
        }
        acousticResolutionCount++
        updateAcousticOpportunity(player)
        val future = SettableFuture.create<List<MediaItem>>()
        val job = serviceScope.launch(Dispatchers.IO) {
            try {
                val resolved = mediaItems.map { requested ->
                    if (requested.localConfiguration != null) {
                        requested
                    } else {
                        val trackId = mediaLibrary.parseTrackId(requested.mediaId)
                        val playable = if (trackId != null) {
                            playbackCatalog.playableTrack(trackId)
                        } else {
                            // Legacy car voice commands arrive through Media3 with a search query
                            // instead of a canonical mediaId. Resolve it through the *same* local,
                            // Persian-aware search and authoritative source resolver as the app.
                            val query = requested.requestMetadata.searchQuery
                                ?: throw IllegalArgumentException("Unsupported media id")
                            val matches = if (query.isBlank()) {
                                libraryQueryRepository.homeFallback(limit = CAR_VOICE_CANDIDATES)
                            } else {
                                libraryQueryRepository.search(query, limit = CAR_VOICE_CANDIDATES)
                            }
                            var firstPlayable: dev.behradhz.meowzix.domain.playback.PlayableTrack? = null
                            for (match in matches) {
                                firstPlayable = playbackCatalog.playableTrack(match.id)
                                if (firstPlayable != null) break
                            }
                            firstPlayable
                        }
                        playable?.toMediaItem(currentPlaybackMode(), currentRepeatMode())
                            ?: throw IllegalStateException("Track is currently unavailable")
                    }
                }
                future.set(resolved)
            } catch (cancelled: CancellationException) {
                future.cancel(false)
                throw cancelled
            } catch (error: Throwable) {
                future.setException(error)
            }
        }
        job.invokeOnCompletion {
            serviceScope.launch {
                acousticResolutionCount--
                updateAcousticOpportunity(player)
            }
        }
        future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
        return future
    }

    private fun buildPlayer(handleAudioFocus: Boolean): ExoPlayer {
        val mediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(
                MeowzixDataSourceFactory(this) { trackId ->
                    remotePlaybackResolver.cachedLocalForPlayback(trackId)?.contentUri
                },
            )
        return ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            // Start with a small playable-duration buffer, not a percentage of
            // the Telegram download. The growing DataSource supplies more data
            // as playback advances.
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(20_000, 50_000, 1_000, 2_000)
                    .build()
            )
            .setSeekForwardIncrementMs(FORWARD_INCREMENT_MS)
            .setAudioAttributes(playbackAudioAttributes, handleAudioFocus)
            .setHandleAudioBecomingNoisy(handleAudioFocus)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
    }

    private fun mediaButtons(includeForward: Boolean = true): List<CommandButton> = listOfNotNull(
        CommandButton.Builder(CommandButton.ICON_PREVIOUS)
            .setDisplayName("Previous")
            .setPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .setSlots(CommandButton.SLOT_BACK)
            .build(),
        CommandButton.Builder(CommandButton.ICON_NEXT)
            .setDisplayName("Next")
            .setPlayerCommand(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .setSlots(CommandButton.SLOT_FORWARD)
            .build(),
        if (includeForward) CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setCustomIconResId(R.drawable.ic_telegram_plane)
            .setDisplayName("Forward on Telegram")
            .setSessionCommand(forwardCommand)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build() else null,
        CommandButton.Builder(
            if (currentPlaybackMode() == PlaybackMode.PURE_SHUFFLE) CommandButton.ICON_SHUFFLE_ON
            else CommandButton.ICON_SHUFFLE_OFF,
        )
            .setDisplayName("Shuffle")
            .setSessionCommand(shuffleCommand)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build(),
        CommandButton.Builder(
            when (currentRepeatMode()) {
                RepeatMode.OFF -> CommandButton.ICON_REPEAT_OFF
                RepeatMode.ONE -> CommandButton.ICON_REPEAT_ONE
                RepeatMode.ALL -> CommandButton.ICON_REPEAT_ALL
            },
        )
            .setDisplayName("Repeat")
            .setSessionCommand(repeatCommand)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build(),
        CommandButton.Builder(
            if (currentFavorite) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED,
        )
            .setDisplayName(if (currentFavorite) "Remove favorite" else "Favorite")
            .setSessionCommand(favoriteCommand)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build(),
    )

    private fun refreshMediaButtons() {
        if (!::mediaSession.isInitialized) return
        mediaSession.setMediaButtonPreferences(mediaButtons())
        // A global state refresh must not reintroduce phone-only actions for car hosts.
        mediaSession.connectedControllers
            .filter { mediaSession.isAutoCompanionController(it) || mediaSession.isAutomotiveController(it) }
            .forEach { mediaSession.setMediaButtonPreferences(it, mediaButtons(includeForward = false)) }
    }

    @Suppress("DEPRECATION")
    private fun openTelegramForwardPicker(): Boolean {
        if (player.currentMediaItem == null) return false
        // Launch the translucent picker directly. The old opaque gateway drew
        // a visible black fullscreen frame before displaying the real panel.
        // SystemUI/OEM firmware still controls the notification shade transition.
        val creatorOptions = if (Build.VERSION.SDK_INT >= 35) {
            ActivityOptions.makeBasic()
                .setPendingIntentCreatorBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                )
                .toBundle()
        } else {
            null
        }
        val forwardIntent = PendingIntent.getActivity(
            this,
            1,
            TelegramForwardActivity.intent(
                this,
                player.currentMediaItem?.mediaId,
                player.currentMediaItem?.mediaMetadata?.title?.toString(),
                player.currentMediaItem?.mediaMetadata?.artist?.toString(),
                timestampMs = player.currentPosition.coerceAtLeast(0L),
                occurrenceId = player.currentMediaItem?.queueOccurrenceId()?.toString(),
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            creatorOptions,
        )
        val launchOptions = if (Build.VERSION.SDK_INT >= 34) {
            ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    if (Build.VERSION.SDK_INT >= 36) {
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                    } else {
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    },
                )
                .toBundle()
        } else {
            null
        }
        return runCatching {
            if (launchOptions == null) {
                forwardIntent.send()
            } else {
                forwardIntent.send(this, 0, null, null, null, null, launchOptions)
            }
            true
        }.getOrElse { error ->
            Log.w(TAG, "Unable to open Telegram forward picker", error)
            false
        }
    }

    private fun syncLogicalCurrentFromPlayer(): Boolean {
        if (progressiveQueue.snapshot() == null) return false
        val mediaItem = player.currentMediaItem
        val mediaId = mediaItem?.mediaId
        val expectedOccurrence = mediaItem?.queueOccurrenceId()
        if (expectedOccurrence != null) {
            val snapshot = progressiveQueue.snapshot() ?: return false
            val index = snapshot.materializedStartIndex + player.currentMediaItemIndex
            if (snapshot.occurrenceIds.getOrNull(index) != expectedOccurrence) return false
        }
        if (progressiveQueue.updateCurrentFromWindowIndex(player.currentMediaItemIndex, mediaId)) {
            return true
        }
        // An ID-only fallback cannot distinguish multiple occurrences of the same song.
        // Preserve the logical index rather than attaching the player to the wrong occurrence.
        val occurrences = progressiveQueue.snapshot()?.tracks?.count { it.id.toString() == mediaId } ?: 0
        return occurrences == 1 && progressiveQueue.updateCurrent(mediaId)
    }

    /** Remove historical manual entries from the shared logical and Media3 timelines.
     * All Previous controls then follow the regular listening order without a UI-specific override.
     */
    private fun pruneConsumedQueueHistory(snapshot: ProgressiveQueueSnapshot) {
        val removed = snapshot.consumedHistoryIndices(skipPlayedQueueHistory)
        if (removed.isEmpty()) return
        val start = snapshot.materializedStartIndex
        if (player.mediaItemCount != snapshot.materializedEndExclusive - start ||
            player.currentMediaItemIndex != snapshot.currentIndex - start
        ) return
        // Verify every materialized occurrence before changing either timeline. Descending
        // indices preserve the window mapping even when several manual songs just played.
        if (removed.any { index ->
                index >= start &&
                    player.getMediaItemAt(index - start).queueOccurrenceId() != snapshot.occurrenceIds[index]
            }
        ) return
        for (index in removed) {
            if (progressiveQueue.removeOccurrence(snapshot.occurrenceIds[index]) && index >= start) {
                player.removeMediaItem(index - start)
            }
        }
        schedulePersist()
    }

    private fun expandProgressiveWindow() {
        if (isExpandingWindow || player.mediaItemCount == 0) return
        if (progressiveQueue.snapshot() == null) return
        if (!syncLogicalCurrentFromPlayer()) {
            // A transient Media3 timeline mismatch must never discard the logical queue.
            Log.w(TAG, "Media3 window/current item mismatch; preserving the queue")
            return
        }
        isExpandingWindow = true
        try {
            val snapshot = progressiveQueue.snapshot() ?: return
            pruneConsumedQueueHistory(snapshot)
            val removeCount = progressiveQueue.trimMaterializedHistory()
            if (removeCount > 0 && removeCount <= player.currentMediaItemIndex) {
                player.removeMediaItems(0, removeCount)
            }

            progressiveQueue.claimGeneratedRefill()?.let { batch ->
                serviceScope.launch {
                    val loaded = runCatching { playbackCatalog.availableTracks(batch.ids) }.getOrDefault(emptyList())
                    val byId = loaded.associateBy { it.id }
                    if (progressiveQueue.appendGeneratedBatch(batch, batch.ids.mapNotNull(byId::get))) {
                        if (player.playbackState == Player.STATE_ENDED) {
                            val remaining = progressiveQueue.snapshot()
                            when {
                                remaining == null -> Unit
                                remaining.currentIndex < remaining.tracks.lastIndex ->
                                    resumeLogicalNextAfterWindowEnd()
                                remaining.pendingGeneratedIds.isNotEmpty() ->
                                    expandProgressiveWindow()
                                else -> startNextQueueCycle()
                            }
                        } else {
                            expandProgressiveWindow()
                        }
                        schedulePersist()
                    }
                }
            }
            val forward = progressiveQueue.takeForwardBatchIfNeeded()
            if (forward.isNotEmpty()) {
                val policy = progressiveQueue.snapshot() ?: snapshot
                val end = policy.materializedEndExclusive
                player.addMediaItems(policy.mediaItems(end - forward.size, end))
            }

            val backward = progressiveQueue.takeBackwardBatchIfNeeded()
            if (backward.isNotEmpty()) {
                val policy = progressiveQueue.snapshot() ?: snapshot
                val start = policy.materializedStartIndex
                player.addMediaItems(0, policy.mediaItems(start, start + backward.size))
            }
        } finally {
            isExpandingWindow = false
        }
    }

    private fun handlePlaybackFailure(error: PlaybackException) {
        if (activeCrossfade != null) cancelCrossfade("active player error")
        val currentItem = player.currentMediaItem
        val mediaId = currentItem?.mediaId
        val uri = currentItem?.localConfiguration?.uri
        val isTelegramStream = uri?.scheme == TDLIB_SCHEME
        val identityFailure = isTelegramStream && isTelegramIdentityFailure(error)
        Log.w(
            TAG,
            "Media3 failure: ${error.errorCodeName} (${error.errorCode}), source=${uri?.scheme}",
            error,
        )
        // An invalid numeric ID is not evidence that the original message was deleted.
        // Avoid a redundant GetMessage alongside the targeted identity recovery.
        if (isTelegramStream && !identityFailure && mediaId != null && uri != null) {
            investigateDeletedTelegramSource(mediaId, uri)
        }

        if (mediaId != null && uri != null && isOwnedPlaybackFile(uri) &&
            remoteFallbackMediaId != mediaId
        ) {
            remoteFallbackMediaId = mediaId
            val shouldResume = player.playWhenReady
            val failedUri = uri
            playbackRetryJob?.cancel()
            playbackRetryJob = serviceScope.launch {
                val trackId = runCatching { UUID.fromString(mediaId) }.getOrNull()
                val remote = trackId?.let {
                    runCatching { remotePlaybackResolver.prepareRemoteForPlayback(it) }
                        .onFailure { Log.w(TAG, "Failed to recover a local copy via Telegram", it) }
                        .getOrNull()
                }
                if (player.currentMediaItem?.mediaId != mediaId ||
                    player.currentMediaItem?.localConfiguration?.uri != failedUri
                ) return@launch
                if (remote != null) {
                    Log.w(TAG, "Replacing failed managed local source with Telegram streaming: $mediaId", error)
                    progressiveQueue.replacePlayableSource(remote.id, remote)
                    player.replaceMediaItem(
                        player.currentMediaItemIndex,
                        remote.toMediaItem(
                            currentPlaybackMode(), currentRepeatMode(),
                            player.currentMediaItem?.queueOccurrenceId(),
                        ),
                    )
                    player.prepare()
                    if (shouldResume) player.play()
                } else {
                    // An invalid saved copy may also have lost its Telegram origin.
                    // Re-check the original before deciding that the queue is stuck.
                    val missing = trackId?.let { id ->
                        runCatching {
                            withContext(Dispatchers.IO) {
                                remotePlaybackResolver.confirmDeletedSource(id)
                            }
                        }.getOrDefault(false)
                    } ?: false
                    if (missing) {
                        investigateDeletedTelegramSource(mediaId, failedUri, alreadyConfirmed = true)
                    } else {
                        Log.w(TAG, "Unable to recover failed local audio; preserving the queue", error)
                        player.pause()
                    }
                }
                schedulePersist()
            }
            return
        }

        if (isTelegramStream && mediaId != null) {
            val failedOccurrence = currentItem?.queueOccurrenceId()
            if (!keepTelegramPlaybackRetryForOccurrence(
                    retryMediaId, retryOccurrenceId, mediaId, failedOccurrence,
                )
            ) {
                clearPlaybackRetry()
                retryMediaId = mediaId
                retryOccurrenceId = failedOccurrence
            }
            if (retryCount < MAX_REMOTE_PLAYBACK_RETRIES) {
                retryCount += 1
                val attempt = retryCount
                val shouldResume = player.playWhenReady
                val failedUri = uri
                val resumePositionMs = player.currentPosition.coerceAtLeast(0L)
                playbackRetryJob?.cancel()
                Log.w(
                    TAG,
                    "Telegram playback failed for $mediaId; retrying attempt $attempt/$MAX_REMOTE_PLAYBACK_RETRIES",
                    error,
                )
                playbackRetryJob = serviceScope.launch {
                    // Only the identity failure needs an immediate GetFile validation.
                    // Other transient errors retain their bounded retry backoff.
                    if (!identityFailure) delay(REMOTE_PLAYBACK_RETRY_BASE_DELAY_MS * attempt)
                    if (missingSourceMediaId == mediaId) missingSourceCheckJob?.join()
                    // A new queue occurrence wins even when it references the same song.
                    if (failedUri == null ||
                        !isStillFailedSource(mediaId, failedUri, failedOccurrence)
                    ) return@launch
                    val trackId = runCatching { UUID.fromString(mediaId) }.getOrNull()
                    val refreshed = trackId?.let { id ->
                        runCatching {
                            if (identityFailure) remotePlaybackResolver.recoverTelegramIdentity(id)
                            else remotePlaybackResolver.prepareForPlayback(id)
                        }.onFailure { Log.w(TAG, "Unable to refresh Telegram playback source", it) }
                            .getOrNull()
                    }
                    if (!isStillFailedSource(mediaId, failedUri, failedOccurrence)) return@launch
                    if (refreshed != null && refreshed.contentUri != failedUri.toString()) {
                        // Prefer an existing verified local copy. Otherwise refresh only
                        // the originating Telegram message and its numeric file ID.
                        progressiveQueue.replacePlayableSource(refreshed.id, refreshed)
                        player.replaceMediaItem(
                            player.currentMediaItemIndex,
                            refreshed.toMediaItem(
                                currentPlaybackMode(), currentRepeatMode(),
                                player.currentMediaItem?.queueOccurrenceId(),
                            ),
                        )
                        if (resumePositionMs > 0L) player.seekTo(resumePositionMs)
                    }
                    // An unchanged URI may succeed after a transient TDLib state race,
                    // but cannot spin forever: the retry budget survives replacement.
                    val stillWantsPlayback = player.playWhenReady
                    player.prepare()
                    if (shouldResume && stillWantsPlayback) player.play()
                }
                schedulePersist()
                return
            }
        }

        Log.w(TAG, "Playback failed; keeping the current queue item selected", error)
        clearPlaybackRetry()
        player.pause()
        if (sleepTimer.state.value.mode == SleepTimerMode.END_OF_TRACK) {
            serviceScope.launch { completeSleepTimer(SleepTimerTerminationReason.END_OF_TRACK_PLAYBACK_ERROR) }
        }
        schedulePersist()
    }

    private suspend fun handleConfirmedDeletedTelegramSource(trackId: UUID) {
        val id = trackId.toString()
        val previousItem = player.currentMediaItem
        // Another source (e.g. a saved audio file or another Telegram message)
        // can keep the canonical song playable. Never delete that copy.
        val alternative = runCatching { playbackCatalog.playableTrack(trackId) }.getOrNull()
        val sameStaleUri = previousItem?.mediaId == id &&
            previousItem.localConfiguration?.uri?.scheme == TDLIB_SCHEME &&
            previousItem.localConfiguration?.uri?.toString() == alternative?.contentUri
        if (alternative != null && !sameStaleUri) {
            progressiveQueue.replacePlayableSource(trackId, alternative)
            if (previousItem?.mediaId == id &&
                previousItem.localConfiguration?.uri?.toString() != alternative.contentUri
            ) {
                val wasPlaying = player.playWhenReady
                player.replaceMediaItem(
                    player.currentMediaItemIndex,
                    alternative.toMediaItem(
                        currentPlaybackMode(), currentRepeatMode(), previousItem.queueOccurrenceId(),
                    ),
                )
                player.prepare()
                if (wasPlaying) player.play()
                schedulePersist()
            } else if (previousItem?.mediaId != id) {
                syncProgressiveFutureInPlace()
            }
            return
        }

        if (previousItem?.mediaId == id) {
            val uri = previousItem.localConfiguration?.uri ?: return
            investigateDeletedTelegramSource(id, uri, alreadyConfirmed = true)
            return
        }
        if (progressiveQueue.removeUnavailableTrack(trackId)) {
            // Keep the current song and its Media3 decoder untouched.
            syncProgressiveFutureInPlace()
            schedulePersist()
        }
    }

    /**
     * Ordinary buffering/TDLib errors are recoverable and must not remove songs.
     * Only a separate source lookup confirming deletion removes the failed occurrence.
     * The notice stays visible for five seconds before the next track starts.
     */
    private fun investigateDeletedTelegramSource(
        mediaId: String,
        failedUri: android.net.Uri,
        alreadyConfirmed: Boolean = false,
    ) {
        if (missingSourceMediaId == mediaId && missingSourceCheckJob?.isActive == true &&
            !alreadyConfirmed
        ) return
        // A positive deletion notification supersedes a slower in-flight
        // network check; otherwise the stale stream could keep buffering.
        missingSourceCheckJob?.cancel()
        missingSourceMediaId = mediaId
        val trackId = runCatching { UUID.fromString(mediaId) }.getOrNull() ?: return
        val expectedOccurrence = player.currentMediaItem?.queueOccurrenceId()
        val wasPlaying = player.playWhenReady
        missingSourceCheckJob = serviceScope.launch {
            val confirmed = try {
                alreadyConfirmed || withContext(Dispatchers.IO) {
                    remotePlaybackResolver.confirmDeletedSource(trackId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Telegram source verification failed; retaining queue item", failure)
                false
            }
            if (!confirmed || !isStillFailedSource(mediaId, failedUri, expectedOccurrence)) return@launch

            // A download row can vanish before Media3 stops loading its cached URI.
            // Stop the player immediately (which closes the blocking TDLib
            // DataSource), then leave the selected item visible for the notice.
            // Do not let another stream retry run during the five-second hold.
            clearPlaybackRetry()
            player.pause()
            player.stop()
            val title = player.currentMediaItem?.mediaMetadata?.title?.toString()
                ?.takeIf(String::isNotBlank) ?: "This song"
            queueActionFeedbackBus.emit(QueueActionKind.SOURCE_DELETED, title)
            delay(DELETED_SOURCE_NOTICE_MS)
            if (!isStillFailedSource(mediaId, failedUri, expectedOccurrence)) return@launch

            val snapshot = progressiveQueue.snapshot()
            if (snapshot == null) {
                // Older saved sessions use a plain Media3 playlist rather than
                // ProgressiveQueue. Removing the download row alone must not
                // leave its current MediaItem selected in that legacy timeline.
                val index = player.currentMediaItemIndex
                if (index in 0 until player.mediaItemCount &&
                    player.getMediaItemAt(index).mediaId == mediaId
                ) {
                    val hasNext = index < player.mediaItemCount - 1
                    if (hasNext) {
                        player.removeMediaItem(index)
                        player.prepare()
                        if (wasPlaying) player.play()
                    } else {
                        player.clearMediaItems()
                    }
                    schedulePersist()
                }
                return@launch
            }
            val currentOccurrence = snapshot.occurrenceIds.getOrNull(snapshot.currentIndex)
            if (currentOccurrence == null ||
                (expectedOccurrence != null && expectedOccurrence != currentOccurrence)
            ) return@launch

            val hasSuccessor = snapshot.tracks.drop(snapshot.currentIndex + 1)
                .any { it.id != trackId }
            if (!progressiveQueue.removeUnavailableTrack(trackId)) return@launch
            val nextSnapshot = progressiveQueue.snapshot()
            missingSourceCheckJob = null
            missingSourceMediaId = null
            if (!hasSuccessor || nextSnapshot == null) {
                // Never replay a previous history item as the "next" song.
                progressiveQueue.clear()
                player.clearMediaItems()
            } else {
                val plan = progressiveQueue.resetWindow()
                val updated = progressiveQueue.snapshot() ?: return@launch
                player.repeatMode = updated.repeatMode.toPlayerRepeatMode(progressive = true)
                player.setMediaItems(updated.mediaItems(), plan.startIndexInWindow, 0L)
                player.prepare()
                if (wasPlaying) player.play()
            }
            schedulePersist()
        }
    }

    private fun isStillFailedSource(
        mediaId: String,
        uri: android.net.Uri,
        expectedOccurrence: UUID?,
    ): Boolean {
        val current = player.currentMediaItem ?: return false
        return current.mediaId == mediaId &&
            current.localConfiguration?.uri == uri &&
            (expectedOccurrence == null || current.queueOccurrenceId() == expectedOccurrence)
    }

    private fun isOwnedPlaybackFile(uri: android.net.Uri): Boolean {
        if (uri.scheme != "file") return false
        val path = uri.path ?: return false
        return runCatching {
            val parent = File(path).canonicalFile.parentFile
            parent == File(filesDir, "offline").canonicalFile ||
                parent == File(filesDir, "playback-cache").canonicalFile
        }.getOrDefault(false)
    }

    private fun clearPlaybackRetry() {
        playbackRetryJob?.cancel()
        playbackRetryJob = null
        retryMediaId = null
        retryOccurrenceId = null
        retryCount = 0
    }

    private fun applyGain() {
        player.volume = PlaybackGainCoordinator.resolve(
            PlaybackGainState(
                userBaseVolume = 1f,
                normalizationGainDb = normalizationGainDb,
                equalizerPeakBoostDb = equalizerPeakBoostDb,
                sleepTimerGain = sleepTimerGain,
                crossfadeGain = activeCrossfadeGain(),
            ),
        ).playerVolume
    }

    private fun refreshNormalizationGain() {
        normalizationRefreshJob?.cancel()
        if (!normalizationEnabled) {
            normalizationGainDb = 0f
            applyGain()
            return
        }
        val mediaId = player.currentMediaItem?.mediaId
        val trackId = mediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (trackId == null) {
            normalizationGainDb = 0f
            applyGain()
            return
        }
        val replayGain = selectedAudioMetadata()?.let(ReplayGainMetadataParser::parse)
        if (replayGain != null) {
            normalizationGainDb = replayGain.suggestedGainDb
            applyGain()
            normalizationRefreshJob = serviceScope.launch(Dispatchers.IO) {
                runCatching { loudnessNormalization.persistReplayGain(trackId, replayGain) }
            }
            return
        }
        if (!localAudioAnalysisEnabled) {
            normalizationGainDb = 0f
            applyGain()
            return
        }
        normalizationRefreshJob = serviceScope.launch {
            val analysis = runCatching { loudnessNormalization.fallbackAnalysis(trackId) }.getOrNull()
            if (player.currentMediaItem?.mediaId == mediaId && normalizationEnabled) {
                normalizationGainDb = analysis?.suggestedGainDb ?: 0f
                applyGain()
            }
        }
    }

    private fun selectedAudioMetadata(target: ExoPlayer = player): Metadata? {
        target.currentTracks.groups.forEach { group ->
            if (group.type != C.TRACK_TYPE_AUDIO) return@forEach
            for (index in 0 until group.length) {
                if (group.isTrackSelected(index)) return group.getTrackFormat(index).metadata
            }
        }
        return null
    }

    private suspend fun completeSleepTimer(reason: SleepTimerTerminationReason) {
        // The timer is an independent, user-requested stop: never undo it when a
        // microphone that happened to be active later closes.
        cancelAutoResumeForUserIntent()
        if (activeCrossfade != null) cancelCrossfade("sleep timer completed")
        val mediaId = player.currentMediaItem?.mediaId
        val position = player.currentPosition.coerceAtLeast(0L)
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
            ?: player.currentMediaItem?.mediaMetadata?.durationMs?.coerceAtLeast(0L)
            ?: 0L
        player.pause()
        sleepTimer.complete(reason, mediaId, position, duration)
        sleepTimerGain = 1f
        applyGain()
        schedulePersist()
    }

    private fun activeCrossfadeGain(): Float {
        val runtime = activeCrossfade ?: return 1f
        val startedAt = runtime.startedAtElapsedRealtimeMs ?: return 1f
        if (runtime.overlapDurationMs <= 0L) return 1f
        val progress = (
            (SystemClock.elapsedRealtime() - startedAt).toFloat() /
                runtime.overlapDurationMs.toFloat()
        ).coerceIn(0f, 1f)
        val gains = CrossfadePolicy.gains(progress)
        return when (player) {
            runtime.outgoing -> gains.outgoing
            runtime.incoming -> gains.incoming
            else -> 1f
        }
    }

    private fun tickCrossfade() {
        // Wall-clock overlap calculations assume normal-speed music. At custom speeds
        // prefer correct rate and gapless single-player transitions over a mistimed fade.
        if (player.playbackParameters.speed != 1f) {
            if (activeCrossfade != null) cancelCrossfade("non-normal playback speed")
            return
        }
        if (isRestoring || crossfadeDurationSeconds == 0) {
            if (crossfadeDurationSeconds == 0 && activeCrossfade != null) {
                cancelCrossfade("crossfade disabled")
            }
            return
        }

        val runtime = activeCrossfade
        if (runtime == null) {
            maybePrepareCrossfade()
            return
        }

        val tracked = if (runtime.identitySwitched) runtime.incoming else runtime.outgoing
        if (player !== tracked) {
            cancelCrossfade("authoritative player changed")
            return
        }
        if (queueMediaIds(tracked) != runtime.queueMediaIds) {
            cancelCrossfade("queue changed during overlap")
            return
        }
        val expectedMediaId = if (runtime.identitySwitched) runtime.incomingMediaId else runtime.outgoingMediaId
        if (tracked.currentMediaItem?.mediaId != expectedMediaId) {
            cancelCrossfade("active item changed during overlap")
            return
        }
        if (runtime.incoming.playerError != null) {
            cancelCrossfade("incoming preload failed")
            return
        }

        if (runtime.focusPausedIncoming) return
        val startedAt = runtime.startedAtElapsedRealtimeMs
        if (startedAt == null) {
            if (!runtime.outgoing.isPlaying) {
                cancelCrossfade("outgoing playback paused before overlap")
                return
            }
            val outgoingRemaining = currentRemainingMs(runtime.outgoing)
            if (runtime.incoming.playbackState == Player.STATE_READY) {
                resolveIncomingReplayGain(runtime)
                val thresholdMs =
                    CrossfadePolicy.sanitizeSeconds(crossfadeDurationSeconds) * 1_000L
                if (outgoingRemaining <= thresholdMs) {
                    val incomingDuration = resolvedDurationMs(runtime.incoming)
                        .takeIf { it > 0L }
                        ?: runtime.incomingDurationMs
                    val overlapMs = CrossfadePolicy.effectiveOverlapMs(
                        crossfadeDurationSeconds,
                        outgoingRemaining,
                        incomingDuration,
                    )
                    if (overlapMs <= 0L) {
                        cancelCrossfade("insufficient overlap window")
                        return
                    }
                    runtime.overlapDurationMs = overlapMs
                    runtime.incoming.volume = 0f
                    runtime.incoming.play()
                    runtime.startedAtElapsedRealtimeMs = SystemClock.elapsedRealtime()
                }
            } else if (
                outgoingRemaining <=
                CrossfadePolicy.MIN_REAL_OVERLAP_MS + CrossfadePolicy.TRACK_GUARD_MS
            ) {
                cancelCrossfade("incoming player was not ready in time")
            }
            return
        }

        val progress = (
            (SystemClock.elapsedRealtime() - startedAt).toFloat() /
                runtime.overlapDurationMs.coerceAtLeast(1L).toFloat()
        ).coerceIn(0f, 1f)
        applyCrossfadeVolumes(runtime, progress)

        if (!runtime.identitySwitched && CrossfadePolicy.switchIdentity(progress)) {
            if (!switchCrossfadeIdentity(runtime)) {
                cancelCrossfade("media session player handoff failed")
                return
            }
        }
        if (progress >= 1f) finishCrossfade(runtime)
    }

    private fun maybePrepareCrossfade() {
        val active = player
        if (!active.isPlaying || active.mediaItemCount < 2) return
        if (sleepTimer.state.value.active || equalizer.state.value.enabled) return
        if (currentRepeatMode() == RepeatMode.ONE) return

        val currentIndex = active.currentMediaItemIndex
        val nextIndex = currentIndex + 1
        if (currentIndex !in 0 until active.mediaItemCount || nextIndex !in 0 until active.mediaItemCount) return

        val outgoingItem = active.getMediaItemAt(currentIndex)
        val incomingItem = active.getMediaItemAt(nextIndex)
        if (!isCrossfadeLocal(outgoingItem) || !isCrossfadeLocal(incomingItem)) return

        val outgoingDuration = resolvedDurationMs(active)
        val incomingDuration = incomingItem.mediaMetadata.durationMs?.coerceAtLeast(0L) ?: 0L
        val capability = CrossfadePolicy.capability(
            configuredSeconds = crossfadeDurationSeconds,
            currentLocallyReadable = true,
            nextLocallyReadable = true,
            equalizerEnabled = false,
            sleepTimerActive = false,
            repeatMode = currentRepeatMode(),
            currentDurationMs = outgoingDuration,
            nextDurationMs = incomingDuration,
        )
        if (!capability.supported) return

        val requestedMs = CrossfadePolicy.sanitizeSeconds(crossfadeDurationSeconds) * 1_000L
        val remainingMs = currentRemainingMs(active)
        if (remainingMs > requestedMs + CrossfadePolicy.PRELOAD_LEAD_MS) return
        if (remainingMs <= CrossfadePolicy.MIN_REAL_OVERLAP_MS) return

        val queueItems = (0 until active.mediaItemCount).map(active::getMediaItemAt)
        val incoming = buildPlayer(handleAudioFocus = false)
        val runtime = CrossfadeRuntime(
            outgoing = active,
            incoming = incoming,
            outgoingMediaId = outgoingItem.mediaId,
            incomingMediaId = incomingItem.mediaId,
            incomingTrackId = runCatching { UUID.fromString(incomingItem.mediaId) }.getOrNull(),
            incomingDurationMs = incomingDuration,
            queueMediaIds = queueItems.map { it.queueOccurrenceId()?.toString() ?: it.mediaId },
            outgoingNormalizationGainDb = normalizationGainDb,
        )
        activeCrossfade = runtime
        incoming.repeatMode = active.repeatMode
        incoming.volume = 0f
        incoming.setMediaItems(queueItems, nextIndex, 0L)
        incoming.prepare()
        resolveIncomingFallbackNormalization(runtime)
    }

    private fun resolveIncomingFallbackNormalization(runtime: CrossfadeRuntime) {
        if (!normalizationEnabled || !localAudioAnalysisEnabled) return
        val trackId = runtime.incomingTrackId ?: return
        serviceScope.launch {
            val analysis = runCatching { loudnessNormalization.fallbackAnalysis(trackId) }.getOrNull()
            if (activeCrossfade === runtime && !runtime.replayGainResolved && normalizationEnabled) {
                runtime.incomingNormalizationGainDb = analysis?.suggestedGainDb ?: 0f
            }
        }
    }

    private fun resolveIncomingReplayGain(runtime: CrossfadeRuntime) {
        if (!normalizationEnabled || runtime.replayGainResolved) return
        val analysis = selectedAudioMetadata(runtime.incoming)?.let(ReplayGainMetadataParser::parse) ?: return
        runtime.replayGainResolved = true
        runtime.incomingNormalizationGainDb = analysis.suggestedGainDb
        runtime.incomingTrackId?.let { trackId ->
            serviceScope.launch(Dispatchers.IO) {
                runCatching { loudnessNormalization.persistReplayGain(trackId, analysis) }
            }
        }
    }

    private fun applyCrossfadeVolumes(runtime: CrossfadeRuntime, progress: Float) {
        val gains = CrossfadePolicy.gains(progress)
        val outgoingNormalization = if (normalizationEnabled) runtime.outgoingNormalizationGainDb else 0f
        val incomingNormalization = if (normalizationEnabled) runtime.incomingNormalizationGainDb else 0f
        runtime.outgoing.volume = PlaybackGainCoordinator.resolve(
            PlaybackGainState(
                normalizationGainDb = outgoingNormalization,
                crossfadeGain = gains.outgoing,
            ),
        ).playerVolume
        runtime.incoming.volume = PlaybackGainCoordinator.resolve(
            PlaybackGainState(
                normalizationGainDb = incomingNormalization,
                crossfadeGain = gains.incoming,
            ),
        ).playerVolume
    }

    private fun switchCrossfadeIdentity(runtime: CrossfadeRuntime): Boolean {
        if (activeCrossfade !== runtime || runtime.identitySwitched) return activeCrossfade === runtime
        val outgoing = runtime.outgoing
        val incoming = runtime.incoming

        outgoing.removeListener(playerListener)
        val switched = runCatching {
            mediaSession.setPlayer(incoming)
        }.isSuccess
        if (!switched) {
            outgoing.addListener(playerListener)
            return false
        }

        player = incoming
        incoming.addListener(playerListener)
        runtime.identitySwitched = true
        updateAcousticOpportunity(incoming, disrupted = true)
        // Crossfade switches ExoPlayer identity without an AUTO media-item transition.
        // This is the equivalent of finishing the outgoing Queue occurrence.
        progressiveQueue.consumeFixedOccurrence(lastTransitionOccurrenceId)
        syncLogicalCurrentFromPlayer()
        if (incoming.isPlaying) {
            progressiveQueue.consumeCurrentFixed()
            acknowledgeAudibleTrack(incoming.currentMediaItem?.mediaId)
        }
        lastTransitionOccurrenceId = progressiveQueue.snapshot()?.let { snapshot ->
            snapshot.occurrenceIds.getOrNull(snapshot.currentIndex)
        }
        // MediaSession.setPlayer() does not invoke onMediaItemTransition on our
        // newly attached listener; publish and schedule the same one-shot retry.
        publishLiveSongTransition()
        runtime.focusBridge = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (activeCrossfade !== runtime) return
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
                    suspendCrossfadeForAudioFocus(runtime)
                } else if (playWhenReady) {
                    resumeCrossfadeAfterAudioFocus(runtime)
                } else if (!playWhenReady) {
                    runtime.focusPausedIncoming = false
                    incoming.pause()
                    cancelCrossfade("outgoing audio-focus owner paused")
                }
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                if (activeCrossfade !== runtime) return
                if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
                    suspendCrossfadeForAudioFocus(runtime)
                } else if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                    resumeCrossfadeAfterAudioFocus(runtime)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (activeCrossfade === runtime) {
                    incoming.pause()
                    cancelCrossfade("outgoing audio-focus owner failed")
                }
            }
        }.also(outgoing::addListener)

        normalizationGainDb = if (normalizationEnabled) runtime.incomingNormalizationGainDb else 0f
        runCatching { audioVisualizer.attachToAudioSession(incoming.audioSessionId) }
        runCatching { equalizer.attachToAudioSession(incoming.audioSessionId) }
        runCatching { audioVisualizer.analyze(incoming.currentMediaItem?.localConfiguration?.uri?.toString()) }
        syncLogicalCurrentFromPlayer()
        if (skipPlayedQueueHistory) expandProgressiveWindow()
        refreshFavoriteState()
        refreshMediaButtons()
        schedulePersist()
        return true
    }

    private fun suspendCrossfadeForAudioFocus(runtime: CrossfadeRuntime) {
        if (!runtime.focusPausedIncoming) {
            runtime.focusPausedIncoming = true
            runtime.focusPausedAtMs = SystemClock.elapsedRealtime()
            runtime.incoming.pause()
        }
    }

    private fun resumeCrossfadeAfterAudioFocus(runtime: CrossfadeRuntime) {
        if (!runtime.focusPausedIncoming ||
            !runtime.outgoing.playWhenReady ||
            runtime.outgoing.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
        ) return
        runtime.focusPausedIncoming = false
        runtime.focusPausedAtMs?.let { pausedAt ->
            runtime.startedAtElapsedRealtimeMs = runtime.startedAtElapsedRealtimeMs?.plus(
                SystemClock.elapsedRealtime() - pausedAt,
            )
        }
        runtime.focusPausedAtMs = null
        runtime.incoming.play()
    }

    private fun finishCrossfade(runtime: CrossfadeRuntime) {
        if (activeCrossfade !== runtime) return
        if (!runtime.identitySwitched && !switchCrossfadeIdentity(runtime)) {
            cancelCrossfade("unable to finish identity handoff")
            return
        }
        handoffAudioFocusAndReleaseOutgoing(runtime)
        activeCrossfade = null
        applyGain()
        expandProgressiveWindow()
        refreshNormalizationGain()
        schedulePersist()
    }

    private fun cancelCrossfade(reason: String) {
        val runtime = activeCrossfade ?: return
        activeCrossfade = null
        Log.d(TAG, "Crossfade fallback: " + reason)
        if (runtime.identitySwitched) {
            handoffAudioFocusAndReleaseOutgoing(runtime)
            player = runtime.incoming
        } else {
            runtime.incoming.pause()
            runtime.incoming.release()
            player = runtime.outgoing
        }
        applyGain()
    }

    private fun handoffAudioFocusAndReleaseOutgoing(runtime: CrossfadeRuntime) {
        runtime.focusBridge?.let(runtime.outgoing::removeListener)
        runtime.focusBridge = null
        runCatching { runtime.incoming.setAudioAttributes(playbackAudioAttributes, true) }
        runCatching { runtime.incoming.setHandleAudioBecomingNoisy(true) }
        runtime.outgoing.pause()
        runtime.outgoing.release()
    }

    private fun queueMediaIds(target: ExoPlayer): List<String> =
        (0 until target.mediaItemCount).map { index ->
            target.getMediaItemAt(index).let { it.queueOccurrenceId()?.toString() ?: it.mediaId }
        }

    private fun isCrossfadeLocal(item: androidx.media3.common.MediaItem): Boolean = when (
        item.localConfiguration?.uri?.scheme?.lowercase()
    ) {
        "file", "content", "android.resource" -> true
        else -> false
    }

    private fun resolvedDurationMs(target: ExoPlayer): Long =
        target.duration
            .takeIf { it != C.TIME_UNSET && it > 0L }
            ?: target.currentMediaItem?.mediaMetadata?.durationMs?.coerceAtLeast(0L)
            ?: 0L

    private fun currentRemainingMs(target: ExoPlayer): Long =
        (resolvedDurationMs(target) - target.currentPosition.coerceAtLeast(0L)).coerceAtLeast(0L)

    private fun toggleSystemShuffle() {
        if (activeCrossfade != null) cancelCrossfade("shuffle changed")
        if (player.mediaItemCount == 0) return
        val active = progressiveQueue.snapshot()
        if (active != null && syncLogicalCurrentFromPlayer()) {
            val refreshed = progressiveQueue.snapshot() ?: return
            val nextMode = if (refreshed.playbackMode == PlaybackMode.PURE_SHUFFLE) {
                PlaybackMode.ORDERED
            } else {
                PlaybackMode.PURE_SHUFFLE
            }
            serviceScope.launch {
                val sourceIds = refreshed.sourceTrackIds.ifEmpty { refreshed.tracks.map { it.id } }
                val loaded = runCatching { playbackCatalog.availableTracks(sourceIds) }.getOrDefault(emptyList())
                val excluded = refreshed.tracks.indices
                    .filter { it > refreshed.currentIndex && refreshed.origins[it] == dev.behradhz.meowzix.domain.playback.QueueItemOrigin.MANUAL }
                    .mapTo(hashSetOf()) { refreshed.tracks[it].id }
                excluded += refreshed.tracks[refreshed.currentIndex].id
                val future = loaded.filterNot { it.id in excluded }
                var seed: Long? = null
                val desiredFuture = if (nextMode == PlaybackMode.PURE_SHUFFLE) {
                    PureShuffleEngine.newCycle(future.indices.toList()).let { cycle ->
                        seed = cycle.seed
                        cycle.order.map(future::get)
                    }
                } else {
                    val order = runCatching { playbackCatalog.availableTracks().map { it.id } }.getOrDefault(emptyList())
                    val rank = order.withIndex().associate { it.value to it.index }
                    future.sortedBy { rank[it.id] ?: Int.MAX_VALUE }
                }
                progressiveQueue.replaceFuture(
                    desiredFuture.take(ProgressiveQueue.GENERATED_BATCH_SIZE), nextMode, seed,
                    sourceIds = sourceIds,
                    pendingIds = desiredFuture.drop(ProgressiveQueue.GENERATED_BATCH_SIZE).map { it.id },
                )
                syncProgressiveFutureInPlace()
                refreshMediaButtons()
            }
            return
        }

        val nextMode = if (currentPlaybackMode() == PlaybackMode.PURE_SHUFFLE) PlaybackMode.ORDERED else PlaybackMode.PURE_SHUFFLE
        val currentIndex = player.currentMediaItemIndex.coerceAtLeast(0)
        val currentId = player.currentMediaItem?.mediaId
        serviceScope.launch {
            val desiredFutureIds = when (nextMode) {
                PlaybackMode.PURE_SHUFFLE -> {
                    val ids = (currentIndex + 1 until player.mediaItemCount)
                        .map { player.getMediaItemAt(it).mediaId }
                    PureShuffleEngine.newCycle(ids.indices.toList()).order.map(ids::get)
                }
                else -> {
                    val orderedIds = runCatching { playbackCatalog.availableTracks().map { it.id.toString() } }.getOrDefault(emptyList())
                    val rank = orderedIds.withIndex().associate { it.value to it.index }
                    (currentIndex + 1 until player.mediaItemCount)
                        .map { player.getMediaItemAt(it).mediaId }
                        .sortedBy { rank[it] ?: Int.MAX_VALUE }
                }
            }
            desiredFutureIds.forEachIndexed { offset, desiredMediaId ->
                val destination = currentIndex + 1 + offset
                val sourceIndex = (destination until player.mediaItemCount)
                    .firstOrNull { player.getMediaItemAt(it).mediaId == desiredMediaId }
                    ?: return@forEachIndexed
                if (sourceIndex != destination) player.moveMediaItem(sourceIndex, destination)
            }
            updateQueuePolicyMetadata(nextMode, currentRepeatMode())
            if (currentId != player.currentMediaItem?.mediaId) {
                player.seekTo(currentIndex.coerceAtMost(player.mediaItemCount - 1), player.currentPosition)
            }
            refreshMediaButtons()
        }
    }

    private fun cycleSystemRepeat() {
        if (activeCrossfade != null) cancelCrossfade("repeat changed")
        val next = when (currentRepeatMode()) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        val progressive = progressiveQueue.snapshot() != null
        if (progressive) {
            progressiveQueue.updateRepeatMode(next)
            player.repeatMode = next.toPlayerRepeatMode(progressive = true)
            // Progressive queue state is authoritative. Do not replace the active MediaItem merely
            // to update policy metadata, because that can cause an audible rebuffering step.
            schedulePersist()
        } else {
            player.repeatMode = next.toPlayerRepeatMode(progressive = false)
            updateQueuePolicyMetadata(currentPlaybackMode(), next)
        }
        refreshMediaButtons()
    }

    private fun toggleSystemFavorite() {
        val trackId = player.currentMediaItem?.mediaId
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return
        serviceScope.launch {
            try {
                // A track transition must never collect the entire 10k-track library just to
                // resolve a single favorite. The playback catalog is already UUID-indexed.
                val track = playbackCatalog.browseTrack(trackId) ?: return@launch
                val favorite = !track.favorite
                libraryRepository.setFavorite(trackId, favorite)
                if (player.currentMediaItem?.mediaId == trackId.toString()) {
                    currentFavorite = favorite
                    refreshMediaButtons()
                    updateLiveSongCard()
                    refreshPlaybackWidget()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
            }
        }
    }

    private fun refreshFavoriteState() {
        val trackId = player.currentMediaItem?.mediaId
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (trackId == null) {
            currentFavorite = false
            refreshMediaButtons()
            updateLiveSongCard()
            return
        }
        serviceScope.launch {
            val favorite = try {
                playbackCatalog.browseTrack(trackId)?.favorite == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            // An older lookup must not overwrite the favorite state of a newer track.
            if (player.currentMediaItem?.mediaId == trackId.toString()) {
                currentFavorite = favorite
                refreshMediaButtons()
                updateLiveSongCard()
                refreshPlaybackWidget()
            }
        }
    }

    private fun updateQueuePolicyMetadata(playbackMode: PlaybackMode, repeatMode: RepeatMode) {
        for (index in 0 until player.mediaItemCount) {
            player.replaceMediaItem(index, player.getMediaItemAt(index).withQueuePolicy(playbackMode, repeatMode))
        }
    }

    private fun currentPlaybackMode(): PlaybackMode =
        progressiveQueue.snapshot()?.playbackMode
            ?: player.takeIf { it.mediaItemCount > 0 }?.getMediaItemAt(0)?.playbackMode()
            ?: PlaybackMode.ORDERED

    private fun currentRepeatMode(): RepeatMode =
        progressiveQueue.snapshot()?.repeatMode
            ?: player.takeIf { it.mediaItemCount > 0 }?.getMediaItemAt(0)?.repeatMode()
            ?: when (player.repeatMode) {
                Player.REPEAT_MODE_ONE -> RepeatMode.ONE
                Player.REPEAT_MODE_ALL -> RepeatMode.ALL
                else -> RepeatMode.OFF
            }

    /**
     * Phase 1: publish the saved (small) Media3 window immediately. This prepares
     * the active song and makes its metadata visible without reading the Catalog.
     * Phase 2 runs after that initial player/UI update and resolves only saved
     * logical IDs, prioritizing the next ten and previous three.
     */
    private suspend fun restoreSession() {
        // Codec decoding and merge-journal reads must not run on the UI thread.
        val loaded = withContext(Dispatchers.IO) { stateStore.load() }
        skipPlayedQueueHistory = settingsRepository.playbackPreferenceSettings.first().skipPlayedQueueHistory
        val saved = if (skipPlayedQueueHistory) loaded.withoutConsumedQueueHistory() else loaded
        if (player.mediaItemCount != 0 || saved.items.isEmpty()) {
            isRestoring = false
            return
        }
        val initial = saved.items.mapIndexed { windowIndex, item ->
            val logicalIndex = saved.materializedStartIndex + windowIndex
            val occurrence = saved.logicalOccurrenceIds.getOrNull(logicalIndex)
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            item.toMediaItem(saved.playbackMode, saved.repeatMode, occurrence)
        }
        // The Media3 restore snapshot already contains the currently playing URI.
        // Do not wait for Room or re-prepare this item when the Queue is hydrated.
        player.repeatMode = saved.repeatMode.toPlayerRepeatMode(progressive = false)
        player.setMediaItems(initial, saved.currentIndex.coerceIn(initial.indices), saved.positionMs)
        player.prepare()
        if (saved.logicalMediaIds.isNotEmpty()) {
            pendingDeferredQueueRestore = saved
            deferredQueueRestoreJob?.cancel()
            deferredQueueRestoreJob = serviceScope.launch {
                // Let the newly prepared track, controller and first UI frame run first.
                delay(250L)
                try {
                    restoreLogicalQueueAfterInitialPlayback(saved)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Never destroy the saved full Queue on a temporary DB failure.
                    Log.w(TAG, "Deferred Queue restore failed; preserving saved session", error)
                }
            }
        }
        isRestoring = false
    }

    private fun savedWindowStillActive(saved: PersistedPlaybackSession): Boolean =
        pendingDeferredQueueRestore === saved &&
            progressiveQueue.snapshot() == null &&
            activeCrossfade == null &&
            currentPlaybackMode() == saved.playbackMode &&
            currentRepeatMode() == saved.repeatMode &&
            persistedWindowMatches(saved, (0 until player.mediaItemCount).map { index ->
                val item = player.getMediaItemAt(index)
                Triple(item.mediaId, item.localConfiguration?.uri?.toString(), item.queueOccurrenceId())
            })

    private suspend fun restoreLogicalQueueAfterInitialPlayback(saved: PersistedPlaybackSession) {
        val plan = withContext(Dispatchers.Default) { DeferredQueueRestorePlan.from(saved) }
            ?: return

        // All Room/source work is off-main. The saved Media3 window remains usable
        // throughout, including seek, pause and ordinary Next/Previous navigation.
        val available = withContext(Dispatchers.IO) {
            val resolved = LinkedHashMap<UUID, PlayableTrack>()
            for (batch in plan.batches) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                playbackCatalog.availableTracks(batch).forEach { resolved[it.id] = it }
            }
            resolved
        }

        if (pendingDeferredQueueRestore !== saved) return
        if (!savedWindowStillActive(saved)) {
            // User replaced/reordered the playback timeline during hydration.
            // Their new session wins over this stale disk snapshot.
            pendingDeferredQueueRestore = null
            schedulePersist()
            return
        }

        val windowIndex = player.currentMediaItemIndex
        val originalIndex = saved.materializedStartIndex + windowIndex
        val currentId = plan.logicalIds.getOrNull(originalIndex) ?: return
        if (player.currentMediaItem?.mediaId != currentId.toString()) return

        // Keep saved window positions stable even if a cached source disappeared.
        // Their last playable URI is already in Media3; normal missing-source
        // handling can skip/fallback when that occurrence is actually selected.
        saved.items.forEachIndexed { index, old ->
            val live = player.getMediaItemAt(index).toPersistedPlaybackItem() ?: old
            val id = runCatching { UUID.fromString(live.mediaId) }.getOrNull()
                ?: return@forEachIndexed
            available.putIfAbsent(id, PlayableTrack(
                id = id,
                title = live.title,
                artist = live.artist,
                album = null,
                durationMs = live.durationMs,
                artworkRef = live.artworkUri,
                contentUri = live.uri,
            ))
        }
        if (currentId !in available) return

        val restored = progressiveQueue.restore(
            orderedTrackIds = plan.logicalIds,
            availableTracks = available,
            requestedCurrentIndex = originalIndex,
            requestedMaterializedStartIndex = saved.materializedStartIndex,
            requestedMaterializedEndExclusive = saved.materializedEndExclusive,
            mode = saved.playbackMode,
            repeat = saved.repeatMode,
            seed = saved.shuffleSeed,
            requestedOrigins = saved.logicalOrigins,
            requestedOccurrenceIds = saved.logicalOccurrenceIds.mapNotNull {
                runCatching { UUID.fromString(it) }.getOrNull()
            }.takeIf { it.size == saved.logicalMediaIds.size },
            requestedGroupIds = saved.logicalGroupIds.map { id ->
                id?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            }.takeIf { it.size == saved.logicalMediaIds.size },
            requestedGroups = saved.logicalGroups.mapNotNull {
                runCatching {
                    dev.behradhz.meowzix.domain.playback.QueueGroup(
                        UUID.fromString(it.id),
                        dev.behradhz.meowzix.domain.playback.QueueGroupKind.valueOf(it.kind),
                        it.title,
                    )
                }.getOrNull()
            },
            sourceIds = saved.sourceMediaIds.mapNotNull {
                runCatching { UUID.fromString(it) }.getOrNull()
            },
            pendingIds = saved.pendingMediaIds.mapNotNull {
                runCatching { UUID.fromString(it) }.getOrNull()
            },
            generatedStartedCount = saved.generatedStarted,
            nextGenerationThreshold = saved.nextGenerationAt,
            requestedConsumedOccurrenceIds = saved.consumedFixedOccurrenceIds.mapNotNull {
                runCatching { UUID.fromString(it) }.getOrNull()
            }.toSet(),
            requestedFixedCurrentOccurrenceId = saved.fixedCurrentOccurrenceId?.let {
                runCatching { UUID.fromString(it) }.getOrNull()
            },
            requestedExplorationOccurrences = saved.explorationOccurrenceIds.mapNotNull {
                runCatching { UUID.fromString(it) }.getOrNull()
            }.toSet(),
            requestedPendingExplorationTrackIds = saved.pendingExplorationMediaIds.mapNotNull {
                runCatching { UUID.fromString(it) }.getOrNull()
            }.toSet(),
        )
        if (!restored) return
        val snapshot = progressiveQueue.snapshot()
        if (snapshot?.tracks?.getOrNull(snapshot.currentIndex)?.id != currentId) {
            progressiveQueue.clear()
            return
        }

        pendingDeferredQueueRestore = null
        lastTransitionOccurrenceId = snapshot.occurrenceIds.getOrNull(snapshot.currentIndex)
        // This only replaces upcoming items. It never resets Media3's current item,
        // playWhenReady, playback position or audio decoder.
        syncProgressiveFutureInPlace()
        if (skipPlayedQueueHistory) expandProgressiveWindow()
        refreshMediaButtons()
        refreshPlaybackWidget()
        schedulePersist()
    }

    private fun schedulePersist() {
        if (isRestoring) return
        pendingDeferredQueueRestore?.let { saved ->
            if (savedWindowStillActive(saved)) {
                // Save a seek/pause cursor without overwriting unhydrated Queue topology.
                val mediaId = player.currentMediaItem?.mediaId
                val positionMs = player.currentPosition.coerceAtLeast(0L)
                serviceScope.launch(Dispatchers.IO) {
                    stateStore.savePosition(mediaId, positionMs)
                }
                return
            }
            // An explicit user edit supersedes unfinished disk restoration.
            pendingDeferredQueueRestore = null
            deferredQueueRestoreJob?.cancel()
        }
        persistJob?.cancel()
        persistJob = serviceScope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            persistSafely()
        }
    }

    private suspend fun persistSafely() {
        try {
            persistNow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
        }
    }

    private suspend fun persistPositionSafely() {
        try {
            stateStore.savePosition(
                mediaId = player.currentMediaItem?.mediaId,
                positionMs = player.currentPosition.coerceAtLeast(0),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
        }
    }

    private suspend fun persistNow() {
        val items = (0 until player.mediaItemCount).mapNotNull { player.getMediaItemAt(it).toPersistedPlaybackItem() }
        val logical = progressiveQueue.snapshot()
        stateStore.save(
            PersistedPlaybackSession(
                items = items,
                currentIndex = player.currentMediaItemIndex.coerceAtLeast(0),
                positionMs = player.currentPosition.coerceAtLeast(0),
                playbackMode = currentPlaybackMode(),
                repeatMode = currentRepeatMode(),
                logicalMediaIds = logical?.tracks?.map { it.id.toString() }.orEmpty(),
                logicalCurrentIndex = logical?.currentIndex ?: -1,
                materializedStartIndex = logical?.materializedStartIndex ?: 0,
                materializedEndExclusive = logical?.materializedEndExclusive ?: items.size,
                shuffleSeed = logical?.shuffleSeed,
                logicalOrigins = logical?.origins.orEmpty(),
                logicalOccurrenceIds = logical?.occurrenceIds?.map(UUID::toString).orEmpty(),
                logicalGroupIds = logical?.groupIds?.map { it?.toString() }.orEmpty(),
                logicalGroups = logical?.groups?.values?.map {
                    dev.behradhz.meowzix.playback.persistence.PersistedQueueGroup(
                        it.id.toString(), it.kind.name, it.title
                    )
                }.orEmpty(),
                sourceMediaIds = logical?.sourceTrackIds?.map(UUID::toString).orEmpty(),
                pendingMediaIds = logical?.pendingGeneratedIds?.map(UUID::toString).orEmpty(),
                generatedStarted = logical?.generatedStarted ?: 0,
                nextGenerationAt = logical?.nextGenerationAt ?: 90,
                consumedFixedOccurrenceIds = logical?.consumedFixedOccurrenceIds?.map(UUID::toString)?.toSet().orEmpty(),
                fixedCurrentOccurrenceId = logical?.fixedCurrentOccurrenceId?.toString(),
                explorationOccurrenceIds = logical?.explorationOccurrences?.map(UUID::toString)?.toSet().orEmpty(),
                pendingExplorationMediaIds = logical?.pendingExplorationTrackIds?.map(UUID::toString)?.toSet().orEmpty(),
            ),
        )
    }

    /**
     * Replaces only the materialized future items after a progressive mode change. The current
     * MediaItem remains attached to ExoPlayer, so changing shuffle never calls setMediaItems or
     * prepare on the track that is already playing.
     */
    private fun syncProgressiveFutureInPlace() {
        val snapshot = progressiveQueue.snapshot() ?: return
        val playerCurrentIndex = player.currentMediaItemIndex
        if (playerCurrentIndex !in 0 until player.mediaItemCount) return

        val logicalFutureStart = snapshot.currentIndex + 1
        val logicalFutureEnd = snapshot.materializedEndExclusive
            .coerceIn(logicalFutureStart, snapshot.tracks.size)
        val desiredFuture = snapshot.mediaItems(logicalFutureStart, logicalFutureEnd)
        val playerFutureStart = playerCurrentIndex + 1

        if (playerFutureStart < player.mediaItemCount) {
            player.removeMediaItems(playerFutureStart, player.mediaItemCount)
        }
        if (desiredFuture.isNotEmpty()) {
            player.addMediaItems(desiredFuture)
        }
        player.repeatMode = snapshot.repeatMode.toPlayerRepeatMode(progressive = true)
        schedulePersist()
    }

    private fun rebuildProgressiveWindow() {
        val snapshot = progressiveQueue.snapshot() ?: return
        val currentId = player.currentMediaItem?.mediaId
        progressiveQueue.updateCurrent(currentId)
        val position = player.currentPosition.coerceAtLeast(0)
        val shouldResume = player.playWhenReady
        val plan = progressiveQueue.resetWindow()
        val refreshed = progressiveQueue.snapshot() ?: snapshot
        player.repeatMode = refreshed.repeatMode.toPlayerRepeatMode(progressive = true)
        player.setMediaItems(
            refreshed.mediaItems(),
            plan.startIndexInWindow,
            position,
        )
        player.prepare()
        if (shouldResume) player.play()
        schedulePersist()
    }

    /**
     * The Media3 player contains only a sliding subset of the logical queue. If
     * it reaches ENDED before the logical list is exhausted, continue at exactly
     * the next pre-committed occurrence instead of manufacturing another shuffle.
     */
    private fun resumeLogicalNextAfterWindowEnd() {
        if (player.playbackState != Player.STATE_ENDED) return
        val state = progressiveQueue.snapshot() ?: return
        val nextIndex = state.currentIndex + 1
        if (nextIndex !in state.tracks.indices) return

        val playWhenReady = player.playWhenReady
        val plan = progressiveQueue.jumpTo(nextIndex) ?: return
        player.repeatMode = state.repeatMode.toPlayerRepeatMode(progressive = true)
        player.setMediaItems(
            requireNotNull(progressiveQueue.snapshot()).mediaItems(),
            plan.startIndexInWindow,
            0L,
        )
        player.prepare()
        if (playWhenReady) player.play()
        schedulePersist()
    }

    private fun startNextQueueCycle() {
        if (isChangingQueueCycle || player.mediaItemCount == 0) return
        val progressive = progressiveQueue.snapshot()
        if (progressive != null) {
            // STATE_ENDED can mean the bounded Media3 window ended, NOT that the
            // full Next list ended. Keep its existing order and successor.
            if (progressive.currentIndex < progressive.tracks.lastIndex) {
                resumeLogicalNextAfterWindowEnd()
                return
            }
            if (progressive.pendingGeneratedIds.isNotEmpty()) {
                expandProgressiveWindow()
                return
            }
            // A fresh shuffle is allowed only after a full repeat-all cycle.
            if (!progressive.mayBeginAnotherCycle()) return
            isChangingQueueCycle = true
            serviceScope.launch {
                try {
                    val shouldContinue = progressive.repeatMode == RepeatMode.ALL && player.playWhenReady
                    val previousLast = progressive.tracks.getOrNull(progressive.currentIndex)
                    val candidateIds = progressive.sourceTrackIds
                    val candidates = if (candidateIds.isNotEmpty()) {
                        runCatching { playbackCatalog.availableTracks(candidateIds) }.getOrDefault(emptyList())
                    } else progressive.tracks
                    if (candidates.isEmpty()) return@launch
                    var seed: Long? = progressive.shuffleSeed
                    val nextOrder = when (progressive.playbackMode) {
                        PlaybackMode.PURE_SHUFFLE -> {
                            val byId = candidates.associateBy { it.id }
                            PureShuffleEngine.newCycle(
                                candidates.map { it.id }.distinct(),
                                previousLastItem = previousLast?.id,
                            ).let { cycle ->
                                seed = cycle.seed
                                cycle.order.mapNotNull(byId::get)
                            }
                        }
                        PlaybackMode.ORDERED, PlaybackMode.SMART_SHUFFLE -> candidates
                    }
                    val initial = if (candidateIds.isNotEmpty()) {
                        nextOrder.take(ProgressiveQueue.GENERATED_BATCH_SIZE)
                    } else nextOrder
                    val plan = progressiveQueue.start(
                        orderedTracks = initial,
                        requestedStartIndex = 0,
                        mode = progressive.playbackMode,
                        repeat = progressive.repeatMode,
                        seed = seed,
                        sourceIds = candidateIds,
                        pendingIds = if (candidateIds.isNotEmpty()) nextOrder.drop(initial.size).map { it.id }
                            else emptyList(),
                    )
                    player.repeatMode = Player.REPEAT_MODE_OFF
                    player.setMediaItems(
                        requireNotNull(progressiveQueue.snapshot()).mediaItems(),
                        plan.startIndexInWindow,
                        0,
                    )
                    player.prepare()
                    if (shouldContinue) player.play()
                    schedulePersist()
                } finally {
                    isChangingQueueCycle = false
                }
            }
            return
        }

        startNextLegacyPureShuffleCycle()
    }

    private fun startNextLegacyPureShuffleCycle() {
        if (isChangingQueueCycle || player.mediaItemCount == 0) return
        val currentItems = (0 until player.mediaItemCount).map(player::getMediaItemAt)
        val playbackMode = currentItems.first().playbackMode()
        if (playbackMode != PlaybackMode.PURE_SHUFFLE) return
        // STATE_ENDED is reached at the end of this exact queue. Capture the terminal item
        // before dispatching an asynchronous restart; currentMediaItem/currentIndex can
        // already have advanced or reset by the time the coroutine is scheduled.
        val previousLastItem = currentItems.last()
        isChangingQueueCycle = true
        serviceScope.launch {
            try {
                val repeatMode = currentItems.first().repeatMode()
                val shouldContinue = repeatMode == RepeatMode.ALL && player.playWhenReady
                if (repeatMode != RepeatMode.ALL) return@launch
                // A legacy/controller-provided queue is already the authoritative eligible set.
                // Expanding it through the whole library at the cycle boundary can block playback,
                // leak unrelated tracks into a selected collection, and violates Pure Shuffle's
                // collection isolation. Re-permute exactly the current canonical queue instead.
                val nextCycle = PureShuffleEngine.newCycle(currentItems, previousLastItem).order
                player.repeatMode = Player.REPEAT_MODE_OFF
                player.setMediaItems(nextCycle, 0, 0)
                player.prepare()
                if (shouldContinue) player.play()
                schedulePersist()
            } finally {
                isChangingQueueCycle = false
            }
        }
    }

    private data class CrossfadeRuntime(
        val outgoing: ExoPlayer,
        val incoming: ExoPlayer,
        val outgoingMediaId: String,
        val incomingMediaId: String,
        val incomingTrackId: UUID?,
        val incomingDurationMs: Long,
        val queueMediaIds: List<String>,
        val outgoingNormalizationGainDb: Float,
        var incomingNormalizationGainDb: Float = 0f,
        var replayGainResolved: Boolean = false,
        var overlapDurationMs: Long = 0L,
        var startedAtElapsedRealtimeMs: Long? = null,
        var identitySwitched: Boolean = false,
        var focusBridge: Player.Listener? = null,
        var focusPausedIncoming: Boolean = false,
        var focusPausedAtMs: Long? = null,
    )

    private companion object {
        const val TAG = "MeowzixPlayback"
        const val MAX_CAR_SEARCH_RESULTS = 200
        const val CAR_VOICE_CANDIDATES = 20
        const val TDLIB_SCHEME = "meowzix-tdlib"
        const val ACTION_OPEN_TELEGRAM_FORWARD = "dev.behradhz.meowzix.action.OPEN_TELEGRAM_FORWARD"
        const val ACTION_TOGGLE_SHUFFLE = LiveSongSessionActions.SHUFFLE
        const val ACTION_CYCLE_REPEAT = LiveSongSessionActions.REPEAT
        const val ACTION_TOGGLE_FAVORITE = LiveSongSessionActions.FAVORITE
        const val MAX_REMOTE_PLAYBACK_RETRIES = 3
        const val REMOTE_PLAYBACK_RETRY_BASE_DELAY_MS = 600L
        const val DELETED_SOURCE_NOTICE_MS = 5_000L
        const val FORWARD_INCREMENT_MS = 15_000L
        const val PERSIST_DEBOUNCE_MS = 250L
        const val POSITION_SAVE_INTERVAL_MS = 1_000L
        const val LIVE_SONG_TRANSITION_RETRY_MS = 10_000L
        const val SLEEP_TIMER_TICK_MS = 250L
        const val CROSSFADE_TICK_MS = 50L
    }
}

