package dev.behradhz.meowzix.domain.playback

import java.util.UUID
import dev.behradhz.meowzix.domain.recommendation.RecommendationDecisionSnapshot
import dev.behradhz.meowzix.domain.recommendation.ResearchDecisionReference
import dev.behradhz.meowzix.domain.recommendation.ResearchOccurrence
import javax.inject.Inject
import javax.inject.Singleton

enum class QueueItemOrigin {
    GENERATED,
    MANUAL,
}

enum class QueueGroupKind { ARTIST, ALBUM }

data class QueueGroup(val id: UUID, val kind: QueueGroupKind, val title: String)

enum class SmartFutureRevisionResult {
    APPLIED,
    NO_CHANGE,
    STALE,
    NOT_SMART,
}

/**
 * Owns the complete lightweight logical queue while Media3 only materializes a small sliding
 * window. Track ids identify canonical tracks, while the logical queue may intentionally contain
 * more than one occurrence of the same track (for example Play Next on the current/next item).
 *
 * Smart Shuffle provenance lives beside the logical queue, not in Compose/Media3. This lets a live
 * rerank mutate only automatically generated future entries while explicit user edits remain fixed.
 * [revision] changes only for logical queue/context mutations; Media3 window refill bookkeeping does
 * not invalidate an otherwise valid ranking result.
 */
@Singleton
class ProgressiveQueue @Inject constructor() {
    // Only the bounded, logged recommendation prefix is attributed. Manual edits invalidate it.
    private val researchOccurrences = mutableMapOf<UUID, ResearchOccurrence>()
    private var pendingResearchDecision: ResearchDecisionReference? = null

    // Local playback attribution is independent of research enrollment/consent.
    private val explorationOccurrences = mutableSetOf<UUID>()
    private val pendingExplorationTrackIds = mutableSetOf<UUID>()
    // Only the scored prefix of the active queue is retained. No report strings or model reruns.
    private val decisionOccurrences = mutableMapOf<UUID, RecommendationDecisionSnapshot>()
    private val pendingDecisions = mutableMapOf<UUID, RecommendationDecisionSnapshot>()

    @Synchronized
    fun recommendationDecision(occurrenceId: UUID?, trackId: UUID): RecommendationDecisionSnapshot? {
        if (occurrenceId == null || playbackMode != PlaybackMode.SMART_SHUFFLE ||
            occurrenceId in fixedOccurrences || occurrenceId in consumedFixedOccurrences) return null
        return decisionOccurrences[occurrenceId]?.takeIf { it.trackId == trackId }
    }

    private fun clearExplorationAttribution() {
        explorationOccurrences.clear()
        pendingExplorationTrackIds.clear()
        decisionOccurrences.clear()
        pendingDecisions.clear()
    }

    private fun attributeExplorationFuture(trackIds: Set<UUID>, decisions: Map<UUID, RecommendationDecisionSnapshot>) {
        if (playbackMode != PlaybackMode.SMART_SHUFFLE) return
        for (index in currentIndex + 1 until tracks.size) {
            if (origins[index] == QueueItemOrigin.GENERATED && tracks[index].id in trackIds) {
                explorationOccurrences += occurrenceIds[index]
            }
            if (isGeneratedContextEntry(index)) {
                decisions[tracks[index].id]?.takeIf { it.trackId == tracks[index].id && it.rank != null }
                    ?.let { decisionOccurrences[occurrenceIds[index]] = it }
            }
        }
        pendingExplorationTrackIds.addAll(pendingGeneratedIds.filter { it in trackIds })
        pendingGeneratedIds.forEach { id -> decisions[id]?.takeIf { it.trackId == id && it.rank != null }
            ?.let { pendingDecisions[id] = it } }
        invalidateSnapshot()
    }

    @Synchronized
    fun clearResearchAttribution() {
        researchOccurrences.clear()
        pendingResearchDecision = null
    }

    @Synchronized
    fun researchOccurrence(occurrenceId: UUID?, trackId: UUID): ResearchOccurrence? {
        if (occurrenceId == null || occurrenceId in fixedOccurrences) return null
        return researchOccurrences[occurrenceId]?.takeIf { it.trackId == trackId }
    }

    private fun attributeFuture(decision: ResearchDecisionReference?) {
        researchOccurrences.clear()
        pendingResearchDecision = decision
        if (decision == null) return
        for (index in currentIndex + 1 until tracks.size) {
            if (origins[index] == QueueItemOrigin.GENERATED) {
                decision.occurrence(tracks[index].id)?.let { researchOccurrences[occurrenceIds[index]] = it }
            }
        }
    }

    private val tracks = mutableListOf<PlayableTrack>()
    private val origins = mutableListOf<QueueItemOrigin>()
    private val occurrenceIds = mutableListOf<UUID>()
    private val groupIds = mutableListOf<UUID?>()
    private val groups = linkedMapOf<UUID, QueueGroup>()
    private val fixedOccurrences = linkedSetOf<UUID>()
    // A consumed Play Next occurrence must never be reused as a fresh Next entry.
    private val consumedFixedOccurrences = hashSetOf<UUID>()
    private val trackIds = hashSetOf<UUID>()
    private var currentIndex = -1
    private var materializedStartIndex = 0
    private var materializedEndExclusive = 0
    private var playbackMode = PlaybackMode.ORDERED
    private var repeatMode = RepeatMode.OFF
    private var shuffleSeed: Long? = null
    // Candidate pool is lightweight; Media3 receives its own, smaller materialization window.
    private var sourceTrackIds: List<UUID> = emptyList()
    private var pendingGeneratedIds: List<UUID> = emptyList()
    private var generatedStarted = 0
    // Generated tracks before (or at) the originally selected song do not count
    // toward the 90-song continuation threshold.
    private var generatedStartBaseline = 0
    // A new Smart cycle may accept an initial ranking; automatic advancement commits it.
    private var smartRerankAllowed = false
    private var nextGenerationAt = 90
    private var generationEpoch = 0L
    private var generatedRefillInFlight: GeneratedQueueBatch? = null
    private var generationEnabled = false
    private var revision = 0L

    private var cachedSnapshot: ProgressiveQueueSnapshot? = null

