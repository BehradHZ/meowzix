package dev.behradhz.meowzix.data.settings

import dev.behradhz.meowzix.data.recommendation.AudioFeaturePermission
import kotlinx.coroutines.sync.withLock

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.playback.RepeatMode
import dev.behradhz.meowzix.domain.settings.AppearanceSettings
import dev.behradhz.meowzix.domain.settings.ColorThemePreference
import dev.behradhz.meowzix.domain.settings.DEFAULT_CUSTOM_COLOR_SEED
import dev.behradhz.meowzix.domain.settings.DEFAULT_TEMPORARY_CACHE_BUDGET_BYTES
import dev.behradhz.meowzix.domain.settings.LibraryDisplaySettings
import dev.behradhz.meowzix.domain.settings.LibraryGroupMode
import dev.behradhz.meowzix.domain.settings.LibrarySortMode
import dev.behradhz.meowzix.domain.settings.LibrarySelectionAction
import dev.behradhz.meowzix.domain.settings.LibrarySelectionSettings
import dev.behradhz.meowzix.domain.settings.librarySelectionActionFromName
import dev.behradhz.meowzix.domain.settings.LauncherIconColorSource
import dev.behradhz.meowzix.domain.settings.NetworkPlaybackSettings
import dev.behradhz.meowzix.domain.settings.PlaybackPreferenceSettings
import dev.behradhz.meowzix.domain.settings.PlayerAccentSource
import dev.behradhz.meowzix.domain.settings.PlayerSeekBarStyle
import dev.behradhz.meowzix.domain.settings.LiveSongCardStyle
import dev.behradhz.meowzix.domain.settings.LiveSongSideAction
import dev.behradhz.meowzix.domain.settings.RecommendationPreferenceSettings
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.domain.settings.VolumeButtonShortcutMode
import dev.behradhz.meowzix.domain.settings.DEFAULT_VOLUME_DOUBLE_TAP_WINDOW_MS
import dev.behradhz.meowzix.domain.settings.MIN_VOLUME_DOUBLE_TAP_WINDOW_MS
import dev.behradhz.meowzix.domain.settings.MAX_VOLUME_DOUBLE_TAP_WINDOW_MS
import dev.behradhz.meowzix.domain.settings.SleepTimerPresetMode
import dev.behradhz.meowzix.domain.settings.StoragePolicySettings
import dev.behradhz.meowzix.domain.settings.TelegramForwardSettings
import dev.behradhz.meowzix.domain.settings.TelegramPlaylistSection
import dev.behradhz.meowzix.domain.settings.telegramPlaylistSectionKey
import dev.behradhz.meowzix.domain.settings.ThemePreference
import dev.behradhz.meowzix.domain.settings.WidgetThemeMode
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore by preferencesDataStore("settings")

