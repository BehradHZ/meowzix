package dev.behradhz.meowzix.feature.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import dev.behradhz.meowzix.ui.components.MeowzixHeaderAction

/** Same anchored Material scale/fade popup and glass surface as the Library three-dot menu. */
@Composable
internal fun PlaylistCreateMenu(onCreate: () -> Unit, onImport: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(18.dp)
    val colors = MaterialTheme.colorScheme
    Box {
        MeowzixHeaderAction("Playlist actions", Icons.Rounded.Add, { expanded = true })
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.width(256.dp),
            offset = DpOffset((-8).dp, 0.dp),
            containerColor = Color.Transparent,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Column(Modifier.fillMaxWidth().clip(shape)
                .background(Brush.verticalGradient(listOf(
                    colors.surface.copy(alpha = 0.92f),
                    colors.surfaceVariant.copy(alpha = 0.97f),
                    colors.surface.copy(alpha = 0.995f),
                )))
                .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
                .padding(vertical = 8.dp)
                .testTag("glass-playlist-create-menu")) {
                DropdownMenuItem(
                    text = { Text("New playlist") },
                    leadingIcon = { Icon(Icons.Rounded.Add, null) },
                    onClick = { expanded = false; onCreate() },
                )
                DropdownMenuItem(
                    text = { Text("Import playlist") },
                    leadingIcon = { Icon(Icons.Rounded.FolderOpen, null) },
                    onClick = { expanded = false; onImport() },
                )
            }
        }
    }
}