    @Synchronized
    fun start(
        orderedTracks: List<PlayableTrack>,
        requestedStartIndex: Int,
        mode: PlaybackMode,
        repeat: RepeatMode,
        seed: Long? = null,
        sourceIds: List<UUID> = emptyList(),
        pendingIds: List<UUID> = emptyList(),
        futureOccurrenceIds: List<UUID>? = null,
    ): QueueWindowPlan {
        require(orderedTracks.isNotEmpty()) { "Progressive queue requires at least one track" }
        clearResearchAttribution()
        clearExplorationAttribution()
        // An explicit queued occurrence survives starting any other Library/Next song.
        // Only *unplayed future* manual occurrences survive a new Library context.
        // Current/history entries can never re-enter the user's pending Queue.
        val fixed = tracks.indices.filter { it > currentIndex && occurrenceIds[it] in fixedOccurrences }
            .map { RetainedFixed(tracks[it], occurrenceIds[it], groupIds[it]) }
        // Keep the identity of each unchanged Next entry across a listening-context
        // selection. Regenerating UUIDs for every row made the UI animate the entire
        // list as though its order had changed, even when the order was identical.
        val previousNextOccurrences = tracks.indices
            .filter {
                it > currentIndex && origins[it] == QueueItemOrigin.GENERATED &&
                    occurrenceIds[it] !in consumedFixedOccurrences
            }
            .groupBy({ tracks[it].id }, { occurrenceIds[it] })
            .mapValues { (_, ids) -> ids.toMutableList() }
        val before = orderedTracks.take(requestedStartIndex.coerceIn(orderedTracks.indices) + 1)
        // An identical track ID in Next and explicit Queue denotes two independent
        // occurrences. Never remove one because the other exists.
        val after = orderedTracks.drop(before.size)
        require(futureOccurrenceIds == null || futureOccurrenceIds.size == after.size) {
            "Future occurrence IDs must match the selected Next suffix"
        }
        val savedGroups = groups.filterKeys { id -> fixed.any { it.groupId == id } }
        tracks.clear()
        tracks.addAll(before)
        tracks.addAll(fixed.map { it.track })
        tracks.addAll(after)
        occurrenceIds.clear()
        occurrenceIds.addAll(List(before.size) { UUID.randomUUID() })
        occurrenceIds.addAll(fixed.map { it.occurrenceId })
        occurrenceIds.addAll(after.mapIndexed { index, track ->
            futureOccurrenceIds?.get(index) ?: run {
                val old = previousNextOccurrences[track.id]
                if (old.isNullOrEmpty()) UUID.randomUUID() else old.removeAt(0)
            }
        })
        groupIds.clear()
        groupIds.addAll(List(before.size) { null })
        groupIds.addAll(fixed.map { it.groupId })
        groupIds.addAll(List(after.size) { null })
        groups.clear()
        groups.putAll(savedGroups)
        fixedOccurrences.clear()
        fixedOccurrences.addAll(fixed.map { it.occurrenceId })
        consumedFixedOccurrences.clear()
        origins.clear()
        origins.addAll(List(before.size) { index ->
            if (index == before.lastIndex && mode == PlaybackMode.SMART_SHUFFLE)
                QueueItemOrigin.MANUAL else QueueItemOrigin.GENERATED
        })
        origins.addAll(List(fixed.size) { QueueItemOrigin.MANUAL })
        origins.addAll(List(after.size) { QueueItemOrigin.GENERATED })
        generationEnabled = sourceIds.isNotEmpty()
        sourceTrackIds = sourceIds.toList()
        pendingGeneratedIds = pendingIds.toList()
        generatedStarted = 0
        nextGenerationAt = 90
        generationEpoch++
        generatedRefillInFlight = null
        trackIds.clear()
        trackIds.addAll(tracks.map(PlayableTrack::id))
        currentIndex = before.lastIndex
        generatedStartBaseline = (0..currentIndex).count(::isGeneratedContextEntry)
        smartRerankAllowed = mode == PlaybackMode.SMART_SHUFFLE
        // Playback selection is not a pending manual Queue insertion.
        playbackMode = mode
        repeatMode = repeat
        shuffleSeed = seed
        bumpRevision()
        return resetWindowLocked()
    }

    @Synchronized
    fun restore(
        orderedTrackIds: List<UUID>,
        availableTracks: Map<UUID, PlayableTrack>,
        requestedCurrentIndex: Int,
        requestedMaterializedStartIndex: Int,
        requestedMaterializedEndExclusive: Int,
        mode: PlaybackMode,
        repeat: RepeatMode,
        seed: Long?,
        requestedOrigins: List<QueueItemOrigin>? = null,
        sourceIds: List<UUID> = emptyList(),
        pendingIds: List<UUID> = emptyList(),
        generatedStartedCount: Int = 0,
        nextGenerationThreshold: Int = 90,
        requestedOccurrenceIds: List<UUID>? = null,
        requestedGroupIds: List<UUID?>? = null,
        requestedGroups: List<QueueGroup> = emptyList(),
        requestedExplorationOccurrences: Set<UUID> = emptySet(),
        requestedPendingExplorationTrackIds: Set<UUID> = emptySet(),
        requestedConsumedOccurrenceIds: Set<UUID> = emptySet(),
        requestedFixedCurrentOccurrenceId: UUID? = null,
    ): Boolean {
        clearResearchAttribution()
        clearExplorationAttribution()
        val restoredOrigins = requestedOrigins ?: QueueProvenanceRestoreHints.consume(orderedTrackIds)
        // Missing provenance must never mark all future tracks as manually queued.
        val fallbackOrigin = QueueItemOrigin.GENERATED
        // Missing earlier songs must not silently shift the restored cursor
        // to a different Queue occurrence.
        val indexedRestored = orderedTrackIds.mapIndexedNotNull { index, id ->
            availableTracks[id]?.let { track ->
                index to RestoredEntry(
                    track,
                    restoredOrigins?.getOrNull(index) ?: fallbackOrigin,
                    requestedOccurrenceIds?.getOrNull(index) ?: UUID.randomUUID(),
                    requestedGroupIds?.getOrNull(index),
                )
            }
        }
        val restored = indexedRestored.map { it.second }
        if (restored.isEmpty()) {
            clearLocked()
            return false
        }
        tracks.clear()
        tracks.addAll(restored.map { it.track })
        origins.clear()
        origins.addAll(restored.map { it.origin })
        fixedOccurrences.clear()
        consumedFixedOccurrences.clear()
        occurrenceIds.clear()
        occurrenceIds.addAll(restored.map { it.occurrenceId })
        consumedFixedOccurrences.addAll(requestedConsumedOccurrenceIds.intersect(occurrenceIds.toSet()))
        groupIds.clear()
        groupIds.addAll(restored.map { it.groupId })
        groups.clear()
        requestedGroups.filter { it.id in groupIds }.forEach { groups[it.id] = it }
        trackIds.clear()
        trackIds.addAll(tracks.map(PlayableTrack::id))
        val requested = requestedCurrentIndex.coerceIn(orderedTrackIds.indices)
        currentIndex = indexedRestored.indexOfFirst { it.first == requested }.takeIf { it >= 0 }
            ?: indexedRestored.indexOfFirst { it.first > requested }.takeIf { it >= 0 }
            ?: tracks.lastIndex
        for (index in currentIndex + 1 until tracks.size) {
            if (origins[index] == QueueItemOrigin.MANUAL && occurrenceIds[index] !in consumedFixedOccurrences) {
                fixedOccurrences += occurrenceIds[index]
            }
        }
        if (requestedFixedCurrentOccurrenceId == occurrenceIds[currentIndex] &&
            origins[currentIndex] == QueueItemOrigin.MANUAL && requestedFixedCurrentOccurrenceId !in consumedFixedOccurrences
        ) {
            fixedOccurrences += occurrenceIds[currentIndex]
        }
        // Previous entries belong to history. Preserve explicit provenance on
        // the selected entry, but never treat it as a pending fixed occurrence.
        for (index in 0 until currentIndex) origins[index] = QueueItemOrigin.GENERATED
        materializedStartIndex = indexedRestored.count { it.first < requestedMaterializedStartIndex }
            .coerceIn(0, currentIndex)
        materializedEndExclusive = indexedRestored.count { it.first < requestedMaterializedEndExclusive }
            .coerceIn(currentIndex + 1, tracks.size)
        playbackMode = mode
        repeatMode = repeat
        shuffleSeed = seed
        generationEnabled = sourceIds.isNotEmpty()
        sourceTrackIds = sourceIds.toList()
        pendingGeneratedIds = pendingIds.toList()
        generatedStarted = generatedStartedCount.coerceAtLeast(0)
        generatedStartBaseline = ((0..currentIndex).count(::isGeneratedContextEntry) - generatedStarted).coerceAtLeast(0)
        if (mode == PlaybackMode.SMART_SHUFFLE) {
            explorationOccurrences.addAll(requestedExplorationOccurrences)
            pendingExplorationTrackIds.addAll(requestedPendingExplorationTrackIds)
        }
        smartRerankAllowed = false // Restored cycles already have a committed Next order.
        nextGenerationAt = nextGenerationThreshold.coerceAtLeast(90)
        generationEpoch++
        generatedRefillInFlight = null
        normalizePendingQueueLocked()
        bumpRevision()
        return true
    }

