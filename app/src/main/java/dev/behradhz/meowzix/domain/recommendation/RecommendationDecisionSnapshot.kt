package dev.behradhz.meowzix.domain.recommendation

import dev.behradhz.meowzix.domain.history.TimeBucket
import java.time.Instant
import java.util.UUID

/** Bounded raw evidence from the original ranking, not a second model invocation.
 * A null rank means an on-demand assessment, not an actual queue selection. */
data class RecommendationDecisionSnapshot(
    val candidate: SmartCandidate,
    val score: TrackScore,
    val breakdown: ScoreBreakdown,
    val model: ModelTrackScore?,
    val timestamp: Instant,
    val timeBucket: TimeBucket,
    val rank: Int?,
    val selectedForExploration: Boolean,
    val historyFloorVersion: Long = 0L,
    val outputClass: OutputClass? = null,
    val offlineOnly: Boolean = false,
) {
    val trackId: UUID get() = candidate.trackId
    val selectionPenalty: Double get() = breakdown.total - score.finalScore
    val reasons: List<RecommendationReason> get() = (
        (if (selectedForExploration) listOf(RecommendationReason.DISCOVERY_PICK) else emptyList()) +
        score.reasons.map { if (!selectedForExploration && it == RecommendationReason.DISCOVERY_PICK)
            RecommendationReason.UNDER_EXPLORED else it }
        ).distinct().take(4)
}