@Singleton
class DataStoreSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : SettingsRepository {
    private val safeData = context.settingsDataStore.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }

    override val networkPlaybackSettings: Flow<NetworkPlaybackSettings> = safeData.map { values ->
        NetworkPlaybackSettings(
            offlineMode = values[OFFLINE_MODE] ?: false,
            wifiOnlyDownloads = values[WIFI_ONLY] ?: false,
            prefetchEnabled = values[PREFETCH] ?: true,
            prefetchOnMetered = values[PREFETCH_METERED] ?: false,
            listeningHistoryEnabled = values[LISTENING_HISTORY] ?: true,
        )
    }

    override val storagePolicySettings: Flow<StoragePolicySettings> = safeData.map { values ->
        StoragePolicySettings(
            temporaryCacheBudgetBytes = (values[TEMPORARY_CACHE_BUDGET_BYTES]
                ?: DEFAULT_TEMPORARY_CACHE_BUDGET_BYTES).coerceIn(MIN_TEMPORARY_CACHE_BUDGET_BYTES, MAX_TEMPORARY_CACHE_BUDGET_BYTES),
        )
    }

    override val telegramForwardSettings: Flow<TelegramForwardSettings> = safeData.map { values ->
        TelegramForwardSettings(
            includeSourceAttribution = values[FORWARD_INCLUDE_SOURCE] ?: true,
            keepCaption = values[FORWARD_KEEP_CAPTION] ?: true,
        )
    }

    override val collapsedTelegramPlaylistSections: Flow<Set<String>> = safeData.map { values ->
        values[COLLAPSED_TELEGRAM_PLAYLIST_SECTIONS].orEmpty()
    }

    override val telegramConnectReminderDismissed: Flow<Boolean> = safeData.map { values ->
        values[TELEGRAM_CONNECT_REMINDER_DISMISSED] ?: false
    }
    override val dismissedAnnouncementIds: Flow<Set<String>> = safeData.map { it[DISMISSED_ANNOUNCEMENTS].orEmpty() }
    override suspend fun dismissAnnouncement(id: String) {
        context.settingsDataStore.edit { p -> p[DISMISSED_ANNOUNCEMENTS] = p[DISMISSED_ANNOUNCEMENTS].orEmpty() + id }
    }

    override val libraryDisplaySettings: Flow<LibraryDisplaySettings> = safeData.map { values ->
        LibraryDisplaySettings(
            sortMode = values[LIBRARY_SORT_MODE].enumOrDefault(LibrarySortMode.RECENTLY_ADDED),
            groupMode = values[LIBRARY_GROUP_MODE].enumOrDefault(LibraryGroupMode.NONE),
            highlightNewTelegramTracks = values[HIGHLIGHT_NEW_TELEGRAM_TRACKS] ?: true,
            selection = LibrarySelectionSettings(
                dock = values[LIBRARY_SELECTION_DOCK]?.split(",")?.mapNotNull { name ->
                    librarySelectionActionFromName(name)
                } ?: LibrarySelectionSettings().dock,
                more = values[LIBRARY_SELECTION_MORE]?.split(",")?.mapNotNull { name ->
                    librarySelectionActionFromName(name)
                } ?: LibrarySelectionSettings().more,
                moreOrder = values[LIBRARY_SELECTION_MORE_ORDER]?.split(",")?.mapNotNull(::librarySelectionActionFromName)
                    ?: (values[LIBRARY_SELECTION_MORE]?.split(",")?.mapNotNull(::librarySelectionActionFromName)
                        ?: LibrarySelectionSettings().more),
            ).normalized(),
        )
    }

    override val appearanceSettings: Flow<AppearanceSettings> = safeData.map { values ->
        AppearanceSettings(
            theme = values[THEME].enumOrDefault(ThemePreference.SYSTEM),
            widgetTheme = values[WIDGET_THEME].enumOrDefault(WidgetThemeMode.APP),
            colorTheme = values[COLOR_THEME].enumOrDefault(ColorThemePreference.MEOWZIX),
            customColorSeed = (values[CUSTOM_COLOR_SEED] ?: DEFAULT_CUSTOM_COLOR_SEED) or (0xFF shl 24),
            lyricsTextScalePercent = (values[LYRICS_TEXT_SCALE] ?: 100).coerceIn(80, 160),
            reduceMotion = values[REDUCE_MOTION] ?: false,
            playerAccentSource = values[PLAYER_ACCENT_SOURCE].enumOrDefault(PlayerAccentSource.GLOBAL),
            playerSeekBarStyle = values[PLAYER_SEEKBAR_STYLE].enumOrDefault(PlayerSeekBarStyle.WAVEFORM),
            launcherIconSource = values[LAUNCHER_ICON_SOURCE].enumOrDefault(LauncherIconColorSource.APP_THEME),
            spermerModeEnabled = values[SPERMER_MODE_ENABLED] ?: false,
            highlightExplorationInQueue = values[HIGHLIGHT_EXPLORATION_IN_QUEUE] ?: false,
        )
    }

    override val playbackPreferenceSettings: Flow<PlaybackPreferenceSettings> = safeData.map { values ->
        PlaybackPreferenceSettings(
            defaultMode = values[DEFAULT_PLAYBACK_MODE].enumOrDefault(PlaybackMode.ORDERED),
            artistBalancedShuffle = values[ARTIST_BALANCED_SHUFFLE] ?: true,
            artistShuffleAlpha = (values[ARTIST_SHUFFLE_ALPHA] ?: 0.8f).takeIf(Float::isFinite)?.coerceIn(0.7f, 1f) ?: 0.8f,
            defaultRepeat = values[DEFAULT_REPEAT_MODE].enumOrDefault(RepeatMode.OFF),
            resumeOnLaunch = values[RESUME_ON_LAUNCH] ?: true,
            resumeAfterExternalAudio = values[RESUME_AFTER_EXTERNAL_AUDIO] ?: false,
            volumeButtonTrackNavigationEnabled = values[VOLUME_BUTTON_TRACK_NAVIGATION] ?: false,
            skipPlayedQueueHistory = values[SKIP_PLAYED_QUEUE_HISTORY] ?: false,
            volumeButtonShortcutMode = values[VOLUME_BUTTON_SHORTCUT_MODE]
                .enumOrDefault(VolumeButtonShortcutMode.HOLD),
            volumeButtonDoubleTapWindowMs = (values[VOLUME_BUTTON_DOUBLE_TAP_WINDOW_MS]
                ?: DEFAULT_VOLUME_DOUBLE_TAP_WINDOW_MS)
                .coerceIn(MIN_VOLUME_DOUBLE_TAP_WINDOW_MS, MAX_VOLUME_DOUBLE_TAP_WINDOW_MS),
            pauseOnMicrophoneRecording = values[PAUSE_ON_MICROPHONE_RECORDING] ?: false,
            playbackSpeed = (values[PLAYBACK_SPEED] ?: 1f).coerceIn(0.5f, 5f),
            liveSongCardEnabled = values[LIVE_SONG_CARD_ENABLED] ?: false,
            liveSongCardStyle = values[LIVE_SONG_CARD_STYLE].enumOrDefault(LiveSongCardStyle.MINIMAL),
            liveSongLeftAction = values[LIVE_SONG_LEFT_ACTION].enumOrDefault(LiveSongSideAction.PREVIOUS),
            liveSongRightAction = values[LIVE_SONG_RIGHT_ACTION].enumOrDefault(LiveSongSideAction.NEXT),
            loudnessNormalizationEnabled = values[LOUDNESS_NORMALIZATION] ?: false,
            crossfadeDurationSeconds = (values[CROSSFADE_SECONDS] ?: 0).coerceIn(0, 12),
            sleepTimerFadeEnabled = values[SLEEP_TIMER_FADE_ENABLED] ?: true,
            sleepTimerLastMode = values[SLEEP_TIMER_LAST_MODE].enumOrDefault(SleepTimerPresetMode.DURATION),
            sleepTimerLastMinutes = (values[SLEEP_TIMER_LAST_MINUTES] ?: 30).coerceIn(5, 180),
        )
    }

    override val recommendationPreferenceSettings: Flow<RecommendationPreferenceSettings> = safeData.map { values ->
        RecommendationPreferenceSettings(
            smartRecommendationsEnabled = values[SMART_RECOMMENDATIONS] ?: true,
            explorationPercent = (values[EXPLORATION_PERCENT] ?: 15).coerceIn(0, 50),
            audioAnalysisEnabled = values[AUDIO_ANALYSIS] ?: true,
            diagnosticsVisible = values[DIAGNOSTICS_VISIBLE] ?: false,
        )
    }

    override val recentShuffleTrackIds: Flow<List<UUID>> = safeData.map { values ->
        (values[RECENT_SHUFFLE_TRACK_IDS] ?: "").split(',').mapNotNull {
            runCatching { UUID.fromString(it) }.getOrNull()
        }
    }

    override suspend fun recordShuffleExposure(trackId: UUID) {
        context.settingsDataStore.edit { values ->
            // Keep the privacy gate atomic with the exposure write.
            if (values[SMART_RECOMMENDATIONS] == false) return@edit
            val recent = (values[RECENT_SHUFFLE_TRACK_IDS] ?: "").split(',')
                .filter { it.isNotBlank() && it != trackId.toString() }
            values[RECENT_SHUFFLE_TRACK_IDS] = (listOf(trackId.toString()) + recent.take(159)).joinToString(",")
        }
    }

    override suspend fun setArtistBalancedShuffle(enabled: Boolean) = set(ARTIST_BALANCED_SHUFFLE, enabled)
    override suspend fun setArtistShuffleAlpha(alpha: Float) {
        if (!alpha.isFinite()) return
        context.settingsDataStore.edit { it[ARTIST_SHUFFLE_ALPHA] = alpha.coerceIn(0.7f, 1f) }
    }

    override suspend fun setOfflineMode(enabled: Boolean) = set(OFFLINE_MODE, enabled)
    override suspend fun setWifiOnlyDownloads(enabled: Boolean) = set(WIFI_ONLY, enabled)
    override suspend fun setPrefetchEnabled(enabled: Boolean) = set(PREFETCH, enabled)
    override suspend fun setPrefetchOnMetered(enabled: Boolean) = set(PREFETCH_METERED, enabled)
    override suspend fun setListeningHistoryEnabled(enabled: Boolean) = set(LISTENING_HISTORY, enabled)
    override suspend fun dismissTelegramConnectReminder() = set(TELEGRAM_CONNECT_REMINDER_DISMISSED, true)
    override suspend fun setReduceMotion(enabled: Boolean) = set(REDUCE_MOTION, enabled)
    override suspend fun setPlayerAccentSource(source: PlayerAccentSource) = setEnum(PLAYER_ACCENT_SOURCE, source)
    override suspend fun setPlayerSeekBarStyle(style: PlayerSeekBarStyle) = setEnum(PLAYER_SEEKBAR_STYLE, style)
    override suspend fun setLauncherIconSource(source: LauncherIconColorSource) = setEnum(LAUNCHER_ICON_SOURCE, source)
    override suspend fun setSpermerModeEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { preferences ->
            preferences[SPERMER_MODE_ENABLED] = enabled
            if (!enabled) {
                // Exiting Spermer always restores the equalizer-style waveform
                // in the same atomic transaction as disabling the mode.
                preferences[PLAYER_SEEKBAR_STYLE] = PlayerSeekBarStyle.WAVEFORM.name
            }
        }
    }
    override suspend fun setHighlightExplorationInQueue(enabled: Boolean) = set(HIGHLIGHT_EXPLORATION_IN_QUEUE, enabled)
    override suspend fun setResumeOnLaunch(enabled: Boolean) = set(RESUME_ON_LAUNCH, enabled)
    override suspend fun setResumeAfterExternalAudio(enabled: Boolean) = set(RESUME_AFTER_EXTERNAL_AUDIO, enabled)
    override suspend fun setVolumeButtonTrackNavigationEnabled(enabled: Boolean) =
        set(VOLUME_BUTTON_TRACK_NAVIGATION, enabled)
    override suspend fun setSkipPlayedQueueHistory(enabled: Boolean) =
        set(SKIP_PLAYED_QUEUE_HISTORY, enabled)
    override suspend fun setVolumeButtonShortcutMode(mode: VolumeButtonShortcutMode) =
        setEnum(VOLUME_BUTTON_SHORTCUT_MODE, mode)
    override suspend fun setVolumeButtonDoubleTapWindowMs(windowMs: Int) {
        context.settingsDataStore.edit {
            it[VOLUME_BUTTON_DOUBLE_TAP_WINDOW_MS] = windowMs.coerceIn(
                MIN_VOLUME_DOUBLE_TAP_WINDOW_MS, MAX_VOLUME_DOUBLE_TAP_WINDOW_MS,
            )
        }
    }
    override suspend fun setPauseOnMicrophoneRecording(enabled: Boolean) = set(PAUSE_ON_MICROPHONE_RECORDING, enabled)
    override suspend fun setPlaybackSpeed(speed: Float) {
        if (!speed.isFinite()) return
        context.settingsDataStore.edit { it[PLAYBACK_SPEED] = speed.coerceIn(0.5f, 5f) }
    }
    override suspend fun setLiveSongCardEnabled(enabled: Boolean) = set(LIVE_SONG_CARD_ENABLED, enabled)
    override suspend fun setLiveSongCardStyle(style: LiveSongCardStyle) = setEnum(LIVE_SONG_CARD_STYLE, style)
    override suspend fun setLiveSongLeftAction(action: LiveSongSideAction) = setEnum(LIVE_SONG_LEFT_ACTION, action)
    override suspend fun setLiveSongRightAction(action: LiveSongSideAction) = setEnum(LIVE_SONG_RIGHT_ACTION, action)
    override suspend fun setLoudnessNormalizationEnabled(enabled: Boolean) = set(LOUDNESS_NORMALIZATION, enabled)
    override suspend fun setCrossfadeDurationSeconds(seconds: Int) {
        context.settingsDataStore.edit { it[CROSSFADE_SECONDS] = seconds.coerceIn(0, 12) }
    }
    override suspend fun setSleepTimerFadeEnabled(enabled: Boolean) = set(SLEEP_TIMER_FADE_ENABLED, enabled)
    override suspend fun saveSleepTimerPreset(mode: SleepTimerPresetMode, minutes: Int) {
        context.settingsDataStore.edit {
            it[SLEEP_TIMER_LAST_MODE] = mode.name
            if (mode == SleepTimerPresetMode.DURATION) it[SLEEP_TIMER_LAST_MINUTES] = minutes.coerceIn(5, 180)
        }
    }
    override suspend fun setSmartRecommendationsEnabled(enabled: Boolean): Unit = AudioFeaturePermission.mu.withLock {
        context.settingsDataStore.edit { values ->
            values[SMART_RECOMMENDATIONS] = enabled
            if (!enabled && values[DEFAULT_PLAYBACK_MODE] == PlaybackMode.SMART_SHUFFLE.name) {
                values[DEFAULT_PLAYBACK_MODE] = PlaybackMode.ORDERED.name
            }
        }
        Unit
    }
    override suspend fun setAudioAnalysisEnabled(enabled: Boolean) = AudioFeaturePermission.mu.withLock {
        set(AUDIO_ANALYSIS, enabled)
    }
    override suspend fun setDiagnosticsVisible(enabled: Boolean) = set(DIAGNOSTICS_VISIBLE, enabled)

    override suspend fun setTemporaryCacheBudgetBytes(bytes: Long) {
        context.settingsDataStore.edit { it[TEMPORARY_CACHE_BUDGET_BYTES] = bytes.coerceIn(MIN_TEMPORARY_CACHE_BUDGET_BYTES, MAX_TEMPORARY_CACHE_BUDGET_BYTES) }
    }

    override suspend fun setTelegramForwardDefaults(includeSourceAttribution: Boolean, keepCaption: Boolean) {
        context.settingsDataStore.edit {
            it[FORWARD_INCLUDE_SOURCE] = includeSourceAttribution
            it[FORWARD_KEEP_CAPTION] = if (includeSourceAttribution) true else keepCaption
        }
    }

    override suspend fun setLibrarySortMode(mode: LibrarySortMode) = setEnum(LIBRARY_SORT_MODE, mode)
    override suspend fun setLibraryGroupMode(mode: LibraryGroupMode) = setEnum(LIBRARY_GROUP_MODE, mode)
    override suspend fun setHighlightNewTelegramTracks(enabled: Boolean) = set(HIGHLIGHT_NEW_TELEGRAM_TRACKS, enabled)
    override suspend fun setLibrarySelectionSettings(value: LibrarySelectionSettings) {
        val safe = value.normalized()
        context.settingsDataStore.edit { prefs ->
            prefs[LIBRARY_SELECTION_DOCK] = safe.dock.joinToString(",") { it.name }
            prefs[LIBRARY_SELECTION_MORE] = safe.more.joinToString(",") { it.name }
            prefs[LIBRARY_SELECTION_MORE_ORDER] = safe.moreOrder.joinToString(",") { it.name }
        }
    }

    override suspend fun setTelegramPlaylistSectionExpanded(
        playlistId: UUID,
        section: TelegramPlaylistSection,
        expanded: Boolean,
    ) {
        val key = telegramPlaylistSectionKey(playlistId, section)
        context.settingsDataStore.edit { prefs ->
            val collapsed = prefs[COLLAPSED_TELEGRAM_PLAYLIST_SECTIONS].orEmpty().toMutableSet()
            if (expanded) collapsed.remove(key) else collapsed.add(key)
            prefs[COLLAPSED_TELEGRAM_PLAYLIST_SECTIONS] = collapsed
        }
    }
    override suspend fun setWidgetTheme(mode: WidgetThemeMode) = setEnum(WIDGET_THEME, mode)
    override suspend fun setThemePreference(theme: ThemePreference) = setEnum(THEME, theme)
    override suspend fun setColorThemePreference(colorTheme: ColorThemePreference) = setEnum(COLOR_THEME, colorTheme)
    override suspend fun setCustomColorSeed(argb: Int) {
        context.settingsDataStore.edit {
            it[CUSTOM_COLOR_SEED] = argb or (0xFF shl 24)
            it[COLOR_THEME] = ColorThemePreference.CUSTOM.name
        }
    }
    override suspend fun setDefaultPlaybackMode(mode: PlaybackMode) {
        context.settingsDataStore.edit { values ->
            if (mode == PlaybackMode.SMART_SHUFFLE && values[SMART_RECOMMENDATIONS] == false) return@edit
            values[DEFAULT_PLAYBACK_MODE] = mode.name
        }
    }
    override suspend fun setDefaultRepeatMode(mode: RepeatMode) = setEnum(DEFAULT_REPEAT_MODE, mode)

    override suspend fun setLyricsTextScalePercent(percent: Int) {
        context.settingsDataStore.edit { it[LYRICS_TEXT_SCALE] = percent.coerceIn(80, 160) }
    }

    override suspend fun setExplorationPercent(percent: Int) {
        context.settingsDataStore.edit { it[EXPLORATION_PERCENT] = percent.coerceIn(0, 50) }
    }

    private suspend fun set(key: androidx.datastore.preferences.core.Preferences.Key<Boolean>, value: Boolean) {
        context.settingsDataStore.edit { it[key] = value }
    }

    private suspend fun setEnum(key: androidx.datastore.preferences.core.Preferences.Key<String>, value: Enum<*>) {
        context.settingsDataStore.edit { it[key] = value.name }
    }

    private companion object {
        val OFFLINE_MODE = booleanPreferencesKey("offline_mode")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only_downloads")
        val PREFETCH = booleanPreferencesKey("prefetch_enabled")
        val PREFETCH_METERED = booleanPreferencesKey("prefetch_on_metered")
        val LISTENING_HISTORY = booleanPreferencesKey("listening_history_enabled")
        val TELEGRAM_CONNECT_REMINDER_DISMISSED = booleanPreferencesKey("telegram_connect_reminder_dismissed")
        val DISMISSED_ANNOUNCEMENTS = stringSetPreferencesKey("dismissed_official_announcements")
        val TEMPORARY_CACHE_BUDGET_BYTES = longPreferencesKey("temporary_cache_budget_bytes")
        val FORWARD_INCLUDE_SOURCE = booleanPreferencesKey("telegram_forward_include_source")
        val FORWARD_KEEP_CAPTION = booleanPreferencesKey("telegram_forward_keep_caption")
        val LIBRARY_SORT_MODE = stringPreferencesKey("library_sort_mode")
        val LIBRARY_GROUP_MODE = stringPreferencesKey("library_group_mode")
        val HIGHLIGHT_NEW_TELEGRAM_TRACKS = booleanPreferencesKey("highlight_new_telegram_tracks")
        val LIBRARY_SELECTION_DOCK = stringPreferencesKey("library_selection_dock")
        val LIBRARY_SELECTION_MORE = stringPreferencesKey("library_selection_more")
        val LIBRARY_SELECTION_MORE_ORDER = stringPreferencesKey("library_selection_more_order")
        val COLLAPSED_TELEGRAM_PLAYLIST_SECTIONS =
            stringSetPreferencesKey("collapsed_telegram_playlist_sections")
        val THEME = stringPreferencesKey("theme_preference")
        val WIDGET_THEME = stringPreferencesKey("widget_theme_mode")
        val COLOR_THEME = stringPreferencesKey("color_theme_preference")
        val CUSTOM_COLOR_SEED = intPreferencesKey("custom_color_seed")
        val LYRICS_TEXT_SCALE = intPreferencesKey("lyrics_text_scale_percent")
        val REDUCE_MOTION = booleanPreferencesKey("reduce_motion")
        val PLAYER_ACCENT_SOURCE = stringPreferencesKey("player_accent_source")
        val PLAYER_SEEKBAR_STYLE = stringPreferencesKey("player_seekbar_style")
        val LAUNCHER_ICON_SOURCE = stringPreferencesKey("launcher_icon_color_source")
        val SPERMER_MODE_ENABLED = booleanPreferencesKey("spermer_mode_enabled")
        val HIGHLIGHT_EXPLORATION_IN_QUEUE = booleanPreferencesKey("highlight_exploration_in_queue")
        val DEFAULT_PLAYBACK_MODE = stringPreferencesKey("default_playback_mode")
        val ARTIST_BALANCED_SHUFFLE = booleanPreferencesKey("artist_balanced_shuffle")
        val ARTIST_SHUFFLE_ALPHA = floatPreferencesKey("artist_shuffle_alpha")
        val RECENT_SHUFFLE_TRACK_IDS = stringPreferencesKey("recent_shuffle_track_ids")
        val DEFAULT_REPEAT_MODE = stringPreferencesKey("default_repeat_mode")
        val RESUME_ON_LAUNCH = booleanPreferencesKey("resume_on_launch")
        val RESUME_AFTER_EXTERNAL_AUDIO = booleanPreferencesKey("resume_after_external_audio")
        val PAUSE_ON_MICROPHONE_RECORDING = booleanPreferencesKey("pause_on_microphone_recording")
        val VOLUME_BUTTON_TRACK_NAVIGATION = booleanPreferencesKey("volume_button_track_navigation")
        val SKIP_PLAYED_QUEUE_HISTORY = booleanPreferencesKey("skip_played_queue_history")
        val VOLUME_BUTTON_SHORTCUT_MODE = stringPreferencesKey("volume_button_shortcut_mode")
        val VOLUME_BUTTON_DOUBLE_TAP_WINDOW_MS = intPreferencesKey("volume_button_double_tap_window_ms")
        val PLAYBACK_SPEED = floatPreferencesKey("playback_speed")
        val LIVE_SONG_CARD_ENABLED = booleanPreferencesKey("live_song_card_enabled")
        val LIVE_SONG_CARD_STYLE = stringPreferencesKey("live_song_card_style")
        val LIVE_SONG_LEFT_ACTION = stringPreferencesKey("live_song_left_action")
        val LIVE_SONG_RIGHT_ACTION = stringPreferencesKey("live_song_right_action")
        val LOUDNESS_NORMALIZATION = booleanPreferencesKey("loudness_normalization_enabled")
        val CROSSFADE_SECONDS = intPreferencesKey("crossfade_duration_seconds")
        val SLEEP_TIMER_FADE_ENABLED = booleanPreferencesKey("sleep_timer_fade_enabled")
        val SLEEP_TIMER_LAST_MODE = stringPreferencesKey("sleep_timer_last_mode")
        val SLEEP_TIMER_LAST_MINUTES = intPreferencesKey("sleep_timer_last_minutes")
        val SMART_RECOMMENDATIONS = booleanPreferencesKey("smart_recommendations_enabled")
        val EXPLORATION_PERCENT = intPreferencesKey("recommendation_exploration_percent")
        val AUDIO_ANALYSIS = booleanPreferencesKey("audio_analysis_enabled")
        val DIAGNOSTICS_VISIBLE = booleanPreferencesKey("diagnostics_visible")
        const val MIN_TEMPORARY_CACHE_BUDGET_BYTES = 64L * 1024L * 1024L
        const val MAX_TEMPORARY_CACHE_BUDGET_BYTES = 8L * 1024L * 1024L * 1024L
    }
}

private inline fun <reified T : Enum<T>> String?.enumOrDefault(default: T): T =
    this?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: default
