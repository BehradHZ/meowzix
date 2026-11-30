package dev.behradhz.meowzix.feature.home

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.behradhz.meowzix.BuildConfig
import dev.behradhz.meowzix.data.telegram.OfficialAnnouncementFeed
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.domain.telegram.TelegramAnnouncement
import dev.behradhz.meowzix.domain.telegram.TelegramRepository
import dev.behradhz.meowzix.domain.telegram.TelegramAuthStep
import dev.behradhz.meowzix.domain.telegram.TelegramConnectionStatus
import dev.behradhz.meowzix.domain.telegram.dismissalKey
import dev.behradhz.meowzix.domain.telegram.nextOfficialBanner
import androidx.lifecycle.viewModelScope
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@HiltViewModel
class HomeAnnouncementViewModel @Inject constructor(
    telegram: TelegramRepository,
    private val settings: SettingsRepository,
    private val feed: OfficialAnnouncementFeed,
) : ViewModel() {
    private val channel = BuildConfig.ANNOUNCEMENT_CHAT_ID.trim()
    private val sessionDismissals = MutableStateFlow<Set<String>>(emptySet())
    val offline = settings.networkPlaybackSettings.map { it.offlineMode }.distinctUntilChanged()
    val connected = telegram.authState.map {
        it.step is TelegramAuthStep.Ready && it.connectionStatus == TelegramConnectionStatus.CONNECTED
    }.distinctUntilChanged()
    val banner = combine(feed.announcements, settings.dismissedAnnouncementIds, sessionDismissals) { list, saved, session ->
        nextOfficialBanner(list, channel, saved + session)
    }

    suspend fun refresh() = feed.refresh()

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