    private data class RetainedFixed(val track: PlayableTrack, val occurrenceId: UUID, val groupId: UUID?)

    @Synchronized
    fun consumeCurrentFixed(): Boolean =
        consumeFixedOccurrence(occurrenceIds.getOrNull(currentIndex))

    /**
     * Consume a manual Queue occurrence once it actually begins playback. Retain
     * the occurrence in session history, but remove its pending/manual provenance
     * permanently: it must not be carried to the next playlist or relabelled
     * as Queue after navigating backward.
     */
    @Synchronized
    fun consumeFixedOccurrence(occurrenceId: UUID?): Boolean {
        if (occurrenceId == null || !fixedOccurrences.remove(occurrenceId)) return false
        consumedFixedOccurrences += occurrenceId
        researchOccurrences.remove(occurrenceId)
        val index = occurrenceIds.indexOf(occurrenceId)
        if (index >= 0) {
            origins[index] = QueueItemOrigin.GENERATED
            groupIds[index] = null
            pruneGroups()
        }
        bumpRevision()
        return true
    }

    @Synchronized
    fun isFixedOccurrence(index: Int): Boolean =
        occurrenceIds.getOrNull(index)?.let { it in fixedOccurrences } == true

    @Synchronized
    fun hasFixedFuture(): Boolean = tracks.indices.any {
        it > currentIndex && occurrenceIds[it] in fixedOccurrences
    }

    private data class RestoredEntry(
        val track: PlayableTrack,
        val origin: QueueItemOrigin,
        val occurrenceId: UUID,
        val groupId: UUID?,
    )

    @Synchronized
    fun clear() = clearLocked()

    @Synchronized
    fun snapshot(): ProgressiveQueueSnapshot? = cachedSnapshot ?: snapshotLocked()?.also {
        cachedSnapshot = it
    }

    @Synchronized
    fun updateCurrent(mediaId: String?): Boolean {
        val id = mediaId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return false
        if (tracks.getOrNull(currentIndex)?.id == id) return true
        val forwardIndex = (currentIndex + 1 until tracks.size).firstOrNull { tracks[it].id == id }
        val backwardIndex = (currentIndex - 1 downTo 0).firstOrNull { tracks[it].id == id }
        val index = forwardIndex ?: backwardIndex ?: return false
        if (index != currentIndex) {
            noteGeneratedTransition(index)
            currentIndex = index
            bumpRevision()
        }
        return true
    }

    @Synchronized
    fun updateCurrentFromWindowIndex(windowIndex: Int, expectedMediaId: String? = null): Boolean {
        if (windowIndex < 0) return false
        val logicalIndex = materializedStartIndex + windowIndex
        if (logicalIndex !in tracks.indices || logicalIndex >= materializedEndExclusive) return false
        // A Media3 timeline mutation can move a window index before our logical snapshot
        // catches up. Never silently assign a different track's index to the current song.
        if (expectedMediaId != null && tracks[logicalIndex].id.toString() != expectedMediaId) return false
        if (logicalIndex != currentIndex) {
            noteGeneratedTransition(logicalIndex)
            currentIndex = logicalIndex
            bumpRevision()
        }
        return true
    }

    @Synchronized
    fun takeForwardBatchIfNeeded(): List<PlayableTrack> {
        if (tracks.isEmpty() || currentIndex < 0) return emptyList()
        val remainingAhead = materializedEndExclusive - currentIndex - 1
        if (remainingAhead > REFILL_THRESHOLD || materializedEndExclusive >= tracks.size) return emptyList()
        val oldEnd = materializedEndExclusive
        val newEnd = (oldEnd + REFILL_BATCH_SIZE).coerceAtMost(tracks.size)
        materializedEndExclusive = newEnd
        invalidateSnapshot()
        return tracks.subList(oldEnd, newEnd).toList()
    }

    @Synchronized
    fun trimMaterializedHistory(): Int {
        if (tracks.isEmpty() || currentIndex < 0) return 0
        val desiredStart = (currentIndex - PREVIOUS_WINDOW_SIZE).coerceAtLeast(0)
        if (desiredStart <= materializedStartIndex) return 0
        val removed = desiredStart - materializedStartIndex
        materializedStartIndex = desiredStart
        invalidateSnapshot()
        return removed
    }

    @Synchronized
    fun takeBackwardBatchIfNeeded(): List<PlayableTrack> {
        if (tracks.isEmpty() || currentIndex < 0 || materializedStartIndex == 0) return emptyList()
        val remainingBehind = currentIndex - materializedStartIndex
        if (remainingBehind > BACKWARD_REFILL_THRESHOLD) return emptyList()
        val oldStart = materializedStartIndex
        val newStart = (oldStart - REFILL_BATCH_SIZE).coerceAtLeast(0)
        materializedStartIndex = newStart
        invalidateSnapshot()
        return tracks.subList(newStart, oldStart).toList()
    }

    @Synchronized
    fun resetWindow(): QueueWindowPlan {
        check(tracks.isNotEmpty() && currentIndex >= 0) { "No active progressive queue" }
        return resetWindowLocked()
    }

    @Synchronized
    fun jumpTo(index: Int): QueueWindowPlan? {
        if (index !in tracks.indices) return null
        if (currentIndex != index) {
            noteGeneratedTransition(index)
            currentIndex = index
            bumpRevision()
        }
        return resetWindowLocked()
    }

    /**
     * Seek forward within the current listening session without discarding its
     * navigation history. Example: [A] B C D E, select C -> A B [C] D E.
     *
     * Skipped GENERATED occurrences become history, not future playback. Pending
     * fixed MANUAL Queue occurrences remain ahead of C in their original order:
     * [A] Q1 Q2 B C D -> A B [C] Q1 Q2 D.
     *
     * Preserve occurrence identities, shuffle permutation, candidate pool,
     * future refill cursor, and every track already in this session.
     */
    @Synchronized
    fun selectUpcomingNext(index: Int): QueueWindowPlan? {
        if (currentIndex !in tracks.indices ||
            index <= currentIndex ||
            index !in tracks.indices ||
            origins[index] != QueueItemOrigin.GENERATED
        ) return null

        val oldCurrent = currentIndex
        val historyIndices = (0..oldCurrent).toList()
        val skippedNext = (oldCurrent + 1 until index)
            .filter { origins[it] == QueueItemOrigin.GENERATED }
        val manualFuture = (oldCurrent + 1 until tracks.size)
            .filter { occurrenceIds[it] in fixedOccurrences }
        val remainingNext = (index + 1 until tracks.size)
            .filter { origins[it] == QueueItemOrigin.GENERATED }
        val arrangement = historyIndices + skippedNext + index + manualFuture + remainingNext
        check(arrangement.size == tracks.size) {
            "Next selection must preserve every track and occurrence in the session"
        }

        // Count traversed generated tracks before changing the logical indexes.
        noteGeneratedTransition(index)

        val reorderedTracks = arrangement.map(tracks::get)
        val reorderedOrigins = arrangement.map(origins::get)
        val reorderedOccurrences = arrangement.map(occurrenceIds::get)
        val reorderedGroups = arrangement.map(groupIds::get)

        tracks.clear()
        tracks.addAll(reorderedTracks)
        origins.clear()
        origins.addAll(reorderedOrigins)
        occurrenceIds.clear()
        occurrenceIds.addAll(reorderedOccurrences)
        groupIds.clear()
        groupIds.addAll(reorderedGroups)

        currentIndex = historyIndices.size + skippedNext.size
        bumpRevision()
        return resetWindowLocked()
    }

