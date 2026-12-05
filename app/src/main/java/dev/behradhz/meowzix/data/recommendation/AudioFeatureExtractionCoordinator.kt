package dev.behradhz.meowzix.data.recommendation

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.room.withTransaction
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.core.model.TrackSourceType
import dev.behradhz.meowzix.data.db.*
import dev.behradhz.meowzix.domain.downloads.ManagedStorageRepository
import dev.behradhz.meowzix.domain.recommendation.*
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val ACOUSTIC_LOG_TAG = "MeowzixAcoustics"

internal object AudioFeaturePermission {
    val mu = Mutex()
}

/** Single application-scoped playback opportunity and cache writer for acoustic analysis. */
@Singleton
class AudioFeatureExtractionCoordinator @Inject constructor(
    private val libraryDao: LibraryDao,
    private val audioFeatureDao: AudioFeatureDao,
    private val extractor: AudioFeatureExtractor,
    private val managedStorage: ManagedStorageRepository,
    private val resourcePolicy: AudioAnalysisAdmission,
    private val settings: SettingsRepository,
    private val database: MeowzixDatabase,
    @param:ApplicationContext private val context: Context,
) : FullTrackAcousticRepository {
    private val gate = Mutex()

    private data class Opportunity(val track: UUID?, val generation: Long)
    private val opportunity = MutableStateFlow(Opportunity(null, 0))
    private val dispatcher by lazy {
        ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS, LinkedBlockingQueue()) { runnable ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "Meowzix acoustics")
        }.apply { allowCoreThreadTimeOut(true) }.asCoroutineDispatcher()
    }
    private val observer by lazy {
        CoroutineScope(SupervisorJob() + dispatcher).launch {
            val permission = settings.recommendationPreferenceSettings.map {
                it.smartRecommendationsEnabled && it.audioAnalysisEnabled
            }.distinctUntilChanged()
            combine(opportunity, permission) { request, allowed -> request.takeIf { allowed } }
                .collectLatest { request ->
                    if (request?.track != null) {
                        libraryDao.observeReadableSources(request.track.toString())
                            .map { sources -> sources.filter(::eligibleSource).map { it.id to it.verifiedAt } }
                            .distinctUntilChanged()
                            .collectLatest {
                                delay(1_500)
                                analyzeDuringPlayback(request)
                            }
                    }
                }
        }
    }

    /** Called from the Media3 thread. Only publishes a conflated signal. */
    fun updatePlayback(track: UUID?, disrupted: Boolean = false) {
        opportunity.update { previous ->
            if (previous.track != track || disrupted) Opportunity(track, previous.generation + 1) else previous
        }
        if (track != null) observer
    }

    override suspend fun acousticsFor(trackId: UUID): FullTrackAcoustics? = withContext(dispatcher) {
        if (!analysisAllowed()) return@withContext null
        val schema = FullTrackAcousticSchema
        val row = audioFeatureDao.acousticRecord(trackId.toString(), schema.EXTRACTOR, schema.REVISION, schema.VERSION)
            ?: return@withContext null
        val source = libraryDao.sourceById(row.sourceIdUsed)?.takeIf(::eligibleSource) ?: return@withContext null
        if (source.trackId != row.trackId || libraryDao.trackById(row.trackId)?.hidden != false ||
            (source.contentHashSha256 != null && source.contentHashSha256 != row.sourceContentHash)) return@withContext null
        if (runCatching { sourceStamp(source) }.getOrNull() != row.sourceRevision) return@withContext null
        FullTrackAcousticRecord.decode(row)
    }

    suspend fun scheduleBulk() {
        // The existing diagnostics action can wake the same queue during active playback.
        opportunity.value.track?.let { updatePlayback(it, disrupted = true) }
    }

    private suspend fun analyzeDuringPlayback(request: Opportunity) {
        val current = checkNotNull(request.track).toString()
        var lastDeferral: AudioAnalysisDeferral? = null
        while (currentCoroutineContext().isActive) {
            try {
                checkpoint(request)
                lastDeferral = null
                processFullTrack(current, request)
                val now = System.currentTimeMillis()
                val flow = audioFeatureDao.observePendingAcousticTrack(
                    FullTrackAcousticSchema.EXTRACTOR, FullTrackAcousticSchema.REVISION, FullTrackAcousticSchema.VERSION, now,
                )
                val next = flow.first()
                if (next != null) {
                    if (next != current) processFullTrack(next, request)
                    continue
                }
                val due = audioFeatureDao.nextAcousticRetry(
                    FullTrackAcousticSchema.EXTRACTOR, FullTrackAcousticSchema.REVISION, FullTrackAcousticSchema.VERSION, now,
                )
                if (due == null) flow.first { it != null }
                else withTimeoutOrNull((due - System.currentTimeMillis()).coerceAtLeast(1)) { flow.first { it != null } }
            } catch (pressure: AnalysisPressure) {
                if (lastDeferral != pressure.blocker) {
                    Log.i(ACOUSTIC_LOG_TAG, "Deferred: ${pressure.blocker}")
                    lastDeferral = pressure.blocker
                }
                delay(10_000)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(ACOUSTIC_LOG_TAG, "Queue backed off after ${failure.javaClass.simpleName}")
                delay(10_000)
            }
        }
    }

    private suspend fun processFullTrack(track: String, request: Opportunity) {
        val row = libraryDao.trackById(track)?.takeUnless { it.hidden } ?: return
        val sources = libraryDao.sourcesForTrack(track).filter(::eligibleSource).sortedBy { sourcePriority(it.type) }
        if (sources.isEmpty()) return
        val schema = FullTrackAcousticSchema
        val existing = audioFeatureDao.acousticRecord(track, schema.EXTRACTOR, schema.REVISION, schema.VERSION)
        val readyRevision = sources.maxOf { it.verifiedAt }
        val retry = existing?.retryAtEpochMs
        val retrySource = existing?.takeIf { retry != null && it.sourceRevision != null }?.let { record ->
            sources.firstOrNull { it.id == record.sourceIdUsed }
        }
        val retrySourceChanged = track == request.track.toString() && retrySource != null &&
            runCatching { sourceStamp(retrySource) }.getOrNull()?.let { it != existing.sourceRevision } == true
        if (retry != null && retry > System.currentTimeMillis() && !retrySourceChanged &&
            readyRevision <= (existing.sourceVerifiedAtEpochMs ?: 0L)) return
        var attempted = false
        var incomplete = false
        for (source in sources) {
            checkpoint(request)
            val lease = source.localPath?.let { managedStorage.acquireLease(it, "acoustics") }
            try {
                val revision = sourceStamp(source) ?: continue
                val previous = existing?.takeIf { it.sourceIdUsed == source.id && it.sourceRevision == revision &&
                    (source.contentHashSha256 == null || source.contentHashSha256 == it.sourceContentHash) &&
                    FullTrackAcousticRecord.payload(it) != null }
                if (previous != null) {
                    if (previous.sourceVerifiedAtEpochMs != source.verifiedAt) {
                        commit(request, source, previous.copy(sourceVerifiedAtEpochMs = source.verifiedAt))
                    }
                    return
                }
                attempted = true
                val hash = contentHash(source, request) ?: continue
                if (source.type != TrackSourceType.LOCAL_MEDIASTORE &&
                    source.contentHashSha256 != null && source.contentHashSha256 != hash) continue
                if (sourceStamp(source) != revision) continue
                val shared = audioFeatureDao.matchingContent(hash, schema.EXTRACTOR, schema.REVISION, schema.VERSION)
                    ?.takeIf { FullTrackAcousticRecord.payload(it) != null }
                val result = if (shared != null) shared.copy(id = UUID.randomUUID().toString(), trackId = row.id,
                    sourceIdUsed = source.id, sourceRevision = revision, sourceVerifiedAtEpochMs = source.verifiedAt)
                else {
                    var budgetStart = android.os.Debug.threadCpuTimeNanos()
                    var pressureCheck = android.os.SystemClock.elapsedRealtime()
                    val pcm = extractor.extractFull(AudioFeatureSource(UUID.fromString(source.id), source.contentUri,
                        source.localPath, source.mimeType, source.fileSizeBytes, hash), checkpoint = {
                        currentCoroutineContext().ensureActive()
                        if (opportunity.value != request) throw CancellationException("Playback changed")
                        val wall = android.os.SystemClock.elapsedRealtime()
                        if (wall - pressureCheck >= 250) {
                            checkpoint(request)
                            pressureCheck = wall
                        }
                        if (android.os.Debug.threadCpuTimeNanos() - budgetStart >= 6_000_000) {
                            delay(10)
                            budgetStart = android.os.Debug.threadCpuTimeNanos()
                        }
                    }) ?: continue
                    AudioFeatureVectorEntity(UUID.randomUUID().toString(), row.id, source.id, schema.EXTRACTOR,
                        schema.REVISION, schema.VERSION, schema.FORMAT, FullTrackAcousticRecord.encode(pcm),
                        System.currentTimeMillis(), hash, revision, source.verifiedAt)
                }
                if (sourceStamp(source) != revision || FullTrackAcousticRecord.payload(result) == null) continue
                commit(request, source, result)
                return
            } catch (pressure: AnalysisPressure) {
                throw pressure
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IncompleteAcousticDecode) {
                attempted = true
                incomplete = true
                Log.i(ACOUSTIC_LOG_TAG, "Decoder did not establish full-track coverage")
            } catch (failure: Exception) {
                attempted = true
                Log.w(ACOUSTIC_LOG_TAG, "Source skipped after ${failure.javaClass.simpleName}")
            } finally {
                lease?.close()
            }
        }
        val attempt = (if (!retrySourceChanged && existing?.retryAtEpochMs != null && readyRevision <=
            (existing.sourceVerifiedAtEpochMs ?: 0L)) existing.vectorBlob.firstOrNull()?.toInt() ?: 0 else 0) + 1
        val backoffMs = if (attempted) (30L * 60_000L) shl (attempt - 1).coerceIn(0, 4) else 30L * 60_000L
        val retryAt = if (attempt >= 5) Long.MAX_VALUE else System.currentTimeMillis() + backoffMs
        val source = sources.maxBy { it.verifiedAt }
        commit(request, source, AudioFeatureVectorEntity(UUID.randomUUID().toString(), row.id, source.id, schema.EXTRACTOR,
            schema.REVISION, schema.VERSION, if (incomplete) "ACOUSTIC_INCOMPLETE" else "ACOUSTIC_FAILED",
            byteArrayOf(attempt.coerceAtMost(5).toByte()),
            System.currentTimeMillis(), null, sourceRevision = runCatching { sourceStamp(source) }.getOrNull(),
            sourceVerifiedAtEpochMs = readyRevision, retryAtEpochMs = retryAt))
    }

    private suspend fun commit(request: Opportunity, source: TrackSourceEntity, result: AudioFeatureVectorEntity) {
        checkpoint(request)
        if (result.retryAtEpochMs == null && sourceStamp(source) != result.sourceRevision) return
        AudioFeaturePermission.mu.withLock {
            if (!analysisAllowed()) throw CancellationException("Audio analysis disabled")
            database.withTransaction {
                currentCoroutineContext().ensureActive()
                if (opportunity.value != request) throw CancellationException("Playback changed")
                val current = libraryDao.sourceById(source.id)
                val track = libraryDao.trackById(source.trackId)
                if (current != source || track == null || track.hidden) return@withTransaction
                audioFeatureDao.put(result)
            }
        }
    }

    private suspend fun checkpoint(request: Opportunity) {
        currentCoroutineContext().ensureActive()
        if (opportunity.value != request) throw CancellationException("Playback changed")
        resourcePolicy.blockedBy()?.let { throw AnalysisPressure(it) }
    }

    private fun eligibleSource(source: TrackSourceEntity) = source.trainingEligible &&
        source.availability == SourceAvailability.AVAILABLE_LOCAL &&
        (!source.contentUri.isNullOrBlank() || !source.localPath.isNullOrBlank())

    private val TrackSourceEntity.verifiedAt get() = lastVerifiedAtEpochMs ?: createdAtEpochMs

    private fun sourceStamp(source: TrackSourceEntity): String? {
        val descriptor = if (!source.contentUri.isNullOrBlank()) {
            val uri = Uri.parse(source.contentUri)
            if (uri.scheme != "content" && uri.scheme != "file") return null
            context.contentResolver.openFileDescriptor(uri, "r")
        } else source.localPath?.let {
            android.os.ParcelFileDescriptor.open(File(it), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        }
        return descriptor?.use {
            val stat = android.system.Os.fstat(it.fileDescriptor)
            if (stat.st_size <= 0 || !android.system.OsConstants.S_ISREG(stat.st_mode)) return null
            if (source.type != TrackSourceType.LOCAL_MEDIASTORE &&
                source.fileSizeBytes != null && stat.st_size != source.fileSizeBytes) return null
            val nanos = if (android.os.Build.VERSION.SDK_INT >= 27) "${stat.st_mtim.tv_nsec}:${stat.st_ctim.tv_nsec}" else ""
            "${stat.st_dev}:${stat.st_ino}:${stat.st_size}:${stat.st_mtime}:${stat.st_ctime}:$nanos"
        }
    }

    private class AnalysisPressure(val blocker: AudioAnalysisDeferral) : Exception()


    suspend fun extractIfNeeded(trackId: UUID) = withContext(Dispatchers.IO) {
        val policy = settings.recommendationPreferenceSettings.first()
        if (!policy.smartRecommendationsEnabled || !policy.audioAnalysisEnabled) return@withContext
        // Analysis is opportunistic. Low disk space must preserve playback/download headroom and
        // recovery is automatic: a later scheduled extraction rechecks current storage state.
        if (resourcePolicy.blockedBy() != null || managedStorage.usage().lowSpace) return@withContext
        gate.withLock {
            val current = settings.recommendationPreferenceSettings.first()
            if (!current.smartRecommendationsEnabled || !current.audioAnalysisEnabled) return@withLock
            if (resourcePolicy.blockedBy() != null || managedStorage.usage().lowSpace) return@withLock
            val sources = libraryDao.sourcesForTrack(trackId.toString()).filter {
                it.trainingEligible && it.availability == SourceAvailability.AVAILABLE_LOCAL &&
                    (!it.contentUri.isNullOrBlank() || !it.localPath.isNullOrBlank())
            }.sortedBy { sourcePriority(it.type) }
            for (source in sources) {
                currentCoroutineContext().ensureActive()
                val hash = try { contentHash(source) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null } ?: continue
                if (!analysisAllowed()) return@withLock
                libraryDao.updateContentHash(source.id, hash)
                val existing = audioFeatureDao.compatibleVector(trackId.toString(), extractor.extractorName, extractor.extractorVersion, extractor.schemaVersion)
                if (existing?.sourceContentHash == hash && existing.valid()) return@withLock
                val shared = audioFeatureDao.matchingContent(hash, extractor.extractorName, extractor.extractorVersion, extractor.schemaVersion)
                if (shared != null && shared.valid()) {
                    if (!analysisAllowed()) return@withLock
                    audioFeatureDao.put(shared.copy(id = UUID.randomUUID().toString(), trackId = trackId.toString(),
                        sourceIdUsed = source.id, generatedAtEpochMs = System.currentTimeMillis()))
                    return@withLock
                }
                val vector = try {
                    extractor.extract(trackId, AudioFeatureSource(UUID.fromString(source.id), source.contentUri,
                        source.localPath, source.mimeType, source.fileSizeBytes, hash))
                } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null } ?: continue
                if (!AudioFeatureSchema.isCompatible(vector.values)) continue
                if (resourcePolicy.blockedBy() != null) return@withLock
                val afterHash = try { contentHash(source) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
                if (afterHash != hash) continue
                if (!analysisAllowed()) return@withLock
                audioFeatureDao.put(AudioFeatureVectorEntity(vector.id.toString(), trackId.toString(), source.id,
                    vector.extractorName, vector.extractorVersion, vector.schemaVersion, vector.vectorFormat.name,
                    AudioFeatureVectorCodec.encode(vector.values), vector.generatedAt.toEpochMilli(), hash))
                return@withLock
            }
        }
    }

    private suspend fun analysisAllowed(): Boolean = settings.recommendationPreferenceSettings.first().let {
        it.smartRecommendationsEnabled && it.audioAnalysisEnabled
    }

    private suspend fun contentHash(source: TrackSourceEntity, request: Opportunity? = null): String? {
        val stream = if (!source.contentUri.isNullOrBlank()) context.contentResolver.openInputStream(Uri.parse(source.contentUri))
            else source.localPath?.let { File(it).inputStream() }
        return stream?.use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var blocks = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                if (request != null && blocks++ % 16 == 0) {
                    checkpoint(request)
                    delay(5)
                }
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
    private fun AudioFeatureVectorEntity.valid(): Boolean = try {
        AudioFeatureSchema.isCompatible(AudioFeatureVectorCodec.decode(vectorBlob, AudioVectorFormat.valueOf(vectorFormat)))
    } catch (_: Exception) { false }
    private fun sourcePriority(type: TrackSourceType) = when (type) {
        TrackSourceType.LOCAL_MEDIASTORE -> 0
        TrackSourceType.APP_OFFLINE_COPY -> 1
        TrackSourceType.TDLIB_LOCAL -> 2
        TrackSourceType.TELEGRAM_REMOTE -> 3
    }
}
