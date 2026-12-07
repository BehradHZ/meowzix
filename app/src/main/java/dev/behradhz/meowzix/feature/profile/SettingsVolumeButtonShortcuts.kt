package dev.behradhz.meowzix.feature.profile

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.behradhz.meowzix.domain.settings.VolumeButtonShortcutMode
import dev.behradhz.meowzix.playback.VolumeButtonCalibrationState
import dev.behradhz.meowzix.ui.components.MeowzixGlassDialog

@Composable
internal fun SettingsVolumeButtonShortcuts(
    enabled: Boolean,
    mode: VolumeButtonShortcutMode,
    windowMs: Int,
    onEnabledChange: (Boolean) -> Unit,
    onModeChange: (VolumeButtonShortcutMode) -> Unit,
    onCalibrate: () -> Unit,
) {
    SettingsToggleRow(
        "Volume button shortcuts",
        "Use the volume buttons to switch tracks while Meowzix is playing.",
        Icons.AutoMirrored.Rounded.VolumeUp,
        enabled,
        onEnabledChange,
        showSubtitle = true,
        subtitleMaxLines = 3,
    )
    AnimatedVisibility(
        visible = enabled,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 7.dp)
                .selectableGroup().testTag("volume-shortcut-mode-group"),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            VolumeShortcutChoice(
                title = "Hold",
                subtitle = "Press and hold for 500 ms to skip.",
                selected = mode == VolumeButtonShortcutMode.HOLD,
                tag = "volume-shortcut-hold",
                onSelect = { onModeChange(VolumeButtonShortcutMode.HOLD) },
            )
            VolumeShortcutChoice(
                title = "Double tap",
                subtitle = "Two quick presses on the same button · " + windowMs + " ms",
                selected = mode == VolumeButtonShortcutMode.DOUBLE_TAP,
                tag = "volume-shortcut-double-tap",
                onSelect = { onModeChange(VolumeButtonShortcutMode.DOUBLE_TAP) },
                action = if (mode == VolumeButtonShortcutMode.DOUBLE_TAP) {
                    {
                        OutlinedButton(
                            onClick = onCalibrate,
                            modifier = Modifier.testTag("volume-shortcut-calibrate"),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                        ) { Text("Calibrate") }
                    }
                } else null,
            )
        }
    }
}

@Composable
private fun VolumeShortcutChoice(
    title: String,
    subtitle: String,
    selected: Boolean,
    tag: String,
    onSelect: () -> Unit,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(tag),
        shape = RoundedCornerShape(18.dp),
        color = if (selected) colors.primary.copy(alpha = 0.15f)
            else colors.surfaceVariant.copy(alpha = 0.24f),
        border = BorderStroke(
            1.dp,
            if (selected) colors.primary.copy(alpha = 0.45f)
            else colors.outlineVariant.copy(alpha = 0.35f),
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f)
                    .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
                    .semantics { stateDescription = if (selected) "Selected" else "Not selected" }
                    .padding(vertical = 8.dp, horizontal = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RadioButton(selected = selected, onClick = null, modifier = Modifier.size(36.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            action?.invoke()
        }
    }
}

@Composable
internal fun VolumeButtonCalibrationDialog(
    state: VolumeButtonCalibrationState,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    MeowzixGlassDialog(onDismiss = onDismiss, tag = "volume-calibration-dialog") { dismiss ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Calibrate double tap", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold)
                Text("Set your comfortable tapping speed", style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
            IconButton(onClick = dismiss, modifier = Modifier.testTag("volume-calibration-close")) {
                Icon(Icons.Rounded.Close, contentDescription = "Close calibration")
            }
        }
        Text(
            "Press Volume Up or Volume Down twice with two short taps on the same button. " +
                "During calibration, neither the volume nor the current track will change.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = colors.primary.copy(alpha = 0.10f),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (state) {
                    VolumeButtonCalibrationState.Waiting -> {
                        CircularProgressIndicator(modifier = Modifier.size(30.dp), strokeWidth = 3.dp)
                        Text("Waiting for two volume-button taps…", fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("volume-calibration-waiting"))
                    }
                    is VolumeButtonCalibrationState.Captured -> {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = colors.primary)
                        Text(state.intervalMs.toString() + " ms measured",
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("volume-calibration-result"))
                        Text("With 80 ms tolerance: " + state.windowMs + " ms tap window",
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    is VolumeButtonCalibrationState.Failed -> {
                        Text(state.message, style = MaterialTheme.typography.bodyMedium,
                            color = colors.error, modifier = Modifier.testTag("volume-calibration-failed"))
                    }
                    VolumeButtonCalibrationState.Idle -> {
                        Text("Preparing calibration…", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        Text(
            "A single tap adjusts volume after the tap window. Holding a key still adjusts volume.",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = dismiss) { Text("Cancel") }
            OutlinedButton(onClick = onRetry, modifier = Modifier.testTag("volume-calibration-retry")) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(17.dp))
                Text("Retry")
            }
            if (state is VolumeButtonCalibrationState.Captured) {
                Button(
                    onClick = { onSave(state.windowMs) },
                    modifier = Modifier.testTag("volume-calibration-save"),
                ) { Text("Save") }
            }
        }
    }
}
