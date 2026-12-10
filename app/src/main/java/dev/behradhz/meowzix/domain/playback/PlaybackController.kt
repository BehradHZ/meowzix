package dev.behradhz.meowzix.domain.playback

import java.util.UUID
import kotlinx.coroutines.flow.StateFlow

enum class PlaybackStatus { IDLE, PREPARING, DOWNLOADING, BUFFERING, PLAYING, PAUSED, ERROR }

enum class PlaybackMode { ORDERED, PURE_SHUFFLE, SMART_SHUFFLE }

enum class RepeatMode { OFF, ONE, ALL }

data class NowPlayingTrack(
    val id: UUID,
    val title: String,
    val artist: String?,
    val artworkRef: String?,
)

data class PlaybackState(
    val status: PlaybackStatus = PlaybackStatus.IDLE,
    val currentTrack: NowPlayingTrack? = null,
    val queueIndex: Int = -1,
    val queueSize: Int = 0,
    val positionMs: Long = 0,
    val playbackSpeed: Float = 1f,
    val durationMs: Long = 0,
    val playbackMode: PlaybackMode = PlaybackMode.ORDERED,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val canSkipPrevious: Boolean = false,
    val canSkipNext: Boolean = false,
    val errorMessage: String? = null,
    val playbackOccurrenceId: UUID? = null,
    /** Changes only on a user seek, including notification/lock-screen controls. */
    val seekRevision: Long = 0L,
    val userSelectedOccurrence: Boolean = false,
    val userInterruptedPrevious: Boolean = false,
    /** Stable MediaItem queue identity; distinct from the listening/playback instance. */
    val queueOccurrenceId: UUID? = null,
    val researchOccurrence: dev.behradhz.meowzix.domain.recommendation.ResearchOccurrence? = null,
)

/** Position captured when Forward is requested, tied to one playback occurrence. */
data class ForwardTimestampSnapshot(
    val positionMs: Long,
    val occurrenceId: UUID?,
    val queueOccurrenceId: UUID? = null,
)

fun PlaybackState.forwardTimestampSnapshot(trackId: UUID): ForwardTimestampSnapshot? {
    if (currentTrack?.id != trackId) return null
    val position = positionMs.coerceAtLeast(0L)
    return ForwardTimestampSnapshot(
        if (durationMs > 0L) position.coerceAtMost(durationMs) else position,
        playbackOccurrenceId,
        queueOccurrenceId,
    )
}

fun ForwardTimestampSnapshot.livePosition(state: PlaybackState, trackId: UUID): Long? =
    state.forwardTimestampSnapshot(trackId)
        ?.takeIf { live ->
            if (queueOccurrenceId != null) {
                live.queueOccurrenceId == queueOccurrenceId &&
                    (occurrenceId == null || live.occurrenceId == occurrenceId)
            } else {
                live.occurrenceId == occurrenceId
            }
        }
        ?.positionMs

interface PlaybackController {
    val state: StateFlow<PlaybackState>

    /** Read on the UI thread; implementations may sample the live player directly. */
    fun forwardTimestampPosition(snapshot: ForwardTimestampSnapshot, trackId: UUID): Long? =
        snapshot.livePosition(state.value, trackId)

    fun playTrack(trackId: UUID)
    fun resume()
    fun pause()
    fun togglePlayPause()
    fun seekTo(positionMs: Long)
    fun setPlaybackSpeed(speed: Float) {}
    fun skipToPrevious()
    fun skipToNext()
}
