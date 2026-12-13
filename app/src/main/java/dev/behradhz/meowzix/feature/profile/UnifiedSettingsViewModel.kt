package dev.behradhz.meowzix.feature.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.behradhz.meowzix.domain.backup.BackupOptions
import dev.behradhz.meowzix.domain.backup.BackupPreview
import dev.behradhz.meowzix.domain.backup.BackupRestoreResult
import dev.behradhz.meowzix.domain.backup.LocalBackupRepository
import dev.behradhz.meowzix.domain.downloads.DownloadRepository
import dev.behradhz.meowzix.domain.downloads.DownloadStatus
import dev.behradhz.meowzix.domain.downloads.ManagedStorageRepository
import dev.behradhz.meowzix.domain.downloads.ManagedStorageUsage
import dev.behradhz.meowzix.domain.history.ListeningHistoryRepository
import dev.behradhz.meowzix.domain.library.MusicLibraryRepository
import dev.behradhz.meowzix.domain.playback.PlaybackController
import dev.behradhz.meowzix.domain.playback.AudioVisualizerRepository
import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.playback.RepeatMode
import dev.behradhz.meowzix.playback.SleepTimerManager
import dev.behradhz.meowzix.data.recommendation.ResearchStudy
import dev.behradhz.meowzix.domain.recommendation.RecommendationFeedbackAction
import dev.behradhz.meowzix.domain.recommendation.RecommendationFeedbackRepository
import dev.behradhz.meowzix.domain.settings.AppearanceSettings
import dev.behradhz.meowzix.domain.settings.LibraryDisplaySettings
import dev.behradhz.meowzix.domain.settings.LibrarySelectionAction
import dev.behradhz.meowzix.domain.settings.ColorThemePreference
import dev.behradhz.meowzix.domain.settings.NetworkPlaybackSettings
import dev.behradhz.meowzix.domain.settings.PlaybackPreferenceSettings
import dev.behradhz.meowzix.domain.settings.SleepTimerPresetMode
import dev.behradhz.meowzix.domain.settings.PlayerAccentSource
import dev.behradhz.meowzix.domain.settings.PlayerSeekBarStyle
import dev.behradhz.meowzix.domain.settings.LauncherIconColorSource
import dev.behradhz.meowzix.domain.settings.LiveSongCardStyle
import dev.behradhz.meowzix.domain.settings.LiveSongSideAction
import dev.behradhz.meowzix.domain.settings.RecommendationPreferenceSettings
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.domain.settings.VolumeButtonShortcutMode
import dev.behradhz.meowzix.domain.settings.StoragePolicySettings
import dev.behradhz.meowzix.domain.settings.ThemePreference
import dev.behradhz.meowzix.domain.settings.WidgetThemeMode
import dev.behradhz.meowzix.widget.WidgetInstance
import dev.behradhz.meowzix.widget.WidgetInstancePreferences
import dev.behradhz.meowzix.widget.WidgetKind
import dev.behradhz.meowzix.widget.WidgetVisualStyle
import dev.behradhz.meowzix.domain.telegram.TelegramRepository
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import dev.behradhz.meowzix.data.repository.AutomaticTrackDeduplicator.ScanProgress

data class UnifiedSettingsState(
    val appearance: AppearanceSettings = AppearanceSettings(),
    val playback: PlaybackPreferenceSettings = PlaybackPreferenceSettings(),
    val recommendations: RecommendationPreferenceSettings = RecommendationPreferenceSettings(),
    val network: NetworkPlaybackSettings = NetworkPlaybackSettings(),
    val storage: StoragePolicySettings = StoragePolicySettings(),
    val libraryDisplay: LibraryDisplaySettings = LibraryDisplaySettings(),
)

data class FeedbackSettingRow(
    val trackId: UUID,
    val title: String,
    val action: RecommendationFeedbackAction,
)

data class DownloadSettingsSummary(
    val activeCount: Int = 0,
    val pinnedCount: Int = 0,
)

