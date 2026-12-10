package dev.behradhz.meowzix.data.recommendation

import dev.behradhz.meowzix.data.db.AudioFeatureVectorEntity
import dev.behradhz.meowzix.domain.recommendation.AcousticSection
import dev.behradhz.meowzix.domain.recommendation.AcousticStatistic
import dev.behradhz.meowzix.domain.recommendation.TempoCandidate
import dev.behradhz.meowzix.domain.recommendation.AcousticVector
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcousticSchema
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcoustics
import org.json.JSONArray
import org.json.JSONObject

/** A typed, numeric-only payload in the existing versioned cache. */
internal object FullTrackAcousticRecord {
    private val globalNames = setOf("mean_square_fs2", "sample_peak_fs", "rms_fs", "rms_dbfs", "crest_db",
        "silence_ratio", "dynamic_spread_db", "integrated_lufs", "loudness_range_lu", "onsets_per_second")
    private val spectralNames = setOf("centroid_hz", "bandwidth_hz", "rolloff85_hz", "flatness", "flux", "zero_crossing_rate")
    private val sectionNames = setOf("mean_square_fs2", "centroid_hz", "flux", "silence_ratio", "frame_support")
    private val vectorSizes = mapOf("mfcc" to 13, "chroma" to 12, "contrast" to 7)
    private val payloadNames = setOf("scope", "complete", "duration_ms", "mono_samples", "boundary_ms", "global",
        "spectral", "tempo_candidates", "vectors", "segments", "beginning", "ending")

    fun encode(value: FullTrackAcoustics): ByteArray = JSONObject()
        .put("scope", "full_track").put("complete", true)
        .put("duration_ms", value.durationMs).put("mono_samples", value.monoSamples).put("boundary_ms", value.boundaryMs)
        .put("global", JSONObject()
            .number("mean_square_fs2", value.meanSquare).number("sample_peak_fs", value.samplePeak)
            .number("rms_fs", value.rms).number("rms_dbfs", value.rmsDbfs).number("crest_db", value.crestDb)
            .number("silence_ratio", value.silenceRatio).number("dynamic_spread_db", value.frameDynamicSpreadDb)
            .number("integrated_lufs", value.integratedLufs).number("loudness_range_lu", value.loudnessRangeLu)
            .number("onsets_per_second", value.onsetRate))
        .put("spectral", JSONObject().apply { value.spectral.forEach { (key, stats) ->
            put(key, JSONObject().number("mean", stats.mean).number("sd", stats.standardDeviation).put("count", stats.count))
        } })
        .put("tempo_candidates", JSONArray(value.tempo.map { JSONObject().number("bpm", it.bpm).number("periodicity", it.periodicity) }))
        .put("vectors", JSONObject().apply { AcousticVector.entries.forEach { vector ->
            val values = value.vectors[vector]
            put(vector.name.lowercase(), if (values == null) JSONObject.NULL else JSONArray(values))
        } })
        .put("segments", JSONArray(value.segments.map(::section)))
        .put("beginning", section(value.beginning)).put("ending", section(value.ending))
        .toString().toByteArray(Charsets.UTF_8)

