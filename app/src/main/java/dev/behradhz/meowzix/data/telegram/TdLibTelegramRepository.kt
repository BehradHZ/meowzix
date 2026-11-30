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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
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

    override fun refreshSelectableChats() {
        val activeClient = client ?: return showMusicSourceError("Telegram is not ready yet.")
        val userId = currentUserId ?: return showMusicSourceError("Telegram account information is still loading.")
        if (_musicSourceState.value.isLoadingChats) return
        _musicSourceState.update { it.copy(isLoadingChats = true, errorMessage = null, retryAction = null) }
        scope.launch {
            runCatching {
                retryTransientTelegramRead {
                val accountId = userId.toString()
                val selectedIds = telegramDao.selectedSources(accountId).mapTo(mutableSetOf()) { it.chatId }
                val previouslySelected = sourceHistory.previouslySelected(accountId) +
                    telegramDao.knownChatIds(accountId) + selectedIds
                // TDLib's null chat list is Main only; archived chats need a separate list.
                // GetChats is a local snapshot. Request one Archive page first so a fresh
                // TDLib session can discover chats not already indexed on this device.
                val mainChatIds = activeClient.send(TdApi.GetChats(null, 100)).chatIds.toList()
                val archiveList = TdApi.ChatListArchive()
                var archiveChatIds = activeClient.send(TdApi.GetChats(archiveList, 100)).chatIds.toList()
                if (archiveChatIds.size < 100) {
                    val archivePageLoaded = try {
                        withTimeout(3_000L) {
                            activeClient.send(TdApi.LoadChats(archiveList, 100))
                        }
                        true
                    } catch (cancelled: CancellationException) {
                        if (cancelled is TimeoutCancellationException) false else throw cancelled
                    } catch (_: Exception) {
                        // TDLib uses 404 for end of list. Also keep locally known chats
                        // available when the network or Archive page load fails.
                        false
                    }
                    // List positions arrive through TDLib updates, sometimes after LoadChats.
                    repeat(if (archivePageLoaded) 3 else 1) { attempt ->
                        if (archivePageLoaded && attempt > 0) delay(150L)
                        val updated = activeClient.send(TdApi.GetChats(archiveList, 100)).chatIds.toList()
                        if (updated.size >= archiveChatIds.size) archiveChatIds = updated
                    }
                }
                val chatIds = mergeSelectableTelegramChatIds(
                    mainChatIds, archiveChatIds, selectedIds, previouslySelected,
                ).toMutableSet()
                runCatching { activeClient.send(TdApi.CreatePrivateChat(userId, false)) }
                    .getOrNull()?.let { chatIds += it.id }
                val loadedChats = chatIds.mapNotNull { chatId ->
                    runCatching { activeClient.send(TdApi.GetChat(chatId)) }.getOrNull()
                }
                val summaries = loadedChats.map { chat ->
                    chat.toSummary(
                        currentUserId = userId,
                        selected = chat.id in selectedIds,
                        profilePhotoRef = localChatPhotoRef(chat),
                    )
                }
                LoadedSelectableChats(loadedChats, summaries, previouslySelected)
                }
            }.onSuccess { loaded ->
                _musicSourceState.update {
                    it.copy(chats = loaded.summaries, previouslySelectedChatIds = loaded.previouslySelected,
                        isLoadingChats = false, errorMessage = null, retryAction = null)
                }
                // Reconcile chat renames on startup/manual refresh, not only when a TDLib
                // UpdateChatTitle arrives while the process is alive.
                scope.launch {
                    val accountId = currentUserId?.toString() ?: return@launch
                    loaded.rawChats.filter { it.id in _musicSourceState.value.selectedChatIds }.forEach { chat ->
                        telegramDao.updateSelectedSourceTitle(accountId, chat.id, chat.title)
                        playlistDao.syncTelegramTitle(
                            telegramPlaylistId(accountId, chat.id).toString(),
                            chat.title,
                            Instant.now().toEpochMilli(),
                        )
                    }
                }
                // Avatars are cosmetic. They must never block Telegram chat discovery.
                scope.launch {
                    loaded.rawChats.forEach { chat ->
                        if (localChatPhotoRef(chat) != null) return@forEach
                        val ref = resolveChatPhotoRef(activeClient, chat) ?: return@forEach
                        _musicSourceState.update { state ->
                            state.copy(
                                chats = state.chats.map { row ->
                                    if (row.chatId == chat.id) row.copy(profilePhotoRef = ref) else row
                                },
                            )
                        }
                    }
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _musicSourceState.update {
                    it.copy(isLoadingChats = false, errorMessage = safeMessage(error),
                        retryAction = TelegramSourceRetry.REFRESH_CHATS)
                }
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
                    shouldSync = existing == null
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

    override fun syncSelectedSources() {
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
                    selected.forEach { source ->
                        // Never recreate a source that was deselected during a previous scan.
                        telegramDao.selectedSource(accountId, source.chatId)?.let {
                            total.add(syncSource(accountId, it))
                        }
                    }
                    retrySourceSyncOnReconnect = false
                    _musicSourceState.update {
                        it.copy(lastSyncResult = total.toDomain(), errorMessage = null, retryAction = null)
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
                if (status == TelegramConnectionStatus.CONNECTED &&
                    previous != TelegramConnectionStatus.CONNECTED &&
                    _authState.value.step == TelegramAuthStep.Ready && currentUserId != null
                ) {
                    // Refresh the list after a network/proxy recovery; bounded to avoid
                    // repeated work when TDLib rapidly cycles its connection states.
                    val now = System.currentTimeMillis()
                    if (now - lastAutomaticChatRefreshMs > 30_000L) {
                        lastAutomaticChatRefreshMs = now
                        refreshSelectableChats()
                        if (retrySourceSyncOnReconnect) {
                            // A prior idempotent source sync failed on transport; retry it once
                            // on real reconnection, without changing chat selection or credentials.
                            retrySourceSyncOnReconnect = false
                            syncSelectedSources()
                        }
                    }
                }
            }
            is TdApi.UpdateChatTitle -> refreshSelectedChatMetadata(update.chatId)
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
                    val result = syncSource(accountId, selected)
                    _musicSourceState.update {
                        it.copy(lastSyncResult = result.toDomain(), errorMessage = null, retryAction = null)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            _musicSourceState.update { it.copy(errorMessage = safeMessage(error)) }
        }
    }

    private suspend fun syncSource(
        accountId: String,
        selected: TelegramSelectedSourceEntity,
        forceFullScan: Boolean = false,
    ): MutableSyncResult {
        val activeClient = client ?: error("Telegram is not ready yet.")
        val result = MutableSyncResult(chatsSynced = 1)
        val checkpoint = telegramSyncCheckpoint(selected.newestMessageId, selected.initialScanComplete, forceFullScan)
        val seenEligibleIds = mutableSetOf<Long>()
        val processedMessageIds = mutableSetOf<Long>()
        var fromMessageId = 0L
        var newestScanned = selected.newestMessageId ?: 0L
        var newestInHistory = 0L
        var reachedCheckpoint = false
        var reachedHistoryEnd = false
        var pagesScanned = 0

        // TDLib exposes the last known message even before history pagination catches up.
        val latestMessage = runCatching { activeClient.send(TdApi.GetChat(selected.chatId)).lastMessage }.getOrNull()
        if (latestMessage != null && (checkpoint == null || latestMessage.id > checkpoint)) {
            processedMessageIds += latestMessage.id
            newestScanned = maxOf(newestScanned, latestMessage.id)
            persistTelegramMessage(accountId, latestMessage)?.let { created ->
                seenEligibleIds += latestMessage.id
                result.messagesScanned++
                if (created) result.tracksImported++ else result.tracksUpdated++
                syncChatPlaylist(accountId, selected.chatId, selected.title)
            }
        }

        suspend fun refreshProfileAfterLatestMessages() {
            if (selected.kind != TelegramChatKind.PRIVATE.name &&
                selected.kind != TelegramChatKind.SAVED_MESSAGES.name
            ) return
            try {
                refreshPersonProfileMusic(selected.chatId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _musicSourceState.update {
                    it.copy(errorMessage = "Profile music for " + selected.title + ": " + safeMessage(error))
                }
            }
        }

        while (!reachedCheckpoint) {
            val page = try {
                activeClient.send(TdApi.GetChatHistory(selected.chatId, fromMessageId, 0, 100, false))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Private profile-pinned audio must still refresh if chat history is restricted.
                if (pagesScanned == 0) refreshProfileAfterLatestMessages()
                throw error
            }
            if (page.messages.isEmpty()) {
                reachedHistoryEnd = true
                break
            }
            pagesScanned++
            var lastMessageId = fromMessageId
            var changedInPage = false
            newestInHistory = maxOf(newestInHistory, page.messages.maxOf { it.id })
            for (message in page.messages) {
                result.messagesScanned++
                newestScanned = maxOf(newestScanned, message.id)
                lastMessageId = message.id
                if (checkpoint != null && message.id <= checkpoint) {
                    reachedCheckpoint = true
                    break
                }
                if (!processedMessageIds.add(message.id)) continue
                val persisted = persistTelegramMessage(accountId, message)
                if (persisted != null) {
                    seenEligibleIds += message.id
                    changedInPage = true
                    if (persisted) result.tracksImported++ else result.tracksUpdated++
                    if (pagesScanned == 1 && result.tracksImported + result.tracksUpdated == 1) {
                        // First song becomes visible without waiting for the page or deep scan.
                        syncChatPlaylist(accountId, selected.chatId, selected.title)
                    }
                }
            }
            // Flush latest page before profile requests and deep history. Batch older pages.
            if (changedInPage && (pagesScanned == 1 || pagesScanned % 5 == 0)) {
                syncChatPlaylist(accountId, selected.chatId, selected.title)
            }
            if (pagesScanned == 1) refreshProfileAfterLatestMessages()
            if (reachedCheckpoint || lastMessageId == 0L || lastMessageId == fromMessageId) break
            fromMessageId = lastMessageId
        }
        if (pagesScanned == 0) refreshProfileAfterLatestMessages()

        // Cached history does not prove deletion, especially after a network interruption.
        val verifiedHistoryEnd = reachedHistoryEnd && telegramHistoryConnectionAvailable() &&
            !(pagesScanned == 0 && latestMessage != null)
        if (forceFullScan && !telegramHistoryConnectionAvailable()) {
            error("Telegram disconnected during refresh. Existing songs were kept.")
        }
        if (shouldReconcileTelegramMissing(selected.initialScanComplete, forceFullScan, verifiedHistoryEnd)) {
            // A live message newer than the scan's first history page must not be pruned.
            val scanUpperBound = if (pagesScanned == 0) Long.MAX_VALUE else newestInHistory
            val staleIds = telegramDao.telegramMessageSourcesForChat(accountId, selected.chatId)
                .filter { it.messageId <= scanUpperBound && it.messageId !in seenEligibleIds }
                .map { it.trackSourceId }
            if (staleIds.isNotEmpty()) {
                libraryDao.updateAvailability(staleIds, SourceAvailability.MISSING, Instant.now().toEpochMilli())
                result.sourcesMarkedMissing += staleIds.size
            }
        }

        telegramDao.updateSyncCheckpoint(
            accountId = accountId,
            chatId = selected.chatId,
            newestMessageId = newestScanned.takeIf { it > 0L },
            initialScanComplete = telegramInitialScanComplete(selected.initialScanComplete, verifiedHistoryEnd),
            syncedAt = Instant.now().toEpochMilli(),
        )
        syncChatPlaylist(accountId, selected.chatId, selected.title)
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
        val id = trackId.toString()
        val source = currentUserId?.toString()?.let { telegramDao.telegramSourceForTrack(it, id) }
            ?: telegramDao.telegramSourceForAnyAccountTrack(id) ?: return null
        // A single indexed Room read, then an in-memory snapshot. No GetChat and no photo download.
        val chat = _musicSourceState.value.chats.firstOrNull { it.chatId == source.chatId }
        return TelegramTrackOrigin(
            chatId = source.chatId,
            title = chat?.title ?: telegramDao.selectedSource(source.accountId, source.chatId)?.title ?: "Telegram chat",
            profilePhotoRef = chat?.profilePhotoRef,
            isProfileMusic = telegramSourceIsProfileMusic(source.messageId),
            availableChatCount = telegramDao.availableChatIdsForTrack(source.accountId, id).size,
        )
    }

    override suspend fun refreshChatOriginForTrack(trackId: UUID): TelegramTrackOrigin? {
        // The UI receives the quick Room/StateFlow snapshot before requesting a photo.
        // TDLib/photo IO happens only for the selected open menu.
        val origin = chatOriginForTrack(trackId) ?: return null
        if (origin.profilePhotoRef != null) return origin
        val activeClient = client.takeIf { _authState.value.step == TelegramAuthStep.Ready }
            ?: return origin
        val chat = try {
            activeClient.send(TdApi.GetChat(origin.chatId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return origin
        }
        val photoRef = resolveChatPhotoRef(activeClient, chat)
        val refreshed = origin.copy(
            title = chat.title.takeIf(String::isNotBlank) ?: origin.title,
            profilePhotoRef = photoRef,
        )
        _musicSourceState.update { state ->
            state.copy(chats = state.chats.map { item ->
                if (item.chatId == origin.chatId) item.copy(
                    title = refreshed.title, profilePhotoRef = photoRef ?: item.profilePhotoRef,
                ) else item
            })
        }
        return refreshed
    }

    override suspend fun messageLinkForTrack(trackId: UUID): String? {
        // The same source table holds Telegram messages (positive messageId) and
        // profile music (negative synthetic IDs). A profile audio has no message link.
        val source = currentUserId?.toString()?.let { accountId ->
            telegramDao.telegramSourceForTrack(accountId, trackId.toString())
        } ?: telegramDao.telegramSourceForAnyAccountTrack(trackId.toString()) ?: return null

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
            // Exact TDLib file identity is stronger than titles (often absent in documents).
            // Ambiguous pre-existing duplicate canonical IDs are left untouched for safe review.
            telegramDao.trackIdsForPersistentTelegramFile(accountId, persistentFileId)
                .distinct().singleOrNull()?.let { return it }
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
                true,
                true,
                false,
                false,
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

private data class LoadedSelectableChats(
    val rawChats: List<TdApi.Chat>,
    val summaries: List<TelegramChatSummary>,
    val previouslySelected: Set<Long>,
)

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
