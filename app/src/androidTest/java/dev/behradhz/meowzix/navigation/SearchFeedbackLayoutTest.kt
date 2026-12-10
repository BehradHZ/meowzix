package dev.behradhz.meowzix.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import dev.chrisbanes.haze.rememberHazeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchFeedbackLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun reservedSlotRemainsAboveResultsInShortKeyboardLayout() {
        val presentation = mutableStateOf(ActionFeedbackPresentation())
        val height = mutableStateOf(340.dp)
        compose.setContent {
            MeowzixTheme(darkTheme = true) {
                Box(Modifier.fillMaxWidth().height(height.value)) {
                    DockFeedbackStack(
                        hazeState = rememberHazeState(),
                        presentation = presentation.value,
                        searchActive = true,
                        showSearchPanel = true,
                        reduceMotion = true,
                        modifier = Modifier.fillMaxWidth(),
                        searchPanel = {
                            Box(Modifier.fillMaxWidth().fillMaxHeight().testTag("results"))
                        },
                        dock = {
                            Box(Modifier.fillMaxWidth().height(72.dp).testTag("dock"))
                        },
                    )
                }
            }
        }

        fun assertOrder() {
            val slot = compose.onNodeWithTag("search-feedback-slot").getUnclippedBoundsInRoot()
            val results = compose.onNodeWithTag("results").getUnclippedBoundsInRoot()
            val dock = compose.onNodeWithTag("dock").getUnclippedBoundsInRoot()
            assertTrue(slot.bottom <= results.top)
            assertTrue(results.bottom <= dock.top)
            assertTrue(results.bottom > results.top)
        }
        assertOrder()
        val before = compose.onNodeWithTag("results").getUnclippedBoundsInRoot()
        compose.runOnIdle {
            presentation.value = ActionFeedbackPresentation(
                QueueActionFeedback(QueueActionKind.LIBRARY_ADDED, "Night Song"), true,
            )
        }
        compose.onNodeWithText("Added to Library · Night Song").assertIsDisplayed()
        assertEquals(before, compose.onNodeWithTag("results").getUnclippedBoundsInRoot())
        assertOrder()

        compose.runOnIdle { height.value = 220.dp }
        compose.onNodeWithText("Added to Library · Night Song").assertIsDisplayed()
        assertOrder()
        val banner = compose.onNodeWithTag("queue-action-feedback").getUnclippedBoundsInRoot()
        val results = compose.onNodeWithTag("results").getUnclippedBoundsInRoot()
        assertTrue(banner.bottom <= results.top)
    }
}
