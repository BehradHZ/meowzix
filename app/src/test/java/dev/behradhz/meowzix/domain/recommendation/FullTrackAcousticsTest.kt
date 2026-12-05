package dev.behradhz.meowzix.domain.recommendation

import kotlin.math.*
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class FullTrackAcousticsTest {
    private val rate = FullTrackAcousticSchema.RATE

    @Test fun sineHasReferenceEnergyAndSpectralShape() {
        val pcm = FullTrackPcm(AcousticVector.entries.toSet())
        repeat(rate * 3) { pcm.accept(.25 * sin(2 * PI * 440 * it / rate)) }
        val a = pcm.finish(3000, null, null)
        assertEquals(.03125, a.meanSquare, 1e-8)
        assertEquals(.25 / sqrt(2.0), a.rms, 1e-7)
        assertEquals(.25, a.samplePeak, 1e-6)
        assertEquals(3.0103, a.crestDb!!, 1e-4)
        assertEquals(440.0, a.spectral.getValue("centroid_hz").mean!!, .2)
        assertEquals(rate / 2048.0 / sqrt(3.0), a.spectral.getValue("bandwidth_hz").mean!!, .2)
        assertEquals(441.43, a.spectral.getValue("rolloff85_hz").mean!!, 11.0)
        assertEquals(0.0, a.silenceRatio!!, 0.0)
        assertEquals(9, a.vectors.getValue(AcousticVector.CHROMA)!!.withIndex().maxBy { it.value }.index)
        assertEquals(13, a.vectors.getValue(AcousticVector.MFCC)!!.size)
        assertEquals(7, a.vectors.getValue(AcousticVector.CONTRAST)!!.size)
    }

    @Test fun silenceAndSubFrameAudioKeepMissingDescriptorsExplicit() {
        val pcm = FullTrackPcm()
        repeat(rate) { pcm.accept(0.0) }
        val a = pcm.finish(1000, null, null)
        assertEquals(1.0, a.silenceRatio!!, 0.0)
        assertNull(a.spectral.getValue("centroid_hz").mean)
        assertNull(a.crestDb)
        assertTrue(a.tempo.isEmpty())
        val impulse = FullTrackPcm()
        impulse.accept(.8)
        val short = impulse.finish(1, null, null)
        assertEquals(.8, short.samplePeak, 1e-12)
        assertNull(short.silenceRatio)
        assertTrue(short.segments.all { it.meanSquare == null })
    }

    @Test fun sectionSummariesUseActualDurationAndOrderedFrameCenters() {
        val pcm = FullTrackPcm()
        repeat(rate * 12) { index ->
            val t = index.toDouble() / rate
            val scale = when { t < 4 -> .1; t < 8 -> .35; else -> .7 }
            pcm.accept(scale * sin(2 * PI * 440 * t))
        }
        val a = pcm.finish(12_000, null, null)
        assertEquals(6000L, a.boundaryMs)
        assertEquals(.005, a.segments.first().meanSquare!!, .0001)
        assertEquals(.245, a.segments.last().meanSquare!!, .0002)
        assertTrue(a.beginning.meanSquare!! < a.ending.meanSquare!!)
        assertTrue(a.frameDynamicSpreadDb!! > 16)
        assertEquals(a.spectral.getValue("zero_crossing_rate").count.toDouble(), a.segments.sumOf { it.frameSupport }, 0.01)
    }

    @Test fun loudnessPreservesStereoAndLraMatchesTwoLevelReference() {
        val meter = AcousticLoudness(48_000, 2)
        val samples = DoubleArray(2)
        repeat(40 * 48_000) {
            samples[0] = (if (it < 20 * 48_000) .1 else .0316227766017) * sin(2 * PI * it / 48)
            samples[1] = -samples[0]
            meter.accept(samples)
        }
        assertEquals(-22.60, meter.integrated()!!, .15)
        assertEquals(10.0, meter.range()!!, .12)
    }

    @Test fun pulseTrainKeepsBothHarmonicCandidates() {
        val pulse = PulsePeriodicity()
        val fps = rate / 512.0
        repeat((fps * 20).toInt()) { i ->
            pulse.accept(if (abs((i / fps * 2) - (i / fps * 2).roundToInt()) < .03) .08 else .0)
        }
        val bpm = pulse.candidates().map { it.bpm }
        assertTrue(bpm.toString(), bpm.any { abs(it - 120) < 3 })
        assertTrue(bpm.toString(), bpm.any { abs(it - 60) < 2 })
    }

    @Test fun resamplingPreservesLowToneAndSuppressesAliasAcrossChunks() {
        fun run(frequency: Double, chunk: Int): List<Double> {
            val result = mutableListOf<Double>()
            val filter = AcousticResampler(48_000) { result += it }
            for (base in 0 until 4800 step chunk) for (i in base until minOf(base + chunk, 4800)) {
                filter.accept(sin(2 * PI * frequency * i / 48_000))
            }
            filter.finish()
            return result
        }
        val low = run(1000.0, 157)
        assertEquals(2205, low.size)
        assertEquals(run(1000.0, 1), low)
        assertEquals(.5, low.subList(64, 2100).map { it * it }.average(), .01)
        assertTrue(run(16_000.0, 113).subList(64, 2100).map { it * it }.average() < 1e-5)
    }

    @Test fun longStreamCoarsensWithoutLosingFrameSupport() {
        val pcm = FullTrackPcm()
        val durationSeconds = 21 * 60
        repeat(durationSeconds * rate) { pcm.accept(0.0) }
        val a = pcm.finish(durationSeconds * 1000L, null, null)
        assertEquals((durationSeconds * rate).toLong(), a.monoSamples)
        assertEquals(1.0, a.silenceRatio!!, 0.0)
        assertEquals(a.spectral.getValue("zero_crossing_rate").count.toDouble(), a.segments.sumOf { it.frameSupport }, 0.01)
        assertTrue(a.ending.frameSupport in 640.0..650.0)
    }

    @Test fun harmonicMixtureAndWhiteNoiseHaveDifferentSpectralSpread() {
        val harmonic = FullTrackPcm()
        val noise = FullTrackPcm()
        val rng = Random(42)
        repeat(rate * 2) {
            harmonic.accept(.2 * (sin(2 * PI * it * 500 / rate) + sin(2 * PI * it * 1000 / rate)))
            noise.accept(rng.nextDouble(-.5, .5))
        }
        assertEquals(750.0, harmonic.finish(2000, null, null).spectral.getValue("centroid_hz").mean!!, 1.0)
        assertEquals(5512.5, noise.finish(2000, null, null).spectral.getValue("centroid_hz").mean!!, 130.0)
    }
}
