package dev.behradhz.meowzix.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.behradhz.meowzix.domain.playback.QueueActionFeedback
import dev.behradhz.meowzix.domain.playback.QueueActionKind
import dev.behradhz.meowzix.ui.components.GlassSurface
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/**
 * Both values are window coordinates. An unmounted mini player must not
 * contribute its old bounds while Search or the keyboard hides it.
 */
internal fun queueFeedbackAnchorTopY(
    dockTopInWindow: Float,
    miniPlayerTopInWindow: Float,
    dockVisible: Boolean,
    miniPlayerVisible: Boolean,
    fallbackTopInWindow: Float,
): Float {
    val dockTop = dockTopInWindow.takeIf { dockVisible && it.isFinite() }
    val playerTop = miniPlayerTopInWindow.takeIf { miniPlayerVisible && it.isFinite() }
    return listOfNotNull(dockTop, playerTop).minOrNull() ?: fallbackTopInWindow
}

/** Limit the bottom offset so the feedback remains on-screen on short IME layouts. */
internal fun queueFeedbackBottomPaddingPx(
    rootBottomInWindow: Float,
    anchorTopInWindow: Float,
    gapPx: Float,
    availableHeightPx: Float,
    feedbackHeightPx: Float,
): Float = (rootBottomInWindow - anchorTopInWindow + gapPx)
    .coerceIn(0f, (availableHeightPx - feedbackHeightPx).coerceAtLeast(0f))

/**
 * A single app-level subscriber survives the removal of the mini player during
 * Search/IME transitions. Dock and player bounds are measured in the same window.
 */
@Composable
internal fun QueueFeedbackHost(
    events: Flow<QueueActionFeedback>,
    hazeState: HazeState,
    controls: FloatingControlsTouchBounds,
    dockVisible: Boolean,
    miniPlayerVisible: Boolean,
    playerExpanded: Boolean,
    reduceMotion: Boolean,
) {
    var feedback by remember { mutableStateOf<QueueActionFeedback?>(null) }
    var feedbackVisible by remember { mutableStateOf(false) }
    LaunchedEffect(events) {
        events.collectLatest { event ->
            feedback = event
            feedbackVisible = true
            delay(if (event.kind == QueueActionKind.SOURCE_DELETED) 5_000L else 1_550L)
            feedbackVisible = false
            delay(260L)
            if (feedback == event) feedback = null
        }
    }

    val density = LocalDensity.current
    val imeOrNavigationInsetPx = WindowInsets.ime.union(WindowInsets.navigationBars).getBottom(density)
    var rootBottomInWindow by remember { mutableFloatStateOf(Float.NaN) }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().onGloballyPositioned {
            rootBottomInWindow = it.boundsInWindow().bottom
        },
    ) {
        val rootBottom = rootBottomInWindow.takeIf(Float::isFinite)
            ?: with(density) { maxHeight.toPx() }
        val fallbackDockHeightPx = with(density) { if (dockVisible) 82.dp.toPx() else 0f }
        val fallbackTop = rootBottom - imeOrNavigationInsetPx - fallbackDockHeightPx
        val anchorTop = queueFeedbackAnchorTopY(
            dockTopInWindow = controls.dockTopY,
            miniPlayerTopInWindow = controls.miniPlayerTopY,
            dockVisible = dockVisible,
            miniPlayerVisible = miniPlayerVisible,
            fallbackTopInWindow = fallbackTop,
        )
        val bottomPaddingPx = queueFeedbackBottomPaddingPx(
            rootBottomInWindow = rootBottom,
            anchorTopInWindow = anchorTop,
            gapPx = with(density) { 10.dp.toPx() },
            availableHeightPx = with(density) { maxHeight.toPx() },
            feedbackHeightPx = with(density) { 48.dp.toPx() },
        )

        AnimatedVisibility(
            visible = feedbackVisible && feedback != null && !playerExpanded,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 30.dp)
                .padding(bottom = with(density) { bottomPaddingPx.toDp() })
                .testTag("queue-action-feedback"),
            enter = slideInVertically(
                animationSpec = tween(if (reduceMotion) 0 else 260, easing = FastOutSlowInEasing),
                initialOffsetY = { if (reduceMotion) 0 else it / 2 },
            ) + fadeIn(animationSpec = tween(if (reduceMotion) 0 else 180)),
            exit = slideOutVertically(
                animationSpec = tween(if (reduceMotion) 0 else 240, easing = FastOutSlowInEasing),
                targetOffsetY = { if (reduceMotion) 0 else it / 2 },
            ) + fadeOut(animationSpec = tween(if (reduceMotion) 0 else 170)),
        ) {
            feedback?.let { QueueActionFeedbackPill(hazeState = hazeState, feedback = it) }
        }
    }
}

@Composable
private fun QueueActionFeedbackPill(
    hazeState: HazeState,
    feedback: QueueActionFeedback,
) {
    val prefix = when (feedback.kind) {
        QueueActionKind.PLAY_NEXT -> "Playing next"
        QueueActionKind.ADD_TO_END -> "Added to queue"
        QueueActionKind.REMOVED -> "Removed from queue"
        QueueActionKind.CLEARED -> "Queue cleared"
        QueueActionKind.SOURCE_DELETED -> "Deleted from Telegram"
    }
    GlassSurface(
        hazeState = hazeState,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        fallbackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (feedback.kind == QueueActionKind.SOURCE_DELETED) "!" else "✓",
                style = MaterialTheme.typography.titleMedium,
                color = if (feedback.kind == QueueActionKind.SOURCE_DELETED)
                    MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = when (feedback.kind) {
                    QueueActionKind.CLEARED -> prefix
                    QueueActionKind.SOURCE_DELETED ->
                        "Deleted: ${feedback.trackTitle} · Next in 5s"
                    else -> "$prefix · ${feedback.trackTitle}"
                },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