    @Synchronized
    fun insertNext(track: PlayableTrack): Boolean {
        if (tracks.isEmpty()) {
            tracks += track
            origins += QueueItemOrigin.GENERATED
            // The first item is Now Playing, not a pending fixed Queue occurrence.
            occurrenceIds += UUID.randomUUID()
            groupIds += null
            trackIds += track.id
            currentIndex = 0
            bumpRevision()
            return true
        }
        if (currentIndex !in tracks.indices) return false

        val insertionIndex = currentIndex + 1
        val duplicateRequested =
            tracks[currentIndex].id == track.id || tracks.getOrNull(insertionIndex)?.id == track.id
        if (duplicateRequested) {
            tracks.add(insertionIndex.coerceAtMost(tracks.size), track)
            origins.add(insertionIndex.coerceAtMost(origins.size), QueueItemOrigin.MANUAL)
            occurrenceIds.add(insertionIndex.coerceAtMost(occurrenceIds.size), UUID.randomUUID().also(fixedOccurrences::add))
            groupIds.add(insertionIndex.coerceAtMost(groupIds.size), null)
            trackIds += track.id
            normalizePendingQueueLocked()
            bumpRevision()
            return true
        }

        // Never move an already-listened occurrence out of session history when
        // the user manually queues the same song again. Future copies may be
        // promoted to Queue; past copies remain independently navigable.
        val existingIndex = (currentIndex + 1 until tracks.size)
            .firstOrNull { tracks[it].id == track.id } ?: -1
        val occurrence = if (existingIndex >= 0) occurrenceIds.removeAt(existingIndex) else UUID.randomUUID()
        val item = if (existingIndex >= 0) {
            origins.removeAt(existingIndex)
            groupIds.removeAt(existingIndex)
            tracks.removeAt(existingIndex).also {
                if (existingIndex < currentIndex) currentIndex -= 1
            }
        } else {
            trackIds += track.id
            track
        }
        val destination = (currentIndex + 1).coerceAtMost(tracks.size)
        tracks.add(destination, item)
        origins.add(destination, QueueItemOrigin.MANUAL)
        occurrenceIds.add(destination, occurrence)
        fixedOccurrences += occurrence
        researchOccurrences.remove(occurrence)
        groupIds.add(destination, null)
        pruneGroups()
        if (generationEnabled) pendingGeneratedIds = pendingGeneratedIds.filterNot { it == track.id }
        normalizePendingQueueLocked()
        bumpRevision()
        return true
    }

    @Synchronized
    fun append(track: PlayableTrack): Boolean {
        if (tracks.isEmpty()) {
            tracks += track
            origins += QueueItemOrigin.GENERATED
            occurrenceIds += UUID.randomUUID()
            groupIds += null
            trackIds += track.id
            currentIndex = 0
            bumpRevision()
            return true
        }
        if (currentIndex !in tracks.indices) return false
        if (tracks[currentIndex].id == track.id) {
            // Add to queue on the playing song queues a DIFFERENT occurrence, without
            // moving or consuming the current listening context.
            val destination = (currentIndex + 1 until origins.size)
                .firstOrNull { origins[it] == QueueItemOrigin.GENERATED } ?: tracks.size
            tracks.add(destination, track)
            origins.add(destination, QueueItemOrigin.MANUAL)
            occurrenceIds.add(destination, UUID.randomUUID().also(fixedOccurrences::add))
            groupIds.add(destination, null)
            normalizePendingQueueLocked()
            bumpRevision()
            return true
        }

        val existingIndex = (currentIndex + 1 until tracks.size)
            .firstOrNull { tracks[it].id == track.id } ?: -1
        val occurrence = if (existingIndex >= 0) occurrenceIds.removeAt(existingIndex) else UUID.randomUUID()
        val item = if (existingIndex >= 0) {
            origins.removeAt(existingIndex)
            groupIds.removeAt(existingIndex)
            tracks.removeAt(existingIndex).also {
                if (existingIndex < currentIndex) currentIndex -= 1
            }
        } else {
            trackIds += track.id
            track
        }
        // Explicit Queue always precedes automatic Next, even when playback is ORDERED
        // and no dynamic batch generation is active.
        val destination = (currentIndex + 1 until origins.size)
            .firstOrNull { origins[it] == QueueItemOrigin.GENERATED } ?: tracks.size
        tracks.add(destination, item)
        origins.add(destination, QueueItemOrigin.MANUAL)
        occurrenceIds.add(destination, occurrence)
        fixedOccurrences += occurrence
        researchOccurrences.remove(occurrence)
        groupIds.add(destination, null)
        pruneGroups()
        if (generationEnabled) pendingGeneratedIds = pendingGeneratedIds.filterNot { it == track.id }
        normalizePendingQueueLocked()
        bumpRevision()
        return true
    }

    /**
     * Remove exactly one occurrence. This lookup and the mutation share the
     * same lock so a concurrent queue revision cannot redirect a swipe to
     * another track (including duplicate copies of the same canonical ID).
     */
    @Synchronized
    fun removeOccurrence(occurrenceId: UUID): Boolean {
        val index = occurrenceIds.indexOf(occurrenceId)
        return index >= 0 && removeAt(index)
    }

    @Synchronized
    fun removeAt(index: Int): Boolean {
        if (index !in tracks.indices) return false
        val removingCurrent = index == currentIndex
        val removed = tracks.removeAt(index)
        origins.removeAt(index)
        val removedOccurrence = occurrenceIds.removeAt(index)
        fixedOccurrences.remove(removedOccurrence)
        consumedFixedOccurrences.remove(removedOccurrence)
        researchOccurrences.remove(removedOccurrence)
        groupIds.removeAt(index)
        pruneGroups()
        if (tracks.none { it.id == removed.id }) trackIds.remove(removed.id)
        if (tracks.isEmpty()) {
            clearLocked()
            return true
        }
        // Keep the logical-to-Media3 window mapping aligned after an in-place removal.
        // A removed off-window item must not require rebuilding the playing MediaItem.
        when {
            index < materializedStartIndex -> {
                materializedStartIndex--
                materializedEndExclusive--
            }
            index < materializedEndExclusive -> materializedEndExclusive--
        }
        currentIndex = when {
            removingCurrent -> index.coerceAtMost(tracks.lastIndex)
            index < currentIndex -> currentIndex - 1
            else -> currentIndex
        }
        bumpRevision()
        return true
    }

    /**
     * A verified missing Telegram source must not linger in Next/Queue as another
     * occurrence, nor be regenerated from a stale source candidate list.
     */
    @Synchronized
    fun removeUnavailableTrack(trackId: UUID): Boolean {
        val matches = tracks.indices.filter { tracks[it].id == trackId }
            .map { occurrenceIds[it] }
        matches.forEach { removeOccurrence(it) }
        val oldSources = sourceTrackIds.size
        val oldPending = pendingGeneratedIds.size
        sourceTrackIds = sourceTrackIds.filterNot { it == trackId }
        pendingGeneratedIds = pendingGeneratedIds.filterNot { it == trackId }
        if (matches.isEmpty() && (oldSources != sourceTrackIds.size ||
                oldPending != pendingGeneratedIds.size)) bumpRevision()
        return matches.isNotEmpty()
    }

