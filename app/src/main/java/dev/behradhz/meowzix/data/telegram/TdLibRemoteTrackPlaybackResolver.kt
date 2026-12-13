package dev.behradhz.meowzix.data.telegram

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.core.model.TrackSourceType
import dev.behradhz.meowzix.data.repository.playbackLocalSourcePriority
import dev.behradhz.meowzix.data.db.LibraryDao
import dev.behradhz.meowzix.data.db.TelegramDao
import dev.behradhz.meowzix.data.db.TelegramTrackSourceEntity
import dev.behradhz.meowzix.data.db.TrackSourceEntity
import dev.behradhz.meowzix.data.downloads.ManagedAudioIntegrityCache
import dev.behradhz.meowzix.data.downloads.MainDownloadTask
import dev.behradhz.meowzix.domain.downloads.DownloadRepository
import dev.behradhz.meowzix.data.network.NetworkPolicy
import dev.behradhz.meowzix.data.network.NetworkUse
import dev.behradhz.meowzix.data.repository.isReadableForPlayback
import dev.behradhz.meowzix.domain.playback.PlayableTrack
import dev.behradhz.meowzix.domain.playback.RemoteTrackPlaybackResolver
import dev.behradhz.meowzix.domain.playback.DeletedTelegramSourceEvents
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.domain.telegram.TelegramRepository
import java.io.File
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi

