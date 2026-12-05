package dev.behradhz.meowzix.domain.recommendation

import kotlin.math.*

/** Version 6 is an independent research contract. Version 5 ranker inputs retain their original meaning. */
object FullTrackAcousticSchema {
    const val VERSION = 6
    const val EXTRACTOR = "android-pcm-summary"
    const val REVISION = "6-streaming-1"
    const val FORMAT = "ACOUSTIC_JSON"
    const val RATE = 22_050
    const val FFT = 2048
    const val HOP = 512
    const val SEGMENTS = 12
    const val BOUNDARY_SECONDS = 15
}

data class AcousticStatistic(val mean: Double?, val standardDeviation: Double?, val count: Long)
data class AcousticSection(
    val meanSquare: Double?, val centroidHz: Double?, val flux: Double?, val silenceRatio: Double?,
    val frameSupport: Double,
)
data class TempoCandidate(val bpm: Double, val periodicity: Double)
enum class AcousticVector { MFCC, CHROMA, CONTRAST }

data class FullTrackAcoustics(
    val durationMs: Long,
    val monoSamples: Long,
    val meanSquare: Double,
    val samplePeak: Double,
    val rms: Double,
    val rmsDbfs: Double?,
    val crestDb: Double?,
    val silenceRatio: Double?,
    val frameDynamicSpreadDb: Double?,
    val integratedLufs: Double?,
    val loudnessRangeLu: Double?,
    val spectral: Map<String, AcousticStatistic>,
    val onsetRate: Double?,
    val tempo: List<TempoCandidate>,
    val vectors: Map<AcousticVector, List<Double>?>,
    val segments: List<AcousticSection>,
    val beginning: AcousticSection,
    val ending: AcousticSection,
    val boundaryMs: Long,
)

