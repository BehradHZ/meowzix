package dev.behradhz.meowzix.data.recommendation

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.domain.recommendation.AcousticVector
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcoustics
import dev.behradhz.meowzix.domain.recommendation.AudioFeatureExtractor
import dev.behradhz.meowzix.domain.recommendation.AudioFeatureSchema
import dev.behradhz.meowzix.domain.recommendation.AudioFeatureSource
import dev.behradhz.meowzix.domain.recommendation.AudioFeatureVector
import dev.behradhz.meowzix.domain.recommendation.AudioVectorFormat
import dev.behradhz.meowzix.domain.recommendation.PcmAudioAnalysis
import kotlin.math.roundToInt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext

/**
 * Bounded source-agnostic PCM analysis.
 *
 * At most three 10-second representative regions are decoded: shortly after the intro, near the
 * middle, and near the end. Short or effectively unseekable tracks degrade to whatever regions can
 * be read safely. Raw audio is never persisted; only the compact normalized, versioned acoustic vector is.
 */
@Singleton
class AndroidPcmAudioFeatureExtractor @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : AudioFeatureExtractor {
    override val extractorName: String = "android-pcm-summary"
    override val extractorVersion: String = "5-key-energy-onset-budgeted-3x10s"
    override val schemaVersion: Int = AudioFeatureSchema.VERSION

