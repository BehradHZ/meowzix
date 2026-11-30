package dev.behradhz.meowzix.data.telegram

import android.os.SystemClock
import dev.behradhz.meowzix.BuildConfig
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.domain.telegram.TelegramAnnouncement
import dev.behradhz.meowzix.domain.telegram.TelegramAuthStep
import dev.behradhz.meowzix.domain.telegram.TelegramRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Home and About observe one public channel snapshot, never independent caches. */
@Singleton
class OfficialAnnouncementFeed @Inject constructor(
    private val telegram: TelegramRepository,
    private val settings: SettingsRepository,
) {
    private val mutex = Mutex()
    private val _announcements = MutableStateFlow<List<TelegramAnnouncement>>(emptyList())
    val announcements = _announcements.asStateFlow()
    private val _status = MutableStateFlow("Check for news from the official Telegram channel.")
    val status = _status.asStateFlow()
    private var lastSuccess: Long? = null

    suspend fun refresh(force: Boolean = false) = mutex.withLock {
        if (BuildConfig.ANNOUNCEMENT_CHANNEL.isBlank() || BuildConfig.ANNOUNCEMENT_CHAT_ID.isBlank()) {
            _status.value = "Official channel is not configured."
            return@withLock
        }
        if (settings.networkPlaybackSettings.first().offlineMode) {
            _status.value = "Offline mode is enabled."
            return@withLock
        }
        if (telegram.authState.value.step !is TelegramAuthStep.Ready) {
            _status.value = "Connect Telegram first."
            return@withLock
        }
        if (!force && lastSuccess?.let { SystemClock.elapsedRealtime() - it < 15_000L } == true) return@withLock
        _status.value = "Loading announcements…"
        try {
            val result = telegram.officialAnnouncements()
            if (settings.networkPlaybackSettings.first().offlineMode ||
                telegram.authState.value.step !is TelegramAuthStep.Ready) {
                _status.value = "Telegram unavailable."
                return@withLock
            }
            _announcements.value = result
            lastSuccess = SystemClock.elapsedRealtime()
            _status.value = if (result.isEmpty()) "No announcements yet." else "Official channel announcements"
        } catch (_: TimeoutCancellationException) {
            _status.value = "Telegram did not respond. Try again."
        } catch (cancelled: CancellationException) {
            _status.value = "Check for news from the official Telegram channel."
            throw cancelled
        } catch (_: Exception) {
            _status.value = "Official channel unavailable. Check Telegram connection and app configuration."
        }
    }
}
