package dev.behradhz.meowzix.domain.recommendation

import java.util.Arrays
import kotlin.math.*

/** Independent switches support marginal measurements with exactly the same FFT and PCM input. */
internal class AcousticTimbre(private val enabled: Set<AcousticVector>) {
    private val bins = FullTrackAcousticSchema.FFT / 2 + 1
    private val rate = FullTrackAcousticSchema.RATE
    private val scale = rate.toDouble() / FullTrackAcousticSchema.FFT
    private val melEdges = DoubleArray(42) { 700 * expm1(it * ln1p(rate / 1400.0) / 41) }
    private val mel = DoubleArray(40)
    private val triangle = Array(mel.size) { band ->
        DoubleArray(bins) { bin ->
            val hz = bin * scale
            max(0.0, min((hz - melEdges[band]) / (melEdges[band + 1] - melEdges[band]),
                (melEdges[band + 2] - hz) / (melEdges[band + 2] - melEdges[band + 1])))
        }
    }
    private val dct = Array(13) { order -> DoubleArray(40) { band ->
        sqrt(if (order == 0) 1.0 / 40 else 2.0 / 40) * cos(PI * (band + .5) * order / 40)
    } }
    private val note = IntArray(bins) { i ->
        val hz = i * scale
        if (hz in 55.0..5000.0) (69 + 12 * log2(hz / 440)).roundToInt().mod(12) else -1
    }
    private val bandEdges = intArrayOf(0, 200, 400, 800, 1600, 3200, 6400, rate / 2 + 1)
        .map { ceil(it / scale).toInt().coerceAtMost(bins) }
    private val bandScratch = DoubleArray(bins)
    private val chromaFrame = DoubleArray(12)
    private val mfcc = DoubleArray(13)
    private val chroma = DoubleArray(12)
    private val contrast = DoubleArray(7)
    private var frameCount = 0L
    private var chromaCount = 0L

    fun accept(power: DoubleArray) {
        frameCount++
        if (AcousticVector.MFCC in enabled) {
            for (band in mel.indices) {
                val low = ceil(melEdges[band] / scale).toInt().coerceAtLeast(0)
                val high = floor(melEdges[band + 2] / scale).toInt().coerceAtMost(power.lastIndex)
                var sum = 0.0
                for (i in low..high) sum += power[i] * triangle[band][i]
                mel[band] = ln(max(1e-12, sum))
            }
            for (order in mfcc.indices) for (band in mel.indices) mfcc[order] += dct[order][band] * mel[band]
        }
        if (AcousticVector.CHROMA in enabled) {
            chromaFrame.fill(0.0)
            for (i in power.indices) if (note[i] >= 0) chromaFrame[note[i]] += power[i]
            val total = chromaFrame.sum()
            if (total > 1e-12) {
                chromaCount++
                for (i in chroma.indices) chroma[i] += chromaFrame[i] / total
            }
        }
        if (AcousticVector.CONTRAST in enabled) {
            power.copyInto(bandScratch)
            for (band in contrast.indices) {
                val low = bandEdges[band]
                val end = bandEdges[band + 1]
                Arrays.sort(bandScratch, low, end)
                val p90 = max(1e-12, percentile(low, end, .90))
                val p10 = max(1e-12, percentile(low, end, .10))
                contrast[band] += 10 * log10(p90 / p10)
            }
        }
    }

    private fun percentile(low: Int, end: Int, q: Double): Double {
        val at = low + (end - low - 1) * q
        val i = at.toInt()
        return bandScratch[i] + (bandScratch[min(i + 1, end - 1)] - bandScratch[i]) * (at - i)
    }

    fun value(vector: AcousticVector): List<Double>? {
        if (vector !in enabled || frameCount == 0L) return null
        return when (vector) {
            AcousticVector.MFCC -> mfcc.map { it / frameCount }
            AcousticVector.CHROMA -> if (chromaCount > 0) chroma.map { it / chromaCount } else null
            AcousticVector.CONTRAST -> contrast.map { it / frameCount }
        }
    }
}