@Singleton
class TdLibRemoteTrackPlaybackResolver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val telegramRepository: TelegramRepository,
    private val telegramDao: TelegramDao,
    private val libraryDao: LibraryDao,
    private val downloads: DownloadRepository,
    private val settingsRepository: SettingsRepository,
    private val networkPolicy: NetworkPolicy,
    private val verifiedAudio: ManagedAudioIntegrityCache,
    private val deletedSources: DeletedTelegramSourceEvents,
) : RemoteTrackPlaybackResolver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var prefetchJob: Job? = null
    private var prefetchedFileId: Int? = null
    private val artworkDirectory = File(context.filesDir, "artwork")

    override suspend fun prepareForPlayback(trackId: UUID): PlayableTrack? =
        prepare(trackId, bypassLocalCache = false)

    override suspend fun cachedLocalForPlayback(trackId: UUID): PlayableTrack? =
        cachedLocalTrack(trackId)

    override suspend fun prepareRemoteForPlayback(trackId: UUID): PlayableTrack? =
        prepare(trackId, bypassLocalCache = true)

    override suspend fun recoverTelegramIdentity(trackId: UUID): PlayableTrack? =
        prepare(trackId, bypassLocalCache = false, revalidateFileId = true)

    private suspend fun prepare(
        trackId: UUID,
        bypassLocalCache: Boolean,
        revalidateFileId: Boolean = false,
    ): PlayableTrack? {
        if (!bypassLocalCache) cachedLocalTrack(trackId)?.let { return it }

        val settings = settingsRepository.networkPlaybackSettings.first()
        networkPolicy.blockReason(settings, NetworkUse.USER_REQUEST)?.let(::error)
        val source = resolveSource(trackId, revalidateFileId) ?: return null
        val client = TdLibClientAdapter.activeOrNull() ?: error("Telegram is not ready yet.")

        // For a cold Telegram file prioritize the small contiguous opening range first.
        // Wait only for a small contiguous prefix on a cold start, never for the full file.
        // Media3 can then start from those bytes while the retained unlimited download runs
        // in the background. An already-active opening download stays non-blocking.
        val openingState = client.fileStates.current(source.candidate.fileId)
        val hasActiveOpeningDownload = openingState?.local?.let {
            it.isDownloadingActive && it.downloadOffset == 0L
        } == true
        val initialLimit = if (hasActiveOpeningDownload) 0L else
            initialStreamingPrefixLimit(source.candidate.fileSizeBytes)
        runCatching {
            client.send(
                TdApi.DownloadFile(
                    source.candidate.fileId,
                    TdDownloadPriority.CURRENT_TRACK_AUDIO,
                    0L,
                    initialLimit,
                    initialLimit > 0L,
                ),
            )
        }.getOrNull()?.let(client.fileStates::publish)

        // While the main task is in Recents, retain the stream as an offline download.
        // The repository blocks this optional work after task dismissal; the Media3 stream
        // can still obtain the bytes needed for background playback.
        downloads.pinOffline(trackId)
        upgradeArtworkAsync(trackId, source)

        val track = libraryDao.trackById(trackId.toString()) ?: return null
        return PlayableTrack(
            id = trackId,
            title = track.title,
            artist = track.artist,
            album = track.album,
            durationMs = track.durationMs,
            artworkRef = track.artworkRef,
            contentUri = telegramStreamUri(
                source.candidate.fileId,
                trackId.toString(),
                source.candidate.persistentFileId,
            ) + if (bypassLocalCache) "&ignoreCache=1" else "",
        )
    }

    override suspend fun isPreviouslyConfirmedMissing(trackId: UUID): Boolean {
        val accountId = telegramRepository.musicSourceState.value.accountId ?: return false
        val id = trackId.toString()
        if (telegramDao.telegramSourcesForTrack(accountId, id).isNotEmpty()) return false
        // Only mark the logical song gone when *all* its Telegram occurrences are missing.
        return telegramDao.allTelegramSourcesForTrack(accountId, id).isNotEmpty() &&
            cachedLocalTrack(trackId) == null
    }

    /**
     * Confirm deletion per message. One deleted occurrence must never delete a shared
     * canonical Track, its download, or its other still-usable chat occurrences.
     */
    override suspend fun confirmDeletedSource(trackId: UUID): Boolean {
        if (cachedLocalTrack(trackId) != null) return false
        val accountId = telegramRepository.musicSourceState.value.accountId ?: return false
        val sources = telegramDao.telegramSourcesForTrack(accountId, trackId.toString())
        if (sources.isEmpty()) return isPreviouslyConfirmedMissing(trackId)
        val client = TdLibClientAdapter.activeOrNull() ?: return false

        for (source in sources) {
            val missing = if (source.messageId < 0L) {
                try {
                    findTelegramProfileAudio(
                        client, source.chatId, source.messageId, source.tdPersistentFileId,
                    ) == null
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            } else {
                try {
                    client.send(TdApi.GetMessage(source.chatId, source.messageId)).toAudioCandidate() == null
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: TdLibException) {
                    isConfirmedMissingTelegramMessage(failure.errorCode)
                } catch (_: Exception) {
                    false
                }
            }
            if (!missing) return false
            libraryDao.updateAvailability(
                source.trackSourceId, SourceAvailability.MISSING, Instant.now().toEpochMilli(),
            )
        }

        if (telegramDao.telegramSourcesForTrack(accountId, trackId.toString()).isNotEmpty()) return false
        if (cachedLocalTrack(trackId) != null) return false
        downloads.discardUnavailableSource(trackId)
        deletedSources.notifyDeleted(trackId)
        return true
    }

    override fun prefetch(trackId: UUID) {
        cancelPrefetch()
        if (!MainDownloadTask.isPresent(context)) return
        prefetchJob = scope.launch {
            try {
                runCatching {
                    if (cachedLocalTrack(trackId) != null) return@runCatching
                    val settings = settingsRepository.networkPlaybackSettings.first()
                    if (!settings.prefetchEnabled) return@runCatching
                    if (networkPolicy.blockReason(settings, NetworkUse.PREFETCH) != null) return@runCatching
                    val source = resolveSource(trackId) ?: return@runCatching
                    val client = TdLibClientAdapter.activeOrNull() ?: return@runCatching

                    if (!MainDownloadTask.isPresent(context)) return@runCatching
                    prefetchedFileId = source.candidate.fileId
                    coroutineScope {
                        val transfer = async {
                            client.send(
                                TdApi.DownloadFile(
                                    source.candidate.fileId,
                                    TdDownloadPriority.NEXT_TRACK_PRELOAD,
                                    0L,
                                    PREFETCH_BYTES,
                                    true,
                                ),
                            )
                        }
                        var removed = false
                        try {
                            while (!transfer.isCompleted) {
                                if (!MainDownloadTask.isPresent(context)) {
                                    removed = true
                                    return@coroutineScope
                                }
                                delay(750L)
                            }
                            transfer.await().also(client.fileStates::publish)
                            upgradeArtworkAsync(trackId, source)
                        } catch (cancelled: CancellationException) {
                            removed = cancelled.message == TASK_REMOVED_PREFETCH
                            throw cancelled
                        } finally {
                            if (removed || !MainDownloadTask.isPresent(context)) {
                                withContext(NonCancellable) {
                                    transfer.cancelAndJoin()
                                    runCatching {
                                        client.cancelDownloadUnlessStreaming(
                                            source.candidate.fileId, source.candidate.persistentFileId,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                prefetchedFileId = null
            }
        }
    }

    override fun cancelPrefetch() {
        if (MainDownloadTask.isPresent(context)) {
            prefetchJob?.cancel()
        } else {
            prefetchJob?.cancel(CancellationException(TASK_REMOVED_PREFETCH))
        }
        prefetchJob = null
        // Keep already-fetched TDLib bytes. Queue advance often turns this item into current
        // playback immediately, and discarding useful bytes would create an avoidable rebuffer.
        prefetchedFileId = null
    }

    private suspend fun cachedLocalTrack(trackId: UUID): PlayableTrack? {
        val track = libraryDao.trackById(trackId.toString()) ?: return null
        if (track.hidden) return null
        val now = Instant.now().toEpochMilli()
        val allSources = libraryDao.sourcesForTrack(trackId.toString())
        val sources = allSources
            .filter { it.availability == SourceAvailability.AVAILABLE_LOCAL }
            .sortedBy(::playbackLocalSourcePriority)
        val telegramSizes = allSources
            .filter { it.type == TrackSourceType.TELEGRAM_REMOTE }
            .map { it.fileSizeBytes }

        for (source in sources) {
            val managed = source.type == TrackSourceType.APP_OFFLINE_COPY ||
                source.type == TrackSourceType.TDLIB_LOCAL
            val verified = if (managed) {
                verifiedAudio.isValidForAnyRemoteSize(
                    source.localPath?.let(::File), telegramSizes,
                    source.fileSizeBytes, source.contentHashSha256,
                )
            } else {
                source.isReadableForPlayback()
            }
            if (!verified) {
                if (managed) source.localPath?.let { verifiedAudio.forget(File(it)) }
                if (source.type == TrackSourceType.APP_OFFLINE_COPY || source.type == TrackSourceType.TDLIB_LOCAL) {
                    libraryDao.updateAvailability(source.id, SourceAvailability.MISSING, now)
                }
                continue
            }
            val contentUri = source.contentUri ?: source.localPath?.let { "file://$it" } ?: continue

            return PlayableTrack(
                id = trackId,
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationMs = track.durationMs,
                artworkRef = track.artworkRef,
                contentUri = contentUri,
            )
        }
        return null
    }

    /**
     * Prefer persisted Telegram source metadata. GetMessage is only needed if the file id has not
     * been indexed yet or TDLib rejects the persisted id, removing a metadata round-trip from the
     * normal play path.
     */
    private suspend fun resolveSource(trackId: UUID, revalidateFileId: Boolean = false): ResolvedTelegramSource? {
        val accountId = telegramRepository.musicSourceState.value.accountId ?: return null
        val client = TdLibClientAdapter.activeOrNull() ?: error("Telegram is not ready yet.")
        for (telegramSource in telegramDao.telegramSourcesForTrack(accountId, trackId.toString())) {
            val remoteSource = libraryDao.sourceById(telegramSource.trackSourceId) ?: continue

            telegramSource.tdFileId?.let { persistedFileId ->
                // A recovery request must bypass the cached UpdateFile snapshot: it may
                // still contain the recycled numeric ID that just failed in Media3.
                val persisted = runCatching {
                    if (revalidateFileId) client.refreshFileState(persistedFileId)
                    else client.seedFileState(persistedFileId)
                }.getOrNull()
                // Numeric TDLib IDs can be reused after reconnecting. The remote unique
                // file ID must still match before using cached state.
                if (persisted != null && matchesTelegramFileIdentity(
                        telegramSource.tdPersistentFileId, persisted.remote.uniqueId,
                    )
                ) {
                    return ResolvedTelegramSource(
                        telegramTrackSourceId = telegramSource.trackSourceId,
                        remoteSource = remoteSource,
                        candidate = persistedCandidate(trackId, telegramSource, remoteSource, persistedFileId),
                    )
                }
            }

            val refreshed = if (telegramSource.messageId < 0L) {
                refreshSourceFromProfile(trackId, telegramSource, remoteSource, client)
            } else {
                refreshSourceFromMessage(trackId, telegramSource, remoteSource, client)
            }
            if (refreshed != null &&
                canBuildTelegramStream(refreshed.candidate.fileId, refreshed.candidate.persistentFileId)
            ) return refreshed
        }
        return null
    }

    private suspend fun refreshSourceFromProfile(
        trackId: UUID,
        telegramSource: TelegramTrackSourceEntity,
        remoteSource: TrackSourceEntity,
        client: TdLibClientAdapter,
    ): ResolvedTelegramSource? {
        val audio = runCatching {
            findTelegramProfileAudio(
                client, telegramSource.chatId, telegramSource.messageId, telegramSource.tdPersistentFileId,
            )
        }.getOrNull() ?: return null
        val candidate = audio.toAudioCandidate(telegramSource.messageId)
        telegramDao.upsertTelegramTrackSource(
            telegramSource.copy(
                tdFileId = candidate.fileId,
                tdPersistentFileId = candidate.persistentFileId ?: telegramSource.tdPersistentFileId,
            ),
        )
        runCatching { client.seedFileState(candidate.fileId) }
        return ResolvedTelegramSource(telegramSource.trackSourceId, remoteSource, candidate)
    }

    private suspend fun refreshSourceFromMessage(
        trackId: UUID,
        telegramSource: TelegramTrackSourceEntity,
        remoteSource: TrackSourceEntity,
        client: TdLibClientAdapter,
    ): ResolvedTelegramSource? {
        val message = try {
            client.send(TdApi.GetMessage(telegramSource.chatId, telegramSource.messageId))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: TdLibException) {
            if (isConfirmedMissingTelegramMessage(failure.errorCode)) {
                libraryDao.updateAvailability(
                    telegramSource.trackSourceId,
                    SourceAvailability.MISSING,
                    Instant.now().toEpochMilli(),
                )
            }
            return null
        } catch (_: Exception) {
            return null
        }
        val candidate = message.toAudioCandidate()
        if (candidate == null) {
            libraryDao.updateAvailability(
                telegramSource.trackSourceId,
                SourceAvailability.MISSING,
                Instant.now().toEpochMilli(),
            )
            return null
        }
        telegramDao.upsertTelegramTrackSource(
            telegramSource.copy(
                tdFileId = candidate.fileId,
                tdPersistentFileId = candidate.persistentFileId ?: telegramSource.tdPersistentFileId,
                fileName = candidate.fileName ?: telegramSource.fileName,
                telegramTitle = candidate.title,
                telegramPerformer = candidate.artist,
            ),
        )
        runCatching { client.seedFileState(candidate.fileId) }
        return ResolvedTelegramSource(telegramSource.trackSourceId, remoteSource, candidate)
    }

    private suspend fun persistedCandidate(
        trackId: UUID,
        telegramSource: TelegramTrackSourceEntity,
        remoteSource: TrackSourceEntity,
        fileId: Int,
    ): TelegramAudioCandidate {
        val track = libraryDao.trackById(trackId.toString())
        return TelegramAudioCandidate(
            messageId = telegramSource.messageId,
            title = telegramSource.telegramTitle ?: track?.title ?: telegramSource.fileName ?: "Unknown Track",
            artist = telegramSource.telegramPerformer ?: track?.artist,
            durationMs = track?.durationMs ?: 0L,
            fileName = telegramSource.fileName,
            mimeType = remoteSource.mimeType,
            fileId = fileId,
            persistentFileId = telegramSource.tdPersistentFileId,
            fileSizeBytes = remoteSource.fileSizeBytes,
            artworkMinithumbnail = null,
            artworkFileId = null,
        )
    }

    private fun upgradeArtworkAsync(trackId: UUID, source: ResolvedTelegramSource) {
        scope.launch {
            runCatching {
                val current = libraryDao.trackById(trackId.toString())?.artworkRef
                if (!current.isNullOrBlank() && !current.contains("/artwork-preview/")) return@runCatching
                val client = TdLibClientAdapter.activeOrNull() ?: return@runCatching
                val candidate = if (source.candidate.artworkFileIds.isNotEmpty()) {
                    source.candidate
                } else {
                    val accountId = telegramRepository.musicSourceState.value.accountId ?: return@runCatching
                    val telegramSource = telegramDao.telegramSourceForTrack(accountId, trackId.toString())
                        ?: return@runCatching
                    val refreshed = if (telegramSource.messageId < 0L) {
                        refreshSourceFromProfile(trackId, telegramSource, source.remoteSource, client)
                    } else {
                        refreshSourceFromMessage(trackId, telegramSource, source.remoteSource, client)
                    } ?: return@runCatching
                    refreshed.candidate
                }
                ensureHighQualityArtwork(client, trackId, candidate)
            }
        }
    }

    private suspend fun ensureHighQualityArtwork(
        client: TdLibClientAdapter,
        trackId: UUID,
        candidate: TelegramAudioCandidate,
    ): String? {
        val trackIdString = trackId.toString()
        val current = libraryDao.trackById(trackIdString)?.artworkRef
        if (!current.isNullOrBlank() && !current.contains("/artwork-preview/")) return current

        val artworkFileIds = candidate.artworkFileIds
        if (artworkFileIds.isEmpty()) return current

        artworkDirectory.mkdirs()
        val artworkFile = File(artworkDirectory, "$trackId.artwork")
        val partial = File(artworkDirectory, "$trackId.artwork.part")
        for (artworkFileId in artworkFileIds) {
            val downloaded = runCatching {
                client.send(
                    TdApi.DownloadFile(
                        artworkFileId,
                        TdDownloadPriority.VISIBLE_ARTWORK,
                        0L,
                        0L,
                        true,
                    ),
                )
            }.getOrNull() ?: continue
            val sourcePath = downloaded.local.path.takeIf {
                downloaded.local.isDownloadingCompleted && it.isNotBlank()
            } ?: continue
            val sourceFile = File(sourcePath).takeIf(File::isFile) ?: continue

            val uri = runCatching {
                sourceFile.inputStream().buffered().use { input ->
                    partial.outputStream().buffered().use(input::copyTo)
                }
                if (artworkFile.exists() && !artworkFile.delete()) {
                    error("Unable to replace cached artwork")
                }
                if (!partial.renameTo(artworkFile)) {
                    error("Unable to finalize cached artwork")
                }
                Uri.fromFile(artworkFile).toString().also { ref ->
                    libraryDao.setArtworkRef(trackIdString, ref, Instant.now().toEpochMilli())
                }
            }.getOrElse {
                partial.delete()
                null
            } ?: continue
            return uri
        }
        return current
    }

    private data class ResolvedTelegramSource(
        val telegramTrackSourceId: String,
        val remoteSource: TrackSourceEntity,
        val candidate: TelegramAudioCandidate,
    )

    private companion object {
        const val PREFETCH_BYTES = 2L * 1024L * 1024L
        const val TASK_REMOVED_PREFETCH = "Main task removed"
    }
}

/** 404 is a missing/inaccessible original message, not a transport timeout or flood limit. */
internal fun isConfirmedMissingTelegramMessage(errorCode: Int): Boolean = errorCode == 404