    fun payload(row: AudioFeatureVectorEntity): JSONObject? {
        if (row.schemaVersion != FullTrackAcousticSchema.VERSION || row.extractorName != FullTrackAcousticSchema.EXTRACTOR ||
            row.extractorVersion != FullTrackAcousticSchema.REVISION || row.retryAtEpochMs != null ||
            row.vectorFormat != FullTrackAcousticSchema.FORMAT || row.vectorBlob.size !in 1..16_384) return null
        return runCatching {
            val p = JSONObject(row.vectorBlob.toString(Charsets.UTF_8))
            require(p.keys().asSequence().toSet() == payloadNames && p.get("complete") == true && p.getString("scope") == "full_track")
            for (key in listOf("duration_ms", "mono_samples", "boundary_ms")) {
                require(p.get(key).finite() && p.getDouble(key) >= 0)
            }
            require(p.getLong("duration_ms") > 0 && p.getLong("mono_samples") > 0)
            val global = p.getJSONObject("global")
            require(global.numbers(globalNames))
            require(listOf("rms_fs", "sample_peak_fs", "mean_square_fs2").all {
                !global.isNull(it) && global.getDouble(it) >= 0
            })
            val spectral = p.getJSONObject("spectral")
            require(spectral.keys().asSequence().toSet() == spectralNames)
            require(spectralNames.all {
                val statistic = spectral.getJSONObject(it)
                statistic.numbers(setOf("mean", "sd", "count")) && !statistic.isNull("count") && statistic.getLong("count") >= 0
            })
            val tempo = p.getJSONArray("tempo_candidates")
            require(tempo.length() <= 5 && (0 until tempo.length()).all {
                val t = tempo.getJSONObject(it)
                t.numbers(setOf("bpm", "periodicity")) && t.getDouble("bpm") in 45.0..210.0 &&
                    t.getDouble("periodicity") in 0.0..1.0
            })
            val vectors = p.getJSONObject("vectors")
            require(vectors.keys().asSequence().toSet() == vectorSizes.keys)
            require(vectorSizes.all { (key, size) ->
                vectors.isNull(key) || vectors.getJSONArray(key).let { values ->
                    values.length() == size && (0 until size).all { values.get(it).finite() }
                }
            })
            val segments = p.getJSONArray("segments")
            require(segments.length() == FullTrackAcousticSchema.SEGMENTS)
            require((0 until segments.length()).all { segments.getJSONObject(it).numbers(sectionNames) })
            require(p.getJSONObject("beginning").numbers(sectionNames) && p.getJSONObject("ending").numbers(sectionNames))
            p
        }.getOrNull()
    }

    fun decode(row: AudioFeatureVectorEntity): FullTrackAcoustics? = payload(row)?.let { p ->
        val global = p.getJSONObject("global")
        val spectral = p.getJSONObject("spectral")
        val vectors = p.getJSONObject("vectors")
        val tempo = p.getJSONArray("tempo_candidates")
        val segments = p.getJSONArray("segments")
        FullTrackAcoustics(
            p.getLong("duration_ms"), p.getLong("mono_samples"),
            global.getDouble("mean_square_fs2"), global.getDouble("sample_peak_fs"), global.getDouble("rms_fs"),
            global.optional("rms_dbfs"), global.optional("crest_db"), global.optional("silence_ratio"),
            global.optional("dynamic_spread_db"), global.optional("integrated_lufs"), global.optional("loudness_range_lu"),
            spectralNames.associateWith { key ->
                val item = spectral.getJSONObject(key)
                AcousticStatistic(item.optional("mean"), item.optional("sd"), item.getLong("count"))
            },
            global.optional("onsets_per_second"),
            List(tempo.length()) { tempo.getJSONObject(it).let { t -> TempoCandidate(t.getDouble("bpm"), t.getDouble("periodicity")) } },
            AcousticVector.entries.associateWith { vector ->
                vectors.optJSONArray(vector.name.lowercase())?.let { values -> List(values.length()) { values.getDouble(it) } }
            },
            List(segments.length()) { section(segments.getJSONObject(it)) },
            section(p.getJSONObject("beginning")), section(p.getJSONObject("ending")), p.getLong("boundary_ms"),
        )
    }

    private fun JSONObject.optional(key: String) = if (isNull(key)) null else getDouble(key)

    private fun section(row: JSONObject) = AcousticSection(row.optional("mean_square_fs2"), row.optional("centroid_hz"),
        row.optional("flux"), row.optional("silence_ratio"), row.getDouble("frame_support"))

    private fun section(value: AcousticSection) = JSONObject()
        .number("mean_square_fs2", value.meanSquare).number("centroid_hz", value.centroidHz)
        .number("flux", value.flux).number("silence_ratio", value.silenceRatio).put("frame_support", value.frameSupport)

    private fun JSONObject.number(key: String, value: Double?) = put(key, value ?: JSONObject.NULL)
    private fun JSONObject.numbers(keys: Set<String>) = this.keys().asSequence().toSet() == keys &&
        keys.all { isNull(it) || get(it).finite() } &&
        ("frame_support" !in keys || (!isNull("frame_support") && getDouble("frame_support") >= 0))
    private fun Any.finite() = this is Number && toDouble().isFinite()
}
