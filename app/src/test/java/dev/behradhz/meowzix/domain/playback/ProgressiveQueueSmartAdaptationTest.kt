package dev.behradhz.meowzix.domain.playback

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressiveQueueSmartAdaptationTest {
    @Test
    fun `smart queue protects current and marks future as generated`() {
        val queue = ProgressiveQueue()
        val tracks = tracks(8)

        queue.start(tracks, 2, PlaybackMode.SMART_SHUFFLE, RepeatMode.OFF)

        val snapshot = requireNotNull(queue.snapshot())
        assertEquals(QueueItemOrigin.MANUAL, snapshot.origins[2])
        assertTrue(snapshot.origins.drop(3).all { it == QueueItemOrigin.GENERATED })
    }

    @Test
    fun `manual play next stays fixed while generated future reranks`() {
        val queue = ProgressiveQueue()
        val tracks = tracks(10)
        queue.start(tracks, 0, PlaybackMode.SMART_SHUFFLE, RepeatMode.OFF)
        queue.insertNext(tracks[8])
        val before = requireNotNull(queue.snapshot())
        val generatedBefore = before.tracks.indices
            .filter { it > before.currentIndex && before.origins[it] == QueueItemOrigin.GENERATED }
            .map { before.tracks[it].id }

        val result = queue.rerankGeneratedFuture(generatedBefore.reversed(), before.revision)

        assertEquals(SmartFutureRevisionResult.APPLIED, result)
        val after = requireNotNull(queue.snapshot())
        assertEquals(tracks[8].id, after.tracks[1].id)
        assertEquals(QueueItemOrigin.MANUAL, after.origins[1])
        assertEquals(generatedBefore.reversed(), after.tracks.indices
            .filter { it > after.currentIndex && after.origins[it] == QueueItemOrigin.GENERATED }
            .map { after.tracks[it].id })
    }

    @Test
    fun `stale smart ranking cannot mutate queue`() {
        val queue = ProgressiveQueue()
        val tracks = tracks(8)
        queue.start(tracks, 0, PlaybackMode.SMART_SHUFFLE, RepeatMode.OFF)
        val captured = requireNotNull(queue.snapshot())
        queue.append(tracks[7])
        val beforeApply = requireNotNull(queue.snapshot())

        val result = queue.rerankGeneratedFuture(captured.tracks.drop(1).map { it.id }.reversed(), captured.revision)

        assertEquals(SmartFutureRevisionResult.STALE, result)
        assertEquals(beforeApply.tracks.map { it.id }, requireNotNull(queue.snapshot()).tracks.map { it.id })
    }

    @Test
    fun `pure shuffle remains independent from smart reranking`() {
        val queue = ProgressiveQueue()
        val tracks = tracks(12)
        queue.start(tracks, 0, PlaybackMode.PURE_SHUFFLE, RepeatMode.OFF, seed = 42L)
        val before = requireNotNull(queue.snapshot())

        val result = queue.rerankGeneratedFuture(before.tracks.drop(1).map { it.id }.reversed(), before.revision)

        assertEquals(SmartFutureRevisionResult.NOT_SMART, result)
        assertEquals(before.tracks.map { it.id }, requireNotNull(queue.snapshot()).tracks.map { it.id })
    }

    @Test
    fun `restored provenance remains durable`() {
        val queue = ProgressiveQueue()
        val tracks = tracks(6)
        val origins = listOf(
            QueueItemOrigin.MANUAL,
            QueueItemOrigin.GENERATED,
            QueueItemOrigin.MANUAL,
            QueueItemOrigin.GENERATED,
            QueueItemOrigin.GENERATED,
            QueueItemOrigin.GENERATED,
        )

        assertTrue(queue.restore(
            orderedTrackIds = tracks.map { it.id },
            availableTracks = tracks.associateBy { it.id },
            requestedCurrentIndex = 0,
            requestedMaterializedStartIndex = 0,
            requestedMaterializedEndExclusive = 6,
            mode = PlaybackMode.SMART_SHUFFLE,
            repeat = RepeatMode.OFF,
            seed = null,
            requestedOrigins = origins,
        ))

        val restored = requireNotNull(queue.snapshot())
        // Legacy interleaving is normalized into contiguous manual and generated
        // lanes; provenance must stay attached to each track, not its old index.
        assertEquals(tracks.zip(origins).associate { it.first.id to it.second },
            restored.tracks.zip(restored.origins).associate { it.first.id to it.second })
        assertEquals(QueueItemOrigin.MANUAL, restored.origins[restored.currentIndex])
        assertEquals(QueueItemOrigin.MANUAL, restored.origins[restored.currentIndex + 1])
    }

    @Test
    fun `only committed ranked occurrences are attributed and manual actions remove attribution`() {
        val queue = ProgressiveQueue()
        val items = tracks(6)
        queue.start(listOf(items[0]), 0, PlaybackMode.SMART_SHUFFLE, RepeatMode.OFF,
            sourceIds = items.map { it.id })
        val before = requireNotNull(queue.snapshot())
        val decision = dev.behradhz.meowzix.domain.recommendation.ResearchDecisionReference(
            UUID.randomUUID(), UUID.randomUUID(), mapOf(items[1].id to 1, items[3].id to 2))
        assertTrue(queue.attachFutureToSingleTrack(items[0].id, listOf(items[1], items[2]),
            items.map { it.id }, listOf(items[3].id), PlaybackMode.SMART_SHUFFLE,
            expectedOccurrenceId = before.occurrenceIds.first(), researchDecision = decision))
        val after = requireNotNull(queue.snapshot())
        assertEquals(decision.decisionId, queue.researchOccurrence(after.occurrenceIds[1], items[1].id)?.decisionId)
        assertEquals(1, queue.researchOccurrence(after.occurrenceIds[1], items[1].id)?.rank)
        assertEquals(null, queue.researchOccurrence(after.occurrenceIds[2], items[2].id))
        assertEquals(null, queue.researchOccurrence(after.occurrenceIds[1], items[2].id))
        assertTrue(queue.move(1, 1, QueueItemOrigin.MANUAL))
        assertEquals(null, queue.researchOccurrence(after.occurrenceIds[1], items[1].id))
        queue.clearResearchAttribution()
        assertEquals(null, queue.researchOccurrence(after.occurrenceIds[1], items[1].id))
    }

    @Test
    fun `exploration is occurrence based and survives deferred hydration without marking manual items`() {
        val queue = ProgressiveQueue()
        val items = tracks(4)
        queue.start(listOf(items[0]), 0, PlaybackMode.SMART_SHUFFLE, RepeatMode.OFF,
            sourceIds = items.map { it.id })
        val before = requireNotNull(queue.snapshot())
        assertTrue(queue.attachFutureToSingleTrack(items[0].id, listOf(items[1], items[2]),
            items.map { it.id }, listOf(items[3].id), PlaybackMode.SMART_SHUFFLE,
            expectedOccurrenceId = before.occurrenceIds.first(), explorationTrackIds = setOf(items[1].id, items[3].id)))
        val initial = requireNotNull(queue.snapshot())
        assertEquals(setOf(initial.occurrenceIds[1]), initial.explorationOccurrences)
        assertEquals(setOf(items[3].id), initial.pendingExplorationTrackIds)
        assertTrue(queue.move(1, 1, QueueItemOrigin.MANUAL))
        assertTrue(requireNotNull(queue.snapshot()).explorationOccurrences.isEmpty())
        val snap = requireNotNull(queue.snapshot())
        assertTrue(queue.updateCurrent(snap.tracks.last().id.toString()))
        val batch = requireNotNull(queue.claimGeneratedRefill())
        assertTrue(queue.appendGeneratedBatch(batch, listOf(items[3])))
        val appended = requireNotNull(queue.snapshot())
        assertEquals(setOf(appended.occurrenceIds.last()), appended.explorationOccurrences)
        assertTrue(appended.pendingExplorationTrackIds.isEmpty())
        queue.updatePlaybackMode(PlaybackMode.PURE_SHUFFLE)
        assertTrue(requireNotNull(queue.snapshot()).explorationOccurrences.isEmpty())
    }

    @Test
    fun `committed rerank updates only selected exploration occurrences`() {
        val queue = ProgressiveQueue()
        val items = tracks(4)
        queue.start(items, 0, PlaybackMode.SMART_SHUFFLE, RepeatMode.OFF)
        val before = requireNotNull(queue.snapshot())
        val ranked = items.drop(1).map { it.id }.reversed()
        assertEquals(SmartFutureRevisionResult.APPLIED,
            queue.rerankGeneratedFuture(ranked, before.revision, explorationTrackIds = setOf(items[3].id)))
        val after = requireNotNull(queue.snapshot())
        assertEquals(before.occurrenceIds[3], after.occurrenceIds[1])
        assertEquals(setOf(before.occurrenceIds[3]), after.explorationOccurrences)
        assertEquals(SmartFutureRevisionResult.STALE,
            queue.rerankGeneratedFuture(ranked.reversed(), before.revision, explorationTrackIds = setOf(items[1].id)))
        assertEquals(after.explorationOccurrences, requireNotNull(queue.snapshot()).explorationOccurrences)
    }

    private fun tracks(count: Int): List<PlayableTrack> = List(count) { index ->
        PlayableTrack(
            id = UUID.nameUUIDFromBytes("smart-track-$index".toByteArray()),
            title = "Track $index",
            artist = "Artist ${index % 3}",
            album = null,
            durationMs = 180_000,
            artworkRef = null,
            contentUri = "content://track/$index",
        )
    }
}
