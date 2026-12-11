package dev.behradhz.meowzix.data.telegram

import android.content.Context
import android.net.Uri
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.os.Build
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.BuildConfig
import dev.behradhz.meowzix.core.common.TextNormalizer
import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.core.model.TrackSourceType
import dev.behradhz.meowzix.data.db.LibraryDao
import dev.behradhz.meowzix.data.db.MeowzixDatabase
import dev.behradhz.meowzix.data.db.PlaylistDao
import dev.behradhz.meowzix.data.db.PlaylistEntity
import dev.behradhz.meowzix.data.db.PlaylistTrackEntity
import dev.behradhz.meowzix.data.db.TelegramDao
import dev.behradhz.meowzix.data.db.TelegramSelectedSourceEntity
import dev.behradhz.meowzix.data.db.TelegramTrackSourceEntity
import dev.behradhz.meowzix.data.db.TrackEntity
import dev.behradhz.meowzix.data.db.TrackSourceEntity
import dev.behradhz.meowzix.data.repository.EffectiveTrackSearchIndexer
import dev.behradhz.meowzix.data.repository.IncomingTrackIdentity
import dev.behradhz.meowzix.data.repository.TrackMatchCandidate
import dev.behradhz.meowzix.data.repository.UnifiedTrackMatcher
import dev.behradhz.meowzix.domain.telegram.TelegramAuthState
import dev.behradhz.meowzix.domain.telegram.TelegramAuthStep
import dev.behradhz.meowzix.domain.telegram.TelegramChatKind
import dev.behradhz.meowzix.domain.telegram.TelegramConnectionStatus
import dev.behradhz.meowzix.domain.telegram.TelegramProxyDraft
import dev.behradhz.meowzix.domain.telegram.TelegramProxyState
import dev.behradhz.meowzix.domain.telegram.TelegramChatSummary
import dev.behradhz.meowzix.domain.telegram.TelegramChatSearchPage
import dev.behradhz.meowzix.domain.telegram.TelegramTrackOrigin
import dev.behradhz.meowzix.domain.telegram.telegramSourceIsProfileMusic
import dev.behradhz.meowzix.domain.telegram.TelegramMusicSourceMode
import dev.behradhz.meowzix.domain.telegram.TelegramMusicSourceState
import dev.behradhz.meowzix.domain.telegram.TelegramSourceRetry
import dev.behradhz.meowzix.domain.telegram.TelegramRepository
import dev.behradhz.meowzix.domain.telegram.TelegramSyncResult
import dev.behradhz.meowzix.domain.telegram.telegramAuthRecoveryTimeoutMs
import dev.behradhz.meowzix.domain.telegram.telegramPlaylistId
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.drinkless.tdlib.TdApi