    @Synchronized
    fun move(
        fromIndex: Int,
        toIndex: Int,
        requestedOrigin: QueueItemOrigin? = null,
    ): Boolean {
        if (fromIndex <= currentIndex || toIndex <= currentIndex ||
            fromIndex !in tracks.indices || toIndex !in tracks.indices
        ) return false
        // The drop lane is explicit: the first Next song may be promoted to the
        // end of Queue without a positional move. Existing callers retain the
        // destination row's lane when they omit requestedOrigin.
        val destinationOrigin = requestedOrigin ?: origins[toIndex]
        if (fromIndex == toIndex && origins[fromIndex] == destinationOrigin) return false
        // A manually reordered Next sequence is no longer an unmodified algorithmic selection.
        clearResearchAttribution()
        val moved = tracks.removeAt(fromIndex)
        origins.removeAt(fromIndex)
        val occurrence = occurrenceIds.removeAt(fromIndex)
        val oldGroup = groupIds.removeAt(fromIndex)
        val target = toIndex.coerceIn(currentIndex + 1, tracks.size)
        val newGroup = oldGroup.takeIf { destinationOrigin == QueueItemOrigin.MANUAL &&
            (groupIds.getOrNull(target - 1) == it || groupIds.getOrNull(target) == it) }
        tracks.add(target, moved)
        origins.add(target, destinationOrigin)
        occurrenceIds.add(target, occurrence)
        groupIds.add(target, newGroup)
        if (destinationOrigin == QueueItemOrigin.MANUAL) fixedOccurrences += occurrence
        else fixedOccurrences.remove(occurrence)
        pruneGroups()
        normalizePendingQueueLocked()
        bumpRevision()
        return true
    }

    @Synchronized
    fun retainCurrentOnly(): Boolean {
        val current = tracks.getOrNull(currentIndex) ?: return false
        clearResearchAttribution()
        clearExplorationAttribution()
        val currentOccurrence = occurrenceIds[currentIndex]
        tracks.clear()
        tracks += current
        origins.clear()
        origins += QueueItemOrigin.GENERATED
        occurrenceIds.clear()
        occurrenceIds += currentOccurrence
        groupIds.clear()
        groupIds += null
        groups.clear()
        fixedOccurrences.clear()
        trackIds.clear()
        trackIds += current.id
        currentIndex = 0
        materializedStartIndex = 0
        materializedEndExclusive = 1
        playbackMode = PlaybackMode.ORDERED
        repeatMode = RepeatMode.OFF
        shuffleSeed = null
        generationEnabled = false
        sourceTrackIds = emptyList()
        pendingGeneratedIds = emptyList()
        generationEpoch++
        generatedRefillInFlight = null
        generatedStarted = 0
        generatedStartBaseline = 1
        smartRerankAllowed = false
        consumedFixedOccurrences.clear()
        nextGenerationAt = 90
        bumpRevision()
        return true
    }

    /**
     * Fill a newly started one-track session after async catalog discovery. Unlike
     * changing playback mode, this permits the SAME mode and never replaces the
     * currently playing occurrence or any explicit manual Queue entries.
     */
    @Synchronized
    fun attachFutureToSingleTrack(
        expectedTrackId: UUID,
        future: List<PlayableTrack>,
        sourceIds: List<UUID>,
        pendingIds: List<UUID>,
        mode: PlaybackMode,
        expectedOccurrenceId: UUID? = null,
        seed: Long? = null,
        researchDecision: ResearchDecisionReference? = null,
        explorationTrackIds: Set<UUID> = emptySet(),
        decisionSnapshots: Map<UUID, RecommendationDecisionSnapshot> = emptyMap(),
    ): Boolean {
        if (currentIndex != 0 || tracks.firstOrNull()?.id != expectedTrackId ||
            (sourceTrackIds != listOf(expectedTrackId) && sourceTrackIds != sourceIds) ||
            playbackMode != mode ||
            (expectedOccurrenceId != null && occurrenceIds.firstOrNull() != expectedOccurrenceId) ||
            pendingGeneratedIds.isNotEmpty() ||
            (currentIndex + 1 until tracks.size).any { origins[it] == QueueItemOrigin.GENERATED }
        ) return false
        replaceFuture(
            future = future,
            mode = mode,
            seed = seed,
            sourceIds = sourceIds,
            pendingIds = pendingIds,
            allowSameMode = true,
        )
        attributeFuture(researchDecision.takeIf { mode == PlaybackMode.SMART_SHUFFLE })
        attributeExplorationFuture(explorationTrackIds, decisionSnapshots)
        return true
    }

    @Synchronized
    fun replaceFuture(
        future: List<PlayableTrack>,
        mode: PlaybackMode,
        seed: Long? = null,
        sourceIds: List<UUID>? = null,
        pendingIds: List<UUID>? = null,
        allowSameMode: Boolean = false,
    ) {
        if (tracks.isEmpty() || currentIndex < 0) return
        // A listening cycle commits the visible order of Next. A background
        // suggestion refresh must not rebuild it simply because the current
        // song advanced. Changing playback mode is the explicit reordering action.
        if (mode == playbackMode && !allowSameMode) return
        clearResearchAttribution()
        clearExplorationAttribution()
        val fixedTracks = tracks.take(currentIndex + 1)
        val fixedOrigins = origins.take(currentIndex + 1)
        val currentAndHistoryOccurrences = occurrenceIds.take(currentIndex + 1)
        val fixedGroups = groupIds.take(currentIndex + 1)
        val manualPositions = (currentIndex + 1 until tracks.size)
            .filter { occurrenceIds[it] in fixedOccurrences }
        val manualFuture = manualPositions.map { tracks[it] }
        val manualOccurrences = manualPositions.map { occurrenceIds[it] }
        val manualGroups = manualPositions.map { groupIds[it] }
        tracks.clear()
        tracks.addAll(fixedTracks)
        tracks.addAll(manualFuture)
        tracks.addAll(future)
        origins.clear()
        origins.addAll(fixedOrigins)
        occurrenceIds.clear()
        occurrenceIds.addAll(currentAndHistoryOccurrences)
        occurrenceIds.addAll(manualOccurrences)
        occurrenceIds.addAll(List(tracks.size - fixedTracks.size - manualFuture.size) { UUID.randomUUID() })
        groupIds.clear()
        groupIds.addAll(fixedGroups)
        groupIds.addAll(manualGroups)
        groupIds.addAll(List(tracks.size - fixedTracks.size - manualFuture.size) { null })
        pruneGroups()
        origins.addAll(List(manualFuture.size) { QueueItemOrigin.MANUAL })
        origins.addAll(List(tracks.size - fixedTracks.size - manualFuture.size) { QueueItemOrigin.GENERATED })
        trackIds.clear()
        trackIds.addAll(tracks.map(PlayableTrack::id))
        playbackMode = mode
        shuffleSeed = seed
        if (sourceIds != null) {
            sourceTrackIds = sourceIds.toList()
            generationEnabled = sourceIds.isNotEmpty()
        }
        if (pendingIds != null) pendingGeneratedIds = pendingIds.toList()
        generationEpoch++
        generatedRefillInFlight = null
        generatedStarted = 0
        generatedStartBaseline = (0..currentIndex).count(::isGeneratedContextEntry)
        smartRerankAllowed = mode == PlaybackMode.SMART_SHUFFLE
        nextGenerationAt = 90
        materializedStartIndex = materializedStartIndex.coerceIn(0, currentIndex)
        materializedEndExclusive = (currentIndex + 1 + INITIAL_FORWARD_COUNT).coerceAtMost(tracks.size)
        bumpRevision()
    }

