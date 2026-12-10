package dev.behradhz.meowzix.data.recommendation

import dev.behradhz.meowzix.core.model.SourceAvailability
import dev.behradhz.meowzix.data.db.*
import dev.behradhz.meowzix.domain.history.ListeningEventSemantics
import dev.behradhz.meowzix.domain.history.TimeBucket
import dev.behradhz.meowzix.domain.recommendation.*
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.exp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Historical binding retained. All Smart queues and sections share the same local model/ranking. */
@Singleton
class HeuristicRecommendationEngine @Inject constructor(
    private val recommendationDao: RecommendationDao,
    private val historyDao: HistoryDao,
    private val audioFeatureExtractor: AudioFeatureExtractor,
    private val settings: SettingsRepository,
    private val personalizationModel: PersonalizationModel,
    private val feedbackRepository: RecommendationFeedbackRepository,
    private val audioOutputContext: AndroidAudioOutputContext? = null,
) : RecommendationEngine {
    private val sectionGenerator = RecommendationSectionGenerator()
    private var explanationModelStamp: Pair<Long, Long>? = null
    private fun invalidateExplanationsIfChanged(state: PersonalizationModelState) = synchronized(explanationCache) {
        val stamp = state.historyFloorVersion to state.trainedAtEpochMs
        if (explanationModelStamp != stamp) { explanationCache.clear(); explanationModelStamp = stamp }
    }
    private val explanationCache = object : LinkedHashMap<UUID, Pair<Instant, List<RecommendationReason>>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<UUID, Pair<Instant, List<RecommendationReason>>>?): Boolean = size > 300
    }

    override suspend fun generate(allowedTrackIds: List<UUID>?, currentTrackId: UUID?, timeBucket: TimeBucket, seed: Long): SmartQueue =
        withContext(Dispatchers.Default) {
            val ranked = rank(allowedTrackIds, currentTrackId, timeBucket, seed)
            val items = sectionGenerator.diverseOrder(ranked.pool, seed, ranked.pool.size, ranked.explorationPercent, ranked.artistAlpha)
            remember(items)
            val finalScores = items.associate { it.trackId to it.score.finalScore }
            val candidatesById = ranked.pool.associateBy { it.candidate.trackId }
            val decisions = items.mapIndexed { index, item ->
                item.trackId to ranked.snapshot(candidatesById.getValue(item.trackId), item, index + 1)
            }.toMap()
            SmartQueue(items.map { it.trackId }, ranked.pool.associate { candidate ->
                candidate.candidate.trackId to candidate.breakdown.copy(total = finalScores.getValue(candidate.candidate.trackId))
            }, ranked.eligibleTrackIds, explorationTrackIds = items.filter { it.selectedForExploration }
                .mapTo(hashSetOf()) { it.trackId }, decisionSnapshots = decisions)
        }

    /** The Home UI renders only Made for you, so skip all other section construction. */
    override suspend fun forYouNow(currentTrackId: UUID?, seed: Long): List<RecommendationItem> =
        withContext(Dispatchers.Default) {
            val ranked = rank(null, currentTrackId, null, seed)
            sectionGenerator.diverseOrder(ranked.pool, seed, RecommendationConfig.SECTION_SIZE, ranked.explorationPercent, ranked.artistAlpha)
                .also(::remember)
        }

    override suspend fun sections(currentTrackId: UUID?, seed: Long): List<RecommendationSection> = withContext(Dispatchers.Default) {
        val ranked = rank(null, currentTrackId, null, seed)
        val anchors = ranked.anchors.sortedByDescending { it.recent.strength + if (it.candidate.trackId == currentTrackId) 1.0 else 0.0 }.take(2)
        val sections = sectionGenerator.sections(ranked.pool, ranked.context, seed, anchors,
            explorationPercent = ranked.explorationPercent, artistAlpha = ranked.artistAlpha)
        remember(sections.flatMap { it.items })
        sections
    }

    override suspend fun continueTheVibe(anchorTrackId: UUID, limit: Int): List<RecommendationItem> = withContext(Dispatchers.Default) {
        val ranked = rank(null, anchorTrackId, null, System.nanoTime(), anchorTrackId)
        val anchor = ranked.anchors.firstOrNull { it.candidate.trackId == anchorTrackId } ?: return@withContext emptyList()
        sectionGenerator.continueTheVibe(ranked.pool, anchor, ranked.context, System.nanoTime(), limit).also(::remember)
    }

    override suspend fun whyThisSong(trackId: UUID): List<RecommendationReason> = withContext(Dispatchers.Default) {
        if (!settings.recommendationPreferenceSettings.first().smartRecommendationsEnabled) return@withContext emptyList()
        val currentState = safely { personalizationModel.state() }
        if (currentState != null) invalidateExplanationsIfChanged(currentState)
        synchronized(explanationCache) { explanationCache[trackId] }?.takeIf { Instant.now().epochSecond - it.first.epochSecond < 1_800 }?.let { return@withContext it.second }
        val ranked = rank(listOf(trackId), null, null, 0L)
        ranked.pool.firstOrNull { it.candidate.trackId == trackId }?.item?.score?.reasons.orEmpty()
    }

    override suspend fun assessTrack(trackId: UUID): RecommendationDecisionSnapshot? = withContext(Dispatchers.Default) {
        val ranked = rank(listOf(trackId), null, null, 0L, assessmentOnly = true)
        val candidate = ranked.pool.firstOrNull { it.candidate.trackId == trackId } ?: return@withContext null
        ranked.snapshot(candidate, candidate.item, null)
    }

    private suspend fun rank(allowedTrackIds: List<UUID>?, currentTrackId: UUID?, bucketOverride: TimeBucket?, seed: Long, anchorId: UUID? = null, assessmentOnly: Boolean = false): RankedPool {
        val now = Instant.now()
        val time = ListeningEventSemantics.timeContext(now, ZoneId.systemDefault())
        val preferences = settings.recommendationPreferenceSettings.first()
        if (!preferences.smartRecommendationsEnabled) {
            synchronized(explanationCache) { explanationCache.clear() }
            return RankedPool(
                emptyList(), emptyList(),
                RecommendationContext(time.localHour, time.dayOfWeek.value, time.isWeekend, time.bucket, now),
            )
        }
        val feedbackEffects = safely { feedbackRepository.snapshot(now) }?.effects(now).orEmpty()
        val state = safely { personalizationModel.state() } ?: PersonalizationModelState()
        invalidateExplanationsIfChanged(state)
        val recent = historyDao.recommendationWindow(now.minusSeconds(28L * 86_400).toEpochMilli(), state.historyFloorVersion, 5_000)
        val starts = recent.filter { it.type == "PLAY_STARTED" }
        val recentIds = starts.take(20).mapNotNull { it.trackId.uuid() }
        val positiveIds = recent.filter { it.type in setOf("MANUAL_SELECTED", "REPLAYED", "PLAY_COMPLETED") }
            .mapNotNull { it.trackId.uuid() }.distinct().take(12)
        val feedbackPriorities = feedbackEffects.filterValues { it.moreLikeThis }.keys.toList()
        val priorities = (feedbackPriorities + recentIds + positiveIds + recommendationDao.favoriteTrackIds(96).mapNotNull { it.uuid() } +
            recommendationDao.preferredTrackIds(96).mapNotNull { it.uuid() }).distinct()
        // IDs are cheap to enumerate; only <=800 complete candidates/features are ever hydrated/scored.
        val offlineOnly = settings.networkPlaybackSettings.first().offlineMode
        val explorationPercent = preferences.explorationPercent.coerceIn(0, 50)
        val artistAlpha = settings.playbackPreferenceSettings.first().artistShuffleAlpha.toDouble()
        val eligibleIds = recommendationDao.eligibleTrackIds(offlineOnly).mapNotNull { it.uuid() }
        val eligible = eligibleIds.toHashSet()
        val scoped = (allowedTrackIds ?: eligibleIds).distinct().filter { it in eligible }
        val allowed = (if (scoped.size > 1) scoped.filterNot { it == currentTrackId } else scoped)
            .filterNot { feedbackEffects[it]?.excluded == true }
        // Reserve discovery candidates from the complete eligible set, not only the random
        // 800-track sample. Exposure counts advance this window after each first play.
        val unplayed = if (explorationPercent > 0 && allowed.size > RecommendationConfig.CANDIDATE_LIMIT) {
            recommendationDao.unplayedTrackIds().mapNotNull { it.uuid() }
        } else emptyList()
        val ids = reduceRecommendationCandidateIds(allowed, priorities, RecommendationConfig.CANDIDATE_LIMIT,
            seed, unplayed, explorationPercent)
        val hydrationIds = (ids + recentIds + listOfNotNull(currentTrackId, anchorId) + positiveIds.take(2) + feedbackPriorities.take(8)).distinct()
        if (hydrationIds.isEmpty()) return RankedPool(emptyList(), emptyList(), RecommendationContext(time.localHour, time.dayOfWeek.value, time.isWeekend, time.bucket, now))
        val strings = hydrationIds.map(UUID::toString)
        val tracks = recommendationDao.tracksByIds(strings)
        val trackById = tracks.associateBy { it.id }
        val sources = recommendationDao.activeSourcesForTracks(strings).groupBy { it.trackId }
        val global = recommendationDao.trackStatsForTracks(strings).associateBy { it.trackId }
        val bucket = bucketOverride ?: time.bucket
        val temporal = recommendationDao.timeStatsForTracks(strings, bucket.name).associateBy { it.trackId }
        val aggregates = recommendationDao.artistAlbumStats()
        val artistStats = aggregates.filter { !it.artist.isNullOrBlank() }.groupBy { it.artist!! }.mapValues { (_, rows) -> rows.fold(PreferenceSnapshot()) { stats, row -> stats + row.snapshot() } }
        val albumStats = aggregates.mapNotNull { row -> CausalTrainingDataset.albumKey(row.artist, row.album)?.let { it to row.snapshot() } }.toMap()
        // Match causal training: sequence features describe one active session, not yesterday's skips.
        val sessionId = recent.firstOrNull()?.takeIf {
            now.toEpochMilli() - it.occurredAtEpochMs in 0L..ListeningEventSemantics.SESSION_TIMEOUT_MS
        }?.sessionId
        val sessionStarts = starts.filter { it.sessionId == sessionId }.take(20)
        val outcomes = recent.filter { it.sessionId == sessionId && it.type in CausalTrainingDataset.finalTypes }
        val sessionStartedAt = if (sessionId != null) historyDao.sessionStartedAt(sessionId) else null
        val elapsedMs = sessionStartedAt?.let { startedAt ->
            (now.toEpochMilli() - startedAt).coerceAtLeast(0L)
        }
        val context = RecommendationContext(time.localHour, time.dayOfWeek.value, time.isWeekend, bucket, now,
            sessionId?.uuid(), sessionId?.let { historyDao.sessionPosition(it, state.historyFloorVersion) } ?: 0,
            sessionStarts.mapNotNull { it.trackId.uuid() }, sessionStarts.map { trackById[it.trackId]?.normalizedArtist ?: "" },
            outcomes.takeWhile { it.type == "SKIPPED_EARLY" }.size, currentTrackId, anchorId,
            outputClass = audioOutputContext?.currentClass(), offlineOnly = offlineOnly,
            offlineOnlyKnown = true, sessionElapsedMs = elapsedMs)
        val audio = recommendationDao.compatibleAudioVectorsForTracks(strings, audioFeatureExtractor.extractorName,
            audioFeatureExtractor.extractorVersion, audioFeatureExtractor.schemaVersion).mapNotNull { row ->
            val vector = try { AudioFeatureVectorCodec.decode(row.vectorBlob, AudioVectorFormat.valueOf(row.vectorFormat)) } catch (_: Exception) { null }
            vector?.takeIf(AudioFeatureSchema::isCompatible)?.let { row.trackId to it }
        }.toMap()
        // Reuse the bounded 28-day event window to compute recent evidence once per track.
        // No extra Room queries or work on the playback-position tick.
        val sevenDaysMs = 7.0 * 86_400_000.0
        val byTrack = recent.groupBy { it.trackId }
        val recentEvidence = byTrack.mapValues { (_, events) ->
            fun decayed(type: String) = events.asSequence().filter { it.type == type }.sumOf {
                exp(-(now.toEpochMilli() - it.occurredAtEpochMs).coerceAtLeast(0L) / sevenDaysMs)
            }
            RecentPositiveEvidence(decayed("MANUAL_SELECTED"), decayed("REPLAYED"), decayed("PLAY_COMPLETED"))
        }
        val recentNegative = byTrack.mapValues { (_, events) ->
            events.asSequence().filter { it.type == "SKIPPED_EARLY" || it.type == "SKIPPED_LATE" }
                .sumOf {
                    val weight = if (it.type == "SKIPPED_EARLY") 1.0 else 0.35
                    weight * exp(-(now.toEpochMilli() - it.occurredAtEpochMs).coerceAtLeast(0L) / sevenDaysMs)
                }.coerceAtMost(1.0)
        }
        val candidates = tracks.map { track ->
            val trackSources = sources[track.id].orEmpty()
            val stats = global[track.id]
            val timeStats = temporal[track.id]
            SmartCandidate(UUID.fromString(track.id), track.normalizedArtist, track.favorite, track.hidden,
                trackSources.isNotEmpty(), trackSources.any { it.availability == SourceAvailability.AVAILABLE_LOCAL && (!it.localPath.isNullOrBlank() || !it.contentUri.isNullOrBlank()) },
                stats?.snapshot() ?: PreferenceSnapshot(), timeStats?.snapshot() ?: PreferenceSnapshot(),
                stats?.lastPlayedAtEpochMs?.let(Instant::ofEpochMilli), track.normalizedArtist?.let(context.recentArtistIds::indexOf)?.takeIf { it >= 0 },
                byTrack[track.id].orEmpty().count { it.sessionId == sessionId && it.type == "SKIPPED_EARLY" && it.occurredAtEpochMs >= now.minusSeconds(1_800).toEpochMilli() },
                artistStats = track.normalizedArtist?.let(artistStats::get),
                albumStats = CausalTrainingDataset.albumKey(track.normalizedArtist, track.album)?.let(albumStats::get),
                recentPositive = recentEvidence[track.id]?.strength ?: 0.0,
                recentNegative = recentNegative[track.id] ?: 0.0)
        }
        val valid = CandidateGenerator.generate(candidates.filter { it.trackId in ids }, currentTrackId, offlineOnly)
        val anchorCandidates = candidates.filter { it.trackId == anchorId || it.trackId in positiveIds.take(2) || it.trackId == currentTrackId }
        val scoring = if (assessmentOnly) valid else (valid + anchorCandidates).distinctBy { it.trackId }
        currentCoroutineContext().ensureActive()
        val featureVectors = scoring.map { candidate ->
            currentCoroutineContext().ensureActive()
            val track = trackById.getValue(candidate.trackId.toString())
            TrackFeatures(candidate.trackId, PersonalizationFeatureVectorizer.vectorize(context, TrackPersonalizationFeatures(
                candidate.trackId, track.normalizedArtist, track.favorite, track.durationMs, audio[track.id],
                candidate.global, candidate.time, candidate.lastPlayedAt, track.normalizedArtist?.let(artistStats::get),
                CausalTrainingDataset.albumKey(track.normalizedArtist, track.album)?.let(albumStats::get),
                metadata = CanonicalTrackMetadata.fromLibrary(
                    candidate.trackId, track.normalizedTitle, track.normalizedArtist,
                    track.album, track.durationMs, track.createdAtEpochMs))))
        }
        val learned = safely { personalizationModel.score(context, featureVectors) }?.associateBy { it.trackId }.orEmpty()
        val ranked = scoring.map { candidate ->
            currentCoroutineContext().ensureActive()
            val track = trackById.getValue(candidate.trackId.toString())
            val (score, breakdown) = RecommendationRanking.score(
                candidate,
                context,
                learned[candidate.trackId],
                state.sampleCount,
                feedbackEffects[candidate.trackId] ?: RecommendationFeedbackEffect(),
                explorationPercent = explorationPercent,
            )
            RankedRecommendationCandidate(candidate, RecommendationItem(candidate.trackId, score),
                SimilarityProfile(track.normalizedArtist, track.album, audio[track.id]), track.title,
                recentEvidence[track.id] ?: RecentPositiveEvidence(),
                track.normalizedArtist?.let(artistStats::get)?.let { PersonalizationFeatureVectorizer.affinity(it) } ?: 0.0, breakdown,
                modelScore = learned[candidate.trackId])
        }
        val validSet = valid.mapTo(hashSetOf()) { it.trackId }
        return RankedPool(ranked.filter { it.candidate.trackId in validSet }, ranked.filter { it.candidate in anchorCandidates },
            context, allowed.toSet(), explorationPercent, artistAlpha, state.historyFloorVersion)
    }

    private fun remember(items: List<RecommendationItem>) = synchronized(explanationCache) {
        val now = Instant.now()
        items.forEach { explanationCache[it.trackId] = now to it.score.reasons }
    }
    private suspend fun <T> safely(block: suspend () -> T): T? = try { block() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
    private fun String.uuid(): UUID? = try { UUID.fromString(this) } catch (_: IllegalArgumentException) { null }
    private data class RankedPool(val pool: List<RankedRecommendationCandidate>, val anchors: List<RankedRecommendationCandidate>,
        val context: RecommendationContext, val eligibleTrackIds: Set<UUID> = emptySet(),
        val explorationPercent: Int = 0, val artistAlpha: Double = 0.8, val historyFloorVersion: Long = 0L) {
        fun snapshot(candidate: RankedRecommendationCandidate, item: RecommendationItem, rank: Int?) =
            RecommendationDecisionSnapshot(candidate.candidate, item.score, candidate.breakdown,
                candidate.modelScore, context.timestamp, context.timeBucket, rank, item.selectedForExploration,
                historyFloorVersion, context.outputClass, context.offlineOnly)
    }
}

private fun TrackPreferenceStatsEntity.snapshot() = PreferenceSnapshot(totalStarts, totalCompletions, earlySkips, manualSelections, replays, lateSkips)
private fun TrackTimePreferenceEntity.snapshot() = PreferenceSnapshot(starts, completions, earlySkips, manualSelections)
private fun ArtistAlbumPreferenceRow.snapshot() = PreferenceSnapshot(starts, completions, earlySkips, manualSelections, replays, lateSkips)
private operator fun PreferenceSnapshot.plus(other: PreferenceSnapshot) = PreferenceSnapshot(starts + other.starts, completions + other.completions,
    earlySkips + other.earlySkips, manualSelections + other.manualSelections, replays + other.replays, lateSkips + other.lateSkips)
