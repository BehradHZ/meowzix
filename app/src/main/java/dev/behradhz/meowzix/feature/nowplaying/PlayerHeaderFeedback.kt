package dev.behradhz.meowzix.feature.nowplaying

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.behradhz.meowzix.domain.playback.QueueActionFeedback
import dev.behradhz.meowzix.domain.playback.QueueActionKind
import dev.behradhz.meowzix.navigation.actionFeedbackText

/** Swap content inside the existing glass header; the collapse button stays outside. */
@Composable
internal fun PlayerHeaderFeedbackContent(
    feedback: QueueActionFeedback?,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
    normalContent: @Composable () -> Unit,
) {
    Crossfade(
        targetState = feedback,
        modifier = modifier.clipToBounds(),
        animationSpec = if (reduceMotion) snap() else tween(200),
        label = "player-header-feedback",
    ) { event ->
        if (event == null) {
            normalContent()
        } else {
            val warning = event.kind == QueueActionKind.SOURCE_DELETED
            val accent = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            Row(
                Modifier.fillMaxSize().padding(end = 16.dp)
                    .testTag("player-header-feedback")
                    .semantics { liveRegion = LiveRegionMode.Polite },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (warning) {
                    Text("!", color = accent, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(end = 8.dp))
                } else {
                    Icon(Icons.Rounded.Check, contentDescription = null, tint = accent,
                        modifier = Modifier.padding(end = 8.dp))
                }
                Text(
                    text = actionFeedbackText(event),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