    /**
     * Apply a fresh Smart ranking only before the first track transition of the
     * listening cycle. Once playback advances, Next is committed and delayed
     * rankings cannot silently shuffle the visible future.
     *
     * Reorder generated occurrences as units (track + occurrence id + group);
     * fixed manual Queue entries and the current/history prefix never move.
     */
    @Synchronized
    fun rerankGeneratedFuture(
        rankedTrackIds: List<UUID>,
        expectedRevision: Long,
        windowLimit: Int = SMART_RERANK_WINDOW,
        researchDecision: ResearchDecisionReference? = null,
        explorationTrackIds: Set<UUID> = emptySet(),
        decisionSnapshots: Map<UUID, RecommendationDecisionSnapshot> = emptyMap(),
    ): SmartFutureRevisionResult {
        if (playbackMode != PlaybackMode.SMART_SHUFFLE) return SmartFutureRevisionResult.NOT_SMART
        if (revision != expectedRevision) return SmartFutureRevisionResult.STALE
        if (!smartRerankAllowed || windowLimit <= 1) return SmartFutureRevisionResult.NO_CHANGE

        val eligible = (currentIndex + 1 until tracks.size)
            .filter { origins[it] == QueueItemOrigin.GENERATED }
            .take(windowLimit)
        if (eligible.size <= 1) return SmartFutureRevisionResult.NO_CHANGE

        val preference = rankedTrackIds.withIndex()
            .associate { (index, id) -> id to index }
        if (preference.isEmpty()) return SmartFutureRevisionResult.NO_CHANGE
        val before = eligible.map { index ->
            RestoredEntry(tracks[index], origins[index], occurrenceIds[index], groupIds[index])
        }
        val after = before.withIndex()
            .sortedWith(compareBy<IndexedValue<RestoredEntry>>(
                { preference[it.value.track.id] ?: Int.MAX_VALUE },
                { it.index },
            ))
            .map { it.value }
        if (before == after) return SmartFutureRevisionResult.NO_CHANGE

        eligible.forEachIndexed { offset, index ->
            val entry = after[offset]
            tracks[index] = entry.track
            origins[index] = entry.origin
            occurrenceIds[index] = entry.occurrenceId
            groupIds[index] = entry.groupId
            researchOccurrences.remove(entry.occurrenceId)
            researchDecision?.occurrence(entry.track.id)?.let { researchOccurrences[entry.occurrenceId] = it }
            explorationOccurrences.remove(entry.occurrenceId)
            decisionOccurrences.remove(entry.occurrenceId)
            if (entry.track.id in preference) {
                decisionSnapshots[entry.track.id]?.takeIf { it.trackId == entry.track.id && it.rank != null }
                    ?.let { decisionOccurrences[entry.occurrenceId] = it }
            }
            if (entry.track.id in explorationTrackIds && entry.track.id in preference) {
                explorationOccurrences += entry.occurrenceId
            }
        }
        bumpRevision()
        return SmartFutureRevisionResult.APPLIED
    }

    /**
     * Install an asynchronously ranked mode-change tail only in its original session.
     * The caller changes mode immediately, then finishes ranking / bounded hydration
     * without touching the current MediaItem. Late user Queue edits are retained.
     */
    @Synchronized
    fun commitModeSwitch(
        expectedCurrentOccurrenceId: UUID,
        mode: PlaybackMode,
        sourceIds: List<UUID>,
        future: List<PlayableTrack>,
        pendingIds: List<UUID>,
        seed: Long?,
        researchDecision: ResearchDecisionReference? = null,
        explorationTrackIds: Set<UUID> = emptySet(),
        decisionSnapshots: Map<UUID, RecommendationDecisionSnapshot> = emptyMap(),
    ): Boolean {
        if (currentIndex !in tracks.indices ||
            occurrenceIds[currentIndex] != expectedCurrentOccurrenceId ||
            playbackMode != mode ||
            (sourceTrackIds.isNotEmpty() && sourceTrackIds != sourceIds)
        ) return false

        val blocked = tracks.indices
            .filter { it <= currentIndex || occurrenceIds[it] in fixedOccurrences }
            .mapTo(hashSetOf()) { tracks[it].id }
        val resolved = future.distinctBy { it.id }.filterNot { it.id in blocked }
        val materializedIds = resolved.mapTo(hashSetOf()) { it.id }
        val pending = pendingIds.distinct().filterNot { it in blocked || it in materializedIds }

        replaceFuture(
            future = resolved,
            mode = mode,
            seed = seed,
            sourceIds = sourceIds,
            pendingIds = pending,
            allowSameMode = true,
        )
        attributeFuture(researchDecision.takeIf { mode == PlaybackMode.SMART_SHUFFLE })
        attributeExplorationFuture(explorationTrackIds, decisionSnapshots)
        return true
    }

    @Synchronized
    fun updateRepeatMode(mode: RepeatMode) {
        if (repeatMode != mode) {
            repeatMode = mode
            bumpRevision()
        }
    }

    @Synchronized
    fun updatePlaybackMode(mode: PlaybackMode, seed: Long? = shuffleSeed) {
        if (playbackMode != mode || shuffleSeed != seed) {
            clearResearchAttribution()
            clearExplorationAttribution()
            playbackMode = mode
            shuffleSeed = seed
            // Changing the playback mode must not promote automatic Next items into Queue.
            smartRerankAllowed = mode == PlaybackMode.SMART_SHUFFLE
            bumpRevision()
        }
    }

    private fun isGeneratedContextEntry(index: Int): Boolean =
        origins[index] == QueueItemOrigin.GENERATED && occurrenceIds[index] !in consumedFixedOccurrences

    private fun noteGeneratedTransition(destination: Int) {
        if (destination <= currentIndex) return
        // Even a manual transition commits the Next ordering for this listening cycle.
        smartRerankAllowed = false
        if (!generationEnabled || !isGeneratedContextEntry(destination)) return
        // Exclude the originally selected song and earlier history from the 90-song
        // threshold, including when jumping directly past it or crossing manual Queue.
        val completed = (0..destination).count(::isGeneratedContextEntry) - generatedStartBaseline
        generatedStarted = maxOf(generatedStarted, completed.coerceAtLeast(0))
    }

    @Synchronized
    fun claimGeneratedRefill(): GeneratedQueueBatch? {
        if (!generationEnabled || generatedRefillInFlight != null ||
            pendingGeneratedIds.isEmpty()) return null
        // When removals/failed sources exhaust the materialized logical tail
        // early, load the next batch instead of allowing Media3 to start a
        // freshly shuffled cycle while unplayed candidates still exist.
        if (generatedStarted < nextGenerationAt && currentIndex < tracks.lastIndex) return null
        return GeneratedQueueBatch(
            generationEpoch,
            pendingGeneratedIds.take(GENERATED_BATCH_SIZE),
        ).also { generatedRefillInFlight = it }
    }

