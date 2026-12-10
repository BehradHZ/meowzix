package dev.behradhz.meowzix.data.recommendation

import dev.behradhz.meowzix.domain.history.TimeBucket
import dev.behradhz.meowzix.domain.recommendation.*
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** All recommendation surfaces share the same installation-local selection policy. */
@Singleton
class ResearchRecommendationRouter @Inject constructor(
    private val ranker: HeuristicRecommendationEngine,
    private val study: ResearchStudy,
    private val providers: Set<@JvmSuppressWildcards GenerativeResearchProvider>,
) : RecommendationEngine {
    private data class Route(val engine: RecommendationEngine, val version: String,
        val enrollment: ResearchEnrollment?, val selection: ResearchEngineSelection)

    private suspend fun route(): Route {
        val enrollment = safely { study.enrollment.first()?.takeIf { study.collectionAllowed() } }
        // Missing, ambiguous, failing or not-ready providers never masquerade as treatment.
        val provider = if (enrollment != null) safely {
            providers.singleOrNull()?.takeIf { it.version.isNotBlank() && it.isReady() }
        } else null
        val selection = ResearchExperiment.select(enrollment, provider != null)
        return if (selection.arm == ResearchArm.GENERATIVE && provider != null)
            Route(provider.engine, provider.version, enrollment, selection)
        else Route(ranker, "ranker-" + RecommendationConfig.MODEL_VERSION, enrollment, selection)
    }

    private suspend fun <T> safely(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun <T> execute(block: suspend (RecommendationEngine) -> T): Pair<Route, T> {
        val selected = route()
        if (selected.selection.arm != ResearchArm.GENERATIVE) return selected to block(ranker)
        val result = safely { block(selected.engine) }
        val stillConsented = safely {
            study.collectionAllowed() && study.enrollment.first() == selected.enrollment
        } == true
        if (result != null && stillConsented) return selected to result
        // Failed/unavailable treatment is explicitly a ranker pilot/fallback, not a generated result.
        val fallback = selected.copy(engine = ranker, version = "ranker-" + RecommendationConfig.MODEL_VERSION,
            selection = selected.selection.copy(arm = ResearchArm.RANKER, pilot = true))
        return fallback to block(ranker)
    }

    private suspend fun record(route: Route, surface: String, items: List<UUID>, eligible: Int? = null,
        scores: Map<UUID, Double> = emptyMap()): ResearchDecisionReference? {
        val enrollment = route.enrollment ?: return null
        return try {
            study.recordDecision(enrollment, route.selection, route.version, surface, items, eligible, scores)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Research logging must never break ordinary playback.
            null
        }
    }

    override suspend fun generate(allowedTrackIds: List<UUID>?, currentTrackId: UUID?, timeBucket: TimeBucket, seed: Long): SmartQueue {
        val (route, result) = execute { it.generate(allowedTrackIds, currentTrackId, timeBucket, seed) }
        val decision = record(route, "smart_queue", result.trackIds, result.eligibleTrackIds.size,
            result.explanations.mapValues { it.value.total })
        return result.copy(researchDecision = decision)
    }

    override suspend fun sections(currentTrackId: UUID?, seed: Long): List<RecommendationSection> {
        val (route, result) = execute { it.sections(currentTrackId, seed) }
        result.forEach { section -> record(route, "section_" + section.kind.name, section.items.map { it.trackId },
            scores = section.items.associate { it.trackId to it.score.finalScore }) }
        return result
    }

    override suspend fun forYouNow(currentTrackId: UUID?, seed: Long): List<RecommendationItem> {
        val (route, result) = execute { it.forYouNow(currentTrackId, seed) }
        record(route, "for_you_now", result.map { it.trackId }, scores = result.associate { it.trackId to it.score.finalScore })
        return result
    }

    override suspend fun continueTheVibe(anchorTrackId: UUID, limit: Int): List<RecommendationItem> {
        val (route, result) = execute { it.continueTheVibe(anchorTrackId, limit) }
        record(route, "continue_the_vibe", result.map { it.trackId }, scores = result.associate { it.trackId to it.score.finalScore })
        return result
    }

    override suspend fun assessTrack(trackId: UUID): RecommendationDecisionSnapshot? =
        execute { it.assessTrack(trackId) }.second

    override suspend fun whyThisSong(trackId: UUID): List<RecommendationReason> =
        execute { it.whyThisSong(trackId) }.second
}
