package dev.behradhz.meowzix.domain.recommendation

import dev.behradhz.meowzix.domain.history.TimeBucket
import java.time.Instant
import java.util.UUID
import kotlin.math.max
import kotlin.random.Random

data class PreferenceSnapshot(
    val starts: Int = 0,
    val completions: Int = 0,
    val earlySkips: Int = 0,
    val manualSelections: Int = 0,
    val replays: Int = 0,
    val lateSkips: Int = 0,
)

data class SmartCandidate(
    val trackId: UUID,
    val artist: String?,
    val favorite: Boolean,
    val hidden: Boolean,
    val usable: Boolean,
    val offline: Boolean,
    val global: PreferenceSnapshot = PreferenceSnapshot(),
    val time: PreferenceSnapshot = PreferenceSnapshot(),
    val lastPlayedAt: Instant? = null,
    val recentArtistDistance: Int? = null,
    val sessionEarlySkips: Int = 0,
    val artistStats: PreferenceSnapshot? = null,
    val albumStats: PreferenceSnapshot? = null,
    /** Time-decayed interaction strengths, computed from an already bounded history window. */
    val recentPositive: Double = 0.0,
    val recentNegative: Double = 0.0,
)

data class ScoreBreakdown(
    val total: Double,
    val globalAffinity: Double,
    val timeAffinity: Double,
    val exploration: Double,
    val recencyPenalty: Double,
    val artistPenalty: Double,
    val sessionSkipPenalty: Double,
    val learnedPreference: Double? = null,
    val appliedExplorationBonus: Double = 0.0,
    val learnedAdjustment: Double = 0.0,
    val feedbackAdjustment: Double = 0.0,
    val learnedWeight: Double = 0.0,
) {
    fun explanation(): List<String> = buildList {
        if (learnedPreference != null && learnedPreference > 0.65) add("learned preference for this context")
        if (timeAffinity > globalAffinity + 0.1) add("strong time-of-day preference")
        if (recencyPenalty == 0.0) add("not played recently")
        if (artistPenalty == 0.0) add("artist not repeated")
        if (exploration > 0.5) add("discovery bonus")
    }
}

data class SmartQueue(val trackIds: List<UUID>, val explanations: Map<UUID, ScoreBreakdown>,
    /** Unscored large-library tail may contain only IDs that passed the engine's hard filters. */
    val eligibleTrackIds: Set<UUID> = trackIds.toSet(),
    val researchDecision: ResearchDecisionReference? = null,
    /** Explicit exploration choices in this ranking, not merely tracks with an exploration bonus. */
    val explorationTrackIds: Set<UUID> = emptySet(),
    val decisionSnapshots: Map<UUID, RecommendationDecisionSnapshot> = emptyMap(),
)

interface RecommendationEngine {
    suspend fun sections(currentTrackId: UUID? = null, seed: Long = System.nanoTime()): List<RecommendationSection>

    /**
     * Home needs only the first recommendation section. Existing implementations retain
     * compatibility; optimized engines can override to skip every other section policy.
     */
    suspend fun forYouNow(currentTrackId: UUID? = null, seed: Long = System.nanoTime()): List<RecommendationItem> =
        sections(currentTrackId, seed)
            .firstOrNull { it.kind == RecommendationSectionKind.FOR_YOU_NOW }
            ?.items.orEmpty()
    suspend fun continueTheVibe(anchorTrackId: UUID, limit: Int = 15): List<RecommendationItem>
    suspend fun whyThisSong(trackId: UUID): List<RecommendationReason>
    /** On-demand assessment, never represented as a historical queue decision. */
    suspend fun assessTrack(trackId: UUID): RecommendationDecisionSnapshot? = null
    suspend fun generate(
        allowedTrackIds: List<UUID>? = null,
        currentTrackId: UUID? = null,
        timeBucket: TimeBucket,
        seed: Long = System.nanoTime(),
    ): SmartQueue
}

object CandidateGenerator {
    fun generate(candidates: List<SmartCandidate>, currentTrackId: UUID?, offlineOnly: Boolean): List<SmartCandidate> {
        val valid = candidates.filter { !it.hidden && it.usable && (!offlineOnly || it.offline) }
        if (valid.size <= 1) return valid
        return valid.filterNot { it.trackId == currentTrackId }.ifEmpty { valid }
    }
}

data class AdaptiveScoreWeights(
    val global: Double = 0.40,
    val time: Double = 0.30,
    val exploration: Double = 0.10,
    val freshness: Double = 0.10,
    val diversity: Double = 0.10,
    /** Centered learned score can nudge ranking without bypassing diversity/recency constraints. */
    val learned: Double = 0.25,
    val timeConfidenceK: Double = 5.0,
)

/**
 * Phase 2: empirical-Bayes preference estimates. Sparse tracks borrow a weak prior from
 * their artist/album, with confidence rising as direct observations accumulate.
 * Pure arithmetic on already fetched statistics; no database, audio or UI-thread work.
 */
object BehavioralPreferenceModel {
    fun confidence(starts: Int, k: Double): Double =
        starts.coerceAtLeast(0) / (starts.coerceAtLeast(0) + k)

