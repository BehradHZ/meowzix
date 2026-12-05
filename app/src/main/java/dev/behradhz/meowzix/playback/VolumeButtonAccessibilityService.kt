package dev.behradhz.meowzix.playback

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import dagger.hilt.android.AndroidEntryPoint
import dev.behradhz.meowzix.domain.settings.SettingsRepository
import dev.behradhz.meowzix.domain.settings.VolumeButtonShortcutMode
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@AndroidEntryPoint
class VolumeButtonAccessibilityService : AccessibilityService() {
    @Inject lateinit var settings: SettingsRepository

    private val audio by lazy { requireNotNull(getSystemService(AudioManager::class.java)) }
    private val handler = Handler(Looper.getMainLooper())
    private val holds = mutableMapOf<Pair<Int, Int>, Hold>()
    private val interceptedDoubleTapKeys = mutableSetOf<Pair<Int, Int>>()
    private var doubleTapTimeout: Runnable? = null
    private var preferenceJob: Job? = null
    private var enabled = false
    private var mode = VolumeButtonShortcutMode.HOLD
    private var doubleTapWindowMs = 350
    private val detector = VolumeButtonGestureDetector { doubleTapWindowMs.toLong() }

    override fun onServiceConnected() {
        preferenceJob?.cancel()
        preferenceJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            settings.playbackPreferenceSettings
                .map { Triple(it.volumeButtonTrackNavigationEnabled, it.volumeButtonShortcutMode, it.volumeButtonDoubleTapWindowMs) }
                .distinctUntilChanged()
                .collect { (wanted, method, tapWindow) ->
                    enabled = wanted
                    mode = method
                    doubleTapWindowMs = tapWindow.coerceIn(200, 600)
                    clearHolds()
                    clearDoubleTap()
                    val info = serviceInfo ?: return@collect
                    val flag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                    info.flags = if (wanted) info.flags or flag else info.flags and flag.inv()
                    serviceInfo = info
                }
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val up = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
        if (!up && event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false

        // Calibration is possible without music playing and never changes volume or queue.
        if (VolumeButtonCalibration.isActive) {
            clearHolds()
            clearDoubleTap()
            return VolumeButtonCalibration.onKeyEvent(event)
        }

        if (mode == VolumeButtonShortcutMode.HOLD) return handleHold(event, up)
        return handleDoubleTap(event, up)
    }

    /** Existing 500 ms hold behavior is intentionally unchanged. */
    private fun handleHold(event: KeyEvent, up: Boolean): Boolean {
        val key = event.deviceId to event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !event.isCanceled) {
            holds.remove(key)?.let { handler.removeCallbacks(it.timeout) }
            if (!enabled || audio.mode != AudioManager.MODE_NORMAL) return false
            val playback = PlaybackServiceBridge.activeVolumeKeyPlayback ?: return false
            val hold = Hold(event.downTime, playback, up)
            holds[key] = hold
            handler.postAtTime(hold.timeout, event.downTime + HOLD_MS)
            return true
        }

        val hold = holds[key]?.takeIf { it.downTime == event.downTime } ?: return false
        if (event.isCanceled || event.action == KeyEvent.ACTION_UP) {
            holds.remove(key)
            handler.removeCallbacks(hold.timeout)
            if (!event.isCanceled && enabled && audio.mode == AudioManager.MODE_NORMAL && !hold.handled) {
                if (event.eventTime - event.downTime >= HOLD_MS) {
                    hold.timeout.run()
                } else {
                    adjustVolume(up)
                }
            }
        }
        return true
    }

    private fun handleDoubleTap(event: KeyEvent, up: Boolean): Boolean {
        val key = event.deviceId to event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !event.isCanceled) {
            if (!enabled || audio.mode != AudioManager.MODE_NORMAL) return false
            val playback = PlaybackServiceBridge.activeVolumeKeyPlayback ?: return false
            interceptedDoubleTapKeys.add(key)
            dispatch(detector.down(up, event.deviceId, event.downTime, 0), playback)
            scheduleTapTimeout(playback)
            return true
        }
        if (key !in interceptedDoubleTapKeys) return false
        if (event.isCanceled) {
            interceptedDoubleTapKeys.remove(key)
            clearDoubleTap()
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
            val playback = PlaybackServiceBridge.activeVolumeKeyPlayback
            if (playback != null) {
                dispatch(detector.down(up, event.deviceId, event.eventTime, event.repeatCount), playback)
                scheduleTapTimeout(playback)
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_UP) {
            interceptedDoubleTapKeys.remove(key)
            val playback = PlaybackServiceBridge.activeVolumeKeyPlayback
            if (playback != null) dispatch(detector.up(up, event.deviceId, event.downTime, event.eventTime), playback)
            else detector.reset()
            if (playback != null) scheduleTapTimeout(playback) else clearDoubleTap()
            return true
        }
        return true
    }

    private fun scheduleTapTimeout(playback: Any) {
        doubleTapTimeout?.let(handler::removeCallbacks)
        doubleTapTimeout = null
        val deadline = detector.deadlineMs ?: return
        val task = Runnable {
            doubleTapTimeout = null
            if (enabled && mode == VolumeButtonShortcutMode.DOUBLE_TAP &&
                audio.mode == AudioManager.MODE_NORMAL
            ) {
                dispatch(detector.timeout(SystemClock.uptimeMillis()), playback)
            } else detector.reset()
        }
        doubleTapTimeout = task
        handler.postAtTime(task, deadline)
    }

    private fun dispatch(actions: List<VolumeButtonGestureDetector.Action>, playback: Any) {
        if (!enabled || audio.mode != AudioManager.MODE_NORMAL) return
        actions.forEach { action ->
            when (action) {
                VolumeButtonGestureDetector.Action.VOLUME_UP -> adjustVolume(true)
                VolumeButtonGestureDetector.Action.VOLUME_DOWN -> adjustVolume(false)
                VolumeButtonGestureDetector.Action.NEXT -> PlaybackServiceBridge.skipWithVolumeKey(playback, true)
                VolumeButtonGestureDetector.Action.PREVIOUS -> PlaybackServiceBridge.skipWithVolumeKey(playback, false)
            }
        }
    }

    private fun adjustVolume(up: Boolean) {
        try {
            audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI,
            )
        } catch (_: SecurityException) {
            // Android may reject volume changes that would alter Do Not Disturb.
        }
    }

    private inner class Hold(val downTime: Long, playback: Any, next: Boolean) {
        var handled = false
        val timeout = Runnable {
            if (!handled) {
                handled = true
                if (enabled && audio.mode == AudioManager.MODE_NORMAL) {
                    PlaybackServiceBridge.skipWithVolumeKey(playback, next)
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        clearHolds()
        clearDoubleTap()
        VolumeButtonCalibration.cancel()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        enabled = false
        preferenceJob?.cancel()
        preferenceJob = null
        clearHolds()
        clearDoubleTap()
        VolumeButtonCalibration.cancel()
    }

    private fun clearHolds() {
        for (hold in holds.values) handler.removeCallbacks(hold.timeout)
        holds.clear()
    }

    private fun clearDoubleTap() {
        doubleTapTimeout?.let(handler::removeCallbacks)
        doubleTapTimeout = null
        detector.reset()
        interceptedDoubleTapKeys.clear()
    }

    companion object {
        private const val HOLD_MS = 500L

        fun hasAccess(context: Context): Boolean {
            val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
            val component = ComponentName(context, VolumeButtonAccessibilityService::class.java)
            return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { info ->
                    val service = info.resolveInfo.serviceInfo
                    ComponentName(service.packageName, service.name) == component
                }
        }
    }
}