    @Synchronized
    fun appendGeneratedBatch(batch: GeneratedQueueBatch, resolved: List<PlayableTrack>): Boolean {
        if (batch.epoch != generationEpoch || !generationEnabled ||
            generatedRefillInFlight != batch) return false
        generatedRefillInFlight = null
        val selected = batch.ids.toSet()
        pendingGeneratedIds = pendingGeneratedIds.filterNot { it in selected }
        nextGenerationAt += GENERATED_BATCH_SIZE
        val byId = resolved.associateBy { it.id }
        // Fixed Queue and generated Next may each contain an occurrence of the
        // same track. Deduplicate only the generated portion of this context.
        val generatedIds = tracks.indices.filter { origins[it] == QueueItemOrigin.GENERATED }
            .mapTo(hashSetOf()) { tracks[it].id }
        val accepted = batch.ids.mapNotNull(byId::get).filter { generatedIds.add(it.id) }
        if (accepted.isNotEmpty()) {
            tracks.addAll(accepted)
            origins.addAll(List(accepted.size) { QueueItemOrigin.GENERATED })
            occurrenceIds.addAll(accepted.map { track -> UUID.randomUUID().also { id ->
                pendingResearchDecision?.occurrence(track.id)?.let { researchOccurrences[id] = it }
                if (track.id in pendingExplorationTrackIds) explorationOccurrences += id
                pendingDecisions[track.id]?.let { decisionOccurrences[id] = it }
            } })
            groupIds.addAll(List(accepted.size) { null })
            trackIds.addAll(accepted.map { it.id })
            bumpRevision()
        } else {
            // Persist the claimed cursor even when the entire batch became unavailable.
            bumpRevision()
        }
        return true
    }

    @Synchronized
    fun insertGroup(members: List<PlayableTrack>, kind: QueueGroupKind, title: String, playNext: Boolean): UUID? {
        if (tracks.isEmpty() || currentIndex !in tracks.indices || members.isEmpty()) return null
        val selected = members.distinctBy { it.id }.filter { it.id != tracks[currentIndex].id }
        if (selected.isEmpty()) return null
        val selectedIds = selected.mapTo(hashSetOf()) { it.id }
        for (index in tracks.lastIndex downTo currentIndex + 1) {
            if (origins[index] == QueueItemOrigin.GENERATED && tracks[index].id in selectedIds) removeAt(index)
        }
        pendingGeneratedIds = pendingGeneratedIds.filterNot { it in selectedIds }
        val destination = if (playNext) currentIndex + 1 else
            (currentIndex + 1 until origins.size).firstOrNull { origins[it] == QueueItemOrigin.GENERATED }
                ?: tracks.size
        val id = UUID.randomUUID()
        groups[id] = QueueGroup(id, kind, title)
        tracks.addAll(destination, selected)
        origins.addAll(destination, List(selected.size) { QueueItemOrigin.MANUAL })
        occurrenceIds.addAll(destination, List(selected.size) { UUID.randomUUID().also(fixedOccurrences::add) })
        groupIds.addAll(destination, List(selected.size) { id })
        trackIds.addAll(selected.map { it.id })
        normalizePendingQueueLocked()
        bumpRevision()
        return id
    }

    @Synchronized
    fun removeGroup(id: UUID): Boolean {
        val positions = (currentIndex + 1 until tracks.size).filter { groupIds[it] == id }
        if (positions.isEmpty()) return false
        positions.asReversed().forEach(::removeAt)
        groups.remove(id)
        return true
    }

    @Synchronized
    fun moveGroup(id: UUID, target: Int): Boolean {
        val positions = (currentIndex + 1 until tracks.size).filter { groupIds[it] == id }
        if (positions.isEmpty() || target in positions) return false
        if (positions.last() - positions.first() + 1 != positions.size) return false
        val first = positions.first()
        val count = positions.size
        val firstGenerated = (currentIndex + 1 until origins.size)
            .firstOrNull { origins[it] == QueueItemOrigin.GENERATED } ?: tracks.size
        var destination = target.coerceIn(currentIndex + 1, firstGenerated)
        val targetGroup = groupIds.getOrNull(destination)
        if (targetGroup != null && targetGroup != id) {
            destination = if (destination < first) {
                groupIds.indexOfFirst { it == targetGroup }.coerceAtLeast(currentIndex + 1)
            } else {
                groupIds.indexOfLast { it == targetGroup } + 1
            }
        }
        val tracksBlock = tracks.subList(first, first + count).toList()
        val originsBlock = origins.subList(first, first + count).toList()
        val occurrencesBlock = occurrenceIds.subList(first, first + count).toList()
        val groupsBlock = groupIds.subList(first, first + count).toList()
        repeat(count) {
            tracks.removeAt(first)
            origins.removeAt(first)
            occurrenceIds.removeAt(first)
            groupIds.removeAt(first)
        }
        val at = (destination - if (destination > first) count else 0)
            .coerceIn(currentIndex + 1, tracks.size)
        tracks.addAll(at, tracksBlock)
        origins.addAll(at, originsBlock)
        occurrenceIds.addAll(at, occurrencesBlock)
        groupIds.addAll(at, groupsBlock)
        bumpRevision()
        return true
    }

    /**
     * Restore a single contiguous pending manual Queue followed by generated
     * Next. Older saved sessions could contain GENERATED -> MANUAL -> GENERATED,
     * which rendered duplicate "Next in the queue" headings and wrong priority.
     * Only FUTURE entries are rearranged; current/history and every occurrence
     * identity remain untouched. Explicit Queue order and generated order stay
     * stable within their respective lanes.
     */
    private fun normalizePendingQueueLocked() {
        if (currentIndex !in tracks.indices || currentIndex >= tracks.lastIndex) return
        val future = (currentIndex + 1 until tracks.size).toList()
        val pendingManual = future.filter { occurrenceIds[it] in fixedOccurrences }
        val otherFuture = future.filterNot { occurrenceIds[it] in fixedOccurrences }
        val order = pendingManual + otherFuture
        if (order == future) return

        val reorderedTracks = order.map(tracks::get)
        val reorderedOrigins = order.map { index ->
            if (occurrenceIds[index] in fixedOccurrences) QueueItemOrigin.MANUAL
            else QueueItemOrigin.GENERATED
        }
        val reorderedOccurrences = order.map(occurrenceIds::get)
        val reorderedGroups = order.map(groupIds::get)
        for ((offset, target) in future.withIndex()) {
            tracks[target] = reorderedTracks[offset]
            origins[target] = reorderedOrigins[offset]
            occurrenceIds[target] = reorderedOccurrences[offset]
            groupIds[target] = reorderedGroups[offset]
        }
        // Window indexes after a mutation refer to the canonical queue again.
        materializedEndExclusive = (currentIndex + 1 + INITIAL_FORWARD_COUNT)
            .coerceAtMost(tracks.size)
        pruneGroups()
    }

    private fun pruneGroups() {
        val alive = groupIds.filterNotNull().toSet()
        groups.keys.retainAll(alive)
    }

    @Synchronized
    fun replacePlayableSource(trackId: UUID, replacement: PlayableTrack): Boolean {
        if (trackId != replacement.id) return false
        var changed = false
        tracks.indices.forEach { index ->
            if (tracks[index].id == trackId && tracks[index] != replacement) {
                tracks[index] = replacement
                changed = true
            }
        }
        if (changed) bumpRevision()
        return changed
    }

    @Synchronized
    fun contains(trackId: UUID): Boolean = trackId in trackIds

    @Synchronized
    fun hasPrevious(): Boolean = currentIndex > 0

    @Synchronized
    fun hasNext(): Boolean = currentIndex >= 0 && currentIndex < tracks.lastIndex

