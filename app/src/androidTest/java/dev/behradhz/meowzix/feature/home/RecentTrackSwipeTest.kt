package dev.behradhz.meowzix.feature.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.behradhz.meowzix.ui.theme.MeowzixTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecentTrackSwipeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun directionalSwipesQueueOnceWithoutPlayingAndTapStillPlays() {
        var next = 0
        var queued = 0
        var played = 0
        compose.setContent {
            MeowzixTheme(darkTheme = true) {
                Box(Modifier.width(300.dp)) {
                    RecentTrackSwipe(
                        modifier = Modifier.testTag("recent-swipe"),
                        onPlayNext = { next++ },
                        onAddToQueue = { queued++ },
                    ) {
                        Box(Modifier.fillMaxWidth().height(64.dp)
                            .testTag("recent-play").clickable { played++ })
                    }
                }
            }
        }
        compose.onNodeWithTag("recent-swipe").performTouchInput { swipeRight() }
        compose.runOnIdle {
            assertEquals(1, next)
            assertEquals(0, queued)
            assertEquals(0, played)
        }
        compose.onNodeWithTag("recent-swipe").performTouchInput { swipeLeft() }
        compose.runOnIdle {
            assertEquals(1, next)
            assertEquals(1, queued)
            assertEquals(0, played)
        }
        compose.onNodeWithTag("recent-play").performClick()
        compose.runOnIdle { assertEquals(1, played) }
    }
}