@HiltViewModel
class UnifiedSettingsViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val settings: SettingsRepository,
    private val history: ListeningHistoryRepository,
    private val feedback: RecommendationFeedbackRepository,
    private val backup: LocalBackupRepository,
    private val telegram: TelegramRepository,
    private val downloads: DownloadRepository,
    private val managedStorage: ManagedStorageRepository,
    private val playbackController: PlaybackController,
    private val audioVisualizerRepository: AudioVisualizerRepository,
    private val sleepTimer: SleepTimerManager,
    private val research: ResearchStudy,
    private val officialCommunity: dev.behradhz.meowzix.data.telegram.OfficialCommunityRepository,
    private val officialAnnouncementFeed: dev.behradhz.meowzix.data.telegram.OfficialAnnouncementFeed,
    library: MusicLibraryRepository,
    private val deduplicator: dev.behradhz.meowzix.data.repository.AutomaticTrackDeduplicator,
) : ViewModel() {
    private val _duplicateScanBusy = MutableStateFlow(false)
    val duplicateScanBusy = _duplicateScanBusy.asStateFlow()
    private val _duplicateScanStatus = MutableStateFlow("")
    val duplicateScanStatus = _duplicateScanStatus.asStateFlow()
    private val _duplicateScanProgress = MutableStateFlow<ScanProgress?>(null)
    val duplicateScanProgress = _duplicateScanProgress.asStateFlow()
    private val _duplicateScanStopping = MutableStateFlow(false)
    val duplicateScanStopping = _duplicateScanStopping.asStateFlow()
    private var duplicateScanJob: Job? = null

    fun scanDuplicates() {
        if (_duplicateScanBusy.value) return
        _duplicateScanBusy.value = true
        _duplicateScanStopping.value = false
        _duplicateScanProgress.value = null
        _duplicateScanStatus.value = "Finding duplicate candidates…"
        duplicateScanJob = viewModelScope.launch {
            try {
                val result = deduplicator.scanExistingDuplicates { progress ->
                    _duplicateScanProgress.value = progress
                }
                _duplicateScanStatus.value = if (result.remainingGroups > 0) {
                    "Merged ${result.merged} tracks. ${result.remainingGroups} exact groups remain (queue, transfers, undo or unverifiable files)."
                } else {
                    "Merged ${result.merged} tracks. No exact duplicate groups remain."
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                _duplicateScanStatus.value = "Scan canceled. Completed merges were kept. Tap Scan to resume remaining groups."
                throw cancelled
            } catch (_: Exception) {
                _duplicateScanStatus.value = "Scan interrupted. Some merges may already have completed."
            } finally {
                _duplicateScanProgress.value = null
                _duplicateScanStopping.value = false
                _duplicateScanBusy.value = false
            }
        }
    }

    fun cancelDuplicateScan() {
        if (!_duplicateScanBusy.value || _duplicateScanStopping.value) return
        _duplicateScanStopping.value = true
        duplicateScanJob?.cancel()
    }

    val researchEnrollment = research.enrollment.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val assignedResearchArm = research.assignedArm.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val researchSubmission = research.submission.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun prepareResearchAssignment() = launch {
        if (settings.appearanceSettings.first().spermerModeEnabled) research.prepareAssignment()
    }
    val announcements = officialAnnouncementFeed.announcements
    val announcementStatus = officialAnnouncementFeed.status

    suspend fun enrollResearch() = research.enroll()
    suspend fun withdrawResearch() = research.withdraw()
    suspend fun exportResearch(): ByteArray = research.exportPackage()
    suspend fun canShareResearch(): Boolean = research.enrollment.first() != null &&
        !settings.networkPlaybackSettings.first().offlineMode

    private val _communityBusy = MutableStateFlow(false)
    val communityBusy = _communityBusy.asStateFlow()
    private val _communityStatus = MutableStateFlow("")
    val communityStatus = _communityStatus.asStateFlow()
    private val _researchDeliveryStatus = MutableStateFlow("")
    val researchDeliveryStatus = _researchDeliveryStatus.asStateFlow()

    fun performOfficialAction(action: String) = launch {
        if (_communityBusy.value) return@launch
        _communityBusy.value = true
        val status = if (action == "send") _researchDeliveryStatus else _communityStatus
        status.value = if (action == "send") "Preparing and sending research ZIP…" else "Connecting…"
        try {
            check(!settings.networkPlaybackSettings.first().offlineMode)
            check(telegram.authState.value.step is dev.behradhz.meowzix.domain.telegram.TelegramAuthStep.Ready)
            when (action) {
                "start" -> status.value = deliveryLabel(officialCommunity.startBot(), "Bot start message sent to Telegram.")
                "channel" -> status.value = if (officialCommunity.joinChannel()) "Channel membership confirmed."
                    else "Join requested; membership not yet confirmed."
                "send" -> {
                    val enrollment = requireNotNull(research.enrollment.first())
                    check(research.submission.first() == null) { "Submission already started." }
                    val delivery = officialCommunity.sendResearch(
                        prepare = { research.exportPackage() },
                        reserveSubmission = { research.beginSubmission(enrollment) },
                    ) {
                        research.enrollment.first() == enrollment && research.collectionAllowed() &&
                            settings.appearanceSettings.first().spermerModeEnabled &&
                            !settings.networkPlaybackSettings.first().offlineMode
                    }
                    research.finishSubmission(enrollment,
                        confirmed = delivery == dev.behradhz.meowzix.domain.telegram.OfficialDelivery.CONFIRMED,
                        rejected = delivery == dev.behradhz.meowzix.domain.telegram.OfficialDelivery.REJECTED)
                    status.value = deliveryLabel(delivery, "ZIP sent to @MeowzixBot. Researcher receipt not yet available.")
                }
                else -> error("Unknown official action")
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            status.value = "Telegram request timed out. Check the bot or channel before trying again."
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            status.value = "Interrupted. Check Telegram before trying again."
            throw cancelled
        } catch (_: Exception) {
            status.value = "Could not complete the request. Check connection, identity and Telegram before retrying."
        } finally {
            _communityBusy.value = false
        }
    }

    private fun deliveryLabel(delivery: dev.behradhz.meowzix.domain.telegram.OfficialDelivery, confirmed: String): String =
        when (delivery) {
            dev.behradhz.meowzix.domain.telegram.OfficialDelivery.CONFIRMED -> confirmed
            dev.behradhz.meowzix.domain.telegram.OfficialDelivery.REJECTED -> "Telegram rejected the message. Check the bot chat."
            dev.behradhz.meowzix.domain.telegram.OfficialDelivery.UNKNOWN ->
                "Delivery not confirmed. Check the bot chat before retrying to avoid duplicates."
        }

    fun refreshAnnouncements() = launch { officialAnnouncementFeed.refresh(force = true) }

    val state = combine(
        settings.appearanceSettings,
        settings.playbackPreferenceSettings,
        settings.recommendationPreferenceSettings,
        settings.networkPlaybackSettings,
        settings.storagePolicySettings,
    ) { appearance, playback, recommendations, network, storage ->
        UnifiedSettingsState(appearance, playback, recommendations, network, storage)
    }.combine(settings.libraryDisplaySettings) { current, libraryDisplay ->
        current.copy(libraryDisplay = libraryDisplay)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UnifiedSettingsState())

    // Observed only while the lazy Playback settings section is composed.
    val seekBarPreviewPlayback = playbackController.state
    val seekBarPreviewSpectrum = audioVisualizerRepository.spectrum

    fun setSettingsPreviewCaptureEnabled(enabled: Boolean) =
        audioVisualizerRepository.setCaptureEnabled(enabled, clientId = "settings-preview")

    val sleepTimerState = sleepTimer.state
    val hasCurrentTrack = playbackController.state
        .map { it.currentTrack != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), playbackController.state.value.currentTrack != null)

    val telegramAuthState = telegram.authState
    val telegramSourceState = telegram.musicSourceState

    val activeFeedback = combine(feedback.feedback, library.observeTracks()) { rows, tracks ->
        val titles = tracks.associate { it.id to it.title }
        val now = Instant.now()
        rows.filter { it.isActive(now) }.map { row ->
            FeedbackSettingRow(row.trackId, titles[row.trackId] ?: "Unknown track", row.action)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val downloadSummary = downloads.observeDownloads().map { rows ->
        DownloadSettingsSummary(
            activeCount = rows.count {
                it.status == DownloadStatus.QUEUED ||
                    it.status == DownloadStatus.DOWNLOADING ||
                    it.status == DownloadStatus.PAUSED
            },
            pinnedCount = rows.count { it.pinned && it.status == DownloadStatus.COMPLETED },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DownloadSettingsSummary())

    private val _widgetInstances = MutableStateFlow<List<WidgetInstance>>(emptyList())
    val widgetInstances = _widgetInstances.asStateFlow()

    fun refreshWidgetInstances() {
        _widgetInstances.value = WidgetInstancePreferences.installed(appContext)
    }

    fun setInstanceTheme(instance: WidgetInstance, theme: WidgetThemeMode) {
        WidgetInstancePreferences.setTheme(appContext, instance.kind, instance.id, theme)
        refreshWidgetInstances()
    }

    fun setInstanceStyle(instance: WidgetInstance, style: WidgetVisualStyle) {
        WidgetInstancePreferences.setStyle(appContext, instance.kind, instance.id, style)
        refreshWidgetInstances()
    }
    fun setInstanceOpacity(instance: WidgetInstance, opacityPercent: Int) {
        WidgetInstancePreferences.setOpacity(
            appContext, instance.kind, instance.id, opacityPercent,
        )
        refreshWidgetInstances()
    }

    fun setInstanceRedIntensity(instance: WidgetInstance, percent: Int) {
        WidgetInstancePreferences.setRedIntensity(appContext, instance.kind, instance.id, percent)
        refreshWidgetInstances()
    }

    private val _storageUsage = MutableStateFlow<ManagedStorageUsage?>(null)
    val storageUsage = _storageUsage.asStateFlow()

    init {
        refreshWidgetInstances()
        refreshStorageUsage()
        launch { sleepTimer.restore() }
    }

    fun setTheme(value: ThemePreference) = launch {
        settings.setThemePreference(value)
        dev.behradhz.meowzix.widget.PlaybackWidgetProvider.requestAppearanceRefresh(appContext)
    }
    // Appearance of each installed widget is configured independently via WidgetInstancePreferences.
    fun setColorTheme(value: ColorThemePreference) = launch {
        settings.setColorThemePreference(value)
        dev.behradhz.meowzix.widget.PlaybackWidgetProvider.requestAppearanceRefresh(appContext)
    }
    fun setCustomColorSeed(argb: Int) = launch {
        settings.setCustomColorSeed(argb)
        dev.behradhz.meowzix.widget.PlaybackWidgetProvider.requestAppearanceRefresh(appContext)
    }
    fun setLyricsScale(value: Int) = launch { settings.setLyricsTextScalePercent(value) }
    fun setReduceMotion(value: Boolean) = launch { settings.setReduceMotion(value) }
    fun setPlayerAccentSource(source: PlayerAccentSource) = launch { settings.setPlayerAccentSource(source) }
    fun setPlayerSeekBarStyle(style: PlayerSeekBarStyle) = launch { settings.setPlayerSeekBarStyle(style) }
    fun setSpermerModeEnabled(enabled: Boolean) = launch { settings.setSpermerModeEnabled(enabled) }
    fun setHighlightExplorationInQueue(enabled: Boolean) = launch { settings.setHighlightExplorationInQueue(enabled) }
    fun setDefaultMode(value: PlaybackMode) = launch { settings.setDefaultPlaybackMode(value) }
    fun setDefaultRepeat(value: RepeatMode) = launch { settings.setDefaultRepeatMode(value) }
    fun setResume(value: Boolean) = launch { settings.setResumeOnLaunch(value) }
    fun setResumeAfterExternalAudio(value: Boolean) = launch { settings.setResumeAfterExternalAudio(value) }
    fun setPauseOnMicrophoneRecording(value: Boolean) = launch { settings.setPauseOnMicrophoneRecording(value) }
    fun setLiveSongCardEnabled(value: Boolean) = launch { settings.setLiveSongCardEnabled(value) }
    fun setLiveSongCardStyle(value: LiveSongCardStyle) = launch { settings.setLiveSongCardStyle(value) }
    fun setLiveSongLeftAction(value: LiveSongSideAction) = launch { settings.setLiveSongLeftAction(value) }
    fun setLiveSongRightAction(value: LiveSongSideAction) = launch { settings.setLiveSongRightAction(value) }
    fun setLoudnessNormalization(value: Boolean) = launch { settings.setLoudnessNormalizationEnabled(value) }
    fun setCrossfadeSeconds(value: Int) = launch { settings.setCrossfadeDurationSeconds(value) }
    fun setVolumeButtonTrackNavigationEnabled(enabled: Boolean) =
        launch { settings.setVolumeButtonTrackNavigationEnabled(enabled) }
    fun setSkipPlayedQueueHistory(enabled: Boolean) =
        launch { settings.setSkipPlayedQueueHistory(enabled) }
    fun setVolumeButtonShortcutMode(mode: VolumeButtonShortcutMode) =
        launch { settings.setVolumeButtonShortcutMode(mode) }
    fun setVolumeButtonDoubleTapWindowMs(windowMs: Int) =
        launch { settings.setVolumeButtonDoubleTapWindowMs(windowMs) }
    fun setSleepTimerFadeEnabled(value: Boolean) = launch { settings.setSleepTimerFadeEnabled(value) }
    fun setSleepTimerMinutes(minutes: Int) = launch {
        val bounded = minutes.coerceIn(5, 180)
        settings.saveSleepTimerPreset(SleepTimerPresetMode.DURATION, bounded)
        val fade = settings.playbackPreferenceSettings.first().sleepTimerFadeEnabled
        sleepTimer.setDuration(bounded * 60_000L, if (fade) SleepTimerManager.DEFAULT_FADE_MS else 0L)
    }
    fun setSleepTimerEndOfTrack() = launch {
        val mediaId = playbackController.state.value.currentTrack?.id?.toString() ?: return@launch
        settings.saveSleepTimerPreset(SleepTimerPresetMode.END_OF_TRACK, 30)
        val fade = settings.playbackPreferenceSettings.first().sleepTimerFadeEnabled
        sleepTimer.stopAtEndOfTrack(mediaId, if (fade) SleepTimerManager.DEFAULT_FADE_MS else 0L)
    }
    fun setSleepTimerEnabled(enabled: Boolean) = launch {
        if (!enabled) {
            sleepTimer.cancel()
            return@launch
        }
        val prefs = settings.playbackPreferenceSettings.first()
        val fadeMs = if (prefs.sleepTimerFadeEnabled) SleepTimerManager.DEFAULT_FADE_MS else 0L
        when (prefs.sleepTimerLastMode) {
            SleepTimerPresetMode.DURATION ->
                sleepTimer.setDuration(prefs.sleepTimerLastMinutes.coerceIn(5, 180) * 60_000L, fadeMs)
            SleepTimerPresetMode.END_OF_TRACK -> {
                val mediaId = playbackController.state.value.currentTrack?.id?.toString() ?: return@launch
                sleepTimer.stopAtEndOfTrack(mediaId, fadeMs)
            }
        }
    }
    fun extendSleepTimer(minutes: Int = 15) = launch { sleepTimer.extend(minutes.coerceAtLeast(1) * 60_000L) }
    fun shortenSleepTimer(minutes: Int = 15) = launch { sleepTimer.extend(-minutes.coerceAtLeast(1) * 60_000L) }
    fun cancelSleepTimer() = setSleepTimerEnabled(false)
    fun setArtistBalancedShuffle(value: Boolean) = launch { settings.setArtistBalancedShuffle(value) }
    fun setArtistShuffleAlpha(value: Float) = launch { settings.setArtistShuffleAlpha(value) }
    fun setSmart(value: Boolean) = launch {
        settings.setSmartRecommendationsEnabled(value)
        if (!value) history.discardActiveTracking()
    }
    fun setHighlightNewTelegramTracks(value: Boolean) = launch { settings.setHighlightNewTelegramTracks(value) }
    fun setLibrarySelectionDockSlot(slot: Int, action: LibrarySelectionAction) = launch {
        val current = settings.libraryDisplaySettings.first().selection
        settings.setLibrarySelectionSettings(current.setDockSlot(slot, action))
    }
    fun setLibrarySelectionMore(action: LibrarySelectionAction, enabled: Boolean) = launch {
        val current = settings.libraryDisplaySettings.first().selection
        settings.setLibrarySelectionSettings(current.setMoreEnabled(action, enabled))
    }
    fun moveLibrarySelectionMore(action: LibrarySelectionAction, targetIndex: Int) = launch {
        val current = settings.libraryDisplaySettings.first().selection
        settings.setLibrarySelectionSettings(current.moveMoreAction(action, targetIndex))
    }
    fun setExploration(value: Int) = launch { settings.setExplorationPercent(value) }
    fun setAudioAnalysis(value: Boolean) = launch { settings.setAudioAnalysisEnabled(value) }
    fun setDiagnostics(value: Boolean) = launch { settings.setDiagnosticsVisible(value) }
    fun setHistory(value: Boolean) = launch {
        settings.setListeningHistoryEnabled(value)
        if (!value) history.discardActiveTracking()
    }
    fun setWifiOnly(value: Boolean) = launch { settings.setWifiOnlyDownloads(value) }
    fun setPrefetch(value: Boolean) = launch { settings.setPrefetchEnabled(value) }
    fun setPrefetchOnMetered(value: Boolean) = launch { settings.setPrefetchOnMetered(value) }
    fun setCacheBudget(bytes: Long) = launch {
        settings.setTemporaryCacheBudgetBytes(bytes)
        _storageUsage.value = managedStorage.reconcileAndEnforceBudget()
    }
    fun clearHistory() = launch { history.clear() }
    fun resetPersonalization() = launch { research.withdraw(); history.resetPersonalization(); feedback.clearAll() }
    fun clearRecommendationFeedback() = launch { feedback.clearAll() }
    fun undoRecommendationFeedback(trackId: UUID, action: RecommendationFeedbackAction) =
        launch { feedback.undo(trackId, action) }

    fun syncTelegram() = telegram.syncSelectedSources()
    fun disconnectTelegram() = telegram.logout()

    fun clearTemporaryCache() = launch { _storageUsage.value = managedStorage.clearTemporaryCache() }
    fun refreshStorageUsage() = launch { _storageUsage.value = managedStorage.usage() }

    suspend fun exportBackup(includeHistory: Boolean): ByteArray = backup.export(BackupOptions(includeHistory))
    suspend fun previewBackup(bytes: ByteArray): BackupPreview = backup.preview(bytes)
    suspend fun restoreBackup(bytes: ByteArray): BackupRestoreResult {
        // Do not attribute imported listening events to this device's ongoing study.
        research.withdraw()
        return backup.restore(bytes)
    }

    private fun launch(block: suspend () -> Unit) = viewModelScope.launch { block() }
}
