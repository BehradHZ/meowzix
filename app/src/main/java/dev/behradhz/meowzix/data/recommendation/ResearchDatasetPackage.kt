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
    const val PACKAGE_SCHEMA = 1

    fun encode(json: ByteArray): ByteArray {
        val source = JSONObject(json.toString(Charsets.UTF_8))
        val manifest = JSONObject()
        val arrayKeys = setOf("events", "catalog", "rewards", "decisions")
        source.keys().forEach { key -> if (key !in arrayKeys) manifest.put(key, source.get(key)) }
        manifest.put("package_schema", PACKAGE_SCHEMA)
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
            listOf("events" to "events.jsonl", "catalog" to "tracks.jsonl",
                "rewards" to "rewards.jsonl", "decisions" to "decisions.jsonl").forEach { (key, name) ->
                val rows = source.getJSONArray(key)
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
        return JSONObject().put("events", events.length()).put("sessions", sessions.size)
            .put("behavior_by_playback_mode", behavior).put("decision_counts", decisionCounts)
            .put("algorithm_attributed_outcomes_available", false)
            .put("note", "Behavior counts are not algorithm-attributed exposures; rates use observed finalized playback outcomes.")
    }
}
