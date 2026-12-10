package dev.behradhz.meowzix.navigation

import org.junit.Assert.assertEquals
import dev.behradhz.meowzix.domain.playback.QueueActionFeedback
import dev.behradhz.meowzix.domain.playback.QueueActionKind
import org.junit.Test

class QueueFeedbackHostTest {
    @Test fun libraryConfirmationsDescribeTheCommittedAction() {
        assertEquals("Added to Library · Night Song", actionFeedbackText(
            QueueActionFeedback(QueueActionKind.LIBRARY_ADDED, "Night Song"),
        ))
        assertEquals("Removed from Library · 3 songs", actionFeedbackText(
            QueueActionFeedback(QueueActionKind.LIBRARY_REMOVED, "3 songs"),
        ))
        assertEquals("Added to queue · Night Song", actionFeedbackText(
            QueueActionFeedback(QueueActionKind.ADD_TO_END, "Night Song"),
        ))
    }

    @Test fun regularDockAnchorsAboveMiniPlayer() {
        assertEquals(620f, queueFeedbackAnchorTopY(
            dockTopInWindow = 760f,
            miniPlayerTopInWindow = 620f,
            dockVisible = true,
            miniPlayerVisible = true,
            fallbackTopInWindow = 710f,
        ), 0f)
    }

    @Test fun searchIgnoresHiddenMiniPlayerAndTracksImeDockMovement() {
        assertEquals(360f, queueFeedbackAnchorTopY(
            dockTopInWindow = 360f,
            miniPlayerTopInWindow = 620f,
            dockVisible = true,
            miniPlayerVisible = false,
            fallbackTopInWindow = 700f,
        ), 0f)
    }

    @Test fun unmountedDockAndPlayerUseImeFallbackInsteadOfStaleBounds() {
        assertEquals(410f, queueFeedbackAnchorTopY(
            dockTopInWindow = 760f,
            miniPlayerTopInWindow = 620f,
            dockVisible = false,
            miniPlayerVisible = false,
            fallbackTopInWindow = 410f,
        ), 0f)
    }

    @Test fun invalidFirstFrameMeasurementsUseFallback() {
        assertEquals(420f, queueFeedbackAnchorTopY(
            dockTopInWindow = Float.POSITIVE_INFINITY,
            miniPlayerTopInWindow = Float.NaN,
            dockVisible = true,
            miniPlayerVisible = true,
            fallbackTopInWindow = 420f,
        ), 0f)
    }

    @Test fun feedbackDoesNotClipOffTopOfShortKeyboardLayouts() {
        assertEquals(312f, queueFeedbackBottomPaddingPx(
            rootBottomInWindow = 400f,
            anchorTopInWindow = 10f,
            gapPx = 10f,
            availableHeightPx = 360f,
            feedbackHeightPx = 48f,
        ), 0f)
    }
}