    private fun resetWindowLocked(): QueueWindowPlan {
        val newStart = (currentIndex - PREVIOUS_WINDOW_SIZE).coerceAtLeast(0)
        val newEnd = (currentIndex + 1 + INITIAL_FORWARD_COUNT).coerceAtMost(tracks.size)
        if (materializedStartIndex != newStart || materializedEndExclusive != newEnd) {
            materializedStartIndex = newStart
            materializedEndExclusive = newEnd
            invalidateSnapshot()
        }
        return QueueWindowPlan(
            tracks = tracks.subList(materializedStartIndex, materializedEndExclusive).toList(),
            startIndexInWindow = currentIndex - materializedStartIndex,
        )
    }

    private fun snapshotLocked(): ProgressiveQueueSnapshot? {
        if (tracks.isEmpty() || currentIndex !in tracks.indices) return null
        return ProgressiveQueueSnapshot(
            tracks = tracks.toList(),
            origins = origins.toList(),
            occurrenceIds = occurrenceIds.toList(),
            groupIds = groupIds.toList(),
            groups = groups.toMap(),
            currentIndex = currentIndex,
            materializedStartIndex = materializedStartIndex,
            materializedEndExclusive = materializedEndExclusive,
            playbackMode = playbackMode,
            repeatMode = repeatMode,
            shuffleSeed = shuffleSeed,
            sourceTrackIds = sourceTrackIds,
            pendingGeneratedIds = pendingGeneratedIds,
            generatedStarted = generatedStarted,
            nextGenerationAt = nextGenerationAt,
            revision = revision,
            explorationOccurrences = explorationOccurrences.toSet(),
            pendingExplorationTrackIds = pendingExplorationTrackIds.toSet(),
            consumedFixedOccurrenceIds = consumedFixedOccurrences.toSet(),
            fixedCurrentOccurrenceId = occurrenceIds[currentIndex].takeIf { it in fixedOccurrences },
        )
    }

    private fun clearLocked() {
        clearResearchAttribution()
        clearExplorationAttribution()
        val hadState = tracks.isNotEmpty() || currentIndex >= 0
        tracks.clear()
        origins.clear()
        occurrenceIds.clear()
        groupIds.clear()
        groups.clear()
        fixedOccurrences.clear()
        consumedFixedOccurrences.clear()
        trackIds.clear()
        currentIndex = -1
        materializedStartIndex = 0
        materializedEndExclusive = 0
        playbackMode = PlaybackMode.ORDERED
        repeatMode = RepeatMode.OFF
        shuffleSeed = null
        generationEnabled = false
        sourceTrackIds = emptyList()
        pendingGeneratedIds = emptyList()
        generationEpoch++
        generatedRefillInFlight = null
        generatedStarted = 0
        generatedStartBaseline = 0
        smartRerankAllowed = false
        nextGenerationAt = 90
        QueueProvenanceRestoreHints.clear()
        if (hadState) bumpRevision() else invalidateSnapshot()
    }

    private fun bumpRevision() {
        // Never retain attribution for a removed or manually promoted occurrence.
        if (explorationOccurrences.isNotEmpty() || decisionOccurrences.isNotEmpty()) {
            val marked = explorationOccurrences + decisionOccurrences.keys
            val generated = occurrenceIds.indices.asSequence()
                .filter { occurrenceIds[it] in marked && isGeneratedContextEntry(it) }
                .map { occurrenceIds[it] }.toSet()
            explorationOccurrences.retainAll(generated)
            decisionOccurrences.keys.retainAll(generated)
        }
        if (pendingExplorationTrackIds.isNotEmpty() || pendingDecisions.isNotEmpty()) {
            val marked = pendingExplorationTrackIds + pendingDecisions.keys
            val pending = pendingGeneratedIds.asSequence().filter { it in marked }.toSet()
            pendingExplorationTrackIds.retainAll(pending)
            pendingDecisions.keys.retainAll(pending)
        }
        revision = if (revision == Long.MAX_VALUE) 1L else revision + 1L
        invalidateSnapshot()
    }

    private fun invalidateSnapshot() {
        cachedSnapshot = null
    }

    companion object {
        const val INITIAL_FORWARD_COUNT = 10
        const val REFILL_THRESHOLD = 3
        const val REFILL_BATCH_SIZE = 10
        const val PREVIOUS_WINDOW_SIZE = 3
        const val BACKWARD_REFILL_THRESHOLD = 1
        const val SMART_RERANK_WINDOW = 20
        const val GENERATED_BATCH_SIZE = 100
    }
}

/**
 * Continuation for a SEPARATE Library listening context that matches an existing
 * queue item. The manual Queue is managed independently by start().
 *
 * Selecting an upcoming song directly inside Next must instead use
 * selectUpcomingNext(), which retains the skipped songs as session history.
 */
internal fun ProgressiveQueueSnapshot.generatedIndicesAfterSelection(selectedIndex: Int): List<Int> {
    val selectedTrack = tracks.getOrNull(selectedIndex) ?: return emptyList()
    val selectingUpcomingNext = selectedIndex > currentIndex &&
        origins[selectedIndex] == QueueItemOrigin.GENERATED
    return (currentIndex + 1 until tracks.size).filter { index ->
        origins[index] == QueueItemOrigin.GENERATED &&
            if (selectingUpcomingNext) index > selectedIndex
            else tracks[index].id != selectedTrack.id
    }
}

/**
 * Media3 may report STATE_ENDED for its small materialized window even when the
 * logical queue still has tracks. Repeating/shuffling is only legal when the
 * entire logical queue AND its not-yet-materialized generated tail are exhausted.
 */
internal fun ProgressiveQueueSnapshot.mayBeginAnotherCycle(): Boolean =
    repeatMode == RepeatMode.ALL &&
        currentIndex == tracks.lastIndex &&
        pendingGeneratedIds.isEmpty()

data class GeneratedQueueBatch(val epoch: Long, val ids: List<UUID>)

data class QueueWindowPlan(
    val tracks: List<PlayableTrack>,
    val startIndexInWindow: Int,
)

data class ProgressiveQueueSnapshot(
    val tracks: List<PlayableTrack>,
    val origins: List<QueueItemOrigin>,
    val occurrenceIds: List<UUID> = emptyList(),
    val groupIds: List<UUID?> = emptyList(),
    val groups: Map<UUID, QueueGroup> = emptyMap(),
    val currentIndex: Int,
    val materializedStartIndex: Int,
    val materializedEndExclusive: Int,
    val playbackMode: PlaybackMode,
    val repeatMode: RepeatMode,
    val shuffleSeed: Long?,
    val sourceTrackIds: List<UUID> = emptyList(),
    val pendingGeneratedIds: List<UUID> = emptyList(),
    val generatedStarted: Int = 0,
    val nextGenerationAt: Int = 90,
    val revision: Long,
    val explorationOccurrences: Set<UUID> = emptySet(),
    val pendingExplorationTrackIds: Set<UUID> = emptySet(),
    val consumedFixedOccurrenceIds: Set<UUID> = emptySet(),
    val fixedCurrentOccurrenceId: UUID? = null,
) {
    /** Only consumed manual occurrences behind the cursor; never match by track ID. */
    fun consumedHistoryIndices(enabled: Boolean): List<Int> =
        if (!enabled || consumedFixedOccurrenceIds.isEmpty()) emptyList()
        else (currentIndex - 1 downTo 0).filter { occurrenceIds[it] in consumedFixedOccurrenceIds }
}
