package dev.behradhz.meowzix.domain.recommendation

import kotlin.math.*

/** Original PCM feeds the channel-preserving meter; a streaming FIR supplies the mono FFT path. */
internal class AcousticPcmInput(sampleRate: Int, private val channels: Int, vectors: Set<AcousticVector> = emptySet()) {
    private val rate = sampleRate
    private val dsp = FullTrackPcm(vectors)
    private val resampler = AcousticResampler(rate, dsp::accept)
    private val loudness = if (channels in 1..2 && rate in 8000..192000 && rate % 10 == 0) AcousticLoudness(rate, channels) else null
    var nativeFrames = 0L
        private set

    fun accept(frame: DoubleArray) {
        require(frame.size == channels && frame.all { it.isFinite() && abs(it) <= 16.0 })
        loudness?.accept(frame)
        resampler.accept(frame.sum() / channels)
        nativeFrames++
    }

    fun finish(): FullTrackAcoustics {
        resampler.finish()
        val integrated = loudness?.integrated()
        val range = loudness?.range()
        return dsp.finish((nativeFrames * 1000 / rate).coerceAtLeast(1), integrated, range)
    }
}

/** 64-tap Blackman-windowed low-pass, normalized 256-phase bank. Output length follows actual decoded frames. */
internal class AcousticResampler(private val sourceRate: Int, private val output: (Double) -> Unit) {
    private val target = FullTrackAcousticSchema.RATE
    private val radius = 32
    private val taps = 2 * radius
    private val ring = DoubleArray(taps)
    private val filters = if (sourceRate == target) emptyArray() else Array(256) { phase ->
        val fraction = phase / 256.0
        val cutoff = .90 * min(1.0, target.toDouble() / sourceRate)
        val weights = DoubleArray(taps) { tap ->
            val t = tap - radius + 1 - fraction
            val v = if (t == 0.0) cutoff else sin(PI * cutoff * t) / (PI * t)
            if (abs(t) >= radius) 0.0 else v * (.42 + .5 * cos(PI * t / radius) + .08 * cos(2 * PI * t / radius))
        }
        val sum = weights.sum()
        for (i in weights.indices) weights[i] /= sum
        weights
    }
    private var written = 0L
    private var emitted = 0L

    fun accept(sample: Double) {
        if (filters.isEmpty()) {
            output(sample)
            return
        }
        ring[(written % taps).toInt()] = sample
        written++
        emit(tail = false)
    }

    fun finish() { if (filters.isNotEmpty()) emit(tail = true) }

    private fun emit(tail: Boolean) {
        val limit = (written * target + sourceRate - 1) / sourceRate
        while (emitted < limit) {
            val position = emitted * sourceRate
            val base = position / target
            if (!tail && base + radius >= written) break
            val weights = filters[((position % target) * 256 / target).toInt()]
            var sample = 0.0
            for (i in weights.indices) {
                val index = base + i - radius + 1
                if (index in 0 until written) sample += ring[(index % taps).toInt()] * weights[i]
            }
            output(sample)
            emitted++
        }
    }
}
