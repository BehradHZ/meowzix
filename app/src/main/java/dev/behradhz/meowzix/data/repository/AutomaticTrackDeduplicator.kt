package dev.behradhz.meowzix.data.repository

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.data.db.LibraryDao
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

/**
 * Reconcile already-imported exact duplicates, not metadata lookalikes. Only pairs with
 * no prior merge journal and no download/send records qualify. Never download for dedup.
 * Existing merge transaction/journal preserves all source and playlist links, history and undo.
 */
@Singleton
class AutomaticTrackDeduplicator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val libraryDao: LibraryDao,
    private val toolsDao: LibraryToolsDao,
    private val database: MeowzixDatabase,
    private val tools: RoomLibraryToolsRepository,
    private val queue: QueueRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialized = java.util.concurrent.atomic.AtomicBoolean(false)

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        scope.launch {
            // Let playback session restoration and initial DB reads settle first.
            delay(3_000L)
            combine(
                database.invalidationTracker.createFlow("tracks", "track_sources", "telegram_track_sources", "track_merge_journal", "download_records", "telegram_send_jobs"),
                queue.queueState.map { it.items.isEmpty() }.distinctUntilChanged(),
            ) { _, idle -> idle }
                .debounce(1_200L)
                .map { idle -> if (idle) toolsDao.automaticDuplicatePairs() else emptyList() }
                .distinctUntilChanged().collect { pairs ->
                    for (pair in pairs) {
                        if (queue.queueState.value.items.isNotEmpty()) break
                        try {
                            // Persisted local SHA may be stale after an external file edit.
                            // Verify the actual readable bytes before merging an existing pair.
                            if (pair.kind == "HASH" &&
                                (!hasVerifiedHash(pair.survivorTrackId, pair.contentKey) ||
                                    !hasVerifiedHash(pair.mergedTrackId, pair.contentKey))) continue
                            tools.mergeAutomatically(pair) { queue.queueState.value.items.isEmpty() }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // A conflicting edit or queued playback wins. Leave both identities intact.
                        }
                        delay(150L)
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
