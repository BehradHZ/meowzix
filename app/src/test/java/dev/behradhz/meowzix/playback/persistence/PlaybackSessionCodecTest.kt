package dev.behradhz.meowzix.playback.persistence

import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.playback.QueueItemOrigin
import dev.behradhz.meowzix.domain.playback.RepeatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackSessionCodecTest {
    @Test
    fun `round trip preserves ordered queue and unicode metadata`() {
        val session = PersistedPlaybackSession(
            items = listOf(
                PersistedPlaybackItem(
                    mediaId = "track|1",
                    uri = "content://media/external/audio/media/1",
                    title = "آهنگ\nیک",
                    artist = "Artist | One",
                    artworkUri = null,
                    durationMs = 123_456,
                ),
                PersistedPlaybackItem(
                    mediaId = "track-2",
                    uri = "content://media/external/audio/media/2",
                    title = "Track Two",
                    artist = null,
                    artworkUri = "content://art/2",
                    durationMs = 654_321,
                ),
            ),
            currentIndex = 1,
            positionMs = 42_000,
            playbackMode = PlaybackMode.ORDERED,
            repeatMode = RepeatMode.ALL,
            logicalMediaIds = listOf("track-0", "track|1", "track-2", "track-3"),
            logicalOrigins = List(4) { QueueItemOrigin.MANUAL },
            logicalCurrentIndex = 2,
            materializedStartIndex = 1,
            materializedEndExclusive = 4,
        )

        assertEquals(session, PlaybackSessionCodec.decode(PlaybackSessionCodec.encode(session)))
    }

    @Test
    fun `decode clamps an invalid queue index`() {
        val encoded = PlaybackSessionCodec.encode(
            PersistedPlaybackSession(
                items = listOf(
                    PersistedPlaybackItem("id", "uri", "title", null, null, 1),
                ),
                currentIndex = 99,
                positionMs = -1,
                playbackMode = PlaybackMode.ORDERED,
                repeatMode = RepeatMode.OFF,
                logicalMediaIds = listOf("id"),
                logicalCurrentIndex = 99,
                materializedEndExclusive = 1,
            ),
        )

        val restored = requireNotNull(PlaybackSessionCodec.decode(encoded))

        assertEquals(0, restored.currentIndex)
        assertEquals(0, restored.logicalCurrentIndex)
        assertEquals(0, restored.positionMs)
    }

    @Test
    fun `decode rejects corrupt state`() {
        assertNull(PlaybackSessionCodec.decode("not-a-session"))
        assertNull(PlaybackSessionCodec.decode("v1|x|0|ORDERED|OFF"))
    }

    @Test
    fun `round trip preserves pure shuffle logical cycle and seed`() {
        val session = PersistedPlaybackSession(
            items = listOf(
                PersistedPlaybackItem("second", "content://2", "Second", null, null, 2),
                PersistedPlaybackItem("first", "content://1", "First", null, null, 1),
            ),
            currentIndex = 1,
            positionMs = 250,
            playbackMode = PlaybackMode.PURE_SHUFFLE,
            repeatMode = RepeatMode.ALL,
            logicalMediaIds = listOf("third", "second", "first", "fourth"),
            logicalOrigins = List(4) { QueueItemOrigin.MANUAL },
            logicalCurrentIndex = 2,
            materializedStartIndex = 1,
            materializedEndExclusive = 4,
            shuffleSeed = 8675309,
        )

        assertEquals(session, PlaybackSessionCodec.decode(PlaybackSessionCodec.encode(session)))
    }

    @Test
    fun `v5 round trip keeps group membership and generation cursor`() {
        val group = java.util.UUID.randomUUID().toString()
        val occurrences = List(3) { java.util.UUID.randomUUID().toString() }
        val session = PersistedPlaybackSession(
            items = listOf(PersistedPlaybackItem("one", "content://one", "One", null, null, 100)),
            currentIndex = 0,
            positionMs = 10,
            playbackMode = PlaybackMode.SMART_SHUFFLE,
            repeatMode = RepeatMode.ALL,
            logicalMediaIds = listOf("one", "two", "three"),
            logicalOrigins = listOf(QueueItemOrigin.MANUAL, QueueItemOrigin.MANUAL, QueueItemOrigin.MANUAL),
            logicalOccurrenceIds = occurrences,
            logicalGroupIds = listOf(null, group, group),
            logicalGroups = listOf(PersistedQueueGroup(group, "ALBUM", "Album name")),
            logicalCurrentIndex = 0,
            sourceMediaIds = listOf("one", "two", "three", "four"),
            pendingMediaIds = listOf("four"),
            generatedStarted = 90,
            nextGenerationAt = 90,
        )
        assertEquals(session, PlaybackSessionCodec.decode(PlaybackSessionCodec.encode(session)))
    }

    @Test
    fun `v5 preserves explicit exploration metadata and reads old sessions without it`() {
        val occurrence = java.util.UUID.randomUUID().toString()
        val session = PersistedPlaybackSession.Empty.copy(
            playbackMode = PlaybackMode.SMART_SHUFFLE,
            explorationOccurrenceIds = setOf(occurrence),
            pendingExplorationMediaIds = setOf("pending"),
        )
        val restored = requireNotNull(PlaybackSessionCodec.decode(PlaybackSessionCodec.encode(session)))
        assertEquals(setOf(occurrence), restored.explorationOccurrenceIds)
        assertEquals(setOf("pending"), restored.pendingExplorationMediaIds)
        val old = requireNotNull(PlaybackSessionCodec.decode(PlaybackSessionCodec.encode(PersistedPlaybackSession.Empty)))
        assertEquals(emptySet<String>(), old.explorationOccurrenceIds)
        assertEquals(emptySet<String>(), old.pendingExplorationMediaIds)
    }

    @Test
    fun `remove only historical consumed occurrences across the saved window`() {
        val ids = listOf("A", "Q1", "B", "Q2", "C", "Q3")
        val occurrences = ids.map { "occ-$it" }
        val session = PersistedPlaybackSession(
            items = ids.drop(2).map { PersistedPlaybackItem(it, "content://$it", it, null, null, 100) },
            currentIndex = 2,
            positionMs = 18,
            playbackMode = PlaybackMode.ORDERED,
            repeatMode = RepeatMode.OFF,
            logicalMediaIds = ids,
            logicalOrigins = List(ids.size) { QueueItemOrigin.GENERATED },
            logicalOccurrenceIds = occurrences,
            logicalGroupIds = List(ids.size) { null },
            logicalCurrentIndex = 4,
            materializedStartIndex = 2,
            materializedEndExclusive = 6,
            consumedFixedOccurrenceIds = setOf(occurrences[1], occurrences[3]),
        )
        val decoded = requireNotNull(PlaybackSessionCodec.decode(PlaybackSessionCodec.encode(session)))
        assertEquals(session, decoded)
        val restored = decoded.withoutConsumedQueueHistory()
        assertEquals(listOf("A", "B", "C", "Q3"), restored.logicalMediaIds)
        assertEquals(listOf("B", "C", "Q3"), restored.items.map { it.mediaId })
        assertEquals(2, restored.logicalCurrentIndex)
        assertEquals(1, restored.currentIndex)
        assertEquals(1, restored.materializedStartIndex)
        assertEquals(4, restored.materializedEndExclusive)
        assertEquals(18L, restored.positionMs)
        assertEquals(emptySet<String>(), restored.consumedFixedOccurrenceIds)
    }

    @Test
    fun `legacy v1 sessions upgrade to a logical queue`() {
        val legacy = """
            v1|1|250|ORDERED|OFF
            i|Zmlyc3Q|Y29udGVudDovLzE|Rmlyc3Q|-|-|1
            i|c2Vjb25k|Y29udGVudDovLzI|U2Vjb25k|-|-|2
        """.trimIndent()

        val restored = requireNotNull(PlaybackSessionCodec.decode(legacy))

        assertEquals(listOf("first", "second"), restored.logicalMediaIds)
        assertEquals(1, restored.logicalCurrentIndex)
        assertEquals(2, restored.materializedEndExclusive)
    }
}
