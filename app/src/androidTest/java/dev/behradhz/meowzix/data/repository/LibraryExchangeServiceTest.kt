package dev.behradhz.meowzix.data.repository

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.core.model.TrackSourceType
import dev.behradhz.meowzix.data.db.LyricsVersionEntity
import dev.behradhz.meowzix.data.db.MeowzixDatabase
import dev.behradhz.meowzix.data.db.TelegramSelectedSourceEntity
import dev.behradhz.meowzix.data.db.TelegramTrackSourceEntity
import dev.behradhz.meowzix.data.db.TrackEntity
import dev.behradhz.meowzix.data.db.TrackSourceEntity
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcousticRepository
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcoustics
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryExchangeServiceTest {
    private lateinit var context: Context
    private lateinit var db: MeowzixDatabase
    private lateinit var repository: RoomPlaylistRepository
    private lateinit var exchange: LibraryExchangeService
    private val device = UUID(0, 1)
    private val cloud = UUID(0, 2)
    private val deselected = UUID(0, 3)
    private val hidden = UUID(0, 4)
    private val account = "private-account-marker"

    @Before fun setup() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, MeowzixDatabase::class.java).build()
        repository = RoomPlaylistRepository(db, db.playlistDao())
        exchange = LibraryExchangeService(context, db, repository, object : FullTrackAcousticRepository {
            override suspend fun acousticsFor(trackId: UUID): FullTrackAcoustics? = null
        })
        db.libraryDao().upsertTrack(track(device, "Local song"))
        db.libraryDao().upsertTrack(track(cloud, "Cloud song"))
        db.libraryDao().upsertTrack(track(deselected, "Deselected song"))
        db.libraryDao().upsertTrack(track(hidden, "Hidden song").copy(hidden = true))
        db.libraryDao().upsertSource(source(device, "device", TrackSourceType.LOCAL_MEDIASTORE, SourceAvailability.AVAILABLE_LOCAL))
        db.libraryDao().upsertSource(source(device, "copy", TrackSourceType.APP_OFFLINE_COPY, SourceAvailability.AVAILABLE_LOCAL))
        db.libraryDao().upsertSource(source(hidden, "hidden", TrackSourceType.LOCAL_MEDIASTORE, SourceAvailability.AVAILABLE_LOCAL))
        db.telegramDao().upsertSelectedSource(TelegramSelectedSourceEntity(
            accountId = account, chatId = 123, title = "private-chat-marker", kind = "CHANNEL",
            includeInLibrary = false, newestMessageId = null, initialScanComplete = true, lastSyncedAtEpochMs = null,
        ))
        addCloud(cloud, "cloud", 123, 10)
        addCloud(deselected, "deselected", 456, 11)
        db.lyricsDao().upsert(LyricsVersionEntity(
            id = UUID.randomUUID().toString(), trackId = device.toString(), sourceType = "USER_PASTE",
            sourceLabel = "private-lyrics-label", rawText = "A fictional lyric\nآرامش",
            contentType = "PLAIN", selected = true, userSelected = true, userDelayMs = 0,
            createdAtEpochMs = 1, updatedAtEpochMs = 1,
        ))
    }

    @After fun close() { db.close() }

    @Test fun exportIsCanonicalIncludesChatOnlyAndDoesNotExposePrivateIdentifiers() = runBlocking {
        val file = File.createTempFile("exchange-test-", ".txt", context.cacheDir)
        try {
            val result = exchange.export(Uri.fromFile(file))
            val text = file.readText()
            val records = text.substringAfter("BEGIN_TRACKS\n").substringBefore("\nEND_TRACKS")
                .lineSequence().map { JSONObject(it) }.associateBy { it.getString("track_id") }
            assertEquals(2, result.trackCount)
            assertEquals(setOf(device.toString(), cloud.toString()), records.keys)
            assertEquals("A fictional lyric\nآرامش", records.getValue(device.toString()).getString("lyrics"))
            assertTrue(records.getValue(cloud.toString()).isNull("lyrics"))
            assertFalse(records.getValue(cloud.toString()).getBoolean("offline_available"))
            assertTrue(text.contains("MEOWZIX_PLAYLIST_V1"))
            assertFalse(text.contains(account))
            assertFalse(text.contains("private-chat-marker"))
            assertFalse(text.contains("private-lyrics-label"))
        } finally { file.delete() }
    }

    @Test fun importingPreservesOrderAndRejectsUnknownAndNoLongerEligibleTracksAtomically() = runBlocking {
        val input = playlist(cloud, device)
        assertEquals(listOf(cloud, device), exchange.preview(input).trackIds)
        val id = exchange.importPlaylist(input)
        assertEquals(listOf(cloud, device), repository.observeTracks(id).first().map { it.id })
        assertEquals("Calm evening", db.playlistDao().playlist(id.toString())?.title)
        for (invalid in listOf(playlist(device, UUID.randomUUID()), playlist(deselected), playlist(hidden))) {
            try {
                exchange.importPlaylist(invalid)
                fail("An unavailable track must reject the entire import")
            } catch (_: IllegalArgumentException) { }
        }
        exchange.preview(playlist(cloud))
        db.telegramDao().deleteSelectedSource(account, 123)
        try {
            exchange.importPlaylist(playlist(cloud))
            fail("Import must revalidate after preview")
        } catch (_: IllegalArgumentException) { }
        assertEquals(listOf(id.toString()), db.playlistDao().allPlaylists().map { it.id })
        assertEquals(listOf(cloud.toString(), device.toString()), db.playlistDao().entries(id.toString()).map { it.trackId })
    }

    private fun playlist(vararg ids: UUID): String =
        "MEOWZIX_PLAYLIST_V1\nName: Calm evening\nDescription: Curated\nTracks:\n" + ids.joinToString("\n")

    private fun track(id: UUID, title: String) = TrackEntity(
        id = id.toString(), title = title, normalizedTitle = title.lowercase(), artist = "Artist",
        normalizedArtist = "artist", album = "Album", durationMs = 120_000L, trackNumber = 1,
        year = 2020, artworkRef = null, favorite = false, hidden = false, createdAtEpochMs = 1, updatedAtEpochMs = 1,
    )

    private fun source(id: UUID, key: String, type: TrackSourceType, availability: SourceAvailability) =
        TrackSourceEntity(id = key, trackId = id.toString(), type = type, availability = availability,
            contentUri = null, localPath = null, mimeType = "audio/mpeg", fileSizeBytes = 100L,
            contentHashSha256 = null, trainingEligible = true, createdAtEpochMs = 1, lastVerifiedAtEpochMs = null)

    private suspend fun addCloud(id: UUID, key: String, chat: Long, message: Long) {
        db.libraryDao().upsertSource(source(id, key, TrackSourceType.TELEGRAM_REMOTE, SourceAvailability.REMOTE_ONLY))
        db.telegramDao().upsertTelegramTrackSource(TelegramTrackSourceEntity(
            trackSourceId = key, accountId = account, chatId = chat, messageId = message,
            tdFileId = null, tdPersistentFileId = null, fileName = "private-file-name.mp3",
            telegramTitle = null, telegramPerformer = null, remoteRevisionKey = null,
        ))
    }
}
