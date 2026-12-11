package dev.behradhz.meowzix.domain.telegram

import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow

sealed interface TelegramAuthStep {
    data object Initializing : TelegramAuthStep
    data object ConfigurationRequired : TelegramAuthStep
    data object WaitPhoneNumber : TelegramAuthStep
    data class WaitCode(val phoneNumber: String, val timeoutSeconds: Int) : TelegramAuthStep
    data class WaitPassword(
        val hint: String,
        val hasRecoveryEmail: Boolean,
        val recoveryEmailPattern: String,
    ) : TelegramAuthStep
    data object WaitEmailAddress : TelegramAuthStep
    data class WaitEmailCode(val emailPattern: String, val codeLength: Int) : TelegramAuthStep
    data object WaitRegistration : TelegramAuthStep
    data class WaitOtherDeviceConfirmation(val link: String) : TelegramAuthStep
    data object Ready : TelegramAuthStep
    data object LoggingOut : TelegramAuthStep
    data object Closing : TelegramAuthStep
    data object Closed : TelegramAuthStep
    data class Unsupported(val reason: String) : TelegramAuthStep
}

data class TelegramAuthState(
    val step: TelegramAuthStep = TelegramAuthStep.Initializing,
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val connectionStatus: TelegramConnectionStatus = TelegramConnectionStatus.STARTING,
)

enum class TelegramChatKind { SAVED_MESSAGES, PRIVATE, BASIC_GROUP, SUPERGROUP_OR_CHANNEL, SECRET }

enum class TelegramMusicSourceMode(val label: String) {
    NONE("None"), PLAYLIST_ONLY("Playlist only"), LIBRARY("Library");

    fun next(): TelegramMusicSourceMode = when (this) {
        NONE -> PLAYLIST_ONLY
        PLAYLIST_ONLY -> LIBRARY
        LIBRARY -> NONE
    }
}

/** Telegram uses negative synthetic message IDs for profile music, positive IDs for chat messages. */
internal fun telegramSourceIsProfileMusic(messageId: Long): Boolean = messageId < 0L

/** Cached chat identity for a track; no TDLib or image decoding on the UI thread. */
data class TelegramTrackOrigin(
    val chatId: Long,
    val title: String,
    val profilePhotoRef: String?,
    val isProfileMusic: Boolean = false,
    val availableChatCount: Int = 1,
    val chatOptions: List<TelegramTrackOrigin> = emptyList(),
)

data class TelegramChatSummary(
    val chatId: Long,
    val title: String,
    val kind: TelegramChatKind,
    val selected: Boolean,
    val profilePhotoRef: String? = null,
    val isArchived: Boolean = false,
)

/** Telegram's own chat folders (not Meowzix music playlists). A chat may appear in several folders. */
data class TelegramForwardFolder(
    val id: Int,
    val title: String,
    val chats: List<TelegramChatSummary>,
)

data class TelegramChatSearchPage(
    val chats: List<TelegramChatSummary> = emptyList(),
    val searching: Boolean = false,
    val incomplete: Boolean = false,
)

data class TelegramSyncResult(
    val chatsSynced: Int,
    val messagesScanned: Int,
    val tracksImported: Int,
    val tracksUpdated: Int,
    val sourcesMarkedMissing: Int,
)

/** Retry actions map to safe user-initiated recovery operations. */
enum class TelegramSourceRetry { REFRESH_CHATS, SYNC_SELECTED }

data class TelegramMusicSourceState(
    val accountId: String? = null,
    val chats: List<TelegramChatSummary> = emptyList(),
    val selectedChatIds: Set<Long> = emptySet(),
    val sourceModes: Map<Long, TelegramMusicSourceMode> = emptyMap(),
    val previouslySelectedChatIds: Set<Long> = emptySet(),
    val isLoadingChats: Boolean = false,
    val isSyncing: Boolean = false,
    val lastSyncResult: TelegramSyncResult? = null,
    val errorMessage: String? = null,
    val retryAction: TelegramSourceRetry? = null,
)

data class TelegramForwardOptions(
    val includeSourceAttribution: Boolean = true,
    val keepCaption: Boolean = true,
    /** One-shot media position; never persisted as a Remember preference. */
    val timestampSeconds: Int? = null,
)

fun formatTelegramMediaTimestamp(seconds: Int): String {
    require(seconds >= 0)
    val minutes = (seconds / 60 % 60).toString().padStart(2, '0')
    val remainder = (seconds % 60).toString().padStart(2, '0')
    return if (seconds >= 3600) "${seconds / 3600}:$minutes:$remainder"
    else "${seconds / 60}:$remainder"
}

enum class TelegramSendState {
    QUEUED,
    CHECKING,
    WAITING_FOR_NETWORK,
    WAITING_FOR_TELEGRAM,
    PREPARING_FILE,
    UPLOADING,
    SENDING,
    CANCELING,
    VERIFYING,
    RETRYING,
    SENT,
    FAILED,
    CANCELED,
}

data class TelegramSendJob(
    val id: UUID,
    val trackId: UUID,
    val targetChatId: Long,
    val targetTitle: String?,
    val state: TelegramSendState,
    val progressPercent: Int = 0,
    val attemptCount: Int = 0,
    val sentMessageId: Long? = null,
    val errorMessage: String? = null,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
) {
    val isTerminal: Boolean
        get() = state == TelegramSendState.SENT || state == TelegramSendState.CANCELED
}

sealed interface TelegramSendEnqueueResult {
    data class Queued(val job: TelegramSendJob) : TelegramSendEnqueueResult
    data class AlreadyQueued(val job: TelegramSendJob) : TelegramSendEnqueueResult
    data class AlreadyInChat(val targetTitle: String?) : TelegramSendEnqueueResult
}

