package dev.behradhz.meowzix.feature.recommendation

import dev.behradhz.meowzix.domain.recommendation.*
import java.util.Locale

internal fun RecommendationActionState.summaryLines(): List<String> {
    if (reasons.isEmpty()) return if (decisionStatus != null) emptyList()
        else listOf(RecommendationReason.INSUFFICIENT_EVIDENCE.label())
    val d = decision
    return reasons.take(4).map { reason ->
        if (d == null) reason.label() else when (reason) {
            RecommendationReason.STRONG_CURRENT_TIME_AFFINITY ->
                "At this time of day, you finished ${d.candidate.time.completions} of ${d.candidate.time.starts} plays."
            RecommendationReason.HIGH_GLOBAL_AFFINITY ->
                "You finished ${d.candidate.global.completions} of ${d.candidate.global.starts} plays."
            RecommendationReason.DISCOVERY_PICK ->
                "Chosen through exploration · ${d.candidate.global.starts} previous plays."
            RecommendationReason.UNDER_EXPLORED ->
                "Limited listening history · ${d.candidate.global.starts} previous plays."
            else -> reason.label()
        }
    }
}

private fun Double.number(): String = String.format(Locale.ROOT, "%.3f", this)
private fun Double.signed(): String = String.format(Locale.ROOT, "%+.3f", this)
private fun PreferenceSnapshot.summary(): String =
    "${starts} starts · ${completions} completions · ${earlySkips} early skips · ${manualSelections} manual selections"

/** Called only when the user expands the song-specific report. No ranking or DB work here. */
internal fun RecommendationDecisionSnapshot.detailedReport(): String = buildString {
    val c = candidate
    val b = breakdown
    if (rank != null) {
        appendLine(if (selectedForExploration) "EXPLORATION PICK" else "RANKED PICK")
        appendLine("Evidence at selection · Rank in recommendation batch: $rank")
    } else {
        appendLine("CURRENT ASSESSMENT")
        appendLine("Original selection details unavailable. This is not a reconstruction.")
    }
    appendLine("Time: $timestamp")
    appendLine("Time bucket: ${timeBucket.name.replace('_', ' ').lowercase(Locale.ROOT)}")
    outputClass?.let { appendLine("Audio output: ${it.name.lowercase(Locale.ROOT)}") }
    appendLine("Offline-only policy: ${if (offlineOnly) "On" else "Off"}")
    appendLine()
    appendLine("LISTENING EVIDENCE")
    appendLine("Overall: ${c.global.summary()}")
    appendLine("Replays: ${c.global.replays} · Late skips: ${c.global.lateSkips}")
    appendLine("This time bucket: ${c.time.summary()}")
    appendLine("Artist: ${c.artistStats?.summary() ?: "Unavailable"}")
    appendLine("Album: ${c.albumStats?.summary() ?: "Unavailable"}")
    appendLine("Last recorded play: ${c.lastPlayedAt ?: "None"}")
    appendLine("Favorite: ${if (c.favorite) "Yes" else "No"}")
    appendLine()
    appendLine("RANKING SCORE")
    appendLine("Final score: ${score.finalScore.number()}")
    appendLine("Global affinity: ${b.globalAffinity.number()}")
    appendLine("Time affinity: ${b.timeAffinity.number()}")
    appendLine("Weighted global affinity: ${(0.40 * b.globalAffinity).signed()}")
    appendLine("Weighted time affinity: ${(0.30 * b.timeAffinity).signed()}")
    appendLine("Freshness: ${(0.10 * (1.0 - b.recencyPenalty.coerceIn(0.0, 1.0))).signed()}")
    appendLine("Diversity: ${(0.10 * (1.0 - (b.artistPenalty * 4).coerceIn(0.0, 1.0))).signed()}")
    appendLine("Exploration bonus: ${b.appliedExplorationBonus.signed()}")
    appendLine("Learned adjustment: ${b.learnedAdjustment.signed()}")
    appendLine("Feedback adjustment: ${b.feedbackAdjustment.signed()}")
    appendLine("Recent behavior adjustment: ${BehavioralPreferenceModel.recentAdjustment(c).signed()}")
    appendLine("Recency penalty: ${(-b.recencyPenalty).signed()}")
    appendLine("Artist repetition penalty: ${(-b.artistPenalty).signed()}")
    appendLine("Session skip penalty: ${(-b.sessionSkipPenalty).signed()}")
    appendLine("Sequential artist penalty: ${(-selectionPenalty).signed()}")
    appendLine()
    appendLine("EVIDENCE & MODEL")
    appendLine("Time evidence confidence: ${BehavioralPreferenceModel.confidence(c.time.starts, 5.0).number()} (not a probability)")
    appendLine("Learned blend weight: ${b.learnedWeight.number()}")
    if (model != null && b.learnedWeight > 0.0) {
        appendLine("Model expected reward: ${model.expectedReward.number()}")
        appendLine("Model uncertainty: ${model.uncertainty.number()} (not a calibrated probability)")
        appendLine("Strongest signed feature terms (raw linear reward, before clipping and blending):")
        val terms = model.detailedContributions()
        if (terms.isEmpty()) appendLine("No significant feature terms available.")
        terms.forEach { appendLine("${it.featureName.replace('_', ' ')}: ${it.value.signed()}") }
    } else {
        appendLine("Heuristic ranking · No learned adjustment applied.")
        appendLine("Under-observation signal: ${(1.0 / (1.0 + c.global.starts.coerceAtLeast(0))).number()}")
    }
    if (rank != null) {
        appendLine()
        appendLine("Selection also uses seeded sampling; scores are not selection probabilities.")
    }
}.trimEnd()
