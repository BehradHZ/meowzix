package dev.behradhz.meowzix.data.repository

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.data.db.LibraryDao
import dev.behradhz.meowzix.data.db.AutomaticDuplicatePair
import dev.behradhz.meowzix.data.db.LibraryToolsDao
import dev.behradhz.meowzix.data.db.MeowzixDatabase
import dev.behradhz.meowzix.domain.playback.QueueRepository
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reconcile already-imported exact duplicates, not metadata lookalikes. Keep tracks owning
 * transfer records as survivors, and defer unsafe queue identities. Never download for dedup.
 * Existing merge transaction/journal preserves source and playlist links, history and undo.
 */
@Singleton
class AutomaticTrackDeduplicator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val libraryDao: LibraryDao,
    private val toolsDao: LibraryToolsDao,
    private val database: MeowzixDatabase,
    private val tools: RoomLibraryToolsRepository,
    private val queue: QueueRepository,
    private val progressiveQueue: dev.behradhz.meowzix.domain.playback.ProgressiveQueue,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = java.util.concurrent.atomic.AtomicBoolean(false)

    private val scanMutex = Mutex()

    data class ScanResult(val merged: Int, val remainingGroups: Int)

    /** Candidate progress is scoped to one pass; further passes can discover new pairs. */
    data class ScanProgress(val pass: Int, val checked: Int, val total: Int, val merged: Int) {
        val fraction: Float get() = if (total > 0) (checked.toFloat() / total).coerceIn(0f, 1f) else 0f
    }

    private val manualRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    // Access only under scanMutex. A cancelled manual scan must not immediately be
    // restarted by Room invalidations from the merges it just committed.
    private data class GroupKey(val kind: String, val accountId: String, val contentKey: String)
    private fun AutomaticDuplicatePair.groupKey() = GroupKey(kind, accountId, contentKey)
    private var deferredGroups = emptySet<GroupKey>()
    private var deferAll = false

    /** Refresh a hash set only when the queue topology changes, not for every candidate. */
    private inner class QueueGuard {
        private var lastQueue: dev.behradhz.meowzix.domain.playback.QueueState? = null
        private var lastLogical: dev.behradhz.meowzix.domain.playback.ProgressiveQueueSnapshot? = null
        private var blocked = emptySet<java.util.UUID>()

        fun canAbsorb(trackId: String): Boolean {
            val current = queue.queueState.value
            val logical = progressiveQueue.snapshot()
            if (current !== lastQueue || logical !== lastLogical) {
                blocked = buildSet {
                    current.items.forEach { add(it.id) }
                    logical?.let { snapshot ->
                        snapshot.tracks.forEach { add(it.id) }
                        addAll(snapshot.pendingGeneratedIds)
                        addAll(snapshot.sourceTrackIds)
                    }
                }
                lastQueue = current
                lastLogical = logical
            }
            return java.util.UUID.fromString(trackId) !in blocked
        }
    }

    /** Manual scans have priority over automatic reconciliation, not over an in-flight commit. */
    suspend fun scanExistingDuplicates(onProgress: (ScanProgress?) -> Unit = {}): ScanResult {
        check(manualRequested.compareAndSet(false, true)) { "A manual scan is already running" }
        try {
            return scan(automatic = false, onProgress = onProgress)
        } catch (cancelled: CancellationException) {
            // Complete the current atomic merge (if any), then defer its remaining exact groups.
            // New unrelated duplicate groups can still be reconciled automatically.
            withContext(NonCancellable + Dispatchers.IO) {
                scanMutex.withLock {
                    try {
                        deferredGroups = toolsDao.automaticDuplicatePairs().map { it.groupKey() }.toSet()
                    } catch (_: Exception) {
                        // If discovery itself failed, err on the side of honoring cancellation.
                        deferAll = true
                    }
                }
            }
            throw cancelled
        } finally {
            manualRequested.set(false)
        }
    }

    private suspend fun scan(
        automatic: Boolean,
        onProgress: (ScanProgress?) -> Unit = {},
    ): ScanResult = withContext(Dispatchers.IO) {
        scanMutex.withLock {
            fun stopAutomatic() = automatic && (manualRequested.get() || deferAll)
            if (stopAutomatic()) return@withLock ScanResult(0, 0)
            if (!automatic) {
                deferredGroups = emptySet()
                deferAll = false
            }
            val guard = QueueGuard()
            var merged = 0
            var pass = 0
            var changed: Boolean
            do {
                changed = false
                if (stopAutomatic()) break
                onProgress(null)
                val pairs = toolsDao.automaticDuplicatePairs().filterNot {
                    automatic && it.groupKey() in deferredGroups
                }
                pass++
                if (pairs.isNotEmpty()) onProgress(ScanProgress(pass, 0, pairs.size, merged))
                for ((index, pair) in pairs.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (stopAutomatic()) break
                    try {
                        if (guard.canAbsorb(pair.mergedTrackId) &&
                            (pair.kind != "HASH" ||
                                (hasVerifiedHash(pair.survivorTrackId, pair.contentKey) &&
                                    hasVerifiedHash(pair.mergedTrackId, pair.contentKey)))
                        ) {
                            // Cancellation must not leave the committed DB, feedback or search index
                            // half-repaired. Check cancellation before starting the atomic work.
                            currentCoroutineContext().ensureActive()
                            if (stopAutomatic()) break
                            val result = withContext(NonCancellable) {
                                tools.mergeAutomatically(pair) { guard.canAbsorb(pair.mergedTrackId) }
                            }
                            if (result != null) {
                                merged++
                                changed = true
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A conflicting edit or queued playback wins. Leave unsafe identities alone.
                    }
                    currentCoroutineContext().ensureActive()
                    onProgress(ScanProgress(pass, index + 1, pairs.size, merged))
                }
            } while (changed && !stopAutomatic())
            onProgress(null)
            ScanResult(merged, toolsDao.remainingExactDuplicateGroups())
        }
    }

    internal suspend fun reconcileAutomatically(): ScanResult = scan(automatic = true)

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        scope.launch {
            // Let playback session restoration and initial DB reads settle first.
            delay(3_000L)
            combine(
                database.invalidationTracker.createFlow("tracks", "track_sources", "telegram_track_sources", "track_merge_journal", "download_records", "telegram_send_jobs"),
                queue.queueState.map { state -> state.items.map { it.id }.toSet() }.distinctUntilChanged(),
            ) { _, _ -> Unit }
                .debounce(1_200L)
                .collect {
                    try {
                        reconcileAutomatically()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // The next invalidation or explicit scan can retry.
                    }
                }
        }
    }

    private suspend fun hasVerifiedHash(trackId: String, expected: String): Boolean {
        for (source in libraryDao.sourcesForTrack(trackId)) {
            if (source.availability != SourceAvailability.AVAILABLE_LOCAL ||
                source.contentHashSha256 != expected) continue
            val actual = try {
                val input = source.contentUri?.let { context.contentResolver.openInputStream(Uri.parse(it)) }
                    ?: source.localPath?.let { File(it).inputStream() }
                    ?: continue
                input.use { stream ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = stream.read(buffer)
                        if (size < 0) break
                        digest.update(buffer, 0, size)
                    }
                    digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (actual == expected) return true
        }
        return false
    }
}
