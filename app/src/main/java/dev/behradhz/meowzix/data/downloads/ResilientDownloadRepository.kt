package dev.behradhz.meowzix.data.downloads

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.behradhz.meowzix.data.db.DownloadDao
import dev.behradhz.meowzix.data.db.DownloadRecordEntity
import dev.behradhz.meowzix.data.db.LibraryDao
import dev.behradhz.meowzix.core.model.TrackSourceType
import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.domain.downloads.DownloadDisplayRecord
import dev.behradhz.meowzix.domain.downloads.DownloadRepository
import dev.behradhz.meowzix.domain.downloads.DownloadStatus
import dev.behradhz.meowzix.domain.downloads.OfflineDownload
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps user-requested offline downloads alive across transient network failures and process death.
 *
 * TdLibDownloadRepository remains the component that performs the actual TDLib transfer. This
 * wrapper adds durable WorkManager recovery around it. A pinned download is retried until it
 * completes, is explicitly paused/canceled/removed, the main task is dismissed, or fails permanently.
 */
@Singleton
class ResilientDownloadRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val delegate: TdLibDownloadRepository,
    private val downloadDao: DownloadDao,
    private val libraryDao: LibraryDao,
    private val settingsRepository: SettingsRepository,
) : DownloadRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = AtomicBoolean(false)
    private val workManager by lazy { WorkManager.getInstance(context) }
    private val startMutex = Mutex()
    private val manuallyStopped = ConcurrentHashMap.newKeySet<UUID>()

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return

        // Recover work that was left QUEUED/DOWNLOADING (or transiently FAILED) if the process died.
        // PAUSED is intentionally durable and does not auto-resume after process recreation.
        scope.launch {
            // Application startup can precede the Activity's entry into Recents.
            if (!MainDownloadTask.isPresent(context)) delay(TASK_CHECK_INTERVAL_MS)
            startMutex.withLock {
                if (!MainDownloadTask.isPresent(context)) {
                    pauseUnfinishedLocked()
                    return@withLock
                }
                downloadDao.all()
                    .filter(::shouldRecover)
                    .forEach { record ->
                        val trackId = runCatching { UUID.fromString(record.trackId) }.getOrNull()
                            ?: return@forEach
                        if (record.status == DownloadStatus.DOWNLOADING.name) {
                            markQueued(trackId, record.failureReason)
                        }
                        enqueueRecovery(trackId)
                    }
            }
        }

        // A download can keep the process alive even without a started media service.
        // Observe our own task in Recents only while recoverable downloads exist.
        scope.launch {
            while (isActive) {
                downloadDao.observeAll().first { rows -> rows.any(::shouldRecover) }
                delay(TASK_CHECK_INTERVAL_MS)
                if (!MainDownloadTask.isPresent(context)) {
                    startMutex.withLock {
                        if (!MainDownloadTask.isPresent(context)) pauseUnfinishedLocked()
                    }
                }
            }
        }

        // Convert transient failures back into a durable waiting state and make sure recovery work
        // exists. Permanent failures remain FAILED so the UI can surface them normally.
        scope.launch {
            delegate.observeDownloads().collectLatest { downloads ->
                downloads
                    .filter {
                        it.pinned &&
                            it.status == DownloadStatus.FAILED &&
                            isRetryableFailure(it.failureReason)
                    }
                    .forEach { download ->
                        startMutex.withLock {
                            if (MainDownloadTask.isPresent(context) &&
                                download.trackId !in manuallyStopped
                            ) {
                                markQueued(download.trackId, download.failureReason)
                                enqueueRecovery(download.trackId)
                            }
                        }
                    }
            }
        }
    }

    /** Immediate service callback; the observer above also covers download-only sessions. */
    fun pauseOnTaskRemoval() {
        scope.launch {
            startMutex.withLock { pauseUnfinishedLocked() }
        }
    }

    private suspend fun pauseUnfinishedLocked() {
        downloadDao.all().filter(::shouldRecover).forEach { record ->
            val trackId = runCatching { UUID.fromString(record.trackId) }.getOrNull()
                ?: return@forEach
            manuallyStopped.add(trackId)
            delegate.pauseForTaskRemoval(trackId)
            workManager.cancelUniqueWork(workName(trackId))
        }
    }

    override fun observeDownloads(): Flow<List<OfflineDownload>> = delegate.observeDownloads()

    override fun observeDownloadDisplayRecords(): Flow<List<DownloadDisplayRecord>> =
        downloadDao.observeDisplayRows().map { rows ->
            rows.mapNotNull { row ->
                val trackId = runCatching { UUID.fromString(row.trackId) }.getOrNull() ?: return@mapNotNull null
                val status = runCatching { DownloadStatus.valueOf(row.status) }.getOrNull() ?: return@mapNotNull null
                DownloadDisplayRecord(
                    download = OfflineDownload(
                        trackId = trackId,
                        status = status,
                        downloadedBytes = row.downloadedBytes,
                        totalBytes = row.totalBytes,
                        pinned = row.pinned,
                        failureReason = row.failureReason,
                        updatedAtEpochMs = row.updatedAtEpochMs,
                        hasManagedCopy = !row.localPath.isNullOrBlank(),
                    ),
                    title = row.title,
                    artworkRef = row.artworkRef,
                )
            }
        }

    override fun pinOffline(trackId: UUID) {
        if (!MainDownloadTask.isPresent(context)) return
        manuallyStopped.remove(trackId)
        scope.launch {
            startMutex.withLock {
                if (trackId in manuallyStopped) return@withLock
                val telegramSources = libraryDao.sourcesForTrack(trackId.toString())
                    .filter { it.type == TrackSourceType.TELEGRAM_REMOTE }
                // A verified deleted source cannot silently reappear in Downloads
                // when playback, prefetch, or WorkManager requests it again.
                if (telegramSources.isNotEmpty() &&
                    telegramSources.all { it.availability == SourceAvailability.MISSING }
                ) return@withLock
                // Persist user intent before waiting on Telegram or starting an async transfer.
                // Playback-initiated streams are saved just like an explicit download tap.
                val existing = downloadDao.byTrackId(trackId.toString())
                if (existing == null) {
                    val remote = telegramSources.firstOrNull {
                        it.availability != SourceAvailability.MISSING
                    }
                    if (remote != null) {
                        val now = Instant.now().toEpochMilli()
                        downloadDao.upsert(
                            DownloadRecordEntity(
                                id = UUID.randomUUID().toString(),
                                trackId = trackId.toString(),
                                trackSourceId = remote.id,
                                tdFileId = null,
                                status = DownloadStatus.QUEUED.name,
                                downloadedBytes = 0L,
                                totalBytes = remote.fileSizeBytes,
                                localPath = null,
                                pinned = true,
                                failureReason = null,
                                createdAtEpochMs = now,
                                updatedAtEpochMs = now,
                            ),
                        )
                    }
                } else if (existing.status != DownloadStatus.COMPLETED.name) {
                    downloadDao.upsert(
                        existing.copy(
                            status = DownloadStatus.QUEUED.name,
                            pinned = true,
                            failureReason = null,
                            updatedAtEpochMs = Instant.now().toEpochMilli(),
                        ),
                    )
                }
                if (trackId !in manuallyStopped) {
                    if (MainDownloadTask.isPresent(context)) {
                        delegate.pinOffline(trackId)
                        enqueueRecovery(trackId)
                    } else {
                        // This request was made before dismissal; retain the intent but do not
                        // begin a transfer after the task has gone.
                        pauseUnfinishedLocked()
                    }
                }
            }
        }
    }

    override fun pause(trackId: UUID) {
        manuallyStopped.add(trackId)
        workManager.cancelUniqueWork(workName(trackId))
        delegate.pause(trackId)
    }

    override fun retry(trackId: UUID) = pinOffline(trackId)

    override fun cancel(trackId: UUID) {
        manuallyStopped.add(trackId)
        workManager.cancelUniqueWork(workName(trackId))
        delegate.cancel(trackId)
    }

    override suspend fun removeOfflineCopy(trackId: UUID) {
        manuallyStopped.add(trackId)
        workManager.cancelUniqueWork(workName(trackId))
        delegate.removeOfflineCopy(trackId)
    }

    override suspend fun discardUnavailableSource(trackId: UUID) {
        manuallyStopped.add(trackId)
        workManager.cancelUniqueWork(workName(trackId))
        delegate.discardUnavailableSource(trackId)
    }

    override suspend fun storageBytes(): Long = delegate.storageBytes()

    override suspend fun clearTemporaryCache() = delegate.clearTemporaryCache()

    internal suspend fun runPersistentAttempt(trackId: UUID): PersistentAttemptResult {
        startMutex.withLock {
            if (!MainDownloadTask.isPresent(context)) {
                // Commit PAUSED before this worker exits, even if cancelUniqueWork cancels
                // the worker itself during the pause.
                withContext(NonCancellable) { pauseUnfinishedLocked() }
                return PersistentAttemptResult.SUCCESS
            }
            if (trackId in manuallyStopped) return PersistentAttemptResult.SUCCESS
            val before = downloadDao.byTrackId(trackId.toString())
            when {
                before == null -> return PersistentAttemptResult.SUCCESS
                before.status == DownloadStatus.COMPLETED.name -> return PersistentAttemptResult.SUCCESS
                before.status == DownloadStatus.CANCELED.name -> return PersistentAttemptResult.SUCCESS
                before.status == DownloadStatus.PAUSED.name -> return PersistentAttemptResult.SUCCESS
                !before.pinned -> return PersistentAttemptResult.SUCCESS
                before.status == DownloadStatus.FAILED.name && !isRetryableFailure(before.failureReason) -> {
                    return PersistentAttemptResult.FAILURE
                }
            }

            // Serialize worker starts with task-removal pauses. The delegate deduplicates jobs.
            delegate.retry(trackId)
        }

        val startedAt = System.currentTimeMillis()
        while (currentCoroutineContext().isActive) {
            delay(POLL_INTERVAL_MS)
            if (!MainDownloadTask.isPresent(context)) {
                withContext(NonCancellable) {
                    startMutex.withLock { pauseUnfinishedLocked() }
                }
                return PersistentAttemptResult.SUCCESS
            }
            if (trackId in manuallyStopped) return PersistentAttemptResult.SUCCESS
            val current = downloadDao.byTrackId(trackId.toString())
            when (current?.status) {
                DownloadStatus.COMPLETED.name,
                DownloadStatus.CANCELED.name,
                DownloadStatus.PAUSED.name,
                -> return PersistentAttemptResult.SUCCESS

                DownloadStatus.DOWNLOADING.name -> Unit

                DownloadStatus.FAILED.name -> {
                    return if (isRetryableFailure(current.failureReason)) {
                        startMutex.withLock {
                            if (trackId !in manuallyStopped && MainDownloadTask.isPresent(context)) {
                                markQueued(trackId, current.failureReason)
                            }
                        }
                        PersistentAttemptResult.RETRY
                    } else {
                        PersistentAttemptResult.FAILURE
                    }
                }

                DownloadStatus.QUEUED.name -> {
                    // A transient failure observer moves FAILED -> QUEUED. Once an attempt has had
                    // enough time to start, QUEUED means "wait for the next constrained retry".
                    if (System.currentTimeMillis() - startedAt >= QUEUED_SETTLE_MS) {
                        return PersistentAttemptResult.RETRY
                    }
                }

                null -> {
                    // The original Telegram source may have been verified as deleted.
                    // A removed record must not cause an endless WorkManager retry.
                    if (System.currentTimeMillis() - startedAt >= RECORD_SETTLE_MS) {
                        return PersistentAttemptResult.SUCCESS
                    }
                }
            }

            // Do not occupy a normal Worker indefinitely for a very slow/stalled transfer. Returning
            // retry preserves the durable request; an already-active TDLib job is deduplicated.
            if (System.currentTimeMillis() - startedAt >= WORKER_WATCHDOG_MS) {
                return PersistentAttemptResult.RETRY
            }
        }
        return PersistentAttemptResult.RETRY
    }

    private suspend fun enqueueRecovery(trackId: UUID) {
        if (trackId in manuallyStopped || !MainDownloadTask.isPresent(context)) return
        val current = downloadDao.byTrackId(trackId.toString())
        if (current?.status == DownloadStatus.PAUSED.name || current?.status == DownloadStatus.CANCELED.name) {
            return
        }
        val settings = settingsRepository.networkPlaybackSettings.first()
        val networkType = if (settings.wifiOnlyDownloads) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }
        val request = OneTimeWorkRequestBuilder<OfflineDownloadWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .build(),
            )
            .setInputData(workDataOf(OfflineDownloadWorker.KEY_TRACK_ID to trackId.toString()))
            .setInitialDelay(750, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                androidx.work.WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            .build()

        workManager.enqueueUniqueWork(
            workName(trackId),
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    private suspend fun markQueued(trackId: UUID, reason: String?) {
        if (trackId in manuallyStopped) return
        val current = downloadDao.byTrackId(trackId.toString()) ?: return
        if (
            current.status == DownloadStatus.COMPLETED.name ||
            current.status == DownloadStatus.CANCELED.name ||
            current.status == DownloadStatus.PAUSED.name
        ) {
            return
        }
        downloadDao.upsert(
            current.copy(
                status = DownloadStatus.QUEUED.name,
                failureReason = reason,
                updatedAtEpochMs = Instant.now().toEpochMilli(),
            ),
        )
    }

    private fun shouldRecover(record: dev.behradhz.meowzix.data.db.DownloadRecordEntity): Boolean {
        if (!record.pinned) return false
        return when (record.status) {
            DownloadStatus.QUEUED.name,
            DownloadStatus.DOWNLOADING.name,
            -> true
            DownloadStatus.FAILED.name -> isRetryableFailure(record.failureReason)
            else -> false
        }
    }

    private fun isRetryableFailure(reason: String?): Boolean {
        if (reason.isNullOrBlank()) return true
        return !PERMANENT_FAILURE_MARKERS.any { marker -> reason.contains(marker, ignoreCase = true) }
    }

    private fun workName(trackId: UUID): String = "offline-download-$trackId"

    private companion object {
        const val POLL_INTERVAL_MS = 750L
        const val TASK_CHECK_INTERVAL_MS = 1_000L
        const val QUEUED_SETTLE_MS = 10_000L
        const val RECORD_SETTLE_MS = 15_000L
        const val WORKER_WATCHDOG_MS = 8 * 60 * 1_000L
        val PERMANENT_FAILURE_MARKERS = listOf(
            "file is no longer available",
            "source is no longer available",
        )
    }
}

internal enum class PersistentAttemptResult { SUCCESS, RETRY, FAILURE }

@EntryPoint
@InstallIn(SingletonComponent::class)
interface DownloadWorkerEntryPoint {
    fun resilientDownloadRepository(): ResilientDownloadRepository
}

class OfflineDownloadWorker(
    appContext: Context,
    workerParameters: WorkerParameters,
) : CoroutineWorker(appContext, workerParameters) {
    override suspend fun doWork(): Result {
        val trackId = inputData.getString(KEY_TRACK_ID)
            ?.let { value -> runCatching { UUID.fromString(value) }.getOrNull() }
            ?: return Result.failure()
        val repository = EntryPointAccessors.fromApplication(
            applicationContext,
            DownloadWorkerEntryPoint::class.java,
        ).resilientDownloadRepository()

        return when (repository.runPersistentAttempt(trackId)) {
            PersistentAttemptResult.SUCCESS -> Result.success()
            PersistentAttemptResult.RETRY -> Result.retry()
            PersistentAttemptResult.FAILURE -> Result.failure()
        }
    }

    companion object {
        const val KEY_TRACK_ID = "track_id"
    }
}
