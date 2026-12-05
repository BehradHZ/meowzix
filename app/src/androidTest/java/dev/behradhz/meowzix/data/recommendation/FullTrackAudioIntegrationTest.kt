package dev.behradhz.meowzix.data.recommendation

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.core.model.TrackSourceType
import dev.behradhz.meowzix.data.db.*
import dev.behradhz.meowzix.data.settings.DataStoreSettingsRepository
import dev.behradhz.meowzix.domain.downloads.ManagedFileLease
import dev.behradhz.meowzix.domain.downloads.ManagedStorageRepository
import dev.behradhz.meowzix.domain.downloads.ManagedStorageUsage
import dev.behradhz.meowzix.domain.recommendation.AcousticVector
import dev.behradhz.meowzix.domain.recommendation.AudioFeatureSource
import dev.behradhz.meowzix.domain.recommendation.AudioFeatureExtractor
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcoustics
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcousticSchema
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import android.content.Context.POWER_SERVICE
import android.os.Build
import android.os.PowerManager
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FullTrackAudioIntegrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val decoder = AndroidPcmAudioFeatureExtractor(context)

    @Test fun currentThenOldestCacheIsReusedAndPauseCancelsWork() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, MeowzixDatabase::class.java).build()
        val settings = DataStoreSettingsRepository(context)
        val oldSettings = settings.recommendationPreferenceSettings.first()
        val defer = AtomicBoolean(true)
        val admission = AudioAnalysisAdmission { AudioAnalysisDeferral.THERMAL.takeIf { defer.get() } }
        Log.i(TAG, "Unmodified device admission before scheduler tests: ${AudioAnalysisResourcePolicy(context).blockedBy() ?: "open"}")
        val coordinator = AudioFeatureExtractionCoordinator(db.libraryDao(), db.audioFeatureDao(), decoder,
            Storage, admission, settings, db, context)
        val files = mutableListOf<File>()
        suspend fun seed(added: Long, amplitude: Double): UUID {
            val file = wav(2, amplitude).also { files += it }
            val id = UUID.randomUUID()
            db.libraryDao().upsertTrack(TrackEntity(id.toString(), "Fixture", "fixture", null, null, null, 2_000,
                null, null, null, false, false, added, added))
            db.libraryDao().upsertSource(TrackSourceEntity(UUID.randomUUID().toString(), id.toString(),
                TrackSourceType.LOCAL_MEDIASTORE, SourceAvailability.AVAILABLE_LOCAL, null, file.path, "audio/wav",
                file.length(), null, true, added, added))
            return id
        }
        suspend fun record(id: UUID): AudioFeatureVectorEntity? = db.audioFeatureDao().acousticRecord(id.toString(),
            FullTrackAcousticSchema.EXTRACTOR, FullTrackAcousticSchema.REVISION, FullTrackAcousticSchema.VERSION)
        suspend fun ready(id: UUID) = withTimeout(20_000) {
            var row = record(id)
            while (row == null) { delay(25); row = record(id) }
            requireNotNull(row).also { assertNotNull(FullTrackAcousticRecord.payload(it)) }
        }
        try {
            settings.setSmartRecommendationsEnabled(true)
            settings.setAudioAnalysisEnabled(true)
            val oldest = seed(1, .2)
            val current = seed(2, .4)
            assertEquals(oldest.toString(), db.audioFeatureDao().observePendingAcousticTrack(
                FullTrackAcousticSchema.EXTRACTOR, FullTrackAcousticSchema.REVISION, FullTrackAcousticSchema.VERSION,
                System.currentTimeMillis()).first())
            coordinator.updatePlayback(oldest)
            coordinator.updatePlayback(current, disrupted = true)
            delay(1800)
            assertNull(record(current))
            assertNull(record(oldest))
            defer.set(false)
            coordinator.updatePlayback(current, disrupted = true)
            val first = ready(current)
            val second = ready(oldest)
            assertTrue(first.generatedAtEpochMs <= second.generatedAtEpochMs)
            val new = seed(3, .6)
            settings.setAudioAnalysisEnabled(false)
            coordinator.updatePlayback(new)
            delay(1800)
            assertNull(record(new))
            settings.setAudioAnalysisEnabled(true)
            coordinator.updatePlayback(new, disrupted = true)
            coordinator.updatePlayback(null)
            delay(1700)
            assertNull(record(new))
            coordinator.updatePlayback(current)
            ready(new)
            assertEquals(first.id, record(current)?.id)
        } finally {
            coordinator.updatePlayback(null)
            delay(100)
            settings.setAudioAnalysisEnabled(oldSettings.audioAnalysisEnabled)
            settings.setSmartRecommendationsEnabled(oldSettings.smartRecommendationsEnabled)
            db.close()
            files.forEach(File::delete)
        }
    }

    @Test fun wavProducesFullCoverageAndReportsVectorCostsSeparately() = runBlocking {
        val file = wav(5, .25)
        try {
            val input = source(file)
            val runs = listOf(emptySet(), setOf(AcousticVector.MFCC), setOf(AcousticVector.CHROMA),
                setOf(AcousticVector.CONTRAST))
            requireNotNull(decoder.extractFull(input, {}, emptySet()))
            val wall = runs.associateWith { mutableListOf<Double>() }
            val cpu = runs.associateWith { mutableListOf<Double>() }
            repeat(5) { repeatIndex ->
                for (i in runs.indices) {
                    val vectors = runs[(i + repeatIndex) % runs.size]
                    val begin = SystemClock.elapsedRealtimeNanos()
                    val cpuBegin = Debug.threadCpuTimeNanos()
                    val result = requireNotNull(decoder.extractFull(input, {}, vectors))
                    cpu.getValue(vectors) += (Debug.threadCpuTimeNanos() - cpuBegin) / 1e6
                    wall.getValue(vectors) += (SystemClock.elapsedRealtimeNanos() - begin) / 1e6
                    assertEquals(5000L, result.durationMs)
                    assertEquals(.25 / kotlin.math.sqrt(2.0), result.rms, .001)
                    assertEquals(1000.0, result.spectral.getValue("centroid_hz").mean!!, 1.0)
                    assertEquals(vectors, result.vectors.filterValues { it != null }.keys)
                }
            }
            runs.forEach { flags ->
                Log.i(TAG, "marginal vectors=$flags wall_ms=${wall.getValue(flags)} thread_cpu_ms=${cpu.getValue(flags)}")
            }
        } finally { file.delete() }
    }

    @Test fun optionalLocalAuditCorpus() = runBlocking {
        val requested = InstrumentationRegistry.getArguments().getString("phase5Corpus")
        assumeTrue("Local corpus transfer was not requested", requested == "true")
        val dir = File(context.filesDir, "phase5-corpus")
        val files = checkNotNull(dir.listFiles()).filter { it.extension.lowercase() in setOf("mp3", "m4a", "flac") }
        require(files.isNotEmpty())
        var decoded = 0
        for (file in files.sortedBy { it.name }) {
            val start = SystemClock.elapsedRealtimeNanos()
            val outcome = runCatching { decoder.extractFull(source(file), {}, emptySet()) }
            val result = outcome.getOrNull()
            if (result != null) decoded++
            Log.i(TAG, JSONObject().put("file", file.name).put("wall_ms", (SystemClock.elapsedRealtimeNanos() - start) / 1e6)
                .put("duration_ms", result?.durationMs ?: JSONObject.NULL)
                .put("byte_count", result?.let { FullTrackAcousticRecord.encode(it).size } ?: JSONObject.NULL)
                .put("rms_dbfs", result?.rmsDbfs ?: JSONObject.NULL)
                .put("integrated_lufs", result?.integratedLufs ?: JSONObject.NULL)
                .put("lra_lu", result?.loudnessRangeLu ?: JSONObject.NULL)
                .put("centroid_hz", result?.spectral?.get("centroid_hz")?.mean ?: JSONObject.NULL)
                .put("tempo_bpm", result?.tempo?.firstOrNull()?.bpm ?: JSONObject.NULL)
                .put("failure", outcome.exceptionOrNull()?.javaClass?.simpleName ?: JSONObject.NULL)
                .toString())
        }
        assertEquals("All local audit inputs should produce complete representations", files.size, decoded)
    }

    @Test fun changingSmartPermissionDuringDecodeReleasesWorkerWithoutCommit() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, MeowzixDatabase::class.java).build()
        val settings = DataStoreSettingsRepository(context)
        val old = settings.recommendationPreferenceSettings.first()
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val pausedDecoder = object : AudioFeatureExtractor by decoder {
            override suspend fun extractFull(source: AudioFeatureSource, checkpoint: suspend () -> Unit,
                vectors: Set<AcousticVector>): FullTrackAcoustics? {
                entered.complete(Unit)
                try { awaitCancellation() } finally { released.complete(Unit) }
            }
        }
        val coordinator = AudioFeatureExtractionCoordinator(db.libraryDao(), db.audioFeatureDao(), pausedDecoder,
            Storage, AudioAnalysisAdmission { null }, settings, db, context)
        val input = wav(2, .4)
        val track = UUID.randomUUID()
        try {
            seed(db, track, input)
            settings.setSmartRecommendationsEnabled(true)
            settings.setAudioAnalysisEnabled(true)
            coordinator.updatePlayback(track)
            withTimeout(15_000) { entered.await() }
            settings.setSmartRecommendationsEnabled(false)
            withTimeout(5_000) { released.await() }
            assertNull(db.audioFeatureDao().acousticRecord(track.toString(), FullTrackAcousticSchema.EXTRACTOR,
                FullTrackAcousticSchema.REVISION, FullTrackAcousticSchema.VERSION))
        } finally {
            coordinator.updatePlayback(null)
            settings.setAudioAnalysisEnabled(old.audioAnalysisEnabled)
            settings.setSmartRecommendationsEnabled(old.smartRecommendationsEnabled)
            db.close()
            input.delete()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun optionalPlaybackComparison() = runBlocking {
        assumeTrue("Set phase5Playback=true for an emulator or device benchmark",
            InstrumentationRegistry.getArguments().getString("phase5Playback") == "true")
        val settings = DataStoreSettingsRepository(context)
        val old = settings.recommendationPreferenceSettings.first()
        val db = Room.inMemoryDatabaseBuilder(context, MeowzixDatabase::class.java).build()
        val active = AtomicBoolean()
        val releasedAt = AtomicLong()
        val workerCpuNanos = AtomicLong()
        val decodeStarts = AtomicLong()
        val measuredDecoder = object : AudioFeatureExtractor by decoder {
            override suspend fun extractFull(source: AudioFeatureSource, checkpoint: suspend () -> Unit,
                vectors: Set<AcousticVector>): FullTrackAcoustics? {
                val cpu = Debug.threadCpuTimeNanos()
                active.set(true)
                decodeStarts.incrementAndGet()
                try { return decoder.extractFull(source, checkpoint, vectors) }
                finally {
                    workerCpuNanos.addAndGet((Debug.threadCpuTimeNanos() - cpu).coerceAtLeast(0))
                    releasedAt.set(SystemClock.elapsedRealtimeNanos())
                    active.set(false)
                }
            }
        }
        val admission = AudioAnalysisResourcePolicy(context)
        val coordinator = AudioFeatureExtractionCoordinator(db.libraryDao(), db.audioFeatureDao(), measuredDecoder,
            Storage, admission, settings, db, context)
        val inputs = (0 until 6).map { wav(25, .1 + it / 20.0) }
        try {
            settings.setSmartRecommendationsEnabled(true)
            for (round in inputs.indices) {
                val input = inputs[round]
                val track = UUID.randomUUID()
                val nextTrack = UUID.randomUUID()
                val nextInput = inputs[(round + 1) % inputs.size]
                seed(db, track, input)
                seed(db, nextTrack, nextInput)
                for (enabled in if (round % 2 == 0) listOf(false, true) else listOf(true, false)) {
                    settings.setAudioAnalysisEnabled(enabled)
                    val beforeCpu = android.os.Process.getElapsedCpuTime()
                    val beforeWorkerCpu = workerCpuNanos.get()
                    val beforePss = Debug.getPss()
                    val beforeThermal = thermalStatus()
                    val beforeDeferral = admission.blockedBy()
                    val beforeDecodeStarts = decodeStarts.get()
                    val metrics = withContext(Dispatchers.Main) {
                        val player = ExoPlayer.Builder(context).build()
                        var underruns = 0
                        var buffers = 0
                        var sought = false
                        val listener = object : Player.Listener {
                            override fun onEvents(player: Player, events: Player.Events) {
                                if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)) {
                                    if (player.playbackState == Player.STATE_BUFFERING) buffers++
                                    val current = player.currentMediaItem?.mediaId
                                    coordinator.updatePlayback(if (player.isPlaying) {
                                        when (current) { track.toString() -> track; nextTrack.toString() -> nextTrack; else -> null }
                                    } else null)
                                }
                            }
                            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,
                                newPosition: Player.PositionInfo, reason: Int) {
                                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                                    sought = true
                                    coordinator.updatePlayback(track.takeIf { player.isPlaying }, disrupted = true)
                                }
                            }
                        }
                        player.addListener(listener)
                        player.addAnalyticsListener(object : AnalyticsListener {
                            override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int,
                                bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) { underruns++ }
                        })
                        try {
                            suspend fun awaitReady(condition: () -> Boolean) = withTimeout(15_000) {
                                while (!condition()) {
                                    player.playerError?.let { throw it }
                                    delay(2)
                                }
                            }
                            val start = SystemClock.elapsedRealtimeNanos()
                            player.setMediaItem(MediaItem.Builder().setMediaId(track.toString()).setUri(Uri.fromFile(input)).build())
                            player.prepare()
                            player.play()
                            awaitReady { player.isPlaying }
                            val startup = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                            delay(2_000)
                            val overlap = active.get()
                            val seekStart = SystemClock.elapsedRealtimeNanos()
                            player.seekTo(5000)
                            awaitReady { sought && player.isPlaying }
                            val seek = (SystemClock.elapsedRealtimeNanos() - seekStart) / 1e6
                            val cancelledAfter = if (overlap) kotlinx.coroutines.withTimeoutOrNull(1_000) {
                                while (releasedAt.get() < seekStart) delay(2)
                                (releasedAt.get() - seekStart) / 1e6
                            } else null
                            delay(2_000)
                            val transitionStart = SystemClock.elapsedRealtimeNanos()
                            player.setMediaItem(MediaItem.Builder().setMediaId(nextTrack.toString()).setUri(Uri.fromFile(nextInput)).build())
                            player.prepare()
                            awaitReady { player.isPlaying && player.currentMediaItem?.mediaId == nextTrack.toString() }
                            val transition = (SystemClock.elapsedRealtimeNanos() - transitionStart) / 1e6
                            delay(500)
                            JSONObject().put("benchmark", "Media3 playback").put("round", round)
                                .put("analysis_enabled", enabled).put("startup_ms", startup).put("seek_ready_ms", seek)
                                .put("transition_ms", transition).put("analysis_active_at_seek", overlap)
                                .put("decode_release_after_seek_ms", cancelledAfter ?: JSONObject.NULL)
                                .put("buffering_callbacks", buffers).put("underruns", underruns)
                        } finally {
                            player.release()
                            coordinator.updatePlayback(null)
                        }
                    }
                    metrics.put("process_cpu_ms", android.os.Process.getElapsedCpuTime() - beforeCpu)
                        .put("analysis_thread_cpu_ms", (workerCpuNanos.get() - beforeWorkerCpu) / 1e6)
                        .put("before_pss_kib", beforePss).put("after_pss_kib", Debug.getPss())
                        .put("before_thermal_status", beforeThermal ?: JSONObject.NULL)
                        .put("after_thermal_status", thermalStatus() ?: JSONObject.NULL)
                        .put("before_deferral", beforeDeferral?.name ?: JSONObject.NULL)
                        .put("after_deferral", admission.blockedBy()?.name ?: JSONObject.NULL)
                        .put("analysis_decode_starts", decodeStarts.get() - beforeDecodeStarts)
                    Log.i(TAG, metrics.toString())
                }
            }
        } finally {
            coordinator.updatePlayback(null)
            settings.setAudioAnalysisEnabled(old.audioAnalysisEnabled)
            settings.setSmartRecommendationsEnabled(old.smartRecommendationsEnabled)
            db.close()
            inputs.forEach(File::delete)
        }
    }

    private fun thermalStatus(): Int? =
        if (Build.VERSION.SDK_INT >= 29) (context.getSystemService(POWER_SERVICE) as? PowerManager)?.currentThermalStatus else null

    private suspend fun seed(db: MeowzixDatabase, track: UUID, file: File) {
        db.libraryDao().upsertTrack(TrackEntity(track.toString(), "Fixture", "fixture", null, null, null, 25_000,
            null, null, null, false, false, 1, 1))
        db.libraryDao().upsertSource(TrackSourceEntity(UUID.randomUUID().toString(), track.toString(),
            TrackSourceType.LOCAL_MEDIASTORE, SourceAvailability.AVAILABLE_LOCAL, null, file.path, "audio/wav",
            file.length(), null, true, 1, 1))
    }

    private fun source(file: File) = AudioFeatureSource(UUID.randomUUID(), null, file.path, null, file.length(), null)

    private fun wav(seconds: Int, amplitude: Double): File {
        val rate = 44_100
        val samples = rate * seconds
        val bytes = samples * 2
        val buffer = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
        buffer.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(bytes)
        repeat(samples) { buffer.putShort((amplitude * sin(2 * PI * 1000 * it / rate) * 32767).toInt().toShort()) }
        return File.createTempFile("phase5-", ".wav", context.cacheDir).also { it.writeBytes(buffer.array()) }
    }

    private object Storage : ManagedStorageRepository {
        override suspend fun usage() = ManagedStorageUsage(0, 0, 0, 0, Long.MAX_VALUE, false)
        override suspend fun reconcileAndEnforceBudget() = usage()
        override suspend fun clearTemporaryCache() = usage()
        override fun acquireLease(path: String, owner: String): ManagedFileLease = object : ManagedFileLease {
            override val path = path
            override val owner = owner
            override fun close() = Unit
        }
    }

    private companion object { const val TAG = "MeowzixPhase5" }
}