@Singleton
class TdLibTelegramRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val database: MeowzixDatabase,
    private val libraryDao: LibraryDao,
    private val telegramDao: TelegramDao,
    private val playlistDao: PlaylistDao,
    private val searchIndexer: EffectiveTrackSearchIndexer,
    private val sourceHistory: TelegramSourceHistoryStore,
) : TelegramRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _authState = MutableStateFlow(TelegramAuthState())
    override val authState: StateFlow<TelegramAuthState> = _authState.asStateFlow()
    private val _musicSourceState = MutableStateFlow(TelegramMusicSourceState())
    override val musicSourceState: StateFlow<TelegramMusicSourceState> = _musicSourceState.asStateFlow()
    private val proxyCoordinator = TdLibProxyCoordinator(scope) { client }
    override val proxyState: StateFlow<TelegramProxyState> = proxyCoordinator.state
    private var client: TdLibClientAdapter? = null
    private var clientStartJob: Job? = null
    private var clientCollectors: Job? = null
    private var resetJob: Job? = null
    private var authRecoveryJob: Job? = null
    @Volatile private var lastAuthProgressElapsedMs = SystemClock.elapsedRealtime()
    private var autoRecoveryAttempts = 0
    private var lastAutoRecoveryElapsedMs = 0L
    private var restartAfterClose = false
    @Volatile private var resettingClient = false
    private var restartAttempts = 0
    private var lastAutomaticChatRefreshMs = 0L
    private var refreshAfterTransportRecovery = false
    private val chatRefreshInProgress = java.util.concurrent.atomic.AtomicReference<TdLibClientAdapter?>(null)
    @Volatile private var retrySourceSyncOnReconnect = false
    private var currentUserId: Long? = null
    private val profileSyncMutexes = ConcurrentHashMap<Long, Mutex>()
    private val sourceSyncCoordinator = TelegramSourceSyncCoordinator(scope)
    private val activeSourceSyncs = AtomicInteger(0)

    init {
        startClient()
    }

    override suspend fun officialAnnouncements(): List<dev.behradhz.meowzix.domain.telegram.TelegramAnnouncement> {
        val username = BuildConfig.ANNOUNCEMENT_CHANNEL.trim().removePrefix("@")
        val pinnedId = BuildConfig.ANNOUNCEMENT_CHAT_ID.trim().toLongOrNull()
            ?: error("Official announcement channel is not configured.")
        require(username.matches(Regex("[A-Za-z0-9_]{5,32}")) && pinnedId < 0L) {
            "Official announcement channel is not configured."
        }
        check(authState.value.step is TelegramAuthStep.Ready) { "Connect Telegram to read announcements." }
        val activeClient = client ?: error("Telegram is not connected.")
        return withTimeout(15_000L) {
            val chat = activeClient.send(TdApi.SearchPublicChat(username))
            val type = chat.type as? TdApi.ChatTypeSupergroup
            check(dev.behradhz.meowzix.domain.telegram.OfficialCommunity.matchesChannel(
                pinnedId, chat.id, type?.isChannel == true)) { "Official channel identity did not match." }
            val seen = mutableSetOf<Long>()
            val announcements = mutableListOf<dev.behradhz.meowzix.domain.telegram.TelegramAnnouncement>()
            var cursor = 0L
            // TDLib may return fewer messages than requested; continue across short pages.
            for (page in 0 until 8) {
                val messages = activeClient.send(TdApi.GetChatHistory(chat.id, cursor, 0, 50, false))
                val rows = messages.messages.filter { it.chatId == chat.id && seen.add(it.id) }
                if (rows.isEmpty()) break
                rows.forEach { message ->
                    val raw = when (val content = message.content) {
                        is TdApi.MessageText -> content.text.text
                        is TdApi.MessagePhoto -> content.caption.text
                        is TdApi.MessageVideo -> content.caption.text
                        is TdApi.MessageDocument -> content.caption.text
                        else -> null
                    }
                    if (raw != null) dev.behradhz.meowzix.domain.telegram.OfficialAnnouncement.parse(
                        message.id, raw, message.date.toLong())?.let(announcements::add)
                }
                if (announcements.size >= 10 || seen.size >= 50) break
                val next = rows.minOf { it.id }
                if (cursor != 0L && next >= cursor) break
                cursor = next
            }
            check(client === activeClient && authState.value.step is TelegramAuthStep.Ready) {
                "Telegram session changed while reading announcements."
            }
            announcements.sortedByDescending { it.id }.take(10)
        }
    }

    override fun submitPhoneNumber(phoneNumber: String) = submit(
        value = normalizeTelegramPhoneNumber(phoneNumber),
        emptyMessage = "Enter your phone number (e.g. 09123456789 or +989123456789).",
    ) { TdApi.SetAuthenticationPhoneNumber(it, TdApi.PhoneNumberAuthenticationSettings()) }

    override fun submitCode(code: String) = submit(code, "Enter the authentication code.") {
        TdApi.CheckAuthenticationCode(it)
    }

    override fun submitPassword(password: String) {
        if (password.isEmpty()) {
            showError("Enter your two-step verification password.")
            return
        }
        submitRequest { TdApi.CheckAuthenticationPassword(password) }
    }

    override fun submitEmailAddress(emailAddress: String) = submit(emailAddress, "Enter an email address.") {
        TdApi.SetAuthenticationEmailAddress(it)
    }

    override fun submitEmailCode(code: String) = submit(code, "Enter the email authentication code.") {
        TdApi.CheckAuthenticationEmailCode(TdApi.EmailAddressAuthenticationCode(it))
    }

    override fun register(firstName: String, lastName: String) {
        if (firstName.isBlank()) {
            showError("Enter your first name.")
            return
        }
        submitRequest { TdApi.RegisterUser(firstName.trim(), lastName.trim(), false) }
    }

    override fun logout() {
        restartAfterClose = true
        submitRequest { TdApi.LogOut() }
    }

    override fun resetClient() {
        if (resetJob?.isActive == true) return
        resetJob = scope.launch {
            resettingClient = true
            try {
                clientStartJob?.join()
                val stale = client
                _authState.value = TelegramAuthState(
                    step = TelegramAuthStep.Initializing,
                    isSubmitting = true,
                    connectionStatus = TelegramConnectionStatus.STARTING,
                )
                // Keep the collectors until the native client has really closed. Canceling them
                // first leaves a dead UI on a slow/failed Close and loses the eventual Closed event.
                if (stale != null) {
                    try {
                        withTimeout(20_000) { stale.closeAndAwaitClosed() }
                    } catch (_: TimeoutCancellationException) {
                        restartAfterClose = true
                        showError("Telegram is still closing. It will reopen once TDLib finishes. Your login and library are preserved.")
                        return@launch
                    }
                }
                clientCollectors?.cancelAndJoin()
                stale?.deactivate()
                if (client === stale) client = null
                currentUserId = null
                restartAfterClose = false
                restartAttempts = 0
                _musicSourceState.value = TelegramMusicSourceState()
                startClient()
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                showError("Telegram reset failed. Retry without deleting your music or session.")
            } finally {
                resettingClient = false
                // Closed may have arrived while the reset coroutine held ownership. If a timeout
                // also ended the coroutine, recover even if the Closed update was already observed.
                if (restartAfterClose && client?.authorizationStates?.value is TdApi.AuthorizationStateClosed) {
                    restartAfterClose = false
                    clientCollectors?.cancel()
                    client?.deactivate()
                    client = null
                    startClient()
                }
            }
        }
    }

    override fun setAuthScreenActive(active: Boolean) {
        if (!active) {
            authRecoveryJob?.cancel()
            authRecoveryJob = null
            return
        }
        if (authRecoveryJob?.isActive == true) return
        authRecoveryJob = scope.launch {
            while (true) {
                delay(10_000L)
                val state = _authState.value
                val timeout = telegramAuthRecoveryTimeoutMs(state) ?: continue
                val now = SystemClock.elapsedRealtime()
                if (now - lastAuthProgressElapsedMs < timeout) continue
                // TDLib reconnects itself after normal network loss. Restarting while offline
                // only destroys pending login requests and creates a reconnect storm.
                if (!hasValidatedNetwork()) continue
                if (resetJob?.isActive == true) continue
                val retryDelayMs = (30_000L * (1L shl autoRecoveryAttempts.coerceAtMost(3)))
                    .coerceAtMost(240_000L)
                if (lastAutoRecoveryElapsedMs != 0L &&
                    now - lastAutoRecoveryElapsedMs < retryDelayMs
                ) continue
                lastAutoRecoveryElapsedMs = now
                autoRecoveryAttempts++
                resetClient()
            }
        }
    }

    private fun hasValidatedNetwork(): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager?.activeNetwork ?: return@runCatching false
        manager.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }.getOrDefault(false)

    override fun refreshProxies() { proxyCoordinator.refresh() }
    override fun addProxy(draft: TelegramProxyDraft) { proxyCoordinator.add(draft) }
    override fun importProxyLink(link: String) { proxyCoordinator.importLink(link) }
    override fun enableProxy(id: Int) { proxyCoordinator.enable(id) }
    override fun disableProxy() { proxyCoordinator.disable() }
    override fun removeProxy(id: Int) { proxyCoordinator.remove(id) }
    override fun pingProxy(id: Int) { proxyCoordinator.ping(id) }
    override fun clearProxyError() { proxyCoordinator.clearError() }

    override fun clearError() {
        _authState.update { it.copy(errorMessage = null) }
    }

    override fun clearMusicSourceError() {
        _musicSourceState.update { it.copy(errorMessage = null, retryAction = null) }
    }

    private fun currentChatSession(activeClient: TdLibClientAdapter, userId: Long): Boolean =
        client === activeClient && currentUserId == userId &&
            _authState.value.step == TelegramAuthStep.Ready

    private fun publishChatSummaries(
        activeClient: TdLibClientAdapter,
        userId: Long,
        chats: List<TdApi.Chat>,
    ): List<TelegramChatSummary> {
        if (!currentChatSession(activeClient, userId)) return emptyList()
        val selected = _musicSourceState.value.selectedChatIds
        val rows = chats.filterNot { isMtprotoProxySponsoredForwardChat(it.positions) }.map { chat ->
            chat.toSummary(userId, chat.id in selected, localChatPhotoRef(chat))
        }
        _musicSourceState.update { state ->
            if (!currentChatSession(activeClient, userId) || state.accountId != userId.toString()) state
            else state.copy(chats = mergeDiscoveredChatSummaries(state.chats, rows, state.selectedChatIds))
        }
        return rows
    }

    override fun searchSelectableChats(query: String): Flow<TelegramChatSearchPage> = channelFlow {
        val activeClient = client
        val userId = currentUserId
        if (activeClient == null || userId == null || !currentChatSession(activeClient, userId)) {
            send(TelegramChatSearchPage(incomplete = true))
            return@channelFlow
        }
        val found = LinkedHashMap<Long, TelegramChatSummary>()
        val completed = withTimeoutOrNull(5_000L) {
            discoverTelegramChats(activeClient, query, 50) { raw ->
                if (!currentChatSession(activeClient, userId)) throw CancellationException("Telegram session changed")
                publishChatSummaries(activeClient, userId, raw).forEach { found[it.chatId] = it }
                send(TelegramChatSearchPage(found.values.toList(), searching = true))
            }
        }
        send(TelegramChatSearchPage(found.values.toList(), incomplete = completed != true))
    }.flowOn(Dispatchers.IO)

    override fun refreshSelectableChats() {
        val activeClient = client ?: return showMusicSourceError("Telegram is not ready yet.")
        val userId = currentUserId ?: return showMusicSourceError("Telegram account information is still loading.")
        if (chatRefreshInProgress.getAndSet(activeClient) === activeClient) return
        _musicSourceState.update { it.copy(isLoadingChats = true, errorMessage = null, retryAction = null) }
        scope.launch {
            val accountId = userId.toString()
            try {
                val completed = withTimeoutOrNull(10_000L) {
                    val selectedIds = telegramDao.selectedSources(accountId).mapTo(mutableSetOf()) { it.chatId }
                    val previouslySelected = sourceHistory.previouslySelected(accountId) +
                        telegramDao.knownChatIds(accountId) + selectedIds
                    if (!currentChatSession(activeClient, userId)) return@withTimeoutOrNull false
                    _musicSourceState.update { state ->
                        if (!currentChatSession(activeClient, userId)) state
                        else state.copy(previouslySelectedChatIds = previouslySelected)
                    }
                    val archive = TdApi.ChatListArchive()
                    suspend fun snapshots(): Pair<List<Long>, List<Long>> = coroutineScope {
                        val main = async { boundedChatRead { activeClient.sendBound(TdApi.GetChats(null, 100)) } }
                        val archived = async { boundedChatRead { activeClient.sendBound(TdApi.GetChats(archive, 100)) } }
                        Pair(main.await()?.chatIds?.toList().orEmpty(), archived.await()?.chatIds?.toList().orEmpty())
                    }
                    val resolved = linkedMapOf<Long, TdApi.Chat>()
                    suspend fun hydrate(ids: Collection<Long>) {
                        for (batch in ids.distinct().filterNot(resolved::containsKey).chunked(12)) {
                            if (!currentChatSession(activeClient, userId)) return
                            val chats = coroutineScope {
                                batch.map { id -> async { boundedChatRead(600L) { activeClient.sendBound(TdApi.GetChat(id)) } } }
                                    .awaitAll().filterNotNull()
                            }
                            chats.forEach { resolved[it.id] = it }
                            publishChatSummaries(activeClient, userId, chats)
                        }
                    }
                    val initial = snapshots()
                    // Publish known/selected chats first. Archive/network loading cannot hide cached results.
                    hydrate(mergeSelectableTelegramChatIds(initial.first, initial.second, selectedIds, previouslySelected))
                    boundedChatRead(500L) { activeClient.sendBound(TdApi.CreatePrivateChat(userId, false)) }?.let { self ->
                        resolved[self.id] = self
                        publishChatSummaries(activeClient, userId, listOf(self))
                    }
                    // Warm a page of Main/Archive independently; TDLib delivers list updates asynchronously.
                    coroutineScope {
                        if (initial.first.size < 100) launch {
                            boundedChatRead(2_500L) { activeClient.sendBound(TdApi.LoadChats(null, 100)) }
                        }
                        if (initial.second.size < 100) launch {
                            boundedChatRead(2_500L) { activeClient.sendBound(TdApi.LoadChats(archive, 100)) }
                        }
                    }
                    val refreshed = snapshots()
                    hydrate(refreshed.first + refreshed.second)
                    if (!currentChatSession(activeClient, userId)) return@withTimeoutOrNull false
                    // Preserve generated playlist titles and user overrides. Avatar IO is restricted to
                    // selected sources rather than downloading hundreds of unrelated chat photos.
                    for (chat in resolved.values.filter { it.id in selectedIds }) {
                        if (!currentChatSession(activeClient, userId)) break
                        telegramDao.updateSelectedSourceTitle(accountId, chat.id, chat.title)
                        playlistDao.syncTelegramTitle(telegramPlaylistId(accountId, chat.id).toString(), chat.title,
                            Instant.now().toEpochMilli())
                        if (localChatPhotoRef(chat) == null && chat.photo != null) {
                            scope.launch {
                                if (!currentChatSession(activeClient, userId)) return@launch
                                val ref = boundedChatRead(4_000L) { resolveChatPhotoRef(activeClient, chat) } ?: return@launch
                                _musicSourceState.update { state ->
                                    if (!currentChatSession(activeClient, userId)) state
                                    else state.copy(chats = state.chats.map { row ->
                                        if (row.chatId == chat.id) row.copy(profilePhotoRef = ref) else row
                                    })
                                }
                            }
                        }
                    }
                    true
                }
                if (completed != true && currentChatSession(activeClient, userId) && _musicSourceState.value.chats.isEmpty()) {
                    _musicSourceState.update { it.copy(errorMessage = "Telegram chat refresh timed out. Try search or Refresh again.", retryAction = TelegramSourceRetry.REFRESH_CHATS) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (currentChatSession(activeClient, userId)) {
                    _musicSourceState.update { it.copy(errorMessage = safeMessage(error), retryAction = TelegramSourceRetry.REFRESH_CHATS) }
                }
            } finally {
                chatRefreshInProgress.compareAndSet(activeClient, null)
                if (currentChatSession(activeClient, userId)) _musicSourceState.update { it.copy(isLoadingChats = false) }
            }
        }
    }

    override fun setMusicSourceMode(chatId: Long, mode: TelegramMusicSourceMode) {
        val accountId = currentUserId?.toString() ?: return showMusicSourceError("Telegram account information is still loading.")
        val chat = _musicSourceState.value.chats.firstOrNull { it.chatId == chatId }
            ?: return showMusicSourceError("That Telegram chat is no longer available.")
        scope.launch {
            var shouldSync = false
            runCatching {
                if (mode != TelegramMusicSourceMode.NONE) {
                    val existing = telegramDao.selectedSource(accountId, chatId)
                    shouldSync = existing == null || !existing.initialScanComplete
                    database.withTransaction {
                        telegramDao.upsertSelectedSource(
                            TelegramSelectedSourceEntity(
                                accountId = accountId,
                                chatId = chatId,
                                title = chat.title,
                                kind = chat.kind.name,
                                includeInLibrary = mode == TelegramMusicSourceMode.LIBRARY,
                                newestMessageId = existing?.newestMessageId,
                                initialScanComplete = existing?.initialScanComplete ?: false,
                                lastSyncedAtEpochMs = existing?.lastSyncedAtEpochMs,
                            ),
                        )
                    }
                    sourceHistory.recordSelection(accountId, chatId)
                    // Restore the retained membership immediately, even when sync is already in progress.
                    syncChatPlaylist(accountId, chatId, chat.title)
                } else {
                    // Unselect only the source and its generated playlist, not tracks/downloads.
                    database.withTransaction {
                        telegramDao.deleteSelectedSource(accountId, chatId)
                        playlistDao.deletePlaylist(telegramPlaylistId(accountId, chatId).toString())
                    }
                }
            }.onSuccess {
                reloadPersistedSelection(accountId)
                if (shouldSync) syncOneSource(accountId, chatId)
            }.onFailure { showMusicSourceError(safeMessage(it)) }
        }
    }

    private fun telegramHistoryConnectionAvailable(): Boolean =
        _authState.value.connectionStatus == TelegramConnectionStatus.CONNECTED ||
            _authState.value.connectionStatus == TelegramConnectionStatus.UPDATING

    override suspend fun chatIdForPlaylist(playlistId: UUID): Long? {
        val accountId = currentUserId?.toString() ?: _musicSourceState.value.accountId ?: return null
        return chatIdFromSelectedSources(accountId, playlistId, telegramDao.selectedSources(accountId))
    }

    private suspend fun <T> withSourceSyncState(block: suspend () -> T): T {
        if (activeSourceSyncs.incrementAndGet() == 1) {
            _musicSourceState.update { it.copy(isSyncing = true, errorMessage = null, retryAction = null) }
        }
        try {
            return block()
        } finally {
            if (activeSourceSyncs.decrementAndGet() == 0) {
                _musicSourceState.update { it.copy(isSyncing = false) }
            }
        }
    }

    override suspend fun refreshChatSource(chatId: Long): TelegramSyncResult {
        check(_authState.value.step == TelegramAuthStep.Ready) {
            "Reconnect Telegram before refreshing this playlist."
        }
        check(telegramHistoryConnectionAvailable()) {
            "Connect Telegram to refresh this playlist. Previously imported songs are unchanged."
        }
        val accountId = currentUserId?.toString() ?: error("Telegram account is not ready.")
        return sourceSyncCoordinator.foreground {
            withSourceSyncState {
                val selected = telegramDao.selectedSource(accountId, chatId)
                    ?: error("This Telegram chat is no longer a selected music source.")
                try {
                    val result = syncSource(accountId, selected, forceFullScan = true).toDomain()
                    _musicSourceState.update { it.copy(lastSyncResult = result, errorMessage = null) }
                    result
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    _musicSourceState.update { it.copy(errorMessage = safeMessage(error)) }
                    throw error
                }
            }
        }
    }

    override fun syncSelectedSources() = scheduleSourceSync()

    private fun scheduleSourceSync(preferredAccountId: String? = null, preferredChatId: Long? = null) {
        if (currentUserId == null) {
            showMusicSourceError("Telegram account information is still loading.")
            return
        }
        // Automatic indexing is lower priority. A canceled pass resumes from saved checkpoints.
        sourceSyncCoordinator.requestBackground {
            val accountId = currentUserId?.toString() ?: return@requestBackground
            withSourceSyncState {
                val selected = telegramDao.selectedSources(accountId)
                if (selected.isEmpty()) {
                    showMusicSourceError("Choose at least one Telegram music source first.")
                    return@withSourceSyncState
                }
                val total = MutableSyncResult()
                try {
                    val ordered = selected.sortedWith(
                        compareBy<TelegramSelectedSourceEntity> {
                            !(preferredAccountId == accountId && it.chatId == preferredChatId)
                        }.thenBy { it.initialScanComplete },
                    )
                    var firstError: Exception? = null
                    var retryable = false
                    for (source in ordered) {
                        if (currentUserId?.toString() != accountId) return@withSourceSyncState
                        try {
                            // Never recreate a source that was deselected during a previous scan.
                            telegramDao.selectedSource(accountId, source.chatId)?.let {
                                total.add(syncSource(accountId, it))
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (firstError == null) firstError = error
                            retryable = retryable || telegramErrorGuidance(error).retryable
                        }
                    }
                    retrySourceSyncOnReconnect = retryable
                    _musicSourceState.update {
                        it.copy(
                            lastSyncResult = total.toDomain(),
                            errorMessage = firstError?.let(::safeMessage),
                            retryAction = if (firstError != null) TelegramSourceRetry.SYNC_SELECTED else null,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    retrySourceSyncOnReconnect = telegramErrorGuidance(error).retryable
                    _musicSourceState.update {
                        it.copy(errorMessage = safeMessage(error), retryAction = TelegramSourceRetry.SYNC_SELECTED)
                    }
                }
            }
        }
    }

    private fun startClient() {
        lastAuthProgressElapsedMs = SystemClock.elapsedRealtime()
        val apiId = BuildConfig.TELEGRAM_API_ID.toIntOrNull()?.takeIf { it > 0 }
        if (apiId == null || BuildConfig.TELEGRAM_API_HASH.isBlank()) {
            _authState.value = TelegramAuthState(step = TelegramAuthStep.ConfigurationRequired)
            return
        }
        _authState.value = TelegramAuthState(
            step = TelegramAuthStep.Initializing,
            connectionStatus = TelegramConnectionStatus.STARTING,
        )
        clientStartJob = scope.launch {
            runCatching { TdLibClientAdapter() }
                .onSuccess { adapter ->
                    client = adapter
                    clientCollectors = scope.launch {
                        launch { adapter.authorizationStates.filterNotNull().collect {
                            if (client === adapter) handleAuthorizationState(it)
                        } }
                        launch { adapter.updates.collect { if (client === adapter) handleUpdate(it) } }
                        launch { adapter.failures.collect {
                            if (client === adapter) showError("Telegram transport error. Check your network or proxy, then retry.")
                        } }
                    }
                    proxyCoordinator.refresh()
                }
                .onFailure {
                    showError("TDLib could not start. Check the app configuration, then Reset Telegram.")
                    if (restartAttempts < MAX_START_RETRIES && !resettingClient) {
                        val attempt = ++restartAttempts
                        delay(1_000L * (1 shl (attempt - 1)))
                        if (client == null && !resettingClient) startClient()
                    }
                }
        }
    }

    private fun handleUpdate(update: TdApi.Object) {
        when (update) {
            is TdApi.UpdateConnectionState -> {
                val status = when (update.state) {
                    is TdApi.ConnectionStateReady -> TelegramConnectionStatus.CONNECTED
                    is TdApi.ConnectionStateWaitingForNetwork -> TelegramConnectionStatus.WAITING_FOR_NETWORK
                    is TdApi.ConnectionStateConnectingToProxy -> TelegramConnectionStatus.CONNECTING_TO_PROXY
                    is TdApi.ConnectionStateUpdating -> TelegramConnectionStatus.UPDATING
                    else -> TelegramConnectionStatus.CONNECTING
                }
                val previous = _authState.value.connectionStatus
                _authState.update { it.copy(connectionStatus = status) }
                if (status == TelegramConnectionStatus.CONNECTED && previous != status) {
                    lastAuthProgressElapsedMs = SystemClock.elapsedRealtime()
                    autoRecoveryAttempts = 0
                }
                if (status == TelegramConnectionStatus.WAITING_FOR_NETWORK ||
                    status == TelegramConnectionStatus.CONNECTING ||
                    status == TelegramConnectionStatus.CONNECTING_TO_PROXY
                ) refreshAfterTransportRecovery = true
                if (status == TelegramConnectionStatus.CONNECTED && previous != status &&
                    _authState.value.step == TelegramAuthStep.Ready && currentUserId != null
                ) {
                    val recovered = refreshAfterTransportRecovery
                    refreshAfterTransportRecovery = false
                    val now = System.currentTimeMillis()
                    if (recovered && now - lastAutomaticChatRefreshMs > 30_000L) {
                        lastAutomaticChatRefreshMs = now
                        refreshSelectableChats()
                    }
                    if (retrySourceSyncOnReconnect) {
                        retrySourceSyncOnReconnect = false
                        syncSelectedSources()
                    }
                }
            }
            is TdApi.UpdateNewChat -> {
                val activeClient = client
                val userId = currentUserId
                val state = _musicSourceState.value
                if (activeClient != null && userId != null &&
                    (state.chats.size < 200 || update.chat.id in state.selectedChatIds || state.chats.any { it.chatId == update.chat.id })
                ) publishChatSummaries(activeClient, userId, listOf(update.chat))
            }
            is TdApi.UpdateChatTitle -> {
                _musicSourceState.update { state ->
                    state.copy(chats = state.chats.map { if (it.chatId == update.chatId) it.copy(title = update.title) else it })
                }
                refreshSelectedChatMetadata(update.chatId)
            }
            is TdApi.UpdateChatPhoto -> refreshSelectedChatMetadata(update.chatId)
            is TdApi.UpdateNewMessage -> handleNewMessage(update.message)
            // A last-message update can arrive without UpdateNewMessage during initial loading.
            is TdApi.UpdateChatLastMessage -> update.lastMessage?.let(::handleNewMessage)
            is TdApi.UpdateMessageContent -> handleMessageContentChanged(update.chatId, update.messageId)
            is TdApi.UpdateDeleteMessages -> handleDeletedMessages(update)
        }
    }

    private fun handleAuthorizationState(authorizationState: TdApi.AuthorizationState) {
        if (authorizationState is TdApi.AuthorizationStateWaitTdlibParameters) {
            submitParameters()
            return
        }
        val step = authorizationState.toDomainStep()
        if (_authState.value.step != step) {
            lastAuthProgressElapsedMs = SystemClock.elapsedRealtime()
            if (step is TelegramAuthStep.WaitPhoneNumber ||
                step is TelegramAuthStep.WaitCode ||
                step is TelegramAuthStep.Ready
            ) autoRecoveryAttempts = 0
        }
        _authState.update { it.copy(step = step, isSubmitting = false, errorMessage = null) }
        when (step) {
            TelegramAuthStep.Ready -> {
                restartAttempts = 0
                scope.launch { initializeReadyAccount() }
            }
            TelegramAuthStep.Closed -> {
                currentUserId = null
                _musicSourceState.value = TelegramMusicSourceState()
                if (!resettingClient) {
                    val shouldRestart = restartAfterClose || restartAttempts < MAX_START_RETRIES
                    restartAfterClose = false
                    clientCollectors?.cancel()
                    client?.deactivate()
                    client = null
                    if (shouldRestart) {
                        val attempt = ++restartAttempts
                        scope.launch {
                            delay(1_000L * (1 shl (attempt - 1).coerceAtMost(4)))
                            if (client == null && !resettingClient) startClient()
                        }
                    } else {
                        showError("Telegram closed repeatedly. Check your proxy, then use Reset Telegram.")
                    }
                }
            }
            else -> Unit
        }
    }

    private suspend fun initializeReadyAccount() {
        val activeClient = client ?: return
        runCatching { retryTransientTelegramRead { activeClient.send(TdApi.GetMe()) } }
            .onSuccess { me ->
                currentUserId = me.id
                val accountId = me.id.toString()
                reloadPersistedSelection(accountId)
                pruneDeselectedChatPlaylists(accountId)
                // Reconcile incrementally whenever the TDLib session becomes ready. This catches
                // messages that arrived while the process was stopped or before account state was
                // fully restored, without rebuilding the chat history.
                if (telegramDao.selectedSources(accountId).isNotEmpty()) {
                    syncSelectedSources()
                }
                lastAutomaticChatRefreshMs = System.currentTimeMillis()
                refreshSelectableChats()
            }
            .onFailure { showMusicSourceError(safeMessage(it)) }
    }

    private suspend fun reloadPersistedSelection(accountId: String) {
        val sources = telegramDao.selectedSources(accountId)
        val modes = sources.associate { source ->
            source.chatId to if (source.includeInLibrary) TelegramMusicSourceMode.LIBRARY
                else TelegramMusicSourceMode.PLAYLIST_ONLY
        }
        val selected = modes.keys
        val previouslySelected = sourceHistory.previouslySelected(accountId) +
            telegramDao.knownChatIds(accountId) + selected
        _musicSourceState.update { state ->
            state.copy(
                accountId = accountId,
                selectedChatIds = selected,
                sourceModes = modes,
                previouslySelectedChatIds = previouslySelected,
                chats = state.chats.map { it.copy(selected = it.chatId in selected) },
            )
        }
    }

    /** Upgrade older libraries whose deselected chat playlists were left visible. */
    private suspend fun pruneDeselectedChatPlaylists(accountId: String) {
        val selectedIds = telegramDao.selectedSources(accountId).mapTo(mutableSetOf()) { it.chatId }
        telegramDao.knownChatIds(accountId).filterNot(selectedIds::contains).forEach { chatId ->
            playlistDao.deletePlaylist(telegramPlaylistId(accountId, chatId).toString())
        }
    }

    /**
     * TDLib title/photo events are independent of music-message updates. Persist the canonical
     * Telegram title, but only apply it to the playlist when its title has no user override.
     */
    private fun refreshSelectedChatMetadata(chatId: Long) {
        val accountId = currentUserId?.toString() ?: return
        val activeClient = client ?: return
        scope.launch {
            val selected = telegramDao.selectedSource(accountId, chatId) ?: return@launch
            val chat = runCatching { activeClient.send(TdApi.GetChat(chatId)) }.getOrNull() ?: return@launch
            telegramDao.updateSelectedSourceTitle(accountId, chatId, chat.title)
            playlistDao.syncTelegramTitle(telegramPlaylistId(accountId, chatId).toString(), chat.title, Instant.now().toEpochMilli())
            val photoRef = localChatPhotoRef(chat)
            _musicSourceState.update { state ->
                state.copy(chats = state.chats.map { row ->
                    if (row.chatId == chatId) row.copy(title = chat.title, profilePhotoRef = photoRef) else row
                })
            }
            if (photoRef == null && chat.photo != null) {
                val downloaded = resolveChatPhotoRef(activeClient, chat)
                if (downloaded != null) {
                    _musicSourceState.update { state ->
                        state.copy(chats = state.chats.map { row ->
                            if (row.chatId == chatId) row.copy(profilePhotoRef = downloaded) else row
                        })
                    }
                }
            }
        }
    }

    private fun handleNewMessage(message: TdApi.Message) {
        val accountId = currentUserId?.toString() ?: return
        scope.launch {
            // Room is authoritative for source selection. Avoid dropping a live TDLib update just
            // because the in-memory StateFlow has not caught up yet during startup/reconnect.
            val selected = telegramDao.selectedSource(accountId, message.chatId) ?: return@launch
            val imported = persistTelegramMessage(accountId, message)
            // Live updates can arrive out of order. Only a history scan may advance its
            // checkpoint; otherwise a newer unrelated message can hide unsynced songs.
            if (imported != null) {
                syncChatPlaylist(accountId, message.chatId, selected.title)
                reloadPersistedSelection(accountId)
            }
        }
    }

    private fun handleMessageContentChanged(chatId: Long, messageId: Long) {
        val accountId = currentUserId?.toString() ?: return
        val activeClient = client ?: return
        scope.launch {
            val selected = telegramDao.selectedSource(accountId, chatId) ?: return@launch
            runCatching { activeClient.send(TdApi.GetMessage(chatId, messageId)) }
                .onSuccess {
                    persistTelegramMessage(accountId, it)
                    syncChatPlaylist(accountId, chatId, selected.title)
                }
        }
    }

    private fun handleDeletedMessages(update: TdApi.UpdateDeleteMessages) {
        if (update.fromCache && !update.isPermanent) return
        val accountId = currentUserId?.toString() ?: return
        scope.launch {
            val selected = telegramDao.selectedSource(accountId, update.chatId) ?: return@launch
            val ids = telegramDao.trackSourceIdsForMessages(accountId, update.chatId, update.messageIds.toList())
            if (ids.isNotEmpty()) libraryDao.updateAvailability(ids, SourceAvailability.MISSING, Instant.now().toEpochMilli())
            syncChatPlaylist(accountId, update.chatId, selected.title)
        }
    }

    private suspend fun syncOneSource(accountId: String, chatId: Long) {
        try {
            sourceSyncCoordinator.foreground {
                withSourceSyncState {
                    val selected = telegramDao.selectedSource(accountId, chatId)
                        ?: return@withSourceSyncState
                    // Only the small playable preview owns the foreground lane. Deep history,
                    // profile reconciliation and checkpoint commits are background work.
                    try {
                        previewNewSource(accountId, selected)
                    } finally {
                        if (currentUserId?.toString() == accountId) {
                            scheduleSourceSync(accountId, chatId)
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            _musicSourceState.update { it.copy(errorMessage = safeMessage(error)) }
        }
    }

    /**
     * Publish playable metadata from whichever recent/filtered read finishes first.
     * This is intentionally additive: no checkpoint, missing-source reconciliation or
     * media downloads may depend on the result of a partial search.
     */
    private suspend fun previewNewSource(accountId: String, selected: TelegramSelectedSourceEntity) {
        val activeClient = client ?: return
        val chatId = selected.chatId
        fun playable(messages: List<TdApi.Message>): List<TdApi.Message> =
            messages.filter { it.chatId == chatId && it.toAudioCandidate() != null }

        collectTelegramPlayablePreview(
            reads = listOf(
                { boundedChatRead(600L) {
                    playable(activeClient.sendBound(TdApi.GetChatHistory(chatId, 0L, 0, 50, true)).messages.toList())
                }.orEmpty() },
                { boundedChatRead(4_000L) {
                    playable(searchMediaPage(activeClient, chatId, TelegramMediaFilter.AUDIO, 0L, 40).rows)
                }.orEmpty() },
                { boundedChatRead(4_000L) {
                    playable(searchMediaPage(activeClient, chatId, TelegramMediaFilter.DOCUMENT, 0L, 30).rows)
                }.orEmpty() },
            ),
            key = { message -> message.id },
        ) { batch ->
            if (client !== activeClient || currentUserId?.toString() != accountId ||
                telegramDao.selectedSource(accountId, chatId) == null
            ) return@collectTelegramPlayablePreview
            for (message in batch) {
                persistTelegramMessage(accountId, message)
            }
            syncChatPlaylist(accountId, chatId, selected.title)
        }
    }

    private suspend fun searchMediaPage(
        activeClient: TdLibClientAdapter,
        chatId: Long,
        mediaFilter: TelegramMediaFilter,
        cursor: Long,
        pageSize: Int = 100,
    ): TelegramMediaPage<TdApi.Message> {
        val request = TdApi.SearchChatMessages().apply {
            this.chatId = chatId
            query = ""
            fromMessageId = cursor
            limit = pageSize
            filter = when (mediaFilter) {
                TelegramMediaFilter.AUDIO -> TdApi.SearchMessagesFilterAudio()
                TelegramMediaFilter.DOCUMENT -> TdApi.SearchMessagesFilterDocument()
            }
        }
        val page = withTimeoutOrNull(12_000L) { activeClient.sendBound(request) }
            ?: throw IOException("Telegram media search timed out")
        val messages = page.messages.toList()
        check(messages.all { it.chatId == chatId }) { "Telegram returned a different chat." }
        return TelegramMediaPage(messages, page.nextFromMessageId)
    }

    private fun verifyMusicSyncSession(activeClient: TdLibClientAdapter, accountId: String) {
        check(client === activeClient && currentUserId?.toString() == accountId &&
            authState.value.step == TelegramAuthStep.Ready) { "Telegram session changed." }
    }

    private fun verifyMusicSyncConnected(activeClient: TdLibClientAdapter, accountId: String) {
        verifyMusicSyncSession(activeClient, accountId)
        if (authState.value.connectionStatus != TelegramConnectionStatus.CONNECTED) {
            throw IOException("Telegram connection interrupted during music sync")
        }
    }

    private suspend fun syncSource(
        accountId: String,
        selected: TelegramSelectedSourceEntity,
        forceFullScan: Boolean = false,
    ): MutableSyncResult {
        val activeClient = client ?: error("Telegram is not ready yet.")
        val chatId = selected.chatId
        val result = MutableSyncResult(chatsSynced = 1)
        val checkpoint = telegramSyncCheckpoint(selected.newestMessageId, selected.initialScanComplete, forceFullScan)
        val seenEligibleIds = mutableSetOf<Long>()
        val processedMessageIds = mutableSetOf<Long>()
        var newestScanned = selected.newestMessageId ?: 0L
        // Capture existing sources before scanning. A concurrent live arrival is never a
        // deletion candidate merely because it was not in the search snapshot.
        val knownBeforeScan = if (checkpoint == null) {
            telegramDao.telegramMessageSourcesForChat(accountId, chatId)
        } else emptyList()

        suspend fun checkSelected() {
            verifyMusicSyncSession(activeClient, accountId)
            check(telegramDao.selectedSource(accountId, chatId) != null) {
                "This chat is no longer a selected music source."
            }
        }

        suspend fun publish(messages: List<TdApi.Message>) {
            checkSelected()
            var pending = 0
            for (message in messages) {
                if (checkpoint != null && message.id <= checkpoint) continue
                if (!processedMessageIds.add(message.id)) continue
                verifyMusicSyncSession(activeClient, accountId)
                result.messagesScanned++
                newestScanned = maxOf(newestScanned, message.id)
                val created = persistTelegramMessage(accountId, message) ?: continue
                seenEligibleIds += message.id
                if (created) result.tracksImported++ else result.tracksUpdated++
                pending++
                if (result.tracksImported + result.tracksUpdated == 1 || pending >= 16) {
                    syncChatPlaylist(accountId, chatId, selected.title)
                    pending = 0
                }
            }
            if (pending > 0) syncChatPlaylist(accountId, chatId, selected.title)
        }

        suspend fun refreshProfileMusicIfApplicable() {
            if (selected.kind != TelegramChatKind.PRIVATE.name &&
                selected.kind != TelegramChatKind.SAVED_MESSAGES.name
            ) return
            verifyMusicSyncSession(activeClient, accountId)
            try {
                refreshPersonProfileMusic(chatId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _musicSourceState.update {
                    it.copy(errorMessage = "Profile music for " + selected.title + ": " + safeMessage(error))
                }
            }
        }

        // A temporary connection failure must not turn a cached empty search into a completed
        // initial scan or a new checkpoint. The foreground preview remains available meanwhile.
        withTimeoutOrNull(10_000L) {
            authState.first { it.connectionStatus == TelegramConnectionStatus.CONNECTED }
        } ?: throw IOException("Telegram connection timed out before music sync")
        checkSelected()

        var refreshedProfile = false
        suspend fun refreshProfileOnce() {
            if (!refreshedProfile) {
                refreshedProfile = true
                refreshProfileMusicIfApplicable()
            }
        }

        // Only unsupported/invalid search or a broken cursor invokes the old history path.
        // Network timeouts, flood waits, cancellation and authorization errors never trigger
        // a competing scan or advance a checkpoint.
        val mediaSupported = try {
            scanTelegramMediaPages(
                checkpoint = checkpoint,
                key = { message: TdApi.Message -> message.id },
                read = { filter, cursor ->
                    checkSelected()
                    searchMediaPage(activeClient, chatId, filter, cursor)
                },
                publish = { messages ->
                    publish(messages)
                    if (result.tracksImported + result.tracksUpdated > 0) refreshProfileOnce()
                },
            )
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: TelegramMediaPaginationException) {
            false
        } catch (error: TdLibException) {
            if (error.errorCode == 400 || error.errorCode == 501) false else throw error
        }

        if (!mediaSupported) {
            var cursor = 0L
            while (true) {
                checkSelected()
                val page = withTimeoutOrNull(12_000L) {
                    activeClient.sendBound(TdApi.GetChatHistory(chatId, cursor, 0, 100, false))
                } ?: throw IOException("Telegram history fallback timed out")
                val rows = page.messages.toList()
                if (rows.isEmpty()) break
                check(rows.all { it.chatId == chatId && it.id > 0L &&
                    (cursor == 0L || it.id <= cursor) }) { "Invalid Telegram history page." }
                publish(rows)
                if (result.tracksImported + result.tracksUpdated > 0) refreshProfileOnce()
                if (checkpoint != null && rows.any { it.id <= checkpoint }) break
                val next = rows.minOf { it.id }
                if (cursor != 0L && next >= cursor) throw IOException("Telegram history cursor did not progress")
                cursor = next
            }
        }
        refreshProfileOnce()
        verifyMusicSyncConnected(activeClient, accountId)
        checkSelected()

        // Search indexes may omit messages. Absence from a filtered result alone is
        // never proof of deletion; ask TDLib for each previously known missing candidate.
        // No destructive writes occur until all verification reads have succeeded.
        val staleIds = mutableSetOf<String>()
        if (shouldReconcileTelegramMissing(selected.initialScanComplete, forceFullScan, checkpoint == null)) {
            val candidates = knownBeforeScan.filterNot { it.messageId in seenEligibleIds }
            for (batch in candidates.chunked(50)) {
                verifyMusicSyncConnected(activeClient, accountId)
                checkSelected()
                val ids = batch.map { it.messageId }.toLongArray()
                val response = withTimeoutOrNull(12_000L) {
                    activeClient.sendBound(TdApi.GetMessages(chatId, ids))
                } ?: throw IOException("Telegram message verification timed out")
                check(response.messages.size == batch.size) { "Incomplete Telegram message verification." }
                for ((index, old) in batch.withIndex()) {
                    val message: TdApi.Message? = response.messages[index]
                    if (message == null) {
                        staleIds += old.trackSourceId
                    } else {
                        check(message.chatId == chatId && message.id == old.messageId) {
                            "Telegram message verification did not match."
                        }
                        if (message.toAudioCandidate() == null) staleIds += old.trackSourceId
                        else publish(listOf(message))
                    }
                }
            }
        }

        database.withTransaction {
            verifyMusicSyncConnected(activeClient, accountId)
            checkSelected()
            val now = Instant.now().toEpochMilli()
            staleIds.toList().chunked(400).forEach {
                libraryDao.updateAvailability(it, SourceAvailability.MISSING, now)
            }
            result.sourcesMarkedMissing = staleIds.size
            // Both filters (or a successful fallback) must finish before the shared checkpoint
            // is advanced. A canceled/failed scan leaves the previous checkpoint intact.
            telegramDao.updateSyncCheckpoint(
                accountId = accountId,
                chatId = chatId,
                newestMessageId = newestScanned.takeIf { it > 0L },
                initialScanComplete = telegramInitialScanComplete(selected.initialScanComplete, checkpoint == null),
                syncedAt = now,
            )
            syncChatPlaylist(accountId, chatId, selected.title)
        }
        return result
    }

    override suspend fun personChatIdForPlaylist(playlistId: UUID): Long? {
        val accountId = currentUserId?.toString() ?: _musicSourceState.value.accountId ?: return null
        return personChatIdFromSelectedSources(accountId, playlistId, telegramDao.selectedSources(accountId))
    }

    override suspend fun refreshPersonProfileMusic(chatId: Long): Int {
        val accountId = currentUserId?.toString()
            ?: _musicSourceState.value.accountId ?: error("Telegram account is not ready.")
        val selected = telegramDao.selectedSource(accountId, chatId)
            ?: error("This person is no longer selected as a music source.")
        require(selected.kind == TelegramChatKind.PRIVATE.name ||
            selected.kind == TelegramChatKind.SAVED_MESSAGES.name) {
            "Profile music is only available for people."
        }
        return profileSyncMutexes.getOrPut(chatId) { Mutex() }.withLock {
            val count = syncProfileMusic(accountId, selected)
            // Flush the playlist immediately; chat history can be huge or inaccessible.
            syncChatPlaylist(accountId, chatId, selected.title)
            count
        }
    }

    /** Profile music is paginated independently; failed/incomplete fetch never prunes old tracks. */
    private suspend fun syncProfileMusic(accountId: String, selected: TelegramSelectedSourceEntity): Int {
        val activeClient = client ?: error("Telegram is not connected.")
        val chat = activeClient.send(TdApi.GetChat(selected.chatId))
        val privateChat = chat.type as? TdApi.ChatTypePrivate
            ?: error("Profile music requires a private Telegram chat.")
        val seen = mutableSetOf<Long>()
        var offset = 0
        var total = Int.MAX_VALUE
        while (offset < 10_000 && offset < total) {
            val result = activeClient.send(TdApi.GetUserProfileAudios(privateChat.userId, offset, 100))
            total = result.totalCount
            if (result.audios.isEmpty()) break
            for (audio in result.audios) {
                val id = telegramProfileMessageId(audio.profileIdentity())
                persistTelegramCandidate(accountId, selected.chatId, id, audio.toAudioCandidate(id))
                seen += id
            }
            offset += result.audios.size
            if (offset >= result.totalCount) break
        }
        // Do not silently delete from a previously successful scan if Telegram truncated
        // the result or the configured safety limit was reached.
        if (offset >= total) {
            val stale = telegramDao.telegramProfileSourcesForChat(accountId, selected.chatId)
                .filterNot { it.messageId in seen }
                .map { it.trackSourceId }
            if (stale.isNotEmpty()) {
                libraryDao.updateAvailability(stale, SourceAvailability.MISSING, Instant.now().toEpochMilli())
            }
        }
        return seen.size
    }

    /** Returns true for a new source, false for an update, null for non-music. */
    private suspend fun persistTelegramMessage(accountId: String, message: TdApi.Message): Boolean? {
        val candidate = message.toAudioCandidate() ?: return null
        return persistTelegramCandidate(accountId, message.chatId, message.id, candidate)
    }

    private suspend fun persistTelegramCandidate(
        accountId: String, chatId: Long, messageId: Long, candidate: TelegramAudioCandidate,
    ): Boolean {
        val now = Instant.now().toEpochMilli()
        var affectedTrackId: String? = null
        val created = database.withTransaction {
            val existingTelegram = telegramDao.telegramSourceForMessage(accountId, chatId, messageId)
            val selectedSource = telegramDao.selectedSource(accountId, chatId)
            val existingSource = existingTelegram?.let { libraryDao.sourceById(it.trackSourceId) }
            val existingTrack = existingSource?.let { libraryDao.trackById(it.trackId) }
            val created = existingSource == null
            val normalizedTitle = TextNormalizer.normalize(candidate.title) ?: "unknown track"
            val normalizedArtist = TextNormalizer.normalize(candidate.artist)
            val trackId = existingTrack?.id ?: existingSource?.trackId ?: findMatchingTrack(
                IncomingTrackIdentity(
                    normalizedTitle = normalizedTitle,
                    normalizedArtist = normalizedArtist,
                    durationMs = candidate.durationMs,
                ),
                accountId,
                candidate.persistentFileId,
            ) ?: UUID.randomUUID().toString()
            affectedTrackId = trackId
            val sourceId = existingSource?.id ?: UUID.randomUUID().toString()
            val canonicalTrack = existingTrack ?: libraryDao.trackById(trackId)
            // A new occurrence must not overwrite the established song's display metadata.
            // A refresh of the same occurrence may still refine its own metadata.
            val trackTitle = if (existingSource == null && canonicalTrack != null &&
                canonicalTrack.normalizedTitle != "unknown track"
            ) canonicalTrack.title else candidate.title
            val trackArtist = if (existingSource == null && canonicalTrack != null) {
                canonicalTrack.artist ?: candidate.artist
            } else candidate.artist

            val isNewArrival = existingTelegram?.isUnheardNew ?: (
                created && canonicalTrack == null && NewTelegramTrackPolicy.isNewAfterBaseline(
                    selectedSource?.initialScanComplete == true,
                    selectedSource?.newestMessageId,
                    messageId,
                )
            )
            libraryDao.upsertTrack(
                TrackEntity(
                    id = trackId,
                    title = trackTitle,
                    normalizedTitle = TextNormalizer.normalize(trackTitle) ?: "unknown track",
                    artist = trackArtist,
                    normalizedArtist = TextNormalizer.normalize(trackArtist),
                    album = canonicalTrack?.album,
                    durationMs = candidate.durationMs.takeIf { it > 0L } ?: canonicalTrack?.durationMs ?: 0L,
                    trackNumber = canonicalTrack?.trackNumber,
                    year = canonicalTrack?.year,
                    artworkRef = canonicalTrack?.artworkRef,
                    favorite = canonicalTrack?.favorite ?: false,
                    hidden = canonicalTrack?.hidden ?: false,
                    addedToLibrary = canonicalTrack?.addedToLibrary ?: false,
                    isUnheardNew = canonicalTrack?.isUnheardNew ?: isNewArrival,
                    createdAtEpochMs = canonicalTrack?.createdAtEpochMs ?: now,
                    updatedAtEpochMs = now,
                ),
            )
            libraryDao.upsertSource(
                TrackSourceEntity(
                    id = sourceId,
                    trackId = trackId,
                    type = TrackSourceType.TELEGRAM_REMOTE,
                    availability = SourceAvailability.REMOTE_ONLY,
                    contentUri = null,
                    localPath = null,
                    mimeType = candidate.mimeType,
                    fileSizeBytes = candidate.fileSizeBytes,
                    contentHashSha256 = existingSource?.contentHashSha256,
                    trainingEligible = existingSource?.trainingEligible ?: true,
                    createdAtEpochMs = existingSource?.createdAtEpochMs ?: now,
                    lastVerifiedAtEpochMs = now,
                ),
            )
            telegramDao.upsertTelegramTrackSource(
                TelegramTrackSourceEntity(
                    trackSourceId = sourceId,
                    accountId = accountId,
                    chatId = chatId,
                    messageId = messageId,
                    tdFileId = candidate.fileId,
                    tdPersistentFileId = candidate.persistentFileId,
                    fileName = candidate.fileName,
                    telegramTitle = candidate.title,
                    telegramPerformer = candidate.artist,
                    remoteRevisionKey = null,
                    isUnheardNew = isNewArrival,
                ),
            )
            created
        }
        affectedTrackId?.let { searchIndexer.refreshTrack(it) }
        return created
    }

    override suspend fun chatOriginForTrack(trackId: UUID): TelegramTrackOrigin? {
        val accountId = currentUserId?.toString()
        val sources = if (accountId != null) telegramDao.telegramSourcesForTrack(accountId, trackId.toString())
            else telegramDao.telegramSourcesForAnyAccountTrack(trackId.toString()).let { rows ->
                val firstAccount = rows.firstOrNull()?.accountId
                rows.filter { it.accountId == firstAccount }
            }
        if (currentUserId?.toString() != accountId) return null
        val account = sources.firstOrNull()?.accountId ?: return null
        val snapshot = _musicSourceState.value
        val chats = if (snapshot.accountId == account) snapshot.chats.associateBy { it.chatId } else emptyMap()
        val titles = telegramDao.selectedSources(account).associate { it.chatId to it.title }
        val origins = sources.distinctBy { it.chatId }.map { source ->
            val chat = chats[source.chatId]
            TelegramTrackOrigin(
                chatId = source.chatId,
                title = chat?.title ?: titles[source.chatId] ?: "Telegram chat ${source.chatId}",
                profilePhotoRef = chat?.profilePhotoRef,
                isProfileMusic = telegramSourceIsProfileMusic(source.messageId),
            )
        }
        if (currentUserId?.toString() != accountId) return null
        val primary = origins.firstOrNull() ?: return null
        return if (origins.size == 1) primary else
            primary.copy(availableChatCount = origins.size, chatOptions = origins)
    }

    override suspend fun refreshChatOriginForTrack(trackId: UUID): TelegramTrackOrigin? {
        val origin = chatOriginForTrack(trackId) ?: return null
        val accountId = currentUserId ?: return origin
        val activeClient = client.takeIf { _authState.value.step == TelegramAuthStep.Ready } ?: return origin
        // At most three avatar requests, and only while a menu is open.
        val refreshed = origin.chatOptions.ifEmpty { listOf(origin) }.mapIndexed { index, item ->
            if (index >= 3 || item.profilePhotoRef != null || currentUserId != accountId) item
            else {
                val chat = try { activeClient.send(TdApi.GetChat(item.chatId)) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                if (chat == null || currentUserId != accountId) item else {
                    val photo = resolveChatPhotoRef(activeClient, chat)
                    val updated = item.copy(title = chat.title.takeIf(String::isNotBlank) ?: item.title, profilePhotoRef = photo)
                    _musicSourceState.update { state ->
                        if (currentUserId != accountId) state else state.copy(chats = state.chats.map { cached ->
                            if (cached.chatId == item.chatId) cached.copy(title = updated.title, profilePhotoRef = photo ?: cached.profilePhotoRef)
                            else cached
                        })
                    }
                    updated
                }
            }
        }
        return if (refreshed.size == 1) refreshed.first() else
            refreshed.first().copy(availableChatCount = refreshed.size, chatOptions = refreshed)
    }

    override suspend fun messageLinkForTrack(trackId: UUID): String? {
        // The same source table holds Telegram messages (positive messageId) and
        // profile music (negative synthetic IDs). A profile audio has no message link.
        val source = currentUserId?.toString()?.let { accountId ->
            telegramDao.telegramSourceForTrack(accountId, trackId.toString())
        } ?: telegramDao.telegramSourceForAnyAccountTrack(trackId.toString()) ?: return null
        return messageLinkForSource(source)
    }

    override suspend fun messageLinkForTrackInChat(trackId: UUID, chatId: Long): String? {
        val accountId = currentUserId?.toString() ?: return null
        val source = telegramDao.telegramSourceForTrackInChat(accountId, chatId, trackId.toString()) ?: return null
        if (currentUserId?.toString() != accountId) return null
        val link = messageLinkForSource(source)
        return link.takeIf { currentUserId?.toString() == accountId }
    }

    private suspend fun messageLinkForSource(source: TelegramTrackSourceEntity): String? {
        val activeClient = client.takeIf {
            currentUserId?.toString() == source.accountId &&
                _authState.value.step == TelegramAuthStep.Ready
        }

        if (source.messageId < 0L) {
            // A private chat ID is not necessarily the corresponding user ID.
            // Resolve the actual peer through TDLib; never construct a profile link
            // from the synthetic message ID or an unverified chat identifier.
            val resolved = activeClient?.let { tdlib ->
                runCatching {
                    val privateChat = tdlib.send(TdApi.GetChat(source.chatId)).type
                        as? TdApi.ChatTypePrivate ?: return@runCatching null
                    val userId = privateChat.userId
                    val user = runCatching { tdlib.send(TdApi.GetUser(userId)) }.getOrNull()
                    telegramProfileDeepLink(
                        userId,
                        user?.usernames?.activeUsernames?.firstOrNull(),
                        user?.phoneNumber,
                    )
                }.getOrNull()
            }
            return resolved
        }

        if (source.messageId <= 0L) return null
        if (activeClient != null) {
            // TDLib generates correct public/private links, including its own message IDs.
            val link = runCatching {
                activeClient.send(
                    TdApi.GetMessageLink(source.chatId, source.messageId, 0, 0, "", false, false),
                ).link
            }.getOrNull()
            if (link?.startsWith("https://t.me/") == true) return link
        }

        // Saved Messages and private/basic-group messages usually have no shareable link.
        return telegramMessageDeepLink(source.chatId, source.messageId)
    }

    override suspend fun trackIdsForChat(chatId: Long): List<UUID> {
        val accountId = currentUserId?.toString() ?: _musicSourceState.value.accountId ?: return emptyList()
        return telegramDao.activeTrackIdsForChat(accountId, chatId)
            .mapNotNull { trackId -> runCatching { UUID.fromString(trackId) }.getOrNull() }
    }

    override suspend fun profileTrackIdsForChat(chatId: Long): Set<UUID> {
        val accountId = currentUserId?.toString() ?: _musicSourceState.value.accountId ?: return emptySet()
        return telegramDao.activeProfileTrackIdsForChat(accountId, chatId)
            .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
            .toSet()
    }

    override suspend fun messageTrackIdsForChat(chatId: Long): Set<UUID> {
        val accountId = currentUserId?.toString() ?: _musicSourceState.value.accountId ?: return emptySet()
        return telegramDao.activeMessageTrackIdsForChat(accountId, chatId)
            .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }.toSet()
    }

    private suspend fun ensureChatPlaylist(accountId: String, chatId: Long, title: String) {
        val now = Instant.now().toEpochMilli()
        // Membership is source-managed; user-edited title, description and artwork are not.
        playlistDao.insertPlaylistIfAbsent(
            PlaylistEntity(
                id = telegramPlaylistId(accountId, chatId).toString(),
                title = title.ifBlank { "Telegram" },
                telegramManaged = true,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            ),
        )
        playlistDao.syncTelegramTitle(telegramPlaylistId(accountId, chatId).toString(), title.ifBlank { "Telegram" }, now)
    }

    private suspend fun syncChatPlaylist(accountId: String, chatId: Long, title: String) = database.withTransaction {
        val playlistId = telegramPlaylistId(accountId, chatId).toString()
        // A sync started before deselection must not re-create the generated playlist.
        val selected = telegramDao.selectedSource(accountId, chatId)
        if (selected == null) {
            playlistDao.deletePlaylist(playlistId)
            return@withTransaction
        }
        // Read the latest title; an in-flight message sync may hold an older source snapshot.
        ensureChatPlaylist(accountId, chatId, selected.title)
        val now = Instant.now().toEpochMilli()
        val trackIds = telegramDao.activeTrackIdsForChat(accountId, chatId)
        playlistDao.clearTracks(playlistId)
        if (trackIds.isNotEmpty()) {
            playlistDao.upsertTracks(
                trackIds.mapIndexed { index, trackId ->
                    PlaylistTrackEntity(playlistId, trackId, index, now)
                },
            )
        }
    }

    private fun localChatPhotoRef(chat: TdApi.Chat): String? {
        val photo = chat.photo?.small ?: return null
        if (!photo.local.isDownloadingCompleted || photo.local.path.isBlank()) return null
        return File(photo.local.path).takeIf(File::isFile)?.let { Uri.fromFile(it).toString() }
    }

    private suspend fun resolveChatPhotoRef(activeClient: TdLibClientAdapter, chat: TdApi.Chat): String? {
        localChatPhotoRef(chat)?.let { return it }
        val photo = chat.photo?.small ?: return null
        val resolved = runCatching {
            activeClient.send(TdApi.DownloadFile(photo.id, CHAT_PHOTO_PRIORITY, 0L, 0L, true))
        }.getOrNull() ?: return null
        val path = resolved.local.path.takeIf {
            resolved.local.isDownloadingCompleted && it.isNotBlank()
        } ?: return null
        return File(path).takeIf(File::isFile)?.let { Uri.fromFile(it).toString() }
    }

    private suspend fun findMatchingTrack(
        incoming: IncomingTrackIdentity,
        accountId: String,
        persistentFileId: String?,
    ): String? {
        if (!persistentFileId.isNullOrBlank()) {
            // Exact identity is account-scoped and indexed. Never add a third canonical track
            // merely because older imports already contain two copies.
            telegramDao.preferredTrackIdForPersistentTelegramFile(accountId, persistentFileId)
                ?.let { return it }
        }
        val artist = incoming.normalizedArtist ?: return null
        val candidates = libraryDao.matchingTracks(incoming.normalizedTitle, artist).map { track ->
            TrackMatchCandidate(
                trackId = track.id,
                normalizedTitle = track.normalizedTitle,
                normalizedArtist = track.normalizedArtist,
                durationMs = track.durationMs,
            )
        }
        return UnifiedTrackMatcher.match(incoming, candidates)
    }

    private fun submitParameters() {
        val apiId = requireNotNull(BuildConfig.TELEGRAM_API_ID.toIntOrNull())
        val root = File(context.noBackupFilesDir, "tdlib").apply { mkdirs() }
        val databaseDirectory = File(root, "database").apply { mkdirs() }
        val filesDirectory = File(root, "files").apply { mkdirs() }
        submitRequest {
            TdApi.SetTdlibParameters(
                false,
                databaseDirectory.absolutePath,
                filesDirectory.absolutePath,
                byteArrayOf(),
                true, // use_file_database
                true, // use_chat_info_database
                true, // use_message_database: required by SearchChatMessages
                false, // use_secret_chats
                apiId,
                BuildConfig.TELEGRAM_API_HASH,
                Locale.getDefault().toLanguageTag(),
                Build.MODEL,
                Build.VERSION.RELEASE,
                BuildConfig.VERSION_NAME,
            )
        }
    }

    private fun <R : TdApi.Object> submit(value: String, emptyMessage: String, request: (String) -> TdApi.Function<R>) {
        if (value.isBlank()) {
            showError(emptyMessage)
            return
        }
        submitRequest { request(value.trim()) }
    }

    private fun <R : TdApi.Object> submitRequest(request: () -> TdApi.Function<R>) {
        val activeClient = client
        if (activeClient == null) {
            showError("Telegram is not ready yet.")
            return
        }
        val stepAtRequest = _authState.value.step
        lastAuthProgressElapsedMs = SystemClock.elapsedRealtime()
        _authState.update { it.copy(isSubmitting = true, errorMessage = null) }
        scope.launch {
            runCatching { activeClient.send(request()) }
                .onSuccess {
                    _authState.update { current ->
                        if (current.step == stepAtRequest) current.copy(isSubmitting = false) else current
                    }
                }
                .onFailure { error ->
                    _authState.update { current -> current.copy(isSubmitting = false, errorMessage = safeMessage(error)) }
                }
        }
    }

    private fun showError(message: String) {
        _authState.update { it.copy(isSubmitting = false, errorMessage = message) }
    }

    private fun showMusicSourceError(message: String) {
        _musicSourceState.update {
            it.copy(isLoadingChats = false, isSyncing = false,
                errorMessage = message, retryAction = null)
        }
    }

    private fun safeMessage(error: Throwable): String = telegramErrorGuidance(error).message

    private companion object {
        const val CHAT_PHOTO_PRIORITY = 2
        const val MAX_START_RETRIES = 3
    }
}

/** Main first, then Archive, then persisted sources; preserve TDLib order and unique IDs. */
internal fun mergeSelectableTelegramChatIds(
    main: List<Long>,
    archived: List<Long>,
    selected: Set<Long>,
    previouslySelected: Set<Long>,
): List<Long> = LinkedHashSet<Long>().apply {
    addAll(main)
    addAll(archived)
    addAll(selected)
    addAll(previouslySelected)
}.toList()

/** An interrupted initial scan must resume until the full history has been visited. */
internal fun telegramInitialScanComplete(previous: Boolean, verifiedHistoryEnd: Boolean): Boolean =
    previous || verifiedHistoryEnd

/** Explicit rescans bypass incremental checkpoints and prune only after reaching history end. */
internal fun telegramSyncCheckpoint(
    newestMessageId: Long?,
    initialScanComplete: Boolean,
    forceFullScan: Boolean,
): Long? = newestMessageId.takeIf { initialScanComplete && !forceFullScan }

internal fun shouldReconcileTelegramMissing(
    initialScanComplete: Boolean,
    forceFullScan: Boolean,
    reachedHistoryEnd: Boolean,
): Boolean = reachedHistoryEnd && (forceFullScan || !initialScanComplete)

internal fun chatIdFromSelectedSources(
    accountId: String,
    playlistId: UUID,
    sources: List<TelegramSelectedSourceEntity>,
): Long? = sources.firstOrNull { source ->
    source.accountId == accountId &&
        telegramPlaylistId(accountId, source.chatId) == playlistId
}?.chatId

/** Uses persisted kind/ID; never relies on the chat-picker loading before navigation. */
internal fun personChatIdFromSelectedSources(
    accountId: String,
    playlistId: UUID,
    sources: List<TelegramSelectedSourceEntity>,
): Long? = sources.firstOrNull { source ->
    (source.kind == TelegramChatKind.PRIVATE.name ||
        source.kind == TelegramChatKind.SAVED_MESSAGES.name) &&
        source.accountId == accountId &&
        telegramPlaylistId(accountId, source.chatId) == playlistId
}?.chatId

private data class MutableSyncResult(
    var chatsSynced: Int = 0,
    var messagesScanned: Int = 0,
    var tracksImported: Int = 0,
    var tracksUpdated: Int = 0,
    var sourcesMarkedMissing: Int = 0,
) {
    fun add(other: MutableSyncResult) {
        chatsSynced += other.chatsSynced
        messagesScanned += other.messagesScanned
        tracksImported += other.tracksImported
        tracksUpdated += other.tracksUpdated
        sourcesMarkedMissing += other.sourcesMarkedMissing
    }

    fun toDomain() = TelegramSyncResult(chatsSynced, messagesScanned, tracksImported, tracksUpdated, sourcesMarkedMissing)
}

private fun TdApi.Chat.toSummary(
    currentUserId: Long,
    selected: Boolean,
    profilePhotoRef: String?,
): TelegramChatSummary {
    val kind = when (val chatType = type) {
        is TdApi.ChatTypePrivate -> if (chatType.userId == currentUserId) TelegramChatKind.SAVED_MESSAGES else TelegramChatKind.PRIVATE
        is TdApi.ChatTypeBasicGroup -> TelegramChatKind.BASIC_GROUP
        is TdApi.ChatTypeSupergroup -> TelegramChatKind.SUPERGROUP_OR_CHANNEL
        is TdApi.ChatTypeSecret -> TelegramChatKind.SECRET
        else -> TelegramChatKind.PRIVATE
    }
    return TelegramChatSummary(
        chatId = id,
        title = title.ifBlank { "Untitled chat" },
        kind = kind,
        selected = selected,
        profilePhotoRef = profilePhotoRef,
        isArchived = chatLists.any { it is TdApi.ChatListArchive },
    )
}

internal fun TdApi.AuthorizationState.toDomainStep(): TelegramAuthStep = when (this) {
    is TdApi.AuthorizationStateWaitPhoneNumber -> TelegramAuthStep.WaitPhoneNumber
    is TdApi.AuthorizationStateWaitCode -> TelegramAuthStep.WaitCode(phoneNumber = codeInfo.phoneNumber, timeoutSeconds = codeInfo.timeout)
    is TdApi.AuthorizationStateWaitPassword -> TelegramAuthStep.WaitPassword(
        hint = passwordHint,
        hasRecoveryEmail = hasRecoveryEmailAddress,
        recoveryEmailPattern = recoveryEmailAddressPattern,
    )
    is TdApi.AuthorizationStateWaitEmailAddress -> TelegramAuthStep.WaitEmailAddress
    is TdApi.AuthorizationStateWaitEmailCode -> TelegramAuthStep.WaitEmailCode(emailPattern = codeInfo.emailAddressPattern, codeLength = codeInfo.length)
    is TdApi.AuthorizationStateWaitRegistration -> TelegramAuthStep.WaitRegistration
    is TdApi.AuthorizationStateWaitOtherDeviceConfirmation -> TelegramAuthStep.WaitOtherDeviceConfirmation(link)
    is TdApi.AuthorizationStateReady -> TelegramAuthStep.Ready
    is TdApi.AuthorizationStateLoggingOut -> TelegramAuthStep.LoggingOut
    is TdApi.AuthorizationStateClosing -> TelegramAuthStep.Closing
    is TdApi.AuthorizationStateClosed -> TelegramAuthStep.Closed
    is TdApi.AuthorizationStateWaitPremiumPurchase -> TelegramAuthStep.Unsupported("Telegram Premium is required to complete this login.")
    is TdApi.AuthorizationStateWaitTdlibParameters -> TelegramAuthStep.Initializing
    else -> TelegramAuthStep.Unsupported("This Telegram authorization step is not supported yet.")
}
