package dev.behradhz.meowzix.feature.nowplaying

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.behradhz.meowzix.domain.playback.QueueActionFeedback
import dev.behradhz.meowzix.domain.playback.QueueActionKind
import dev.behradhz.meowzix.ui.theme.MeowzixTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerHeaderFeedbackTest {
    @get:Rule val compose = createComposeRule()

    @Test fun feedbackReplacesTitleAndRestoresWithoutChangingHeaderBounds() {
        val event = mutableStateOf<QueueActionFeedback?>(null)
        compose.setContent {
            MeowzixTheme(darkTheme = true) {
                Box(Modifier.fillMaxWidth().height(50.dp).testTag("header")) {
                    PlayerHeaderFeedbackContent(
                        feedback = event.value,
                        reduceMotion = true,
                        modifier = Modifier.matchParentSize(),
                    ) { Text("Now Playing") }
                }
            }
        }
        val original = compose.onNodeWithTag("header").getUnclippedBoundsInRoot()
        compose.onNodeWithText("Now Playing").assertIsDisplayed()

        compose.runOnIdle {
            event.value = QueueActionFeedback(QueueActionKind.LIBRARY_ADDED, "Night Song")
        }
        compose.onNodeWithText("Added to Library · Night Song").assertIsDisplayed()
        compose.onNodeWithText("Now Playing").assertDoesNotExist()
        assertEquals(original, compose.onNodeWithTag("header").getUnclippedBoundsInRoot())

        compose.runOnIdle { event.value = QueueActionFeedback(QueueActionKind.REMOVED, "Other Song") }
        compose.onNodeWithText("Removed from queue · Other Song").assertIsDisplayed()
        compose.onNodeWithText("Added to Library · Night Song").assertDoesNotExist()

        compose.runOnIdle { event.value = null }
        compose.onNodeWithText("Now Playing").assertIsDisplayed()
        compose.onNodeWithTag("player-header-feedback").assertDoesNotExist()
        assertEquals(original, compose.onNodeWithTag("header").getUnclippedBoundsInRoot())
    }
}
