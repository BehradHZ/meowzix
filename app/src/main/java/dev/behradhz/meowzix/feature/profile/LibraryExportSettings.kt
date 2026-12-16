package dev.behradhz.meowzix.feature.profile

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.behradhz.meowzix.feature.library.LibraryExchangeViewModel
import java.time.LocalDate

@Composable
internal fun LibraryExportSettings(viewModel: LibraryExchangeViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val state by viewModel.exportState.collectAsStateWithLifecycle()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        uri?.let(viewModel::export)
    }
    SettingsActionRow(
        "Export library",
        "Music metadata, available lyrics and cached audio analysis. Review the file before sharing it with an AI service.",
        Icons.Rounded.Description,
        if (state.busy) "Exporting…" else "Export",
        { launcher.launch("meowzix-library-" + LocalDate.now() + ".txt") },
        enabled = !state.busy,
        showSubtitle = true,
        subtitleMaxLines = 4,
    )
    if (state.busy) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Reading library: " + state.processed + " / " + state.total + " tracks",
                style = MaterialTheme.typography.bodySmall)
            if (state.total > 0) {
                LinearProgressIndicator(
                    progress = { state.processed.toFloat() / state.total },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp)) }
    state.savedUri?.let { uri ->
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text("Exported " + state.total + " tracks", style = MaterialTheme.typography.titleSmall)
            Text(state.location.orEmpty(), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { openOrShare(context, uri, false) }, modifier = Modifier.testTag("library-export-open")) {
                    Icon(Icons.Rounded.OpenInNew, null, Modifier.size(18.dp))
                    Text("Open", Modifier.padding(start = 6.dp))
                }
                TextButton(onClick = { openOrShare(context, uri, true) }, modifier = Modifier.testTag("library-export-share")) {
                    Icon(Icons.Rounded.Share, null, Modifier.size(18.dp))
                    Text("Share", Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

private fun openOrShare(context: Context, uri: Uri, share: Boolean) {
    val intent = if (share) Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
    } else Intent(Intent.ACTION_VIEW).setDataAndType(uri, "text/plain")
    intent.clipData = ClipData.newRawUri("Meowzix library", uri)
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(intent, if (share) "Share library export" else "Open library export"))
    } catch (_: Exception) {
        Toast.makeText(context, "Unable to open this document. Find it in the chosen storage location.", Toast.LENGTH_LONG).show()
    }
}
