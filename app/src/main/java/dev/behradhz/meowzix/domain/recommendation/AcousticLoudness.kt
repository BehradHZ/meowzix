package dev.behradhz.meowzix.domain.recommendation

import kotlin.math.*

/** BS.1770 K weighting and energy gates for mono/stereo. Tech 3342 uses independent short-term gating. */
internal class AcousticLoudness(rate: Int, channels: Int) {
    private val k = Array(channels) { arrayOf(shelf(rate), highPass(rate)) }
    private val step = rate / 10
    private val blocks = DoubleArray(30)
    private val long = LoudnessHistogram()
    private val short = LoudnessHistogram()
    private var sampleCount = 0
    private var total = 0.0
    private var blockCount = 0L
    private val zero = DoubleArray(channels)

    fun accept(frame: DoubleArray, includeIntegrated: Boolean = true) {
        for (i in frame.indices) {
            val weighted = k[i][1].apply(k[i][0].apply(frame[i]))
            total += weighted * weighted
        }
        if (++sampleCount == step) {
            blocks[(blockCount++ % blocks.size).toInt()] = total / step
            if (includeIntegrated && blockCount >= 4) long.add(average(4))
            if (blockCount >= 30) short.add(average(30))
            sampleCount = 0
            total = 0.0
        }
    }

    private fun average(count: Int): Double {
        var sum = 0.0
        for (i in 1..count) sum += blocks[((blockCount - i) % blocks.size).toInt()]
        return sum / count
    }

    fun integrated(): Double? = long.gatedPower(10)?.let(::toLoudness)

    fun range(): Double? {
        // Short-term positions have 1.5 s of look-ahead; include the file-end zero extension.
        if (blockCount < 15) return null
        repeat(step * 15) { accept(zero, false) }
        return short.range()
    }

    private class LoudnessHistogram {
        private val count = LongArray(14001) // -70 through +70 LUFS at 0.01 LU
        private val powers = DoubleArray(count.size)

        fun add(power: Double) {
            val level = toLoudness(power)
            if (level < -70) return
            val bin = bin(level)
            count[bin]++
            powers[bin] += power
        }

        private fun bin(level: Double) = ((level + 70) * 100).roundToInt().coerceIn(count.indices)

        private fun gate(relative: Int): Int? {
            val n = count.sum()
            if (n == 0L) return null
            return bin(max(-70.0, toLoudness(powers.sum() / n) - relative))
        }

        fun gatedPower(relative: Int): Double? {
            val start = gate(relative) ?: return null
            var n = 0L
            var sum = 0.0
            for (i in start..count.lastIndex) { n += count[i]; sum += powers[i] }
            return if (n > 0) sum / n else null
        }

        fun range(): Double? {
            val start = gate(20) ?: return null
            var n = 0L
            for (i in start..count.lastIndex) n += count[i]
            if (n < 2) return null
            val low = (.10 * (n - 1)).roundToLong()
            val high = (.95 * (n - 1)).roundToLong()
            var cumulative = 0L
            var lowBin: Int? = null
            for (i in start..count.lastIndex) {
                cumulative += count[i]
                if (lowBin == null && cumulative > low) lowBin = i
                if (cumulative > high) return (i - checkNotNull(lowBin)) / 100.0
            }
            return null
        }
    }

    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        private var s1 = 0.0
        private var s2 = 0.0
        fun apply(x: Double): Double {
            val y = x * b0 + s1
            s1 = x * b1 - a1 * y + s2
            s2 = x * b2 - a2 * y
            return y
        }
    }

    private companion object {
        fun toLoudness(power: Double) = -0.691 + 10 * log10(power)

        fun shelf(rate: Int): Biquad {
            val k = tan(PI * 1681.974450955533 / rate)
            val q = 0.7071752369554196
            val vh = 10.0.pow(3.999843853973347 / 20)
            val vb = vh.pow(0.4996667741545416)
            val a0 = 1 + k / q + k * k
            return Biquad((vh + vb * k / q + k * k) / a0, 2 * (k * k - vh) / a0,
                (vh - vb * k / q + k * k) / a0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
        }

        fun highPass(rate: Int): Biquad {
            val k = tan(PI * 38.13547087602444 / rate)
            val q = 0.5003270373238773
            val a0 = 1 + k / q + k * k
            return Biquad(1.0, -2.0, 1.0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
        }
    }
}