/** Only complete unpadded left-aligned frames are transformed. Memory is independent of track length. */
internal class FullTrackPcm(private val enabledVectors: Set<AcousticVector> = emptySet()) {
    private val n = FullTrackAcousticSchema.FFT
    private val hop = FullTrackAcousticSchema.HOP
    private val rate = FullTrackAcousticSchema.RATE
    private val window = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / n) }
    private val ring = DoubleArray(n)
    private val real = DoubleArray(n)
    private val imag = DoubleArray(n)
    private val power = DoubleArray(n / 2 + 1)
    private val previousMagnitude = DoubleArray(power.size)
    private val stats = linkedMapOf(
        "centroid_hz" to Stats(), "bandwidth_hz" to Stats(), "rolloff85_hz" to Stats(),
        "flatness" to Stats(), "flux" to Stats(), "zero_crossing_rate" to Stats(),
    )
    private val timeline = Timeline()
    private val frameLevels = LongArray(1441) // 0.1 dB bins from -120 to +24 dBFS
    private val rhythm = PulsePeriodicity()
    private val timbre = if (enabledVectors.isEmpty()) null else AcousticTimbre(enabledVectors)
    private var samples = 0L
    private var frames = 0L
    private var energy = 0.0
    private var energyError = 0.0
    private var peak = 0.0
    private var silent = 0L

    fun accept(sample: Double) {
        require(sample.isFinite() && abs(sample) <= 16.0) { "Invalid decoded PCM sample" }
        val corrected = sample * sample - energyError
        val sum = energy + corrected
        energyError = (sum - energy) - corrected
        energy = sum
        peak = max(peak, abs(sample))
        ring[(samples % n).toInt()] = sample
        samples++
        if (samples >= n && (samples - n) % hop == 0L) frame()
    }

    private fun frame() {
        val oldest = (samples % n).toInt()
        var square = 0.0
        var crossings = 0
        var last = ring[oldest]
        for (i in 0 until n) {
            val value = ring[(oldest + i) % n]
            square += value * value
            if ((value < 0) != (last < 0)) crossings++
            last = value
            real[i] = value * window[i]
            imag[i] = 0.0
        }
        square /= n
        val db = 10 * log10(max(square, 1e-12))
        frameLevels[((db + 120) * 10).roundToInt().coerceIn(frameLevels.indices)]++
        val quiet = db < -50
        if (quiet) silent++
        stats.getValue("zero_crossing_rate").add(crossings.toDouble() / (n - 1))

        if (square == 0.0) {
            previousMagnitude.fill(0.0)
            val flux = if (frames == 0L) null else 0.0
            flux?.let { stats.getValue("flux").add(it); rhythm.accept(it) }
            timeline.add(frames++, square, null, flux, 1.0)
            return
        }
        Radix2Fft.transform(real, imag)
        var total = 0.0
        var firstMoment = 0.0
        var secondMoment = 0.0
        var positiveFlux = 0.0
        var logPower = 0.0
        for (i in power.indices) {
            val p = real[i] * real[i] + imag[i] * imag[i]
            power[i] = p
            total += p
            firstMoment += i * p
            secondMoment += i.toDouble() * i * p
            logPower += ln(max(p, 1e-12))
            val magnitude = ln1p(4 * sqrt(p) / n)
            positiveFlux += max(0.0, magnitude - previousMagnitude[i])
            previousMagnitude[i] = magnitude
        }
        val flux = if (frames == 0L) null else positiveFlux / power.size
        flux?.let { stats.getValue("flux").add(it); rhythm.accept(it) }
        val centroid = if (total > 1e-12) {
            val binWidth = rate.toDouble() / n
            val meanBin = firstMoment / total
            val centroidHz = meanBin * binWidth
            var bin = 0
            var cumulative = power[0]
            while (cumulative < 0.85 * total && bin < power.lastIndex) cumulative += power[++bin]
            stats.getValue("centroid_hz").add(centroidHz)
            stats.getValue("bandwidth_hz").add(binWidth * sqrt(max(0.0, secondMoment / total - meanBin * meanBin)))
            stats.getValue("rolloff85_hz").add(bin * binWidth)
            stats.getValue("flatness").add(exp(logPower / power.size) / power.sumOf { max(it, 1e-12) } * power.size)
            timbre?.accept(power)
            centroidHz
        } else null
        timeline.add(frames++, square, centroid, flux, if (quiet) 1.0 else 0.0)
    }

    fun finish(durationMs: Long, integratedLufs: Double?, lra: Double?): FullTrackAcoustics {
        require(samples > 0 && durationMs > 0)
        val ms = energy / samples
        val rms = sqrt(ms)
        val boundaryMs = min(durationMs / 2, FullTrackAcousticSchema.BOUNDARY_SECONDS * 1000L)
        val candidates = rhythm.candidates()
        return FullTrackAcoustics(
            durationMs, samples, ms, peak, rms, if (rms > 0) 20 * log10(rms) else null,
            if (rms > 0) 20 * log10(peak / rms) else null,
            if (frames > 0) silent.toDouble() / frames else null,
            if (frames > 0) percentile(.95) - percentile(.10) else null,
            integratedLufs, lra, stats.mapValues { it.value.snapshot() },
            if (frames > 1) rhythm.onsets / (samples.toDouble() / rate) else null,
            candidates, AcousticVector.entries.associateWith { timbre?.value(it) },
            timeline.segments(samples, frames), timeline.boundary(frames, samples, boundaryMs, true),
            timeline.boundary(frames, samples, boundaryMs, false), boundaryMs,
        )
    }

    private fun percentile(q: Double): Double {
        val target = (q * (frames - 1)).roundToLong()
        var count = 0L
        for (i in frameLevels.indices) {
            count += frameLevels[i]
            if (count > target) return i / 10.0 - 120
        }
        error("Frame histogram contains fewer observations than expected")
    }

    private class Stats {
        var count = 0L
        var mean = 0.0
        var m2 = 0.0
        fun add(value: Double) {
            count++
            val delta = value - mean
            mean += delta / count
            m2 += delta * (value - mean)
        }
        fun snapshot() = AcousticStatistic(mean.takeIf { count != 0L },
            if (count > 0) sqrt(max(0.0, m2 / count)) else null, count)
    }

    private class Slice {
        var count = 0.0
        var square = 0.0
        var centroid = 0.0
        var centroidCount = 0.0
        var flux = 0.0
        var fluxCount = 0.0
        var silence = 0.0
        fun clear() { count = 0.0; square = 0.0; centroid = 0.0; centroidCount = 0.0; flux = 0.0; fluxCount = 0.0; silence = 0.0 }
        fun add(squareValue: Double, centroidValue: Double?, fluxValue: Double?, quiet: Double) {
            count++
            square += squareValue
            silence += quiet
            if (centroidValue != null) { centroidCount++; centroid += centroidValue }
            if (fluxValue != null) { fluxCount++; flux += fluxValue }
        }
        fun merge(other: Slice, fraction: Double) {
            count += fraction * other.count
            square += fraction * other.square
            centroid += fraction * other.centroid
            centroidCount += fraction * other.centroidCount
            flux += fraction * other.flux
            fluxCount += fraction * other.fluxCount
            silence += fraction * other.silence
        }
        fun snapshot() = AcousticSection(
            if (count > 0) square / count else null, if (centroidCount > 0) centroid / centroidCount else null,
            if (fluxCount > 0) flux / fluxCount else null, if (count > 0) silence / count else null, count,
        )
    }

    /** Coarsen adjacent timeline bins as needed, then apportion only bins straddling a segment boundary. */
    private class Timeline {
        private val bins = Array(2048) { Slice() }
        private val first = Array(650) { Slice() }
        private val last = Array(650) { Slice() }
        private var width = 1L
        fun add(index: Long, square: Double, centroid: Double?, flux: Double?, quiet: Double) {
            if (index / width == bins.size.toLong()) {
                for (i in 0 until bins.size / 2) {
                    if (i != 0) {
                        bins[i].clear()
                        bins[i].merge(bins[i * 2], 1.0)
                    }
                    bins[i].merge(bins[i * 2 + 1], 1.0)
                }
                for (i in bins.size / 2 until bins.size) bins[i].clear()
                width *= 2
            }
            bins[(index / width).toInt()].add(square, centroid, flux, quiet)
            if (index < first.size) first[index.toInt()].add(square, centroid, flux, quiet)
            last[(index % last.size).toInt()].apply { clear(); add(square, centroid, flux, quiet) }
        }

        fun segments(samples: Long, frames: Long): List<AcousticSection> {
            val count = FullTrackAcousticSchema.SEGMENTS
            return List(count) { segment ->
                val from = frameCut(samples * segment.toDouble() / count, frames)
                val to = frameCut(samples * (segment + 1.0) / count, frames)
                val slice = Slice()
                if (to > from) for (bin in (from / width)..((to - 1) / width)) {
                    val low = bin * width
                    val high = min(low + width, frames)
                    val overlap = min(high, to) - max(low, from)
                    slice.merge(bins[bin.toInt()], overlap.toDouble() / (high - low))
                }
                slice.snapshot()
            }
        }

        fun boundary(frames: Long, samples: Long, ms: Long, beginning: Boolean): AcousticSection {
            val length = ms * FullTrackAcousticSchema.RATE / 1000.0
            val cut = frameCut(if (beginning) length else samples - length, frames)
            val summary = Slice()
            if (beginning) for (i in 0 until cut) summary.merge(first[i.toInt()], 1.0)
            else for (i in cut until frames) summary.merge(last[(i % last.size).toInt()], 1.0)
            return summary.snapshot()
        }

        private fun frameCut(sample: Double, frames: Long) =
            ceil((sample - FullTrackAcousticSchema.FFT / 2) / FullTrackAcousticSchema.HOP).toLong().coerceIn(0, frames)
    }
}

