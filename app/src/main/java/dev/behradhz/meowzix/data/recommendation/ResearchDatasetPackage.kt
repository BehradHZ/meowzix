package dev.behradhz.meowzix.data.recommendation

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/** Transport format, separate from the user's restorable .mzx backup. */
object ResearchDatasetPackage {
    const val MIME_TYPE = "application/zip"
    const val FILE_NAME = "meowzix-research.zip"
    const val PACKAGE_SCHEMA = 3

    fun encode(json: ByteArray): ByteArray {
        val source = JSONObject(json.toString(Charsets.UTF_8))
        val manifest = JSONObject()
        val current = source.optInt("schema_version") >= 3
        val tables = listOf("events" to "events.jsonl", "catalog" to "tracks.jsonl",
            "rewards" to "rewards.jsonl", "decisions" to "decisions.jsonl", "exposures" to "exposures.jsonl") +
            if (current) listOf("acoustic_features" to "acoustic_features.jsonl") else emptyList()
        val arrayKeys = tables.mapTo(HashSet()) { it.first }
        source.keys().forEach { key -> if (key !in arrayKeys) manifest.put(key, source.get(key)) }
        manifest.put("package_schema", if (current) PACKAGE_SCHEMA else 2)
            .put("package_id", UUID.randomUUID().toString())
            .put("data_kind", "meowzix_research")
            .put("export_range", "full_bounded_snapshot")
            .put("restorable_backup", false)
        val entries = JSONObject()
        val metrics = summarize(source)
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            fun write(name: String, bytes: ByteArray, rows: Int? = null) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                entries.put(name, JSONObject().put("sha256", digest).put("bytes", bytes.size)
                    .put("rows", rows ?: JSONObject.NULL))
            }
            tables.forEach { (key, name) ->
                val rows = source.optJSONArray(key) ?: JSONArray()
                val bytes = ByteArrayOutputStream()
                for (index in 0 until rows.length()) {
                    bytes.write(rows.getJSONObject(index).toString().toByteArray(Charsets.UTF_8))
                    bytes.write('\n'.code)
                }
                write(name, bytes.toByteArray(), rows.length())
            }
            write("metrics.json", metrics.toString().toByteArray(Charsets.UTF_8))
            manifest.put("files", entries)
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return result.toByteArray()
    }

    private fun summarize(source: JSONObject): JSONObject {
        val events = source.getJSONArray("events")
        val decisions = source.getJSONArray("decisions")
        val sessions = hashSetOf<String>()
        val modes = linkedMapOf<String, MutableMap<String, Int>>()
        for (i in 0 until events.length()) {
            val event = events.getJSONObject(i)
            sessions += event.getString("session")
            val counts = modes.getOrPut(event.getString("playback_mode")) { linkedMapOf() }
            val type = event.getString("type")
            counts[type] = (counts[type] ?: 0) + 1
        }
        val behavior = JSONObject()
        modes.forEach { (mode, counts) ->
            val completed = counts["PLAY_COMPLETED"] ?: 0
            val early = counts["SKIPPED_EARLY"] ?: 0
            val late = counts["SKIPPED_LATE"] ?: 0
            val stopped = counts["PLAY_STOPPED"] ?: 0
            val finalized = completed + early + late + stopped
            behavior.put(mode, JSONObject().put("starts", counts["PLAY_STARTED"] ?: 0)
                .put("completed", completed).put("early_skips", early)
                .put("late_skips", late).put("stopped", stopped).put("finalized", finalized)
                .put("completion_rate", if (finalized == 0) JSONObject.NULL else completed.toDouble() / finalized)
                .put("early_skip_rate", if (finalized == 0) JSONObject.NULL else early.toDouble() / finalized))
        }
        val groups = linkedMapOf<List<Any>, Int>()
        for (i in 0 until decisions.length()) {
            val d = decisions.getJSONObject(i)
            val key = listOf(d.getString("actual_engine"), d.getString("engine_version"),
                d.getBoolean("pilot"), d.getBoolean("qa_override"), d.getString("surface"))
            groups[key] = (groups[key] ?: 0) + 1
        }
        val decisionCounts = JSONArray()
        groups.forEach { (key, count) ->
            decisionCounts.put(JSONObject().put("actual_engine", key[0]).put("engine_version", key[1])
                .put("pilot", key[2]).put("qa_override", key[3]).put("surface", key[4])
                .put("returned_decisions", count))
        }
        val exposures = source.optJSONArray("exposures") ?: JSONArray()
        val decisionsById = (0 until decisions.length()).map { decisions.getJSONObject(it) }
            .filter { it.has("decision_id") }.associateBy { it.getString("decision_id") }
        val terminals = (0 until events.length()).map { events.getJSONObject(it) }
            .filter { it.optString("type") in setOf("PLAY_COMPLETED", "SKIPPED_EARLY", "SKIPPED_LATE", "PLAY_STOPPED") }
            .filter { it.has("playback") }.groupBy { it.getString("playback") }
        val attributed = linkedMapOf<List<Any>, IntArray>()
        val seen = hashSetOf<String>()
        for (i in 0 until exposures.length()) {
            val exposure = exposures.getJSONObject(i)
            val playback = exposure.getString("playback")
            if (!seen.add(playback)) continue
            val decision = decisionsById[exposure.getString("decision_id")] ?: continue
            val group = listOf(decision.getString("actual_engine"), decision.getString("engine_version"),
                decision.getBoolean("pilot"), decision.getBoolean("qa_override"))
            val counts = attributed.getOrPut(group) { IntArray(5) }
            counts[0]++
            val terminal = terminals[playback]?.singleOrNull() ?: continue
            if (terminal.optString("track") != exposure.getString("track") ||
                terminal.optLong("sequence") <= exposure.getLong("start_sequence")) continue
            counts[1]++
            when (terminal.getString("type")) {
                "PLAY_COMPLETED" -> counts[2]++
                "SKIPPED_EARLY" -> counts[3]++
                "SKIPPED_LATE" -> counts[4]++
            }
        }
        val attributedMetrics = JSONArray()
        attributed.forEach { (group, count) ->
            attributedMetrics.put(JSONObject().put("actual_engine", group[0]).put("engine_version", group[1])
                .put("pilot", group[2]).put("qa_override", group[3]).put("exposures", count[0])
                .put("finalized", count[1]).put("completed", count[2]).put("early_skips", count[3])
                .put("late_skips", count[4])
                .put("completion_rate", if (count[1] == 0) JSONObject.NULL else count[2].toDouble() / count[1])
                .put("early_skip_rate", if (count[1] == 0) JSONObject.NULL else count[3].toDouble() / count[1]))
        }
        return JSONObject().put("events", events.length()).put("sessions", sessions.size)
            .put("behavior_by_playback_mode", behavior).put("decision_counts", decisionCounts)
            .put("algorithm_attributed_outcomes_available", attributed.values.any { it[1] > 0 })
            .put("attributed_smart_queue_outcomes", attributedMetrics)
            .put("note", "Only confirmed smart-queue starts with matching terminal events contribute to attributed outcomes. Other behavior counts are descriptive, not causal.")
    }
}
