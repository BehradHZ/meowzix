package dev.behradhz.meowzix.feature.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import dev.behradhz.meowzix.domain.library.ImportedPlaylist
import dev.behradhz.meowzix.domain.library.PlaylistTextCodec
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PlaylistImportDialog(
    onDismiss: () -> Unit,
    onImported: (UUID) -> Unit,
    viewModel: LibraryExchangeViewModel = hiltViewModel(),
) {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<ImportedPlaylist?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) {
            busy = true
            error = null
            preview = null
            scope.launch {
                try {
                    text = viewModel.readPlaylist(uri)
                    preview = viewModel.preview(text)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (invalid: IllegalArgumentException) {
                    error = invalid.message ?: "Invalid playlist."
                } catch (_: Exception) {
                    error = "Unable to read the playlist file."
                } finally {
                    busy = false
                }
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Import playlist") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Choose a Meowzix playlist text file or paste an AI-generated playlist. Only tracks already in your library can be imported.")
                TextButton(
                    onClick = { launcher.launch(arrayOf("text/*", "application/octet-stream")) },
                    enabled = !busy,
                    modifier = Modifier.testTag("playlist-import-file"),
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                    Text("  Choose file")
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { value ->
                        if (value.length <= PlaylistTextCodec.MAX_CHARS) {
                            text = value
                            preview = null
                            error = null
                        } else {
                            text = ""
                            preview = null
                            error = "Playlist text is too large."
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("playlist-import-text"),
                    label = { Text("Playlist text") },
                    placeholder = { Text(PlaylistTextCodec.HEADER + "\nName: …\nTracks:\n…") },
                    minLines = 3,
                    maxLines = 6,
                    enabled = !busy,
                )
                preview?.let { value ->
                    Text(value.title + " · " + value.trackIds.size + " matched tracks",
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("playlist-import-preview"))
                    value.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(
                enabled = text.isNotBlank() && !busy,
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            if (preview == null) preview = viewModel.preview(text)
                            else onImported(viewModel.importPlaylist(text))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (invalid: IllegalArgumentException) {
                            preview = null
                            error = invalid.message ?: "Invalid playlist."
                        } catch (_: Exception) {
                            error = "Unable to create the playlist. No tracks were imported."
                        } finally {
                            busy = false
                        }
                    }
                },
                modifier = Modifier.testTag("playlist-import-confirm"),
            ) { Text(if (busy) "Working…" else if (preview == null) "Preview" else "Create playlist") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } },
    )
}
