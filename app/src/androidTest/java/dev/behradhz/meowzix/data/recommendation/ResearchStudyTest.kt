package dev.behradhz.meowzix.data.recommendation

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.behradhz.meowzix.data.db.*
import dev.behradhz.meowzix.data.settings.DataStoreSettingsRepository
import dev.behradhz.meowzix.domain.recommendation.*
import dev.behradhz.meowzix.domain.settings.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ResearchStudyTest {
    @Test fun exportRequiresEnrollmentExcludesPriorInstancesAndNeverWritesRawIdentifiers() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MeowzixDatabase::class.java).build()
        val directory = File(context.cacheDir, "research-test-" + UUID.randomUUID()).apply { mkdirs() }
        val prefScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefs = PreferenceDataStoreFactory.create(scope = prefScope) { File(directory, "study.preferences_pb") }
        val smart = MutableStateFlow(RecommendationPreferenceSettings(smartRecommendationsEnabled = true))
        val network = MutableStateFlow(NetworkPlaybackSettings(listeningHistoryEnabled = true))
        val appearance = MutableStateFlow(AppearanceSettings(spermerModeEnabled = false))
        val settings = object : SettingsRepository by DataStoreSettingsRepository(context) {
            override val recommendationPreferenceSettings = smart
            override val networkPlaybackSettings = network
            override val appearanceSettings = appearance
        }
        val study = ResearchStudy(db, settings, prefs, File(directory, "decisions.ndjson"))
        val track = UUID.randomUUID()
        val session = UUID.randomUUID().toString()
        val old = UUID.randomUUID().toString()
        val fresh = UUID.randomUUID().toString()
        suspend fun event(playback: String, type: String, time: Long, smartPlayback: Boolean = false) {
            db.historyDao().insertEvent(ListeningEventEntity(UUID.randomUUID().toString(), playback, track.toString(),
                session, type, time, 9, 1, "MORNING", false, 1000L, 180000L, 0.95,
                if (smartPlayback) "SMART_SHUFFLE" else "USER", if (smartPlayback) "SMART_SHUFFLE" else "ORDERED",
                outputClass = "WIRED", offlineOnly = true))
        }
        try {
            db.libraryDao().upsertTrack(TrackEntity(track.toString(), "PRIVATE TITLE", "private title", "Private Artist",
                "private artist", "Private Album", 180000L, 7, 1998, null, false, false, 1L, 1L))
            db.historyDao().upsertSession(ListeningSessionEntity(session, 1L, null, "ORDERED"))
            event(old, "PLAY_STARTED", 1L)
            assertTrue(runCatching { study.exportJson() }.isFailure)
            study.prepareAssignment()
            val assigned = requireNotNull(study.assignedArm.first())
            assertNull(study.enrollment.first())
            study.prepareAssignment()
            assertEquals(assigned, study.assignedArm.first())
            study.enroll()
            val enrolled = requireNotNull(study.enrollment.first())
            assertEquals(assigned, enrolled.assignedArm)
            // A playback started before consent must not enter the exported dataset via its later outcome.
            event(old, "PLAY_COMPLETED", enrolled.consentedAtMs + 1)
            event(fresh, "MANUAL_SELECTED", enrolled.consentedAtMs + 2)
            event(fresh, "PLAY_STARTED", enrolled.consentedAtMs + 3)
            event(fresh, "PLAY_COMPLETED", enrolled.consentedAtMs + 4)
            assertEquals(ResearchOverride.AUTO, study.enrollment.first()?.override)
            assertFalse(study.beginSubmission(enrolled))
            appearance.value = appearance.value.copy(spermerModeEnabled = true)
            assertTrue(study.beginSubmission(enrolled))
            assertFalse(study.beginSubmission(enrolled))
            study.finishSubmission(enrolled, confirmed = false, rejected = true)
            assertNull(study.submission.first())
            assertTrue(study.beginSubmission(enrolled))
            study.finishSubmission(enrolled, confirmed = true, rejected = false)
            assertEquals("confirmed", study.submission.first())
            assertFalse(study.beginSubmission(enrolled))
            val selection = ResearchExperiment.select(enrolled, false)
            val decision = requireNotNull(study.recordDecision(enrolled, selection, "ranker-test", "smart_queue", listOf(track), 1))
            val reference = requireNotNull(decision.occurrence(track))
            val occurrence = UUID.randomUUID()
            // Manual selection and pre-consent starts cannot be attributed.
            study.recordExposure(reference, occurrence, UUID.fromString(fresh))
            study.recordExposure(reference, occurrence, UUID.fromString(old))
            val smartPlayback = UUID.randomUUID()
            event(smartPlayback.toString(), "AUTO_SELECTED", enrolled.consentedAtMs + 5, true)
            event(smartPlayback.toString(), "PLAY_STARTED", enrolled.consentedAtMs + 6, true)
            study.recordExposure(reference, occurrence, smartPlayback)
            study.recordExposure(reference, occurrence, smartPlayback) // duplicate must not inflate metrics
            event(smartPlayback.toString(), "PLAY_COMPLETED", enrolled.consentedAtMs + 7, true)
            smart.value = smart.value.copy(smartRecommendationsEnabled = false)
            study.recordExposure(reference, occurrence, smartPlayback)
            study.recordDecision(enrolled, selection, "ranker-test", "smart_queue", listOf(track), 1)
            val audioId = UUID.randomUUID().toString()
            val hash = "private-local-content-hash"
            db.libraryDao().upsertSource(TrackSourceEntity(audioId, track.toString(),
                dev.behradhz.meowzix.core.model.TrackSourceType.LOCAL_MEDIASTORE,
                dev.behradhz.meowzix.core.model.SourceAvailability.AVAILABLE_LOCAL,
                null, "/private/path/recording.wav", "audio/wav", 100, hash, true, 1, 1))
            val pcm = FullTrackPcm()
            repeat(2205) { pcm.accept(0.0) }
            val schema = FullTrackAcousticSchema
            val acoustic = AudioFeatureVectorEntity(UUID.randomUUID().toString(), track.toString(), audioId,
                schema.EXTRACTOR, schema.REVISION, schema.VERSION, schema.FORMAT,
                FullTrackAcousticRecord.encode(pcm.finish(100, null, null)), enrolled.consentedAtMs - 1, hash, "private-file-stat", 1)
            db.audioFeatureDao().put(acoustic)
            assertEquals(0, JSONObject(study.exportJson().toString(Charsets.UTF_8)).getJSONArray("acoustic_features").length())
            db.audioFeatureDao().put(acoustic.copy(generatedAtEpochMs = enrolled.consentedAtMs + 500))
            val exported = study.exportJson().toString(Charsets.UTF_8)
            val json = JSONObject(exported)
            assertEquals(6, json.getJSONArray("events").length())
            val snapshot = json.getJSONArray("acoustic_features").getJSONObject(0)
            assertEquals(json.getJSONArray("catalog").getJSONObject(0).getString("track"), snapshot.getString("track"))
            assertTrue(json.getBoolean("acoustics_are_export_time_snapshots"))
            assertEquals(500L, snapshot.getLong("extracted_elapsed_ms"))
            assertTrue(snapshot.getJSONObject("global").isNull("integrated_lufs"))
            for (privateValue in listOf(audioId, hash, "private-file-stat", "/private/path")) {
                assertFalse(exported.contains(privateValue))
            }
            assertEquals(2, json.getJSONArray("rewards").length())
            assertEquals(1, json.getJSONArray("exposures").length())
            val exposure = json.getJSONArray("exposures").getJSONObject(0)
            assertEquals(decision.decisionId.toString(), exposure.getString("decision_id"))
            assertEquals(1, exposure.getInt("rank"))
            assertFalse(exported.contains(occurrence.toString()))
            assertFalse(exported.contains(smartPlayback.toString()))
            assertEquals(1, json.getJSONArray("decisions").length())
            val decisionId = json.getJSONArray("decisions").getJSONObject(0).getString("decision_id")
            val repeatExport = JSONObject(study.exportJson().toString(Charsets.UTF_8))
            assertEquals(decisionId, repeatExport.getJSONArray("decisions").getJSONObject(0).getString("decision_id"))
            val zip = study.exportPackage()
            assertEquals(0x50.toByte(), zip[0])
            assertEquals(0x4b.toByte(), zip[1])
            assertEquals("RANKER", json.getJSONArray("decisions").getJSONObject(0).getString("actual_engine"))
            assertTrue(json.getJSONArray("decisions").getJSONObject(0).getBoolean("pilot"))
            assertEquals(json.getJSONArray("events").getJSONObject(0).getString("track"),
                json.getJSONArray("catalog").getJSONObject(0).getString("track"))
            for (raw in listOf(track.toString(), fresh, old, session, "PRIVATE TITLE", "private artist", "Private Album")) {
                assertFalse("Export contains a raw private identifier", exported.contains(raw))
            }
            study.withdraw()
            assertNull(study.enrollment.first())
            assertEquals(assigned, study.assignedArm.first())
            assertTrue(runCatching { study.exportJson() }.isFailure)
            assertTrue(runCatching { study.exportPackage() }.isFailure)
            assertFalse(File(directory, "decisions.ndjson").exists())
        } finally {
            prefScope.cancel()
            db.close()
            directory.deleteRecursively()
        }
    }
}
