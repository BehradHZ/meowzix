package dev.behradhz.meowzix.domain.playback

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayedQueueHistoryTest {
    private fun song(id: Int) = PlayableTrack(
        id = UUID.nameUUIDFromBytes("played-queue-$id".toByteArray()),
        title = "Song $id", artist = "Artist", album = null,
        durationMs = 120_000L, artworkRef = null, contentUri = "content://song/$id",
    )

    @Test fun previousSkipsConsumedQueueButPreservesGeneratedOrderAndPendingQueue() {
        for (mode in PlaybackMode.entries) {
            val songs = (0..5).map(::song)
            val queue = ProgressiveQueue()
            queue.start(songs.take(3), 0, mode, RepeatMode.OFF,
                sourceIds = songs.take(3).map { it.id })
            queue.insertNext(songs[3])
            queue.append(songs[4])
            requireNotNull(queue.jumpTo(1))
            assertTrue(queue.consumeCurrentFixed())
            assertTrue(requireNotNull(queue.snapshot()).consumedHistoryIndices(true).isEmpty())
            requireNotNull(queue.jumpTo(2))
            assertTrue(queue.consumeCurrentFixed())
            requireNotNull(queue.jumpTo(3))
            val before = requireNotNull(queue.snapshot())
            assertEquals(emptyList<Int>(), before.consumedHistoryIndices(false))
            assertEquals(listOf(2, 1), before.consumedHistoryIndices(true))
            before.consumedHistoryIndices(true).forEach {
                queue.removeOccurrence(before.occurrenceIds[it])
            }
            val after = requireNotNull(queue.snapshot())
            assertEquals(songs.take(3).map { it.id }, after.tracks.map { it.id })
            assertEquals(1, after.currentIndex)
            assertEquals(1, after.generatedStarted)
            assertEquals(songs[0].id, after.tracks[after.currentIndex - 1].id)
        }
    }

    @Test fun duplicateTrackIdDoesNotRemoveRegularOccurrence() {
        val a = song(0)
        val b = song(1)
        val queue = ProgressiveQueue()
        queue.start(listOf(a, b), 0, PlaybackMode.ORDERED, RepeatMode.OFF)
        queue.insertNext(a)
        requireNotNull(queue.jumpTo(1))
        queue.consumeCurrentFixed()
        requireNotNull(queue.jumpTo(2))
        val before = requireNotNull(queue.snapshot())
        assertEquals(listOf(1), before.consumedHistoryIndices(true))
        queue.removeOccurrence(before.occurrenceIds[1])
        assertEquals(listOf(a.id, b.id), requireNotNull(queue.snapshot()).tracks.map { it.id })
    }
}
