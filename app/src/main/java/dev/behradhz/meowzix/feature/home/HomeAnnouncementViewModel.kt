package dev.behradhz.meowzix.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.behradhz.meowzix.BuildConfig
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.domain.telegram.TelegramAnnouncement
import dev.behradhz.meowzix.domain.telegram.TelegramRepository
import dev.behradhz.meowzix.domain.telegram.TelegramAuthStep
import dev.behradhz.meowzix.domain.telegram.dismissalKey
import dev.behradhz.meowzix.domain.telegram.nextOfficialBanner
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@HiltViewModel
class HomeAnnouncementViewModel @Inject constructor(
    private val telegram: TelegramRepository,
    private val settings: SettingsRepository,
) : ViewModel() {
    private val channel = BuildConfig.ANNOUNCEMENT_CHAT_ID.trim()
    private val news = MutableStateFlow<List<TelegramAnnouncement>>(emptyList())
    private val sessionDismissals = MutableStateFlow<Set<String>>(emptySet())
    val offline = settings.networkPlaybackSettings.map { it.offlineMode }
    val banner = combine(news, settings.dismissedAnnouncementIds, sessionDismissals) { list, saved, session ->
        nextOfficialBanner(list, channel, saved + session, BuildConfig.VERSION_NAME)
    }
    private var lastSession = Long.MIN_VALUE
    private var loading = false

    fun refresh(sessionId: Long) {
        if (loading || lastSession == sessionId || channel.isBlank() ||
            BuildConfig.ANNOUNCEMENT_CHANNEL.isBlank()) return
        loading = true
        viewModelScope.launch {
            try {
                if (settings.networkPlaybackSettings.first().offlineMode ||
                    telegram.authState.value.step !is TelegramAuthStep.Ready) return@launch
                val loaded = withTimeoutOrNull(20_000L) { telegram.officialAnnouncements() } ?: return@launch
                if (!settings.networkPlaybackSettings.first().offlineMode &&
                    telegram.authState.value.step is TelegramAuthStep.Ready) {
                    news.value = loaded
                    lastSession = sessionId
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* News must not interrupt local playback. */ }
            finally { loading = false }
        }
    }

    fun dismiss(announcement: TelegramAnnouncement) {
        val key = announcement.dismissalKey(channel)
        sessionDismissals.value = sessionDismissals.value + key
        viewModelScope.launch {
            try { settings.dismissAnnouncement(key) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Keep the session dismissal if persistence fails. */ }
        }
    }
}
