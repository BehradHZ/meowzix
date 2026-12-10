package dev.behradhz.meowzix.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

internal data class ActionFeedbackPresentation(
    val feedback: QueueActionFeedback? = null,
    val visible: Boolean = false,
)

/** One subscriber survives changes of destination, keyboard and player expansion. */
@Composable
internal fun rememberActionFeedback(events: Flow<QueueActionFeedback>): ActionFeedbackPresentation {
    var presentation by remember(events) { mutableStateOf(ActionFeedbackPresentation()) }
    LaunchedEffect(events) {
        events.collectLatest { event ->
            presentation = ActionFeedbackPresentation(event, true)
            delay(if (event.kind == QueueActionKind.SOURCE_DELETED) 5_000L else 2_000L)
            presentation = ActionFeedbackPresentation(event, false)
            delay(260L)
            presentation = ActionFeedbackPresentation()
        }
    }
    return presentation
}

/**
 * Measure the reserved feedback slot and dock before the weighted search results.
 * The results can scroll, but cannot occupy the notification's space. Reserve the
 * same height even when the slot is empty so showing feedback never jumps the list.
 */
@Composable
internal fun DockFeedbackStack(
    hazeState: HazeState,
    presentation: ActionFeedbackPresentation,
    searchActive: Boolean,
    showSearchPanel: Boolean,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
    searchPanel: @Composable () -> Unit,
    dock: @Composable () -> Unit,
) {
    val slotHeight = with(LocalDensity.current) { 24.sp.toDp() + 24.dp }.coerceAtLeast(56.dp)
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (searchActive) {
            Box(
                Modifier.fillMaxWidth().height(slotHeight).clipToBounds()
                    .testTag("search-feedback-slot"),
                contentAlignment = Alignment.Center,
            ) {
                ActionFeedbackBanner(
                    hazeState = hazeState,
                    presentation = presentation,
                    reduceMotion = reduceMotion,
                    slide = false,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
        }
        if (showSearchPanel) {
            Box(Modifier.fillMaxWidth().weight(1f, fill = false)) { searchPanel() }
        }
        dock()
    }
}

/** Non-search feedback follows the measured dock/mini-player or the safe screen edge. */
@Composable
internal fun QueueFeedbackHost(
    presentation: ActionFeedbackPresentation,
    hazeState: HazeState,
    controls: FloatingControlsTouchBounds,
    dockVisible: Boolean,
    miniPlayerVisible: Boolean,
    playerExpanded: Boolean,
    searchActive: Boolean,
    reduceMotion: Boolean,
) {
    // Search has its own structural slot. The expanded player is above that slot.
    if (searchActive && !playerExpanded) return
    if (playerExpanded) {
        Box(Modifier.fillMaxSize()) {
            ActionFeedbackBanner(
                hazeState, presentation, reduceMotion, slide = false,
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(horizontal = 30.dp, vertical = 10.dp),
            )
        }
        return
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

        ActionFeedbackBanner(
            hazeState, presentation, reduceMotion, slide = true,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .padding(horizontal = 30.dp)
                .padding(bottom = with(density) { bottomPaddingPx.toDp() }),
        )
    }
}

@Composable
private fun ActionFeedbackBanner(
    hazeState: HazeState,
    presentation: ActionFeedbackPresentation,
    reduceMotion: Boolean,
    slide: Boolean,
    modifier: Modifier = Modifier,
) {
    val fadeInSpec = fadeIn(animationSpec = tween(if (reduceMotion) 0 else 180))
    val fadeOutSpec = fadeOut(animationSpec = tween(if (reduceMotion) 0 else 170))
    AnimatedVisibility(
        visible = presentation.visible && presentation.feedback != null,
        modifier = modifier,
        enter = if (slide && !reduceMotion) slideInVertically(
            animationSpec = tween(260, easing = FastOutSlowInEasing),
            initialOffsetY = { it / 2 },
        ) + fadeInSpec else fadeInSpec,
        exit = if (slide && !reduceMotion) slideOutVertically(
            animationSpec = tween(240, easing = FastOutSlowInEasing),
            targetOffsetY = { it / 2 },
        ) + fadeOutSpec else fadeOutSpec,
    ) {
        presentation.feedback?.let { QueueActionFeedbackPill(hazeState, it) }
    }
}

internal fun actionFeedbackText(feedback: QueueActionFeedback): String = when (feedback.kind) {
    QueueActionKind.PLAY_NEXT -> "Playing next · ${feedback.trackTitle}"
    QueueActionKind.ADD_TO_END -> "Added to queue · ${feedback.trackTitle}"
    QueueActionKind.REMOVED -> "Removed from queue · ${feedback.trackTitle}"
    QueueActionKind.CLEARED -> "Queue cleared"
    QueueActionKind.SOURCE_DELETED -> "Deleted: ${feedback.trackTitle} · Next in 5s"
    QueueActionKind.LIBRARY_ADDED -> "Added to Library · ${feedback.trackTitle}"
    QueueActionKind.LIBRARY_REMOVED -> "Removed from Library · ${feedback.trackTitle}"
}

@Composable
private fun QueueActionFeedbackPill(
    hazeState: HazeState,
    feedback: QueueActionFeedback,
) {
    GlassSurface(
        hazeState = hazeState,
        modifier = Modifier.fillMaxWidth().testTag("queue-action-feedback")
            .semantics { liveRegion = LiveRegionMode.Polite },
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
                text = actionFeedbackText(feedback),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
