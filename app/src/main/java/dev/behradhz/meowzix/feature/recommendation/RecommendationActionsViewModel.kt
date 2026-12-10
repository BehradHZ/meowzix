package dev.behradhz.meowzix.feature.recommendation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.behradhz.meowzix.core.model.Track
import dev.behradhz.meowzix.domain.library.MusicLibraryRepository
import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.playback.QueueRepository
import dev.behradhz.meowzix.domain.playback.ProgressiveQueue
import dev.behradhz.meowzix.domain.recommendation.PersonalizationMaintenance
import dev.behradhz.meowzix.domain.recommendation.PersonalizationModel
import dev.behradhz.meowzix.domain.recommendation.RecommendationDecisionSnapshot
import dev.behradhz.meowzix.domain.recommendation.RecommendationEngine
import dev.behradhz.meowzix.domain.recommendation.RecommendationFeedbackAction
import dev.behradhz.meowzix.domain.recommendation.RecommendationFeedbackRepository
import dev.behradhz.meowzix.domain.recommendation.RecommendationReason
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RecommendationActionState(
    val trackId: UUID? = null,
    val title: String = "",
    val loading: Boolean = false,
    val why: Boolean = false,
    /** True only for the morphing player-menu panel; it must not open a second dialog. */
    val inlineWhy: Boolean = false,
    val reasons: List<RecommendationReason> = emptyList(),
    val tracks: List<Track> = emptyList(),
    val error: String? = null,
    val feedbackNotice: String? = null,
    val feedbackTrackId: UUID? = null,
    val showInsights: Boolean = false,
    val insightsLoading: Boolean = false,
    val insightsText: String? = null,
    val decision: RecommendationDecisionSnapshot? = null,
    val decisionStatus: String? = null,
    val insightDecision: RecommendationDecisionSnapshot? = null,
)