interface TelegramRepository {
    /** Read-only official public channel; no chat joining, posting or music import. */
    suspend fun officialAnnouncements(): List<TelegramAnnouncement> = emptyList()

    val authState: StateFlow<TelegramAuthState>
    val musicSourceState: StateFlow<TelegramMusicSourceState>
    val proxyState: StateFlow<TelegramProxyState>

    fun submitPhoneNumber(phoneNumber: String)
    fun submitCode(code: String)
    fun submitPassword(password: String)
    fun submitEmailAddress(emailAddress: String)
    fun submitEmailCode(code: String)
    fun register(firstName: String, lastName: String)
    fun logout()

    /** Restart the TDLib process client without logging out or deleting imported/local music. */
    fun resetClient()

    /** Run transport recovery only while the Telegram sign-in screen is foregrounded. */
    fun setAuthScreenActive(active: Boolean)

    fun clearError()

    /** TDLib owns/persists the proxy list; these commands work even before Telegram login. */
    fun refreshProxies()
    fun addProxy(draft: TelegramProxyDraft)
    fun importProxyLink(link: String)
    fun enableProxy(id: Int)
    fun disableProxy()
    fun removeProxy(id: Int)
    fun pingProxy(id: Int)
    fun clearProxyError()

    fun refreshSelectableChats()
    fun searchSelectableChats(query: String): Flow<TelegramChatSearchPage> = flowOf(TelegramChatSearchPage())
    fun setMusicSourceMode(chatId: Long, mode: TelegramMusicSourceMode)
    fun syncSelectedSources()
    /** Resolve a selected source playlist without requiring the chat picker to be open. */
    suspend fun chatIdForPlaylist(playlistId: UUID): Long? = null
    /** Full history rescan of one selected chat, initiated explicitly by the user. */
    suspend fun refreshChatSource(chatId: Long): TelegramSyncResult =
        error("Manual Telegram source refresh is unavailable.")
    /** URL/deep link for the source message, or null for tracks without Telegram sources. */
    suspend fun messageLinkForTrack(trackId: UUID): String? = null
    suspend fun messageLinkForTrackInChat(trackId: UUID, chatId: Long): String? = null
    /** Fast local source lookup; profile-photo resolution uses existing chat snapshots only. */
    suspend fun chatOriginForTrack(trackId: UUID): TelegramTrackOrigin? = null
    /** On-demand avatar refresh only for an open menu, not Library row binding. */
    suspend fun refreshChatOriginForTrack(trackId: UUID): TelegramTrackOrigin? = null
    suspend fun trackIdsForChat(chatId: Long): List<UUID>
    /** Profile-pinned music belongs to private user chats, not their shared message history. */
    suspend fun profileTrackIdsForChat(chatId: Long): Set<UUID> = emptySet()
    suspend fun messageTrackIdsForChat(chatId: Long): Set<UUID> = emptySet()
    /** Resolves person playlists from persisted source selection, not the transient chat picker. */
    suspend fun personChatIdForPlaylist(playlistId: UUID): Long? = null
    /** Refreshes profile-only audio without scanning chat history; returns visible profile count. */
    suspend fun refreshPersonProfileMusic(chatId: Long): Int = 0
    fun clearMusicSourceError()
}

interface TelegramForwardRepository {
    val sendJobs: Flow<List<TelegramSendJob>>

    fun initialize()

    suspend fun searchChats(query: String, limit: Int = 50): List<TelegramChatSummary>

    fun searchChatPages(query: String, limit: Int = 50): Flow<TelegramChatSearchPage> = flow {
        emit(TelegramChatSearchPage(searchChats(query, limit)))
    }

    /** Show recent destinations immediately while TDLib refreshes their metadata. */
    fun cachedRecentForwardChats(): List<TelegramChatSummary>? = null

    /** Load a visible destination's thumbnail without blocking list rendering. */
    suspend fun resolveForwardChatPhoto(chatId: Long): String? = null

    /** Return a valid in-memory snapshot without I/O, or null if a load is needed. */
    fun cachedForwardFolders(): List<TelegramForwardFolder>? = null

    /** Reuses the account-scoped snapshot when its TDLib revision is unchanged. */
    suspend fun loadForwardFolders(): List<TelegramForwardFolder>

    /** Explicit user-initiated refresh bypasses the snapshot. */
    suspend fun refreshForwardFolders(): List<TelegramForwardFolder> = loadForwardFolders()

    /** A folder's destinations are resolved on demand, never during the metadata fetch. */
    suspend fun loadForwardFolderChats(folderId: Int): List<TelegramChatSummary> = emptyList()

    /** Returns visible destination batches as they become ready; never waits for the whole folder. */
    fun streamForwardFolderChats(folderId: Int): Flow<List<TelegramChatSummary>> = flow {
        emit(loadForwardFolderChats(folderId))
    }

    /** No-I/O snapshot for revisiting an already opened folder. Null means not yet loaded. */
    fun cachedForwardFolderChats(folderId: Int): List<TelegramChatSummary>? = null

    /** Resolve a selected folder destination title without reloading the folder. */
    fun cachedForwardChat(chatId: Long): TelegramChatSummary? = null

    suspend fun enqueueTrack(
        trackId: UUID,
        targetChatId: Long,
        targetTitle: String? = null,
        options: TelegramForwardOptions = TelegramForwardOptions(),
    ): TelegramSendEnqueueResult

    suspend fun retrySend(jobId: UUID)
    suspend fun cancelSend(jobId: UUID)
    suspend fun processPendingSends()
}

fun telegramPlaylistId(accountId: String, chatId: Long): UUID =
    UUID.nameUUIDFromBytes("telegram-playlist:$accountId:$chatId".toByteArray())
