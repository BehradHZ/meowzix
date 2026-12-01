package dev.behradhz.meowzix.domain.recommendation

import dev.behradhz.meowzix.domain.history.TimeBucket
import dev.behradhz.meowzix.domain.playback.*
import java.time.Instant
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class RecommendationDecisionSnapshotTest {
    private val now = Instant.parse("2026-10-02T20:00:00Z")
    private val context = RecommendationContext(23, 5, false, TimeBucket.NIGHT, now)
    private fun decision(id: UUID, rank: Int? = 1, exploration: Boolean = false): RecommendationDecisionSnapshot {
        val candidate = SmartCandidate(id, null, false, false, true, true)
        val (score, breakdown) = RecommendationRanking.score(candidate, context, null, 0)
        return RecommendationDecisionSnapshot(candidate, score, breakdown, null, now, TimeBucket.NIGHT, rank, exploration)
    }

    @Test fun explorationReasonRequiresActualExplorationSelection() {
        val id = UUID.randomUUID()
        val ranked = decision(id)
        assertFalse(RecommendationReason.DISCOVERY_PICK in ranked.reasons)
        assertTrue(RecommendationReason.UNDER_EXPLORED in ranked.reasons)
        assertEquals(RecommendationReason.DISCOVERY_PICK, decision(id, exploration = true).reasons.first())
    }

    @Test fun capturedBonusMatchesActualScoreNotRawDiscoverySignal() {
        val candidate = decision(UUID.randomUUID()).candidate
        val (off, offBreakdown) = RecommendationRanking.score(candidate, context, null, 0, explorationPercent = 0)
        val (on, onBreakdown) = RecommendationRanking.score(candidate, context, null, 0, explorationPercent = 15)
        assertEquals(0.27, off.finalScore, 1e-12)
        assertEquals(0.37, on.finalScore, 1e-12)
        assertEquals(0.0, offBreakdown.appliedExplorationBonus, 1e-12)
        assertEquals(0.10, onBreakdown.appliedExplorationBonus, 1e-12)
    }

    @Test fun featureEvidenceReturnsRealSignedTermsAndKeepsLegacyPositiveView() {
        val weights = DoubleArray(RecommendationFeatureSchemaV3.size)
        val features = DoubleArray(weights.size)
        weights[0] = 0.6
        features[0] = 0.5
        weights[1] = -0.8
        features[1] = 0.5
        val evidence = LinearFeatureEvidence(weights, features)
        assertTrue(evidence.hasPositiveContribution)
        assertEquals(listOf(FeatureContribution(RecommendationFeatureSchemaV3.names[0], 0.3)), evidence.positiveView())
        assertEquals(listOf(FeatureContribution(RecommendationFeatureSchemaV3.names[1], -0.4),
            FeatureContribution(RecommendationFeatureSchemaV3.names[0], 0.3)), evidence.strongestSigned())
        assertSame(evidence.strongestSigned(), evidence.strongestSigned())
    }

    @Test fun decisionsFollowOccurrencesNotTrackIdsAndSurviveDeferredHydration() {
        val tracks = List(4) { i -> PlayableTrack(UUID.randomUUID(), "Song $i", null, null, 180_000L, null, "content://track/$i") }
        val queue = ProgressiveQueue()
        queue.start(listOf(tracks[0]), 0, PlaybackMode.SMART_SHUFFLE, RepeatMode.OFF, sourceIds = tracks.map { it.id })
        assertTrue(queue.insertNext(tracks[1]))
        val decision = decision(tracks[1].id, exploration = true)
        val later = decision(tracks[3].id, rank = 3)
        assertTrue(queue.attachFutureToSingleTrack(tracks[0].id, listOf(tracks[1], tracks[2]),
            tracks.map { it.id }, listOf(tracks[3].id), PlaybackMode.SMART_SHUFFLE,
            explorationTrackIds = setOf(tracks[1].id),
            decisionSnapshots = mapOf(tracks[1].id to decision, tracks[3].id to later)))
        val snapshot = requireNotNull(queue.snapshot())
        val duplicateIndices = snapshot.tracks.indices.filter { snapshot.tracks[it].id == tracks[1].id }
        assertEquals(2, duplicateIndices.size)
        val manual = duplicateIndices.single { snapshot.origins[it] == QueueItemOrigin.MANUAL }
        val generated = duplicateIndices.single { snapshot.origins[it] == QueueItemOrigin.GENERATED }
        assertNull(queue.recommendationDecision(snapshot.occurrenceIds[manual], tracks[1].id))
        assertSame(decision, queue.recommendationDecision(snapshot.occurrenceIds[generated], tracks[1].id))
        assertNull(queue.recommendationDecision(snapshot.occurrenceIds[generated], tracks[2].id))
        assertTrue(queue.updateCurrent(tracks[2].id.toString()))
        assertTrue(queue.appendGeneratedBatch(requireNotNull(queue.claimGeneratedRefill()), listOf(tracks[3])))
        val appended = requireNotNull(queue.snapshot())
        assertSame(later, queue.recommendationDecision(appended.occurrenceIds.last(), tracks[3].id))
        queue.updatePlaybackMode(PlaybackMode.PURE_SHUFFLE)
        assertNull(queue.recommendationDecision(appended.occurrenceIds.last(), tracks[3].id))
    }
}
