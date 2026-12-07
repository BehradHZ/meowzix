package dev.behradhz.meowzix.playback

/**
 * Deterministic two-key gesture classifier. All times use the Android key-event uptime clock.
 * The first tap is buffered until the double-tap window expires, preventing volume flicker.
 */
internal class VolumeButtonGestureDetector(private val windowMs: () -> Long) {
    enum class Action { VOLUME_UP, VOLUME_DOWN, NEXT, PREVIOUS }

    private data class Pending(
        val up: Boolean,
        val deviceId: Int,
        val firstDownMs: Long,
        var firstReleased: Boolean = false,
        var secondDownMs: Long? = null,
    )

    private var pending: Pending? = null
    val deadlineMs: Long?
        get() = pending?.takeIf { it.secondDownMs == null }?.let {
            it.firstDownMs + windowMs().coerceIn(200L, 600L)
        }

    fun down(up: Boolean, deviceId: Int, atMs: Long, repeatCount: Int): List<Action> {
        val old = pending
        if (repeatCount > 0) {
            // A held key must still repeat ordinary volume adjustments.
            return if (old != null && old.up == up && old.deviceId == deviceId) {
                pending = null
                List(if (old.secondDownMs == null) 2 else 3) { volume(up) }
            } else listOf(volume(up))
        }

        if (old != null && old.up == up && old.deviceId == deviceId &&
            old.firstReleased && old.secondDownMs == null &&
            atMs - old.firstDownMs in 1..windowMs().coerceIn(200L, 600L)
        ) {
            old.secondDownMs = atMs
            return emptyList()
        }

        pending = Pending(up, deviceId, atMs)
        return if (old == null) emptyList() else
            List(if (old.secondDownMs == null) 1 else 2) { volume(old.up) }
    }

    fun up(up: Boolean, deviceId: Int, downAtMs: Long, atMs: Long): List<Action> {
        val current = pending ?: return emptyList()
        if (current.up != up || current.deviceId != deviceId) return emptyList()
        if (current.secondDownMs == downAtMs) {
            pending = null
            return if (atMs - downAtMs in 0..450L) {
                listOf(if (up) Action.NEXT else Action.PREVIOUS)
            } else listOf(volume(up), volume(up))
        }
        if (current.firstDownMs == downAtMs && current.secondDownMs == null) {
            current.firstReleased = true
        }
        return emptyList()
    }

    fun timeout(atMs: Long): List<Action> {
        val current = pending ?: return emptyList()
        if (current.secondDownMs != null || atMs < (deadlineMs ?: Long.MAX_VALUE)) return emptyList()
        pending = null
        return listOf(volume(current.up))
    }

    fun reset() { pending = null }

    private fun volume(up: Boolean) = if (up) Action.VOLUME_UP else Action.VOLUME_DOWN
}