    override suspend fun extract(trackId: UUID, source: AudioFeatureSource): AudioFeatureVector? =
        withContext(Dispatchers.IO) {
            try {
                withTimeoutOrNull(MAX_ANALYSIS_WALL_MS) { decode(trackId, source) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }

    private suspend fun decode(trackId: UUID, source: AudioFeatureSource): AudioFeatureVector? {
        val probe = probe(source) ?: return null
        val vectors = mutableListOf<DoubleArray?>()
        for (startUs in representativeStarts(probe.durationUs)) {
            currentCoroutineContext().ensureActive()
            val vector = try {
                decodeSegment(source, probe, startUs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            vectors += vector
        }
        if (vectors.none { it != null }) return null
        val combined = combineSegments(vectors) ?: return null
        return AudioFeatureVector(
            id = UUID.randomUUID(),
            trackId = trackId,
            sourceIdUsed = source.sourceId,
            extractorName = extractorName,
            extractorVersion = extractorVersion,
            schemaVersion = schemaVersion,
            vectorFormat = AudioVectorFormat.FLOAT64_LE,
            values = combined,
            generatedAt = Instant.now(),
            sourceContentHash = source.contentHashSha256,
        )
    }

    private fun probe(source: AudioFeatureSource): AudioProbe? {
        val extractor = MediaExtractor()
        return try {
            setDataSource(extractor, source)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("audio/") == true) {
                    return AudioProbe(
                        trackIndex = index,
                        mime = mime,
                        sampleRate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: DEFAULT_SAMPLE_RATE,
                        channelCount = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 1,
                        durationUs = format.longOrNull(MediaFormat.KEY_DURATION) ?: 0L,
                    )
                }
            }
            null
        } finally {
            extractor.release()
        }
    }

    override suspend fun extractFull(
        source: AudioFeatureSource,
        checkpoint: suspend () -> Unit,
        vectors: Set<AcousticVector>,
    ): FullTrackAcoustics? {
        val probe = probe(source) ?: return null
        val pcm = FullPcmConsumer(probe.sampleRate, probe.channelCount, checkpoint, vectors)
        if (!readPcm(source, probe, 0, pcm)) throw IncompleteAcousticDecode()
        val result = pcm.finish() ?: return null
        // End-of-stream alone can also mean truncation. Encoded duration is an advisory lower bound.
        if (probe.durationUs > 0 && result.durationMs * 1000 < probe.durationUs - maxOf(500_000, probe.durationUs / 100)) {
            throw IncompleteAcousticDecode()
        }
        return result
    }

    private suspend fun decodeSegment(source: AudioFeatureSource, probe: AudioProbe, startUs: Long): DoubleArray? {
        val pcm = PcmAccumulator(probe.sampleRate, probe.channelCount, SEGMENT_SECONDS)
        readPcm(source, probe, startUs, pcm)
        return pcm.vector()
    }

    private suspend fun readPcm(source: AudioFeatureSource, probe: AudioProbe, startUs: Long, accumulator: PcmConsumer): Boolean {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        return try {
            setDataSource(extractor, source)
            extractor.selectTrack(probe.trackIndex)
            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }
            val format = extractor.getTrackFormat(probe.trackIndex)
            if (probe.mime == "audio/raw") {
                accumulator.updateFormat(format)
                val pcm = ByteBuffer.allocate(BUFFER_BYTES)
                val info = MediaCodec.BufferInfo()
                while (!accumulator.full) {
                    currentCoroutineContext().ensureActive()
                    pcm.clear()
                    val size = extractor.readSampleData(pcm, 0)
                    if (size <= 0) break
                    info.set(0, size, extractor.sampleTime.coerceAtLeast(0L), 0)
                    accumulator.accept(pcm, info)
                    if (!extractor.advance()) break
                }
                return !accumulator.full
            } else {
                decoder = MediaCodec.createDecoderByType(probe.mime)
                format.setInteger(MediaFormat.KEY_PRIORITY, 1)
                decoder.configure(format, null, null, 0)
                decoder.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var timeoutStreak = 0
                var decodedBuffers = 0

                while (!outputDone && !accumulator.full && timeoutStreak < MAX_TIMEOUT_STREAK) {
                    currentCoroutineContext().ensureActive()
                    var progressed = false
                    if (!inputDone) {
                        val inputIndex = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inputIndex >= 0) {
                            val input = decoder.getInputBuffer(inputIndex)
                            if (input == null) {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                input.clear()
                                val sampleSize = extractor.readSampleData(input, 0)
                                if (sampleSize < 0) {
                                    decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    decoder.queueInputBuffer(
                                        inputIndex,
                                        0,
                                        sampleSize,
                                        extractor.sampleTime.coerceAtLeast(0L),
                                        0,
                                    )
                                    extractor.advance()
                                }
                            }
                            progressed = true
                        }
                    }

                    when (val outputIndex = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            accumulator.updateFormat(decoder.outputFormat)
                            progressed = true
                        }
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        else -> if (outputIndex >= 0) {
                            val output = decoder.getOutputBuffer(outputIndex)
                            try {
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    accumulator.accept(checkNotNull(output), info)
                                }
                                outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            } finally {
                                decoder.releaseOutputBuffer(outputIndex, false)
                            }
                            if (++decodedBuffers % 8 == 0) yield()
                            progressed = true
                        }
                    }
                    timeoutStreak = if (progressed) 0 else timeoutStreak + 1
                }
                return outputDone
            }
        } finally {
            decoder?.let { codec ->
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
            extractor.release()
        }
    }

    private fun setDataSource(extractor: MediaExtractor, source: AudioFeatureSource) {
        when {
            !source.contentUri.isNullOrBlank() -> extractor.setDataSource(
                context,
                Uri.parse(source.contentUri),
                emptyMap(),
            )
            !source.localPath.isNullOrBlank() -> extractor.setDataSource(source.localPath)
            else -> error("No readable source")
        }
    }

    private fun representativeStarts(durationUs: Long): List<Long> {
        if (durationUs <= 0L || durationUs <= SHORT_TRACK_US) return listOf(0L)
        val latestStart = (durationUs - SEGMENT_US).coerceAtLeast(0L)
        val starts = listOf(
            INTRO_SKIP_US.coerceAtMost(latestStart),
            (durationUs / 2L - SEGMENT_US / 2L).coerceIn(0L, latestStart),
            (durationUs - SEGMENT_US - OUTRO_MARGIN_US).coerceIn(0L, latestStart),
        )
        return starts.distinct().take(MAX_SEGMENTS)
    }

    /**
     * Stable mean for general descriptors. Tempo is confidence-weighted so a segment where no
     * reliable pulse was measurable does not drag a valid BPM toward 60 BPM.
     */
    private fun combineSegments(vectors: List<DoubleArray?>): DoubleArray? {
        val compatible = vectors.filterNotNull().filter(AudioFeatureSchema::isCompatible)
        if (compatible.isEmpty()) return null
        val result = DoubleArray(AudioFeatureSchema.names.size)
        for (index in 0 until AudioFeatureSchema.TEMPO_BPM) {
            result[index] = compatible.map { it[index] }.average().coerceIn(0.0, 1.0)
        }
        val tempoWeight = compatible.sumOf { it[AudioFeatureSchema.TEMPO_CONFIDENCE] }
        result[AudioFeatureSchema.TEMPO_BPM] = if (tempoWeight > 1e-8) {
            compatible.sumOf {
                it[AudioFeatureSchema.TEMPO_BPM] * it[AudioFeatureSchema.TEMPO_CONFIDENCE]
            } / tempoWeight
        } else 0.0
        result[AudioFeatureSchema.TEMPO_CONFIDENCE] = compatible
            .map { it[AudioFeatureSchema.TEMPO_CONFIDENCE] }
            .average()
            .coerceIn(0.0, 1.0)
        result[AudioFeatureSchema.ONSET_STRENGTH] =
            compatible.map { it[AudioFeatureSchema.ONSET_STRENGTH] }.average().coerceIn(0.0, 1.0)
        // Keep original segment positions even when one region cannot be decoded.
        // Missing regions borrow the nearest available measurement, not a mislabeled slice.
        val energy = vectors.map { it?.takeIf(AudioFeatureSchema::isCompatible)?.get(AudioFeatureSchema.INTRO_ENERGY) }
        val first = energy.firstOrNull() ?: energy.firstNotNullOfOrNull { it } ?: return null
        val last = energy.lastOrNull() ?: energy.lastOrNull { it != null } ?: first
        result[AudioFeatureSchema.INTRO_ENERGY] = first
        result[AudioFeatureSchema.MIDDLE_ENERGY] = energy.getOrNull(1) ?: first
        result[AudioFeatureSchema.OUTRO_ENERGY] = last
        // Key is categorical; averaging roots (or major/minor flags) would produce a false key.
        // Vote across independently analyzed regions and reduce confidence for disagreement.
        val keyVotes = compatible.filter { it[AudioFeatureSchema.KEY_CONFIDENCE] >= 0.08 }
            .groupBy {
                val root = (it[AudioFeatureSchema.KEY_ROOT] * 11.0).roundToInt().coerceIn(0, 11)
                root to (it[AudioFeatureSchema.KEY_MAJOR] >= 0.5)
            }
        val winner = keyVotes.maxByOrNull { (_, votes) ->
            votes.sumOf { it[AudioFeatureSchema.KEY_CONFIDENCE] }
        }
        if (winner != null) {
            result[AudioFeatureSchema.KEY_ROOT] = winner.key.first / 11.0
            result[AudioFeatureSchema.KEY_MAJOR] = if (winner.key.second) 1.0 else 0.0
            result[AudioFeatureSchema.KEY_CONFIDENCE] =
                (winner.value.sumOf { it[AudioFeatureSchema.KEY_CONFIDENCE] } / compatible.size).coerceIn(0.0, 1.0)
        }
        return result.takeIf(AudioFeatureSchema::isCompatible)
    }

    private data class AudioProbe(
        val trackIndex: Int,
        val mime: String,
        val sampleRate: Int,
        val channelCount: Int,
        val durationUs: Long,
    )

    private class PcmAccumulator(
        sampleRate: Int,
        channelCount: Int,
        private val analysisSeconds: Long,
    ) : PcmConsumer {
        private var sampleRate = sampleRate.coerceAtLeast(1)
        private var channelCount = channelCount.coerceAtLeast(1)
        private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        private var downsampleFactor = (this.sampleRate / TARGET_ANALYSIS_SAMPLE_RATE).coerceAtLeast(1)
        private var analysis = PcmAudioAnalysis(this.sampleRate / downsampleFactor)
        private var samplesInDownsample = 0
        private var downsampleSum = 0.0
        private var decodedFrames = 0L
        private var channelSum = 0.0
        private var channelsRead = 0
        val sampleCount: Long get() = analysis.sampleCount
        override val full: Boolean get() = decodedFrames >= sampleRate.toLong() * analysisSeconds

        override fun updateFormat(format: MediaFormat) {
            val newSampleRate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE)?.coerceAtLeast(1) ?: sampleRate
            channelCount = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT)?.coerceAtLeast(1) ?: channelCount
            pcmEncoding = format.intOrNull(MediaFormat.KEY_PCM_ENCODING) ?: AudioFormat.ENCODING_PCM_16BIT
            require(pcmEncoding in setOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_8BIT, AudioFormat.ENCODING_PCM_FLOAT)) {
                "Unsupported PCM encoding"
            }
            if (sampleCount == 0L && newSampleRate != sampleRate) {
                sampleRate = newSampleRate
                downsampleFactor = (sampleRate / TARGET_ANALYSIS_SAMPLE_RATE).coerceAtLeast(1)
                analysis = PcmAudioAnalysis(sampleRate / downsampleFactor)
            }
        }

        override suspend fun accept(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
            val data = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            data.position(info.offset)
            data.limit(info.offset + info.size)
            val bytes = when (pcmEncoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> Float.SIZE_BYTES
                AudioFormat.ENCODING_PCM_8BIT -> 1
                else -> Short.SIZE_BYTES
            }
            while (data.remaining() >= bytes && !full) {
                val sample = when (pcmEncoding) {
                    AudioFormat.ENCODING_PCM_FLOAT -> data.float.toDouble()
                    AudioFormat.ENCODING_PCM_8BIT -> ((data.get().toInt() and 0xff) - 128) / 128.0
                    else -> data.short / 32768.0
                }
                require(sample.isFinite())
                channelSum += sample.coerceIn(-1.0, 1.0)
                channelsRead++
                if (channelsRead == channelCount) {
                    downsampleSum += channelSum / channelCount
                    samplesInDownsample++
                    decodedFrames++
                    if (samplesInDownsample == downsampleFactor) {
                        analysis.accept(downsampleSum / downsampleFactor)
                        downsampleSum = 0.0
                        samplesInDownsample = 0
                    }
                    channelsRead = 0
                    channelSum = 0.0
                }
            }
        }

        fun vector(): DoubleArray? = analysis.finish()
    }

    private companion object {
        const val SEGMENT_SECONDS = 10L
        const val SEGMENT_US = SEGMENT_SECONDS * 1_000_000L
        const val MAX_SEGMENTS = 3
        const val INTRO_SKIP_US = 3_000_000L
        const val OUTRO_MARGIN_US = 3_000_000L
        const val SHORT_TRACK_US = 24_000_000L
        const val DEFAULT_SAMPLE_RATE = 44_100
        const val BUFFER_BYTES = 65_536
        const val TARGET_ANALYSIS_SAMPLE_RATE = 11_025
        const val MAX_ANALYSIS_WALL_MS = 25_000L
        const val CODEC_TIMEOUT_US = 10_000L
        const val MAX_TIMEOUT_STREAK = 50
    }
}

internal class IncompleteAcousticDecode : java.io.IOException("Decoder did not establish full-track coverage")

private fun MediaFormat.intOrNull(key: String): Int? =
    if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

private fun MediaFormat.longOrNull(key: String): Long? =
    if (containsKey(key)) runCatching { getLong(key) }.getOrNull() else null