@HiltViewModel
class RecommendationActionsViewModel @Inject constructor(
    private val engine: RecommendationEngine,
    private val library: MusicLibraryRepository,
    private val queue: QueueRepository,
    private val feedback: RecommendationFeedbackRepository,
    private val maintenance: PersonalizationMaintenance,
    private val settings: SettingsRepository,
    private val progressiveQueue: ProgressiveQueue,
    private val model: PersonalizationModel,
) : ViewModel() {
    private val _state = MutableStateFlow(RecommendationActionState())
    val state = _state.asStateFlow()
    private var load: Job? = null
    // One finished report per ViewModel; immutable decision identity prevents cross-occurrence reuse.
    private var lastDetailedDecision: RecommendationDecisionSnapshot? = null
    private var lastDetailedText: String? = null

    fun why(trackId: UUID, reasons: List<RecommendationReason>? = null, inlineMenu: Boolean = false) =
        open(trackId, true, reasons, inlineWhy = inlineMenu)
    fun whyForOccurrence(trackId: UUID, occurrenceId: UUID?, inlineMenu: Boolean = false) =
        open(trackId, true, inlineWhy = inlineMenu, queueEntry = true, occurrenceId = occurrenceId)
    fun continueVibe(trackId: UUID) = open(trackId, false)

    fun openInsights() {
        val previous = _state.value
        if (previous.loading || previous.insightsLoading) return
        load?.cancel()
        _state.value = if (previous.why) {
            previous.copy(showInsights = true, insightsLoading = true, error = null)
        } else {
            RecommendationActionState(showInsights = true, insightsLoading = true)
        }
        load = viewModelScope.launch {
            try {
                val trackId = previous.trackId
                val decision = if (previous.why && trackId != null &&
                    settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled) {
                    val saved = previous.insightDecision ?: previous.decision
                    saved?.takeIf { it.historyFloorVersion == model.state().historyFloorVersion }
                        ?: engine.assessTrack(trackId)
                } else null
                val report = when {
                    !previous.why -> maintenance.debugReport()
                    decision == null -> "No saved decision or current assessment is available for this song."
                    decision === lastDetailedDecision && lastDetailedText != null -> requireNotNull(lastDetailedText)
                    else -> withContext(Dispatchers.Default) { decision.detailedReport() }
                }
                ensureActive()
                if (decision != null) {
                    lastDetailedDecision = decision
                    lastDetailedText = report
                }
                _state.value = _state.value.copy(insightsLoading = false, insightsText = report, insightDecision = decision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                _state.value = _state.value.copy(insightsLoading = false, error = "Unable to build local insights.")
            }
        }
    }

    fun closeInlineInsights() {
        if (!_state.value.inlineWhy) return
        load?.cancel()
        _state.value = _state.value.copy(showInsights = false, insightsLoading = false, error = null)
    }

    fun moreLikeThis(trackId: UUID) {
        viewModelScope.launch {
            val fromInline = isInlineFor(trackId)
            if (!canSaveFeedback()) return@launch
            feedback.set(trackId, RecommendationFeedbackAction.MORE_LIKE_THIS)
            if (fromInline) {
                if (isInlineFor(trackId)) {
                    _state.value = _state.value.copy(feedbackNotice = "More like this saved", feedbackTrackId = trackId)
                }
            } else {
                open(trackId, false, feedbackNotice = "More like this saved", feedbackTrackId = trackId)
            }
        }
    }

    fun suggestLess(trackId: UUID) = setFeedback(trackId, RecommendationFeedbackAction.SUGGEST_LESS, "We'll suggest this less")
    fun snooze(trackId: UUID) = setFeedback(trackId, RecommendationFeedbackAction.SNOOZE, "Hidden from Smart suggestions for 24 hours")

    fun undoFeedback(trackId: UUID) {
        viewModelScope.launch {
            val fromInline = isInlineFor(trackId)
            feedback.undo(trackId)
            if (fromInline) {
                if (isInlineFor(trackId)) {
                    _state.value = _state.value.copy(
                        feedbackNotice = "Recommendation feedback removed", feedbackTrackId = null,
                    )
                }
            } else {
                _state.value = RecommendationActionState(feedbackNotice = "Recommendation feedback removed")
            }
        }
    }

    private suspend fun canSaveFeedback(): Boolean {
        if (settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled) return true
        val notice = "Enable Smart recommendations in Settings to save recommendation feedback."
        _state.value = if (_state.value.inlineWhy) {
            _state.value.copy(feedbackNotice = notice, feedbackTrackId = null)
        } else {
            RecommendationActionState(feedbackNotice = notice)
        }
        return false
    }

    private fun setFeedback(trackId: UUID, action: RecommendationFeedbackAction, notice: String) {
        viewModelScope.launch {
            val fromInline = isInlineFor(trackId)
            if (!canSaveFeedback()) return@launch
            feedback.set(trackId, action)
            if (fromInline) {
                if (isInlineFor(trackId)) {
                    _state.value = _state.value.copy(feedbackNotice = notice, feedbackTrackId = trackId)
                }
            } else {
                _state.value = RecommendationActionState(feedbackNotice = notice, feedbackTrackId = trackId)
            }
        }
    }

    private fun isInlineFor(trackId: UUID) =
        _state.value.inlineWhy && _state.value.trackId == trackId

    private fun open(
        trackId: UUID,
        why: Boolean,
        knownReasons: List<RecommendationReason>? = null,
        feedbackNotice: String? = null,
        feedbackTrackId: UUID? = null,
        inlineWhy: Boolean = false,
        queueEntry: Boolean = false,
        occurrenceId: UUID? = null,
    ) {
        load?.cancel()
        _state.value = RecommendationActionState(trackId = trackId, loading = true, why = why,
            inlineWhy = inlineWhy, feedbackNotice = feedbackNotice, feedbackTrackId = feedbackTrackId)
        // Capture the exact occurrence before any suspension; a duplicate track or a skip
        // must not cause another occurrence's decision to be substituted.
        val entry = occurrenceId?.let { id -> queue.queueState.value.items.firstOrNull { it.occurrenceId == id && it.id == trackId } }
        val captured = if (queueEntry) progressiveQueue.recommendationDecision(occurrenceId, trackId) else null
        load = viewModelScope.launch {
            try {
                val title = entry?.title ?: library.trackById(trackId)?.title ?: "This song"
                val result = if (why) {
                    val enabled = settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled
                    val decision = when {
                        !enabled -> null
                        captured != null -> captured.takeIf { it.historyFloorVersion == model.state().historyFloorVersion }
                        !queueEntry && knownReasons == null -> engine.assessTrack(trackId)
                        else -> null
                    }
                    val recordedExploration = enabled && queueEntry && captured == null && entry?.selectedForExploration == true
                    val reasons = when {
                        !enabled -> emptyList()
                        decision != null -> decision.reasons
                        recordedExploration -> listOf(RecommendationReason.DISCOVERY_PICK)
                        !queueEntry -> knownReasons.orEmpty().map {
                            if (it == RecommendationReason.DISCOVERY_PICK) RecommendationReason.UNDER_EXPLORED else it
                        }.distinct()
                        else -> emptyList()
                    }
                    val status = when {
                        !enabled -> "Smart recommendations are disabled."
                        decision?.rank != null -> if (decision.selectedForExploration) "Exploration pick · At selection" else "Ranked pick · At selection"
                        decision != null -> "Current assessment · Not a recorded selection"
                        recordedExploration -> "Exploration pick · Original score unavailable"
                        queueEntry -> "No saved recommendation decision for this queue entry."
                        else -> "Recommendation evidence · Original selection not recorded"
                    }
                    RecommendationActionState(trackId = trackId, title = title, why = true, inlineWhy = inlineWhy,
                        reasons = reasons, decision = decision, decisionStatus = status,
                        feedbackNotice = feedbackNotice, feedbackTrackId = feedbackTrackId)
                } else {
                    val ids = engine.continueTheVibe(trackId, 15).map { it.trackId }
                    val tracks = ids.mapNotNull { id -> ensureActive(); library.trackById(id) }
                    RecommendationActionState(trackId = trackId, title = title, tracks = tracks,
                        feedbackNotice = feedbackNotice, feedbackTrackId = feedbackTrackId)
                }
                ensureActive()
                _state.value = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                _state.value = RecommendationActionState(trackId = trackId, why = why, inlineWhy = inlineWhy,
                    error = "Unable to load suggestions. Try again.", feedbackNotice = feedbackNotice, feedbackTrackId = feedbackTrackId)
            }
        }
    }

    fun dismiss() { load?.cancel(); _state.value = RecommendationActionState() }

    fun play(trackId: UUID) {
        val ids = _state.value.tracks.map { it.id }
        if (trackId in ids) queue.replaceAndPlay(ids, trackId, PlaybackMode.ORDERED)
        dismiss()
    }

    fun playMix() { _state.value.tracks.firstOrNull()?.id?.let(::play) }
}
