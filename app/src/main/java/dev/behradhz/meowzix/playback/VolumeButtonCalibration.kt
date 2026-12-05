package dev.behradhz.meowzix.playback

import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface VolumeButtonCalibrationState {
    data object Idle : VolumeButtonCalibrationState
    data object Waiting : VolumeButtonCalibrationState
    data class Captured(val intervalMs: Int, val windowMs: Int) : VolumeButtonCalibrationState
    data class Failed(val message: String) : VolumeButtonCalibrationState
}

/** Shared only within Meowzix's process. Captures keys without touching playback or volume. */
object VolumeButtonCalibration {
    private val current = MutableStateFlow<VolumeButtonCalibrationState>(VolumeButtonCalibrationState.Idle)
    val state: StateFlow<VolumeButtonCalibrationState> = current.asStateFlow()

    private var firstKey: Int? = null
    private var firstDevice: Int? = null
    private var firstDownMs: Long? = null
    private var firstUpMs: Long? = null
    private var secondDownMs: Long? = null

    val isActive: Boolean get() = current.value != VolumeButtonCalibrationState.Idle

    fun begin() {
        firstKey = null
        firstDevice = null
        firstDownMs = null
        firstUpMs = null
        secondDownMs = null
        current.value = VolumeButtonCalibrationState.Waiting
    }

    fun cancel() {
        current.value = VolumeButtonCalibrationState.Idle
        firstKey = null
        firstDevice = null
        firstDownMs = null
        firstUpMs = null
        secondDownMs = null
    }

    /** Return true whenever a volume key belongs to a calibration session. */
    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!isActive || event.keyCode != KeyEvent.KEYCODE_VOLUME_UP &&
            event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (current.value != VolumeButtonCalibrationState.Waiting) return true
        if (event.isCanceled) {
            current.value = VolumeButtonCalibrationState.Failed("Key press was interrupted. Retry.")
            return true
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount != 0) return true
                if (firstKey == null) {
                    firstKey = event.keyCode
                    firstDevice = event.deviceId
                    firstDownMs = event.downTime
                } else if (firstUpMs != null && secondDownMs == null) {
                    if (firstKey != event.keyCode || firstDevice != event.deviceId) {
                        current.value = VolumeButtonCalibrationState.Failed(
                            "Press the same volume button twice. Tap Retry to start over.",
                        )
                    } else {
                        secondDownMs = event.downTime
                    }
                }
            }
            KeyEvent.ACTION_UP -> {
                if (firstDownMs == event.downTime && firstUpMs == null) {
                    firstUpMs = event.eventTime
                    if (event.eventTime - (firstDownMs ?: event.eventTime) > 450L) {
                        current.value = VolumeButtonCalibrationState.Failed(
                            "Use two short taps, not a long press.",
                        )
                    }
                } else if (secondDownMs == event.downTime) {
                    val gap = (secondDownMs ?: 0L) - (firstDownMs ?: 0L)
                    current.value = if (gap in 75L..520L && event.eventTime - event.downTime <= 450L) {
                        VolumeButtonCalibrationState.Captured(gap.toInt(), calibratedWindowMs(gap.toInt()))
                    } else {
                        VolumeButtonCalibrationState.Failed(
                            "That tap interval is outside the supported range. Please retry.",
                        )
                    }
                }
            }
        }
        return true
    }

    fun calibratedWindowMs(intervalMs: Int): Int = (intervalMs + 80).coerceIn(200, 600)
}
