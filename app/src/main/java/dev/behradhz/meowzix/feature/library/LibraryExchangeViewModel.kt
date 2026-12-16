package dev.behradhz.meowzix.feature.library

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.behradhz.meowzix.data.repository.LibraryExchangeService
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class LibraryExportState(
    val busy: Boolean = false,
    val processed: Int = 0,
    val total: Int = 0,
    val savedUri: Uri? = null,
    val location: String? = null,
    val error: String? = null,
)

@HiltViewModel
class LibraryExchangeViewModel @Inject constructor(
    private val exchange: LibraryExchangeService,
) : ViewModel() {
    private val _exportState = MutableStateFlow(LibraryExportState())
    val exportState = _exportState.asStateFlow()

    fun export(uri: Uri) {
        if (_exportState.value.busy) return
        _exportState.value = LibraryExportState(busy = true)
        viewModelScope.launch {
            try {
                val result = exchange.export(uri) { processed, total ->
                    _exportState.value = LibraryExportState(busy = true, processed = processed, total = total)
                }
                _exportState.value = LibraryExportState(
                    processed = result.trackCount, total = result.trackCount,
                    savedUri = uri, location = result.location,
                )
            } catch (cancelled: CancellationException) {
                _exportState.value = LibraryExportState()
                throw cancelled
            } catch (_: Exception) {
                _exportState.value = LibraryExportState(error = "Export failed. Check storage access and try again.")
            }
        }
    }

    suspend fun readPlaylist(uri: Uri) = exchange.readPlaylist(uri)
    suspend fun preview(text: String) = exchange.preview(text)
    suspend fun importPlaylist(text: String) = exchange.importPlaylist(text)
}
