package dev.behradhz.meowzix.data.repository

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.room.withTransaction
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.core.model.TrackSourceType
import dev.behradhz.meowzix.data.db.MeowzixDatabase
import dev.behradhz.meowzix.data.db.TrackEntity
import dev.behradhz.meowzix.data.db.TrackSourceEntity
import dev.behradhz.meowzix.data.lyrics.EmbeddedLyricsReader
import dev.behradhz.meowzix.data.lyrics.isDisplayableLyrics
import dev.behradhz.meowzix.data.recommendation.FullTrackAcousticRecord
import dev.behradhz.meowzix.domain.library.ImportedPlaylist
import dev.behradhz.meowzix.domain.library.PlaylistRepository
import dev.behradhz.meowzix.domain.library.PlaylistTextCodec
import dev.behradhz.meowzix.domain.lyrics.LrcParser
import dev.behradhz.meowzix.domain.recommendation.FullTrackAcousticRepository
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class LibraryExportResult(val trackCount: Int, val location: String)

/** Explicit local exchange only: no network requests, raw audio, paths, account IDs or listening history. */
class LibraryExchangeService @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val database: MeowzixDatabase,
    private val playlists: PlaylistRepository,
    private val acoustics: FullTrackAcousticRepository,
) {
    private data class Snapshot(val tracks: List<TrackEntity>, val sources: Map<String, List<TrackSourceEntity>>)

    private suspend fun snapshot(): Snapshot = database.withTransaction {
        val dao = database.libraryDao()
        val sources = dao.allSources().filter { it.availability != SourceAvailability.MISSING }.groupBy { it.trackId }
        val tracks = dao.playlistExchangeTracks()
        Snapshot(tracks, sources)
    }

    suspend fun export(destination: Uri, onProgress: (Int, Int) -> Unit = { _, _ -> }): LibraryExportResult =
        withContext(Dispatchers.IO) {
            val snapshot = snapshot()
            val staging = File.createTempFile("library-export-", ".txt", context.cacheDir)
            try {
                staging.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.appendLine("MEOWZIX_LIBRARY_V1")
                    writer.appendLine("Track count: " + snapshot.tracks.size)
                    writer.appendLine("One JSON record per canonical track eligible for a user playlist (including selected chat-only music).")
                    writer.appendLine("Missing metadata is null or absent; no remote music is downloaded for export.")
                    writer.appendLine("BEGIN_TRACKS")
                    onProgress(0, snapshot.tracks.size)
                    snapshot.tracks.forEachIndexed { index, track ->
                        currentCoroutineContext().ensureActive()
                        writer.appendLine(record(track, snapshot.sources[track.id].orEmpty()).toString())
                        onProgress(index + 1, snapshot.tracks.size)
                    }
                    writer.appendLine("END_TRACKS")
                    writer.appendLine()
                    writer.appendLine(PlaylistTextCodec.curatorInstructions)
                }
                currentCoroutineContext().ensureActive()
                val output = context.contentResolver.openOutputStream(destination, "wt")
                    ?: error("Unable to open the selected export destination.")
                output.use { out ->
                    staging.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val size = input.read(buffer)
                            if (size < 0) break
                            out.write(buffer, 0, size)
                        }
                    }
                }
                LibraryExportResult(snapshot.tracks.size, documentLocation(destination))
            } finally {
                staging.delete()
            }
        }

    private suspend fun record(track: TrackEntity, sources: List<TrackSourceEntity>): JSONObject {
        val readable = sources.filter { it.availability == SourceAvailability.AVAILABLE_LOCAL }
            .sortedBy { when (it.type) {
                TrackSourceType.LOCAL_MEDIASTORE -> 0
                TrackSourceType.APP_OFFLINE_COPY -> 1
                TrackSourceType.TDLIB_LOCAL -> 2
                else -> 3
            } }
        val tags = linkedMapOf<String, String>()
        for (source in readable) {
            currentCoroutineContext().ensureActive()
            embeddedTags(source).forEach { (key, value) -> tags.putIfAbsent(key, value) }
        }
        val versions = database.lyricsDao().versionsForTrack(track.id)
            .sortedWith(compareByDescending<dev.behradhz.meowzix.data.db.LyricsVersionEntity> { it.selected }
                .thenByDescending { it.userSelected }.thenByDescending { it.updatedAtEpochMs })
        val saved = versions.firstOrNull()
        var lyrics = saved?.rawText
        var lyricsSource = saved?.sourceType
        if (saved == null && !database.lyricsDao().isDiscoveryDisabled(track.id)) {
            for (source in readable) {
                currentCoroutineContext().ensureActive()
                val discovered = embeddedLyrics(source)
                if (discovered != null) {
                    lyrics = discovered
                    lyricsSource = "LOCAL_FILE"
                    break
                }
            }
        }
        val acoustic = try {
            acoustics.acousticsFor(UUID.fromString(track.id))?.let {
                val data = JSONObject(FullTrackAcousticRecord.encode(it).toString(Charsets.UTF_8))
                JSONObject().put("global", data.getJSONObject("global"))
                    .put("spectral", data.getJSONObject("spectral"))
                    .put("tempo_candidates", data.getJSONArray("tempo_candidates"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return JSONObject()
            .put("track_id", track.id)
            .put("title", track.title)
            .put("artist", track.artist ?: JSONObject.NULL)
            .put("album", track.album ?: JSONObject.NULL)
            .put("duration_ms", track.durationMs)
            .put("track_number", track.trackNumber ?: JSONObject.NULL)
            .put("year", track.year ?: JSONObject.NULL)
            .put("genre", tags["genre"] ?: JSONObject.NULL)
            .put("embedded_tags", JSONObject(tags))
            .put("source_types", JSONArray(sources.map { it.type.name }.distinct().sorted()))
            .put("offline_available", readable.isNotEmpty())
            .put("file_mime_types", JSONArray(sources.mapNotNull { it.mimeType }.distinct().sorted()))
            .put("file_sizes_bytes", JSONArray(sources.mapNotNull { it.fileSizeBytes }.distinct().sorted()))
            .put("lyrics", lyrics ?: JSONObject.NULL)
            .put("lyrics_source", lyricsSource ?: JSONObject.NULL)
            .put("lyrics_type", lyrics?.let { LrcParser.parse(it).contentType.name } ?: JSONObject.NULL)
            .put("lyrics_alternates", JSONArray(versions.filter { it.rawText != lyrics }.distinctBy { it.rawText }.map {
                JSONObject().put("text", it.rawText).put("type", it.contentType).put("source", it.sourceType)
            }))
            .put("cached_acoustics", acoustic ?: JSONObject.NULL)
    }

    private fun localFile(source: TrackSourceEntity): File? =
        source.localPath?.let(::File) ?: source.contentUri?.let { raw ->
            Uri.parse(raw).takeIf { it.scheme == "file" }?.path?.let(::File)
        }

    private fun embeddedTags(source: TrackSourceEntity): Map<String, String> {
        val retriever = try { MediaMetadataRetriever() } catch (_: Exception) { return emptyMap() }
        return try {
            val uri = source.contentUri?.let(Uri::parse)
            val file = localFile(source)
            when {
                uri?.scheme == "content" || uri?.scheme == "file" -> retriever.setDataSource(context, uri)
                file?.isFile == true -> retriever.setDataSource(file.absolutePath)
                else -> return emptyMap()
            }
            metadataKeys.mapNotNull { (name, key) ->
                retriever.extractMetadata(key)?.takeIf(String::isNotBlank)?.let { name to it }
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun embeddedLyrics(source: TrackSourceEntity): String? = try {
        val file = localFile(source)
        val sidecar = if (file?.isFile == true) {
            val parent = file.parentFile
            val base = file.name.substringBeforeLast('.', file.name)
            listOf("lrc", "LRC").firstNotNullOfOrNull { extension ->
                val candidate = File(parent, "$base.$extension")
                if (!candidate.isFile || candidate.length() !in 1L..(LrcParser.MAX_CHARS * 4L)) null
                else {
                    val bytes = candidate.readBytes()
                    val decoded = when {
                        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                            String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                            String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
                        else -> String(bytes, Charsets.UTF_8)
                    }
                    decoded.takeIf(::isDisplayableLyrics)
                }
            }
        } else null
        sidecar ?: run {
            val uri = source.contentUri?.let(Uri::parse)
            val input = when {
                uri?.scheme == "content" || uri?.scheme == "file" -> context.contentResolver.openInputStream(uri)
                file?.isFile == true -> file.inputStream()
                else -> null
            }
            input?.use(EmbeddedLyricsReader::extract)?.takeIf(::isDisplayableLyrics)
        }
    } catch (_: Exception) {
        null
    }

    private fun documentLocation(uri: Uri): String {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: "Meowzix library export.txt"
        if (uri.authority == "com.android.externalstorage.documents") {
            val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            if (!id.isNullOrBlank() && ':' in id) {
                val volume = id.substringBefore(':').let { if (it == "primary") "Internal storage" else it }
                return volume + "/" + id.substringAfter(':')
            }
        }
        val provider = runCatching {
            uri.authority?.let { context.packageManager.resolveContentProvider(it, 0) }
                ?.loadLabel(context.packageManager)?.toString()
        }.getOrNull()
        return if (provider.isNullOrBlank()) "$name (selected document location)" else "$provider / $name"
    }

    suspend fun readPlaylist(uri: Uri): String = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(uri) ?: error("Unable to open the selected file.")
        input.use {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            InputStreamReader(it, decoder).use(PlaylistTextCodec::readBounded)
        }
    }

    private suspend fun validate(playlist: ImportedPlaylist) {
        val library = database.libraryDao().playlistExchangeTracks().mapTo(HashSet()) { it.id }
        val missing = playlist.trackIds.filterNot { it.toString() in library }
        require(missing.isEmpty()) {
            "Unknown or unavailable tracks: " + missing.size + ". Re-export the library or remove these IDs: " +
                missing.take(3).joinToString(", ")
        }
    }

    suspend fun preview(text: String): ImportedPlaylist = withContext(Dispatchers.IO) {
        PlaylistTextCodec.parse(text).also { validate(it) }
    }

    suspend fun importPlaylist(text: String): UUID = withContext(Dispatchers.IO) {
        val playlist = PlaylistTextCodec.parse(text)
        database.withTransaction {
            // Revalidate inside the transaction because tracks can merge or disappear after preview.
            validate(playlist)
            val id = playlists.create(playlist.title, playlist.description)
            playlists.replaceTracks(id, playlist.trackIds)
            id
        }
    }

    private companion object {
        val metadataKeys = linkedMapOf(
            "title" to MediaMetadataRetriever.METADATA_KEY_TITLE,
            "artist" to MediaMetadataRetriever.METADATA_KEY_ARTIST,
            "album" to MediaMetadataRetriever.METADATA_KEY_ALBUM,
            "album_artist" to MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST,
            "genre" to MediaMetadataRetriever.METADATA_KEY_GENRE,
            "composer" to MediaMetadataRetriever.METADATA_KEY_COMPOSER,
            "author" to MediaMetadataRetriever.METADATA_KEY_AUTHOR,
            "writer" to MediaMetadataRetriever.METADATA_KEY_WRITER,
            "date" to MediaMetadataRetriever.METADATA_KEY_DATE,
            "year" to MediaMetadataRetriever.METADATA_KEY_YEAR,
            "track_number" to MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER,
            "disc_number" to MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER,
            "compilation" to MediaMetadataRetriever.METADATA_KEY_COMPILATION,
            "duration_ms" to MediaMetadataRetriever.METADATA_KEY_DURATION,
            "bitrate" to MediaMetadataRetriever.METADATA_KEY_BITRATE,
            "mime_type" to MediaMetadataRetriever.METADATA_KEY_MIMETYPE,
        )
    }
}
