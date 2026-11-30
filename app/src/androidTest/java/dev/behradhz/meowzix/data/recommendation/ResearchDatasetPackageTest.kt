package dev.behradhz.meowzix.data.recommendation

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ResearchDatasetPackageTest {
    @Test fun packageContainsVersionedTablesChecksumsAndHonestMetrics() {
        val source = """{"schema_version":1,"participant":"p","assigned_arm":"GENERATIVE",
            "events":[{"sequence":1,"session":"s","playback_mode":"SMART_SHUFFLE","type":"PLAY_STARTED"},
            {"sequence":2,"session":"s","playback_mode":"SMART_SHUFFLE","type":"SKIPPED_EARLY"}],
            "catalog":[{"track":"t"}],"rewards":[],
            "decisions":[{"actual_engine":"RANKER","engine_version":"3","pilot":true,"qa_override":false,"surface":"smart_queue"}]}"""
        val bytes = ResearchDatasetPackage.encode(source.toByteArray())
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                files[entry.name] = zip.readBytes()
            }
        }
        assertEquals(setOf("manifest.json", "events.jsonl", "tracks.jsonl", "rewards.jsonl",
            "decisions.jsonl", "exposures.jsonl", "metrics.json"), files.keys)
        val manifest = JSONObject(files.getValue("manifest.json").toString(Charsets.UTF_8))
        assertEquals("meowzix_research", manifest.getString("data_kind"))
        assertFalse(manifest.getBoolean("restorable_backup"))
        assertEquals("GENERATIVE", manifest.getString("assigned_arm"))
        val eventMeta = manifest.getJSONObject("files").getJSONObject("events.jsonl")
        assertEquals(2, eventMeta.getInt("rows"))
        val eventBytes = files.getValue("events.jsonl")
        assertEquals(eventBytes.size, eventMeta.getInt("bytes"))
        val digest = MessageDigest.getInstance("SHA-256").digest(eventBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(digest, eventMeta.getString("sha256"))
        assertEquals(0, files.getValue("rewards.jsonl").size)
        assertEquals(0, files.getValue("exposures.jsonl").size)
        val metrics = JSONObject(files.getValue("metrics.json").toString(Charsets.UTF_8))
        assertFalse(metrics.getBoolean("algorithm_attributed_outcomes_available"))
        assertEquals(1.0, metrics.getJSONObject("behavior_by_playback_mode")
            .getJSONObject("SMART_SHUFFLE").getDouble("early_skip_rate"), 0.0)
        assertEquals("RANKER", metrics.getJSONArray("decision_counts").getJSONObject(0).getString("actual_engine"))
    }
}
