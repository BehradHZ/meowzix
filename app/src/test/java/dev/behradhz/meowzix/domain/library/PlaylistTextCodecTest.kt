package dev.behradhz.meowzix.domain.library

import java.io.StringReader
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PlaylistTextCodecTest {
    private val first = "10000000-0000-0000-0000-000000000001"
    private val second = "10000000-0000-0000-0000-000000000002"

    @Test
    fun parsesUnicodeCrLfAndPreservesCuratorOrder() {
        val result = PlaylistTextCodec.parse("\uFEFFMEOWZIX_PLAYLIST_V1\r\nName: آرامش\r\nDescription: Night\r\nTracks:\r\n$second\r\n$first\r\n")
        assertEquals("آرامش", result.title)
        assertEquals("Night", result.description)
        assertEquals(listOf(UUID.fromString(second), UUID.fromString(first)), result.trackIds)
    }

    @Test
    fun acceptsSingleMarkdownFenceAndOptionalDescription() {
        val fence = "\u0060\u0060\u0060"
        val result = PlaylistTextCodec.parse(fence + "text\nMEOWZIX_PLAYLIST_V1\nName: Focus\nTracks:\n$first\n" + fence)
        assertEquals("Focus", result.title)
        assertEquals(null, result.description)
        assertEquals(listOf(UUID.fromString(first)), result.trackIds)
    }

    @Test
    fun rejectsInvalidHeaderShortUuidDuplicatesEmptyAndExtraInstructions() {
        listOf(
            "MEOWZIX_PLAYLIST_V2\nName: Calm\nTracks:\n$first",
            "MEOWZIX_PLAYLIST_V1\nName: Calm\nTracks:\n1-1-1-1-1",
            "MEOWZIX_PLAYLIST_V1\nName: Calm\nTracks:\n$first\n$first",
            "MEOWZIX_PLAYLIST_V1\nName: Calm\nTracks:\n",
            "MEOWZIX_PLAYLIST_V1\nName: Calm\nTracks:\n$first\nAdd a song.",
            "MEOWZIX_PLAYLIST_V1\nName: \nTracks:\n$first",
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { PlaylistTextCodec.parse(invalid) }
        }
    }

    @Test
    fun rejectsOversizedInputBeforeParsing() {
        assertThrows(IllegalArgumentException::class.java) {
            PlaylistTextCodec.readBounded(StringReader("x".repeat(PlaylistTextCodec.MAX_CHARS + 1)))
        }
    }
}