internal class PulsePeriodicity {
    private val fps = FullTrackAcousticSchema.RATE.toDouble() / FullTrackAcousticSchema.HOP
    private val minLag = floor(fps * 60 / 210).toInt()
    private val maxLag = ceil(fps * 60 / 45).toInt()
    private val history = DoubleArray(maxLag + 3)
    private val xy = DoubleArray(history.size)
    private val xx = DoubleArray(history.size)
    private val yy = DoubleArray(history.size)
    private var mean = 0.0
    private var deviation = 0.0
    private var count = 0L
    private var lastOnset = -10L
    private var prior = 0.0
    private var rising = false
    var onsets = 0L
        private set

    fun accept(flux: Double) {
        val centered = flux - mean
        if (rising && prior > centered && prior > max(1e-5, 2.5 * deviation) && count - lastOnset >= 4) {
            onsets++
            lastOnset = count
        }
        rising = centered > prior
        prior = centered
        mean += centered / fps
        deviation += (abs(centered) - deviation) / fps
        for (lag in (minLag - 1)..min(count, (maxLag + 1).toLong()).toInt()) {
            val previous = history[((count - lag) % history.size).toInt()]
            xy[lag] += centered * previous
            xx[lag] += centered * centered
            yy[lag] += previous * previous
        }
        history[(count % history.size).toInt()] = centered
        count++
    }

    fun candidates(): List<TempoCandidate> {
        if (count < fps * 5 || onsets < 3) return emptyList()
        val scores = DoubleArray(history.size) { lag ->
            val norm = sqrt(xx[lag] * yy[lag])
            if (norm > 1e-12) (xy[lag] / norm).coerceIn(-1.0, 1.0) else 0.0
        }
        return (minLag..maxLag).mapNotNull { lag ->
            val (left, center, right) = Triple(scores[lag - 1], scores[lag], scores[lag + 1])
            if (center < .12 || center <= left || center < right) return@mapNotNull null
            val shift = .5 * (left - right) / (left - 2 * center + right)
            val bpm = 60 * fps / (lag + shift)
            if (bpm in 45.0..210.0) TempoCandidate(bpm, center) else null
        }.sortedByDescending { it.periodicity }.take(5)
    }
}