    fun affinity(stats: PreferenceSnapshot, favorite: Boolean = false): Double {
        val starts = max(0, stats.starts)
        val completion = (stats.completions + 2.0) / (starts + 4.0)
        val earlySkip = (stats.earlySkips + 1.0) / (starts + 4.0)
        val lateSkip = stats.lateSkips.toDouble() / max(1, starts)
        val manual = stats.manualSelections.toDouble() / max(1, starts)
        val replay = stats.replays.toDouble() / max(1, starts)
        return (0.35 * completion - 0.30 * earlySkip - 0.08 * lateSkip.coerceAtMost(1.0) +
            0.20 * manual.coerceAtMost(1.0) + 0.10 * replay.coerceAtMost(1.0) +
            (if (favorite) 0.05 else 0.0)).coerceIn(0.0, 1.0)
    }

    fun global(candidate: SmartCandidate): Double {
        val direct = affinity(candidate.global, candidate.favorite)
        val artist = candidate.artistStats?.takeIf { it.starts > 0 }
        val album = candidate.albumStats?.takeIf { it.starts > 0 }
        val artistWeight = artist?.let { 0.35 * confidence(it.starts, 12.0) } ?: 0.0
        val albumWeight = album?.let { 0.65 * confidence(it.starts, 8.0) } ?: 0.0
        val evidence = artistWeight + albumWeight
        if (evidence <= 0.0) return direct
        val prior = ((artistWeight * (artist?.let { affinity(it) } ?: 0.0) +
            albumWeight * (album?.let { affinity(it) } ?: 0.0)) / evidence)
        val directConfidence = confidence(candidate.global.starts, 5.0)
        return (directConfidence * direct + (1.0 - directConfidence) * prior).coerceIn(0.0, 1.0)
    }

    fun recentAdjustment(candidate: SmartCandidate): Double =
        (0.08 * candidate.recentPositive.coerceIn(0.0, 1.0) -
            0.10 * candidate.recentNegative.coerceIn(0.0, 1.0)).coerceIn(-0.10, 0.08)
}

class AdaptiveScorer(private val weights: AdaptiveScoreWeights = AdaptiveScoreWeights()) {
    fun score(candidate: SmartCandidate, now: Instant, learnedPreference: Double? = null): ScoreBreakdown {
        val global = BehavioralPreferenceModel.global(candidate)
        val observedTime = BehavioralPreferenceModel.affinity(candidate.time, candidate.favorite)
        val confidence = BehavioralPreferenceModel.confidence(candidate.time.starts, weights.timeConfidenceK)
        val time = confidence * observedTime + (1.0 - confidence) * global
        val exploration = (1.0 / (1.0 + candidate.global.starts)).coerceIn(0.0, 1.0)
        val elapsedMinutes = candidate.lastPlayedAt?.let { (now.toEpochMilli() - it.toEpochMilli()).coerceAtLeast(0) / 60_000.0 }
        val recency = when {
            elapsedMinutes == null -> 0.0
            elapsedMinutes < 30 -> 0.45
            elapsedMinutes < 120 -> 0.25
            elapsedMinutes < 24 * 60 -> 0.10
            else -> 0.0
        }
        val artist = candidate.recentArtistDistance?.let { 0.20 / (it + 1) } ?: 0.0
        val sessionSkip = (candidate.sessionEarlySkips * 0.12).coerceAtMost(0.36)
        val freshness = 1.0 - recency.coerceIn(0.0, 1.0)
        val diversity = 1.0 - (artist * 4).coerceIn(0.0, 1.0)
        val learnedNudge = learnedPreference?.let { weights.learned * (it.coerceIn(0.0, 1.0) - 0.5) } ?: 0.0
        val total = weights.global * global + weights.time * time + weights.exploration * exploration +
            weights.freshness * freshness + weights.diversity * diversity + learnedNudge - recency - artist - sessionSkip +
            BehavioralPreferenceModel.recentAdjustment(candidate)
        return ScoreBreakdown(total, global, time, exploration, recency, artist, sessionSkip, learnedPreference)
    }
}

object SmartSelector {
    fun order(scores: Map<UUID, ScoreBreakdown>, seed: Long): List<UUID> {
        if (scores.isEmpty()) return emptyList()
        val random = Random(seed)
        val ranked = scores.entries.sortedByDescending { it.value.total }
        val window = ArrayList<Map.Entry<UUID, ScoreBreakdown>>(minOf(SELECTION_WINDOW, ranked.size))
        var cursor = 0
        while (cursor < ranked.size && window.size < SELECTION_WINDOW) {
            window += ranked[cursor++]
        }

        return buildList(scores.size) {
            while (window.isNotEmpty()) {
                val floor = window.minOf { it.value.total }
                val weights = window.map { (it.value.total - floor + 0.05).coerceAtLeast(0.01) }
                var roll = random.nextDouble() * weights.sum()
                var selectedIndex = window.lastIndex
                for (index in window.indices) {
                    roll -= weights[index]
                    if (roll <= 0.0) {
                        selectedIndex = index
                        break
                    }
                }
                val selected = window.removeAt(selectedIndex)
                add(selected.key)
                if (cursor < ranked.size) window += ranked[cursor++]
            }
        }
    }

    private const val SELECTION_WINDOW = 10
}
