package dev.behradhz.meowzix.playback.persistence

import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.playback.QueueItemOrigin
import dev.behradhz.meowzix.domain.playback.RepeatMode

data class PersistedPlaybackItem(
    val mediaId: String,
    val uri: String,
    val title: String,
    val artist: String?,
    val artworkUri: String?,
    val durationMs: Long,
)

data class PersistedQueueGroup(val id: String, val kind: String, val title: String)

data class PersistedPlaybackSession(
    val items: List<PersistedPlaybackItem>,
    val currentIndex: Int,
    val positionMs: Long,
    val playbackMode: PlaybackMode,
    val repeatMode: RepeatMode,
    val logicalMediaIds: List<String> = emptyList(),
    val logicalOrigins: List<QueueItemOrigin> = emptyList(),
    val logicalOccurrenceIds: List<String> = emptyList(),
    val logicalGroupIds: List<String?> = emptyList(),
    val logicalGroups: List<PersistedQueueGroup> = emptyList(),
    val logicalCurrentIndex: Int = -1,
    val materializedStartIndex: Int = 0,
    val materializedEndExclusive: Int = 0,
    val shuffleSeed: Long? = null,
    val sourceMediaIds: List<String> = emptyList(),
    val pendingMediaIds: List<String> = emptyList(),
    val generatedStarted: Int = 0,
    val nextGenerationAt: Int = 90,
    val explorationOccurrenceIds: Set<String> = emptySet(),
    val pendingExplorationMediaIds: Set<String> = emptySet(),
    val consumedFixedOccurrenceIds: Set<String> = emptySet(),
    val fixedCurrentOccurrenceId: String? = null,
) {
    companion object {
        val Empty = PersistedPlaybackSession(
            items = emptyList(),
            currentIndex = 0,
            positionMs = 0,
            playbackMode = PlaybackMode.ORDERED,
            repeatMode = RepeatMode.OFF,
        )
    }
}

/** Prune only historical manual occurrences while retaining the current Media3 window and cursor. */
internal fun PersistedPlaybackSession.withoutConsumedQueueHistory(): PersistedPlaybackSession {
    if (consumedFixedOccurrenceIds.isEmpty() || logicalOccurrenceIds.size != logicalMediaIds.size ||
        logicalCurrentIndex !in logicalMediaIds.indices ||
        materializedStartIndex !in 0..logicalCurrentIndex ||
        materializedEndExclusive !in (logicalCurrentIndex + 1)..logicalMediaIds.size ||
        currentIndex != logicalCurrentIndex - materializedStartIndex ||
        items.size != materializedEndExclusive - materializedStartIndex
    ) return this
    val removed = (0 until logicalCurrentIndex)
        .filter { logicalOccurrenceIds[it] in consumedFixedOccurrenceIds }.toSet()
    if (removed.isEmpty()) return this
    fun <T> List<T>.keep(): List<T> = filterIndexed { index, _ -> index !in removed }
    val removedBeforeWindow = removed.count { it < materializedStartIndex }
    val removedInWindow = removed.size - removedBeforeWindow
    val removedIds = removed.map(logicalOccurrenceIds::get).toSet()
    return copy(
        items = items.filterIndexed { index, _ -> materializedStartIndex + index !in removed },
        currentIndex = currentIndex - removedInWindow,
        logicalMediaIds = logicalMediaIds.keep(),
        logicalOrigins = logicalOrigins.takeIf { it.size == logicalMediaIds.size }?.keep().orEmpty(),
        logicalOccurrenceIds = logicalOccurrenceIds.keep(),
        logicalGroupIds = logicalGroupIds.takeIf { it.size == logicalMediaIds.size }?.keep().orEmpty(),
        logicalCurrentIndex = logicalCurrentIndex - removed.size,
        materializedStartIndex = materializedStartIndex - removedBeforeWindow,
        materializedEndExclusive = materializedEndExclusive - removed.size,
        consumedFixedOccurrenceIds = consumedFixedOccurrenceIds - removedIds,
        explorationOccurrenceIds = explorationOccurrenceIds - removedIds,
    )
}
