package dev.behradhz.meowzix.feature.library

import kotlinx.coroutines.delay
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import dev.behradhz.meowzix.navigation.dockAwareBottomPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import dev.behradhz.meowzix.ui.components.GlassLazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import dev.behradhz.meowzix.ui.components.GlassLazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowForward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.QueueMusic
import androidx.compose.material.icons.rounded.QueuePlayNext
import androidx.compose.material.icons.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.behradhz.meowzix.core.model.Track
import dev.behradhz.meowzix.domain.downloads.OfflineDownload
import dev.behradhz.meowzix.domain.library.LibraryTrackAvailability
import dev.behradhz.meowzix.domain.library.PlaylistSummary
import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.domain.settings.LibrarySelectionAction
import dev.behradhz.meowzix.domain.settings.selectionShouldLike
import dev.behradhz.meowzix.navigation.ContextualSelectionController
import dev.behradhz.meowzix.ui.components.TrackArtwork
import dev.behradhz.meowzix.ui.components.GlassSurface
import dev.behradhz.meowzix.ui.components.MeowzixStickyHeader
import dev.behradhz.meowzix.ui.components.MeowzixHeaderAction
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.HazeState
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.launch

private enum class PlaylistTrackSort(val label: String) {
    CUSTOM("Custom"),
    NAME("Name"),
    MODIFIED("Modified"),
}

private enum class PlaylistGroupBy(val label: String) {
    NONE("None"),
    ARTIST("Artist"),
    ALBUM("Album"),
    YEAR("Year"),
}

@Composable
internal fun PlaylistsSectionV3(
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState =
        androidx.compose.foundation.lazy.grid.rememberLazyGridState(),
    playlists: List<PlaylistSummary>,
    playlistArtwork: Map<UUID, String?>,
    newTracksByPlaylist: Map<UUID, Set<UUID>> = emptyMap(),
    reduceMotion: Boolean = false,
    favoriteTracks: List<Track>,
    onOpenFavorites: () -> Unit,
    onOpenPlaylist: (UUID) -> Unit,
    onCreate: (() -> Unit)? = null,
    onSaveQueue: (() -> Unit)? = null,
    onImport: (() -> Unit)? = null,
) {
    var confirmSaveQueue by rememberSaveable { mutableStateOf(false) }
    if (confirmSaveQueue && onSaveQueue != null) {
        AlertDialog(
            onDismissRequest = { confirmSaveQueue = false },
            title = { Text("Save current queue?") },
            text = { Text("Create a new playlist from the tracks currently in your queue? Your queue and music files will stay unchanged.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmSaveQueue = false
                        onSaveQueue()
                    },
                ) { Text("Save as playlist") }
            },
            dismissButton = {
                TextButton(onClick = { confirmSaveQueue = false }) { Text("Cancel") }
            },
        )
    }

    PlaylistGlassBackdrop(variation = 1) { hazeState ->
        Box(Modifier.fillMaxSize()) {
            GlassLazyVerticalGrid(
                state = gridState,
                columns = GridCells.Adaptive(minSize = 156.dp),
                modifier = Modifier.fillMaxSize().statusBarsPadding()
                    .hazeSource(hazeState).testTag("playlist-grid"),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 100.dp, bottom = dockAwareBottomPadding(188.dp)),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
            item(key = "favorites-v3", span = { GridItemSpan(maxLineSpan) }) {
                PlaylistMorphCardV3(
                    hazeState = hazeState,
                    title = "Favorites",
                    artworkRef = null,
                    favorite = true,
                    trackCount = favoriteTracks.size,
                    onClick = onOpenFavorites,
                )
            }
            item(key = "playlist-count", span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Playlists", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("${playlists.size}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(playlists, key = { "playlist-v3:${it.id}" }, contentType = { "playlist" }) { playlist ->
                PlaylistMorphCardV3(
                    hazeState = hazeState,
                    title = playlist.title,
                    artworkRef = playlist.artworkRef ?: playlistArtwork[playlist.id],
                    favorite = false,
                    trackCount = playlist.trackCount,
                    newSongCount = if (playlist.newTrackHighlightEnabled) newTracksByPlaylist[playlist.id]?.size ?: 0 else 0,
                    reduceMotion = reduceMotion,
                    onClick = { onOpenPlaylist(playlist.id) },
                )
            }
            if (playlists.isEmpty()) {
                item(key = "no-playlists", span = { GridItemSpan(maxLineSpan) }) {
                    PlaylistGlassPanel(hazeState, Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(24.dp)) {
                            Icon(Icons.Rounded.PlaylistPlay, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                            Text("Make it yours", modifier = Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Create a playlist or save your current queue to start a collection.",
                                modifier = Modifier.padding(top = 6.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            }
            MeowzixStickyHeader(
                title = "Your collections",
                subtitle = "A place for every mood.",
                hazeState = hazeState,
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                onCreate?.let { create ->
                    if (onImport == null) MeowzixHeaderAction("New playlist", Icons.Rounded.Add, create)
                    else PlaylistCreateMenu(onCreate = create, onImport = onImport)
                }
                onSaveQueue?.let {
                    MeowzixHeaderAction(
                        "Save queue", Icons.Rounded.PlaylistAdd,
                        onClick = { confirmSaveQueue = true },
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaylistMorphCardV3(
    hazeState: HazeState,
    title: String,
    artworkRef: String?,
    favorite: Boolean,
    trackCount: Int,
    onClick: () -> Unit,
    newSongCount: Int = 0,
    reduceMotion: Boolean = false,
) {
    val newArrival = newSongCount > 0
    val titleTint by animateColorAsState(
        targetValue = if (newArrival) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface,
        animationSpec = if (reduceMotion) snap() else tween(480),
        label = "playlist-new-title",
    )
    PlaylistGlassPanel(
        hazeState = hazeState,
        modifier = Modifier.fillMaxWidth()
            .then(if (favorite) Modifier else Modifier.height(232.dp))
            .testTag("playlist-card:$title")
            .clickable(role = Role.Button, onClick = onClick),
        accented = favorite,
        newArrival = newArrival,
        reduceMotion = reduceMotion,
    ) {
        if (favorite) {
            Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                PlaylistArtworkV3(null, title, true, 92.dp)
                Column(Modifier.weight(1f).padding(start = 18.dp)) {
                    Text("THE ONES YOU LOVE", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    Text(title, modifier = Modifier.padding(top = 5.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(playlistTrackCount(trackCount), modifier = Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Rounded.ArrowForward, null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            }
        } else {
            Column(Modifier.fillMaxSize().padding(14.dp), horizontalAlignment = Alignment.Start) {
                BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val coverSize = minOf(maxWidth, 124.dp)
                    PlaylistArtworkV3(artworkRef, title, false, coverSize, newArrival, reduceMotion)
                }
                Spacer(Modifier.weight(1f))
                Text(
                    title,
                    modifier = Modifier.heightIn(min = 48.dp),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = titleTint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    playlistTrackCount(trackCount),
                    modifier = Modifier.padding(top = 5.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun playlistTrackCount(count: Int): String = if (count == 1) "1 track" else "$count tracks"

/** Delay the sticky title until the hero's cover/title/info row is completely hidden.
 * The action buttons may remain visible beneath the sticky bar.
 */
internal fun shouldRevealPlaylistCollapsedHeader(
    firstVisibleItemIndex: Int,
    heroSummaryBottomInRoot: Float,
    stickyHeaderBottomInRoot: Float,
): Boolean =
    firstVisibleItemIndex > 0 ||
        (stickyHeaderBottomInRoot > 0f && heroSummaryBottomInRoot <= stickyHeaderBottomInRoot)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PlaylistDetailScreenV3(
    isActive: Boolean = true,
    playlist: PlaylistSummary?,
    title: String,
    tracks: List<Track>,
    smartRecommendationsEnabled: Boolean = true,
    artworkRef: String?,
    editable: Boolean,
    isFavorites: Boolean,
    searchQuery: String = "",
    newTrackIds: Set<UUID> = emptySet(),
    reduceMotion: Boolean = false,
    onNewSongsToggle: (Boolean) -> Unit = {},
    onTrackInteracted: (Track) -> Unit = {},
    currentTrackId: UUID?,
    availability: Map<UUID, LibraryTrackAvailability>,
    downloads: Map<UUID, OfflineDownload>,
    playlists: List<PlaylistSummary>,
    onBack: () -> Unit,
    onSaveMetadata: (String, String?, String?) -> Unit,
    onPlay: (List<Track>, PlaybackMode) -> Unit,
    onPlayTrack: (Track, List<Track>) -> Unit,
    onPlayNext: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    onPinOffline: (Track) -> Unit,
    onRemoveOfflineCopy: (Track) -> Unit = {},
    onFavorite: (Track) -> Unit,
    onAddToPlaylist: (Track, UUID) -> Unit,
    onGoToArtist: (Track) -> Unit,
    onMove: (Int, Int) -> Unit,
    onRemove: (Track) -> Unit,
    onEnsureArtwork: (Track) -> Unit,
    onDelete: () -> Unit,
    deleting: Boolean = false,
    errorMessage: String? = null,
    canEditMetadata: Boolean = editable,
    onRestoreTelegramMetadata: () -> Unit = {},
    libraryTrackIds: Set<UUID> = emptySet(),
    onAddToLibrary: (Track) -> Unit = {},
    onRemoveTrack: ((Track, Boolean, Boolean) -> Unit)? = null,
    telegramPerson: Boolean = false,
    profileTrackIds: Set<UUID> = emptySet(),
    messageTrackIds: Set<UUID> = emptySet(),
    profileRefreshing: Boolean = false,
    profileRefreshStatus: String? = null,
    profileRefreshError: String? = null,
    onRefreshProfile: () -> Unit = {},
    collapsedTelegramSections: Set<String> = emptySet(),
    onTelegramSectionExpandedChange:
        (dev.behradhz.meowzix.domain.settings.TelegramPlaylistSection, Boolean) -> Unit = { _, _ -> },
    refreshing: Boolean = false,
    refreshError: String? = null,
    refreshStatus: String? = null,
    onRefresh: (() -> Unit)? = null,
    onBulkAddToLibrary: (List<Track>) -> Unit = {},
    onBulkRemoveFromLibrary: (List<Track>) -> Unit = {},
    onBulkAddToPlaylist: (List<Track>, UUID) -> Unit = { _, _ -> },
    onBulkAddToQueue: (List<Track>) -> Unit = {},
    onBulkLike: (List<Track>) -> Unit = {},
    onBulkUnlike: (List<Track>) -> Unit = {},
    onBulkForward: (List<Track>) -> Unit = {},
    selectionController: ContextualSelectionController? = null,
    selectionMoreActions: List<LibrarySelectionAction> = emptyList(),
    onBulkRemove: (List<Track>) -> Unit = {},
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = isActive && editing) { editing = false }
    if (editing && canEditMetadata) {
        PlaylistEditScreenV3(
            initialTitle = title,
            initialDescription = playlist?.description,
            initialArtworkRef = playlist?.artworkRef,
            telegramManaged = playlist?.telegramManaged == true,
            isModified = playlist?.modified == true,
            onRestore = {
                onRestoreTelegramMetadata()
                editing = false
            },
            onBack = { editing = false },
            onSave = { newTitle, description, selectedArtwork ->
                onSaveMetadata(newTitle, description, selectedArtwork)
                editing = false
            },
        )
        return
    }

    var showDeleteConfirmation by rememberSaveable { mutableStateOf(false) }
    if (showDeleteConfirmation && editable) {
        AlertDialog(
            onDismissRequest = { if (!deleting) showDeleteConfirmation = false },
            title = { Text("Delete playlist?") },
            text = { Text("Delete \"$title\"? This removes the playlist, not its songs or downloads.") },
            confirmButton = {
                TextButton(
                    enabled = !deleting,
                    onClick = {
                        showDeleteConfirmation = false
                        onDelete()
                    },
                ) { Text("Delete playlist", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    enabled = !deleting,
                    onClick = { showDeleteConfirmation = false },
                ) { Text("Cancel") }
            },
        )
    }

    var selectionMode by rememberSaveable(playlist?.id, isFavorites) { mutableStateOf(false) }
    var selectedIds by remember(playlist?.id, isFavorites) { mutableStateOf(emptySet<UUID>()) }
    // Favorites disappear from the source list when unliked. Keep them rendered only
    // for the current selection session, so the Like/Unlike exception is meaningful.
    var favoriteSelectionSnapshot by remember(playlist?.id, isFavorites) {
        mutableStateOf<Map<UUID, Track>>(emptyMap())
    }
    var bulkPlaylistMenu by remember { mutableStateOf(false) }
    var showBulkLibraryRemoval by rememberSaveable(playlist?.id, isFavorites) { mutableStateOf(false) }
    BackHandler(enabled = isActive && selectionMode) { selectionMode = false; selectedIds = emptySet() }
    LaunchedEffect(tracks) {
        if (!isFavorites || !selectionMode) {
            val kept = selectedIds.intersect(tracks.map(Track::id).toSet())
            if (selectionMode && selectedIds.isNotEmpty() && kept.isEmpty()) selectionMode = false
            selectedIds = kept
        }
    }
    LaunchedEffect(selectedIds, tracks, selectionMode) {
        favoriteSelectionSnapshot = if (isFavorites && selectionMode) {
            favoriteSelectionSnapshot.filterKeys { it in selectedIds } +
                tracks.filter { it.id in selectedIds }.associateBy(Track::id)
        } else emptyMap()
    }
    val showProfileSections = telegramPerson && playlist?.telegramManaged == true && !isFavorites
    val profileSectionExpanded = playlist?.id?.let {
        dev.behradhz.meowzix.domain.settings.isTelegramPlaylistSectionExpanded(
            collapsedTelegramSections, it,
            dev.behradhz.meowzix.domain.settings.TelegramPlaylistSection.PROFILE_MUSIC,
        )
    } ?: true
    val chatSectionExpanded = playlist?.id?.let {
        dev.behradhz.meowzix.domain.settings.isTelegramPlaylistSectionExpanded(
            collapsedTelegramSections, it,
            dev.behradhz.meowzix.domain.settings.TelegramPlaylistSection.SHARED_IN_CHAT,
        )
    } ?: true
    fun toggleSelection(trackId: UUID) {
        selectedIds = if (trackId in selectedIds) selectedIds - trackId else selectedIds + trackId
        if (selectedIds.isEmpty()) selectionMode = false
    }

    var sort by rememberSaveable { mutableStateOf(PlaylistTrackSort.CUSTOM) }
    var ascending by rememberSaveable { mutableStateOf(true) }
    var groupBy by rememberSaveable { mutableStateOf(PlaylistGroupBy.NONE) }
    val listState = rememberLazyListState()
    var heroSummaryBottomInRoot by remember(playlist?.id, isFavorites) { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    var headerBottomInRoot by remember { mutableFloatStateOf(0f) }
    val showCollapsedHeader by remember(playlist?.id, isFavorites) {
        derivedStateOf {
            shouldRevealPlaylistCollapsedHeader(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                heroSummaryBottomInRoot = heroSummaryBottomInRoot,
                stickyHeaderBottomInRoot = headerBottomInRoot,
            )
        }
    }
    var refreshBaseline by remember(playlist?.id, isFavorites) { mutableStateOf<Set<UUID>?>(null) }
    LaunchedEffect(newTrackIds, refreshBaseline, refreshing) {
        val baseline = refreshBaseline ?: return@LaunchedEffect
        if ((newTrackIds - baseline).isNotEmpty()) {
            // Selection controls exist only in selection mode.
            val firstTrackIndex = 2
            listState.animateScrollToItem(firstTrackIndex.coerceAtMost(listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
            refreshBaseline = null
        } else if (!refreshing) {
            delay(800)
            if (!refreshing) refreshBaseline = null
        }
    }
    val scope = rememberCoroutineScope()
    val shownTracks = if (isFavorites && selectionMode) {
        tracks + favoriteSelectionSnapshot.values.filterNot { snapshot ->
            tracks.any { it.id == snapshot.id }
        }
    } else tracks
    var customTracks by remember { mutableStateOf(shownTracks) }
    var draggedTrackId by remember { mutableStateOf<UUID?>(null) }
    var draggedDistance by remember { mutableStateOf(0f) }

    LaunchedEffect(shownTracks, draggedTrackId) {
        if (draggedTrackId == null) customTracks = shownTracks
    }

    val sortedTracks = remember(shownTracks, sort, ascending, customTracks, newTrackIds, playlist) {
        val ordered = when (sort) {
            PlaylistTrackSort.CUSTOM -> customTracks
            PlaylistTrackSort.NAME -> shownTracks.sortedBy { it.title.lowercase() }.let { if (ascending) it else it.reversed() }
            PlaylistTrackSort.MODIFIED -> shownTracks.sortedBy(Track::updatedAt).let { if (ascending) it else it.reversed() }
        }
        // Virtual Local and Telegram playlists have no user-defined custom ordering to
        // override. Keep unread arrivals at the top, without changing persisted membership.
        if ((playlist?.localManaged == true || playlist?.telegramManaged == true) && newTrackIds.isNotEmpty()) {
            ordered.filter { it.id in newTrackIds } + ordered.filterNot { it.id in newTrackIds }
        } else ordered
    }
    val visibleTracks = remember(sortedTracks, searchQuery) { filterPlaylistTracks(sortedTracks, searchQuery) }
    LaunchedEffect(searchQuery) {
        if (searchQuery.isNotBlank()) {
            selectedIds = emptySet()
            // The optional selection panel adds one row above the sort controls.
            // Don't skip the first result when selection is off.
            listState.scrollToItem(2)
        }
    }
    val selectedTracks = sortedTracks.filter { it.id in selectedIds }
    val selectedToLibrary = selectedTracks.filterNot { it.id in libraryTrackIds }
    val selectedInLibrary = selectedTracks.filter { it.id in libraryTrackIds }
    val selectionContext = LocalContext.current
    fun cancelSelection() {
        selectionMode = false
        selectedIds = emptySet()
        bulkPlaylistMenu = false
    }
    fun toggleAllVisible() {
        val ids = visibleTracks.map(Track::id).toSet()
        selectedIds = if (ids.isNotEmpty() && ids.all(selectedIds::contains)) selectedIds - ids
            else selectedIds + ids
        if (selectedIds.isEmpty()) selectionMode = false
    }
    fun handleSelectionAction(action: LibrarySelectionAction) {
        if (selectedTracks.isEmpty()) return
        when (action) {
            LibrarySelectionAction.DELETE -> {
                if (editable) {
                    onBulkRemove(selectedTracks)
                    cancelSelection()
                } else if (selectedInLibrary.isNotEmpty()) showBulkLibraryRemoval = true
                else android.widget.Toast.makeText(
                    selectionContext, "This playlist cannot be edited", android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
            LibrarySelectionAction.PLAY_NEXT -> {
                selectedTracks.asReversed().forEach(onPlayNext)
                cancelSelection()
            }
            LibrarySelectionAction.ADD_TO_PLAYLIST -> bulkPlaylistMenu = true
            LibrarySelectionAction.SHARE -> {
                onBulkForward(selectedTracks)
                cancelSelection()
            }
            LibrarySelectionAction.ADD_TO_QUEUE -> {
                onBulkAddToQueue(selectedTracks)
                cancelSelection()
            }
            LibrarySelectionAction.DOWNLOAD -> {
                selectedTracks.forEach(onPinOffline)
                cancelSelection()
            }
            LibrarySelectionAction.LIKE -> {
                val like = selectionShouldLike(selectedTracks.map(Track::favorite))
                if (like) onBulkLike(selectedTracks) else onBulkUnlike(selectedTracks)
                if (isFavorites) {
                    favoriteSelectionSnapshot = favoriteSelectionSnapshot +
                        selectedTracks.associate { it.id to it.copy(favorite = like) }
                }
                // This is the only bulk action that intentionally preserves selection.
            }
            LibrarySelectionAction.PLAY_SELECTED, LibrarySelectionAction.SHUFFLE -> {
                onPlay(selectedTracks, if (action == LibrarySelectionAction.PLAY_SELECTED)
                    PlaybackMode.ORDERED else PlaybackMode.PURE_SHUFFLE)
                cancelSelection()
            }
        }
    }
    SideEffect {
        selectionController?.active = isActive && selectionMode && !editing
        selectionController?.onAction = ::handleSelectionAction
        selectionController?.allSelectedLiked = selectedTracks.isNotEmpty() &&
            selectedTracks.all(Track::favorite)
    }
    DisposableEffect(selectionController) {
        onDispose { selectionController?.active = false }
    }
    val grouped: List<Pair<String?, List<Track>>> = remember(
        visibleTracks, groupBy, showProfileSections, profileTrackIds, messageTrackIds, searchQuery,
    ) {
        if (showProfileSections) listOf(
            "Profile music" to visibleTracks.filter { it.id in profileTrackIds },
            "Shared in chat" to visibleTracks.filter { it.id in messageTrackIds },
        ).filter { searchQuery.isBlank() || it.second.isNotEmpty() } else when (groupBy) {
            PlaylistGroupBy.NONE -> listOf<String?>(null).map { it to visibleTracks }
            PlaylistGroupBy.ARTIST -> visibleTracks.groupBy { it.artist?.takeIf(String::isNotBlank) ?: "Unknown artist" }
                .toSortedMap(String.CASE_INSENSITIVE_ORDER).toList()
            PlaylistGroupBy.ALBUM -> visibleTracks.groupBy { it.album?.takeIf(String::isNotBlank) ?: "Unknown album" }
                .toSortedMap(String.CASE_INSENSITIVE_ORDER).toList()
            PlaylistGroupBy.YEAR -> visibleTracks.groupBy { it.year?.toString() ?: "Unknown year" }
                .toSortedMap(compareByDescending<String> { it.toIntOrNull() ?: Int.MIN_VALUE }).toList()
        }
    }

    if (bulkPlaylistMenu) {
        AlertDialog(
            onDismissRequest = { bulkPlaylistMenu = false },
            title = { Text("Add ${selectedTracks.size} songs to playlist") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    val destinations = playlists.filter { !it.telegramManaged && !it.localManaged }
                    if (destinations.isEmpty()) Text("Create a playlist first.")
                    destinations.forEach { destination ->
                        Text(
                            destination.title,
                            modifier = Modifier.fillMaxWidth().clickable {
                                onBulkAddToPlaylist(selectedTracks, destination.id)
                                cancelSelection()
                            }.padding(vertical = 12.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { bulkPlaylistMenu = false }) { Text("Cancel") }
            },
        )
    }
    if (showBulkLibraryRemoval) {
        AlertDialog(
            onDismissRequest = { showBulkLibraryRemoval = false },
            title = { Text("Remove ${selectedInLibrary.size} songs from Library?") },
            text = { Text("Only the selected songs already in Library will be hidden. Audio files and playlist entries will not be deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    showBulkLibraryRemoval = false
                    onBulkRemoveFromLibrary(selectedInLibrary)
                    selectionMode = false
                    selectedIds = emptySet()
                }) { Text("Remove ${selectedInLibrary.size}", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showBulkLibraryRemoval = false }) { Text("Cancel") }
            },
        )
    }

    fun finishDrag(commit: Boolean) {
        val id = draggedTrackId
        if (commit && id != null) {
            val from = tracks.indexOfFirst { it.id == id }
            val to = customTracks.indexOfFirst { it.id == id }
            if (from >= 0 && to >= 0 && from != to) onMove(from, to)
        } else if (!commit) {
            customTracks = tracks
        }
        draggedTrackId = null
        draggedDistance = 0f
    }

    val refreshContentAlpha by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (refreshing) 0.88f else 1f,
        animationSpec = tween(150),
        label = "playlist-refresh-content-fade",
    )
    val playlistPullState = rememberPullToRefreshState()
    PlaylistGlassBackdrop { hazeState ->
        @Composable
        fun PlaylistTrackRowContent(
            track: Track,
            playbackCollection: List<Track>,
            moveUp: (() -> Unit)? = null,
            moveDown: (() -> Unit)? = null,
        ) {
                            SwipeableLibraryTrackRow(
                                track = track,
                                isCurrent = track.id == currentTrackId,
                                onClick = {
                                    if (selectionMode) toggleSelection(track.id) else onPlayTrack(track, playbackCollection)
                                },
                                onPlayNext = { onPlayNext(track) },
                                onAddToQueue = { onAddToQueue(track) },
                                onPinOffline = { onPinOffline(track) },
                                onRemoveOfflineCopy = { onRemoveOfflineCopy(track) },
                                onRemoveTrack = onRemoveTrack?.let { remove ->
                                    { offline, library -> remove(track, offline, library) }
                                },
                                canRemoveFromLibrary = playlist?.telegramManaged != true ||
                                    track.id in libraryTrackIds,
                                availability = availability[track.id] ?: LibraryTrackAvailability.UNAVAILABLE,
                                download = downloads[track.id],
                                playlists = playlists,
                                onFavorite = { onFavorite(track) },
                                onAddToPlaylist = { playlistId -> onAddToPlaylist(track, playlistId) },
                                onAddToLibrary = if (playlist?.telegramManaged == true && track.id !in libraryTrackIds) {
                                    { onAddToLibrary(track) }
                                } else null,
                                chatLibraryMembership = if (playlist?.telegramManaged == true) {
                                    track.id in libraryTrackIds
                                } else null,
                                onChatLibraryToggle = if (playlist?.telegramManaged == true) {
                                    if (track.id in libraryTrackIds) {
                                        onRemoveTrack?.let { remove -> { remove(track, false, true) } }
                                    } else {
                                        { onAddToLibrary(track) }
                                    }
                                } else null,
                                onGoToArtist = { onGoToArtist(track) },
                                onEnsureArtwork = { onEnsureArtwork(track) },
                                onRemoveFromPlaylist = if (editable) ({ onRemove(track) }) else null,
                                onMoveUp = moveUp,
                                onMoveDown = moveDown,
                                containerColor = Color.Transparent,
                                isNewArrival = track.id in newTrackIds,
                                reduceMotion = reduceMotion,
                                onLongClick = {
                                    selectionMode = true
                                    selectedIds = selectedIds + track.id
                                },
                            )
        }

        Box(Modifier.fillMaxSize()) {
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                if (!refreshing && !selectionMode && draggedTrackId == null) {
                    refreshBaseline = newTrackIds
                    onRefresh?.invoke()
                }
            },
            modifier = Modifier.fillMaxSize().testTag("playlist-pull-refresh"),
            state = playlistPullState,
            indicator = {
                FadeRefreshIndicator(
                    state = playlistPullState,
                    refreshing = refreshing,
                    modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 92.dp),
                )
            },
        ) {
        GlassLazyColumn(
            modifier = Modifier.fillMaxSize().statusBarsPadding()
                .graphicsLayer { alpha = refreshContentAlpha }
                .hazeSource(hazeState).testTag("playlist-detail-list"),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 100.dp, bottom = dockAwareBottomPadding(188.dp)),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "playlist-hero") {
                PlaylistGlassPanel(
                    hazeState, Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    radius = 28.dp, accented = true,
                ) {
                    // Physical positions remain stable even when Android uses an RTL locale.
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .onGloballyPositioned { heroSummaryBottomInRoot = it.boundsInRoot().bottom }
                                .testTag("playlist-hero-summary"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Box(
                                modifier = Modifier.size(108.dp).testTag("playlist-hero-artwork"),
                            ) {
                                PlaylistArtworkV3(
                                    artworkRef, title, isFavorites, 108.dp,
                                    newTrackIds.isNotEmpty(), reduceMotion,
                                )
                            }
                            Spacer(Modifier.size(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        title,
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (canEditMetadata) {
                                        IconButton(
                                            onClick = { editing = true },
                                            enabled = !deleting,
                                            modifier = Modifier.size(34.dp).testTag("playlist-edit-pencil"),
                                        ) {
                                            Icon(
                                                Icons.Rounded.Edit, contentDescription = "Edit playlist",
                                                modifier = Modifier.size(17.dp),
                                            )
                                        }
                                    }
                                }
                                playlist?.description?.takeIf(String::isNotBlank)?.let { description ->
                                    Text(
                                        description,
                                        modifier = Modifier.padding(top = 4.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val durationMinutes = tracks.sumOf { it.durationMs.coerceAtLeast(0L) } / 60_000L
                                Text(
                                    "${playlistTrackCount(tracks.size)} · $durationMinutes min",
                                    modifier = Modifier.padding(top = 7.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    playlist?.updatedAt?.takeUnless { it == java.time.Instant.EPOCH }?.let { updated ->
                                        Text(
                                            "Updated " + DateTimeFormatter.ofPattern("MMM d, yyyy")
                                                .withZone(ZoneId.systemDefault()).format(updated),
                                            modifier = Modifier.weight(1f, fill = false),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (editable) {
                                        IconButton(
                                            onClick = { showDeleteConfirmation = true },
                                            enabled = !deleting,
                                            modifier = Modifier.size(32.dp).testTag("playlist-delete"),
                                        ) {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                contentDescription = "Delete playlist",
                                                modifier = Modifier.size(17.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val hasTracks = sortedTracks.isNotEmpty()
                            Button(
                                onClick = { onPlay(sortedTracks, PlaybackMode.ORDERED) },
                                enabled = hasTracks,
                                modifier = Modifier.weight(1f).height(44.dp).testTag("playlist-play"),
                                shape = RoundedCornerShape(22.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp),
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.size(4.dp))
                                Text("Play", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            }
                            PlaylistCircleAction(
                                hazeState, "Shuffle", Icons.Rounded.Shuffle, hasTracks,
                            ) { onPlay(sortedTracks, PlaybackMode.PURE_SHUFFLE) }
                            PlaylistCircleAction(
                                hazeState, "Smart Shuffle", Icons.Rounded.AutoAwesome, hasTracks && smartRecommendationsEnabled,
                            ) { onPlay(sortedTracks, PlaybackMode.SMART_SHUFFLE) }
                            PlaylistCircleAction(
                                hazeState, "Play next", Icons.Rounded.QueuePlayNext, hasTracks,
                            ) { sortedTracks.distinctBy(Track::id).asReversed().forEach(onPlayNext) }
                            PlaylistCircleAction(
                                hazeState, "Add to queue", Icons.Rounded.QueueMusic, hasTracks,
                            ) { sortedTracks.distinctBy(Track::id).forEach(onAddToQueue) }
                        }
                    }
                    }
                }
            }

            item(key = "playlist-controls") {
                PlaylistOrganizationControlsV3(
                    hazeState = hazeState,
                    sort = sort,
                    ascending = ascending,
                    groupBy = groupBy,
                    onSort = { selected ->
                        sort = selected
                        if (selected == PlaylistTrackSort.CUSTOM) groupBy = PlaylistGroupBy.NONE
                    },
                    onToggleDirection = { ascending = !ascending },
                    showGrouping = !showProfileSections,
                    newSongsHighlightEnabled = playlist?.takeIf { it.telegramManaged }?.newTrackHighlightEnabled,
                    onNewSongsToggle = onNewSongsToggle,
                    onGroupBy = { selected ->
                        groupBy = selected
                        if (selected != PlaylistGroupBy.NONE && sort == PlaylistTrackSort.CUSTOM) {
                            sort = PlaylistTrackSort.NAME
                        }
                    },
                )
            }

            if (searchQuery.isNotBlank()) {
                item(key = "playlist-filter-status") {
                    Text(
                        "${visibleTracks.size} matching songs",
                        modifier = Modifier.padding(start = 4.dp).testTag("playlist-filter-count"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            errorMessage?.let { message ->
                item(key = "playlist-error") {
                    Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
            refreshError?.let { message ->
                item(key = "playlist-refresh-error") {
                    Text(message, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            .testTag("playlist-refresh-error"))
                }
            }
            refreshStatus?.let { message ->
                item(key = "playlist-refresh-status") {
                    Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            .testTag("playlist-refresh-status"))
                }
            }
            if (editable && !selectionMode && searchQuery.isBlank() && sort == PlaylistTrackSort.CUSTOM && tracks.isNotEmpty()) {
                item(key = "reorder-hint") {
                    Text("Hold the handle to reorder", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
                }
            }
            if (searchQuery.isNotBlank() && visibleTracks.isEmpty()) {
                item(key = "playlist-no-search-results") {
                    Text(
                        "No songs match “${searchQuery.trim()}”",
                        modifier = Modifier.padding(24.dp).testTag("playlist-search-empty"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else if (sortedTracks.isEmpty() && !showProfileSections) {
                item(key = "playlist-empty") {
                    PlaylistGlassPanel(hazeState, Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(if (isFavorites) Icons.Rounded.Favorite else Icons.Rounded.PlaylistPlay, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
                            Text(if (isFavorites) "Your favorites start here" else "Ready for your first track", modifier = Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                            Text(
                                if (isFavorites) "Favorite a track and it will appear here." else "Use a track's menu to add music to this playlist.",
                                modifier = Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            } else if (searchQuery.isBlank() && !showProfileSections && sort == PlaylistTrackSort.CUSTOM && groupBy == PlaylistGroupBy.NONE) {
                itemsIndexed(customTracks, key = { _, track -> "track:${track.id}" }) { index, track ->
                    val isDragging = draggedTrackId == track.id
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem()
                            .zIndex(if (isDragging) 1f else 0f)
                            .graphicsLayer { translationY = if (isDragging) draggedDistance else 0f },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (selectionMode) Checkbox(
                            checked = track.id in selectedIds,
                            onCheckedChange = { toggleSelection(track.id) },
                            modifier = Modifier.testTag("playlist-select:${track.id}"),
                        )
                        PlaylistGlassPanel(hazeState, Modifier.weight(1f).testTag("playlist-track:${track.id}"), radius = 20.dp) {
                            PlaylistTrackRowContent(
                                track = track,
                                playbackCollection = customTracks,
                                moveUp = if (editable && index > 0) ({ onMove(index, index - 1) }) else null,
                                moveDown = if (editable && index < customTracks.lastIndex) ({ onMove(index, index + 1) }) else null,
                            )
                        }
                        if (editable && !selectionMode) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("playlist-drag:${track.id}")
                                    .pointerInput(track.id) {
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = {
                                                draggedTrackId = track.id
                                                draggedDistance = 0f
                                            },
                                            onDragCancel = { finishDrag(false) },
                                            onDragEnd = { finishDrag(true) },
                                            onDrag = { change, dragAmount ->
                                                change.consume()
                                                val draggedId = draggedTrackId ?: return@detectDragGesturesAfterLongPress
                                                val currentIndex = customTracks.indexOfFirst { it.id == draggedId }
                                                if (currentIndex < 0) return@detectDragGesturesAfterLongPress
                                                draggedDistance += dragAmount.y
                                                val currentInfo = listState.layoutInfo.visibleItemsInfo
                                                    .firstOrNull { it.key == "track:$draggedId" }
                                                    ?: return@detectDragGesturesAfterLongPress
                                                val draggedCenter = currentInfo.offset + currentInfo.size / 2f + draggedDistance
                                                val targetInfo = listState.layoutInfo.visibleItemsInfo
                                                    .asSequence()
                                                    .filter { it.key is String && (it.key as String).startsWith("track:") && it.key != "track:$draggedId" }
                                                    .minByOrNull { info -> abs((info.offset + info.size / 2f) - draggedCenter) }
                                                val targetId = (targetInfo?.key as? String)?.removePrefix("track:")
                                                val targetIndex = targetId?.let { raw ->
                                                    runCatching { UUID.fromString(raw) }.getOrNull()
                                                }?.let { id -> customTracks.indexOfFirst { it.id == id } } ?: -1
                                                if (targetInfo != null && targetIndex in customTracks.indices && targetIndex != currentIndex) {
                                                    val targetCenter = targetInfo.offset + targetInfo.size / 2f
                                                    val crossed = if (targetIndex > currentIndex) draggedCenter >= targetCenter else draggedCenter <= targetCenter
                                                    if (crossed) {
                                                        val oldOffset = currentInfo.offset
                                                        val reordered = customTracks.toMutableList()
                                                        val moved = reordered.removeAt(currentIndex)
                                                        reordered.add(targetIndex, moved)
                                                        customTracks = reordered
                                                        draggedDistance += oldOffset - targetInfo.offset
                                                    }
                                                }
                                                val layout = listState.layoutInfo
                                                val top = currentInfo.offset + draggedDistance
                                                val bottom = top + currentInfo.size
                                                val overscroll = when {
                                                    dragAmount.y > 0f && bottom > layout.viewportEndOffset ->
                                                        (bottom - layout.viewportEndOffset).coerceAtMost(currentInfo.size.toFloat())
                                                    dragAmount.y < 0f && top < layout.viewportStartOffset ->
                                                        (top - layout.viewportStartOffset).coerceAtLeast(-currentInfo.size.toFloat())
                                                    else -> 0f
                                                }
                                                if (overscroll != 0f) {
                                                    scope.launch {
                                                        val consumed = listState.scrollBy(overscroll)
                                                        draggedDistance += consumed
                                                    }
                                                }
                                            },
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Rounded.DragHandle, contentDescription = "Drag to reorder")
                            }
                        }
                    }
                }
            } else {
                grouped.forEach { (groupTitle, groupTracks) ->
                    val expandable = showProfileSections &&
                        (groupTitle == "Profile music" || groupTitle == "Shared in chat")
                    val expanded = when (groupTitle) {
                        "Profile music" -> profileSectionExpanded
                        "Shared in chat" -> chatSectionExpanded
                        else -> true
                    }
                    if (groupTitle != null) {
                        item(key = "group:$groupTitle") {
                            Column(Modifier.fillMaxWidth()) {
                                val arrowRotation by animateFloatAsState(
                                    targetValue = if (expanded) 0f else 180f,
                                    animationSpec = tween(180),
                                    label = "telegram-section-arrow",
                                )
                                val toggle = if (expandable) Modifier.clickable(role = Role.Button) {
                                    when (groupTitle) {
                                        "Profile music" -> onTelegramSectionExpandedChange(
                                            dev.behradhz.meowzix.domain.settings.TelegramPlaylistSection.PROFILE_MUSIC,
                                            !profileSectionExpanded,
                                        )
                                        "Shared in chat" -> onTelegramSectionExpandedChange(
                                            dev.behradhz.meowzix.domain.settings.TelegramPlaylistSection.SHARED_IN_CHAT,
                                            !chatSectionExpanded,
                                        )
                                    }
                                } else Modifier
                                Row(
                                    modifier = Modifier.fillMaxWidth().then(toggle)
                                        .testTag("playlist-section:$groupTitle")
                                        .padding(start = 4.dp, top = 12.dp, bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        groupTitle,
                                        modifier = if (expandable) Modifier else Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    if (expandable) {
                                        Icon(
                                            Icons.Rounded.KeyboardArrowDown,
                                            contentDescription = if (expanded) "Collapse $groupTitle" else "Expand $groupTitle",
                                            modifier = Modifier.size(28.dp).rotate(arrowRotation),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.weight(1f))
                                    }
                                    if (showProfileSections && groupTitle == "Profile music") {
                                        IconButton(
                                            onClick = onRefreshProfile,
                                            enabled = !profileRefreshing,
                                            modifier = Modifier.size(44.dp).testTag("telegram-profile-refresh"),
                                        ) {
                                            if (profileRefreshing) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(21.dp),
                                                    strokeWidth = 2.dp,
                                                )
                                            } else {
                                                Icon(Icons.Rounded.Refresh, contentDescription = "Refresh profile music")
                                            }
                                        }
                                    }
                                }
                                if (showProfileSections && groupTitle == "Profile music") {
                                    profileRefreshError?.let { message ->
                                        Text(
                                            message,
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                        )
                                    }
                                    profileRefreshStatus?.let { message ->
                                        Text(
                                            message,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (expanded && showProfileSections && groupTracks.isEmpty() && searchQuery.isBlank()) {
                        item(key = "empty:$groupTitle") {
                            Text(
                                if (groupTitle == "Profile music") "No music visible on this profile" else "No music shared in this chat",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                    if (expanded) items(groupTracks, key = { "${groupTitle ?: "sorted"}:${it.id}" }) { track ->
                        Row(modifier = Modifier.animateItem(), verticalAlignment = Alignment.CenterVertically) {
                        if (selectionMode) Checkbox(
                            checked = track.id in selectedIds,
                            onCheckedChange = { toggleSelection(track.id) },
                            modifier = Modifier.testTag("playlist-select:${track.id}"),
                        )
                        PlaylistGlassPanel(hazeState, Modifier.weight(1f).testTag("playlist-track:${track.id}"), radius = 20.dp) {
                            PlaylistTrackRowContent(track = track, playbackCollection = sortedTracks)
                        }
                        }
                    }
                }
            }
        }
        }
        Crossfade(
            targetState = selectionMode,
            animationSpec = tween(if (reduceMotion) 0 else 240),
            modifier = Modifier.align(Alignment.TopCenter),
            label = "playlist-selection-header",
        ) { selecting ->
            MeowzixStickyHeader(
                title = "",
                subtitle = "",
                hazeState = hazeState,
                modifier = Modifier.onGloballyPositioned {
                    headerBottomInRoot = it.boundsInRoot().bottom
                },
                leadingActions = {
                    if (selecting) MeowzixHeaderAction("Cancel selection", Icons.Rounded.Close, ::cancelSelection)
                    else MeowzixHeaderAction("Back to playlists", Icons.Rounded.ArrowBack, onBack)
                },
                centerContent = {
                    if (selecting) {
                        Text(
                            "Selected ${selectedIds.size}",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    } else {
                        AnimatedVisibility(
                            visible = showCollapsedHeader,
                            enter = if (reduceMotion) EnterTransition.None else {
                                fadeIn(tween(180)) + scaleIn(initialScale = 0.96f, animationSpec = tween(180))
                            },
                            exit = if (reduceMotion) ExitTransition.None else fadeOut(tween(160)),
                        ) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().testTag("playlist-collapsed-header"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center,
                                ) {
                                    PlaylistArtworkV3(artworkRef, title, isFavorites, 32.dp, reduceMotion = reduceMotion)
                                    Spacer(Modifier.size(8.dp))
                                    Text(
                                        title,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                },
            ) {
                if (selecting) {
                    MeowzixHeaderAction("Select all", Icons.Rounded.SelectAll, ::toggleAllVisible)
                    LibrarySelectionMoreMenu(
                        actions = selectionMoreActions,
                        onAction = ::handleSelectionAction,
                        allSelectedLiked = selectedTracks.isNotEmpty() &&
                            selectedTracks.all(Track::favorite),
                        onSelectAll = ::toggleAllVisible,
                        onAddToLibrary = if (selectedToLibrary.isNotEmpty())
                            ({ onBulkAddToLibrary(selectedToLibrary); cancelSelection() }) else null,
                        onRemoveFromLibrary = if (selectedInLibrary.isNotEmpty())
                            ({ showBulkLibraryRemoval = true }) else null,
                    )
                } else {
                    TextButton(
                        onClick = { selectionMode = true; selectedIds = emptySet() },
                        modifier = Modifier.testTag("playlist-header-select"),
                    ) { Text("Select") }
                }
            }
        }
        }
    }
}

/** Compact round glass controls used by every playlist, including Favorites and chat collections. */
@Composable
private fun PlaylistCircleAction(
    hazeState: HazeState,
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    GlassSurface(
        hazeState = hazeState,
        modifier = Modifier.size(42.dp).clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag("playlist-action:" + label),
        shape = CircleShape,
        fallbackColor = colors.surfaceVariant.copy(alpha = 0.94f),
        tint = colors.surface.copy(alpha = 0.60f),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = label,
                modifier = Modifier.size(21.dp),
                tint = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.35f),
            )
        }
    }
}

/** Material tooltip shows an animated label on long press; icons stay compact. */
@Composable
private fun PlaylistBulkIconAction(
    label: String,
    icon: ImageVector,
    tag: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 0.85f else 0.35f),
        ) {
            IconButton(
                enabled = enabled,
                onClick = onClick,
                modifier = Modifier.size(46.dp).testTag(tag),
            ) {
                Icon(icon, contentDescription = label, modifier = Modifier.size(21.dp))
            }
        }
    }
}

@Composable
private fun PlaylistOrganizationControlsV3(
    hazeState: HazeState,
    sort: PlaylistTrackSort,
    ascending: Boolean,
    groupBy: PlaylistGroupBy,
    onSort: (PlaylistTrackSort) -> Unit,
    onToggleDirection: () -> Unit,
    onGroupBy: (PlaylistGroupBy) -> Unit,
    showGrouping: Boolean = true,
    newSongsHighlightEnabled: Boolean? = null,
    onNewSongsToggle: (Boolean) -> Unit = {},
) {
    var sortMenu by remember { mutableStateOf(false) }
    var groupMenu by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            PlaylistGlassAction(hazeState, "Sort · ${sort.label}", Icons.Rounded.Tune, { sortMenu = true })
            DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                PlaylistTrackSort.entries.forEach { option ->
                    DropdownMenuItem(text = { Text(option.label) }, onClick = { sortMenu = false; onSort(option) })
                }
            }
        }
        if (sort != PlaylistTrackSort.CUSTOM) {
            PlaylistGlassPanel(hazeState, radius = 18.dp) {
                IconButton(onClick = onToggleDirection) {
                    Icon(
                        if (ascending) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                        contentDescription = if (ascending) "Ascending order" else "Descending order",
                    )
                }
            }
        }
        if (newSongsHighlightEnabled != null) {
            PlaylistGlassAction(
                hazeState,
                if (newSongsHighlightEnabled) "New songs · On" else "New songs · Off",
                Icons.Rounded.AutoAwesome,
                { onNewSongsToggle(!newSongsHighlightEnabled) },
            )
        }
        if (showGrouping) Box {
            PlaylistGlassAction(hazeState, "Group by · ${groupBy.label}", Icons.Rounded.KeyboardArrowDown, { groupMenu = true })
            DropdownMenu(expanded = groupMenu, onDismissRequest = { groupMenu = false }) {
                PlaylistGroupBy.entries.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.label) },
                        leadingIcon = {
                            when (option) {
                                PlaylistGroupBy.ARTIST -> Icon(Icons.Rounded.Person, null)
                                PlaylistGroupBy.ALBUM -> Icon(Icons.Rounded.Album, null)
                                else -> Unit
                            }
                        },
                        onClick = { groupMenu = false; onGroupBy(option) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun PlaylistEditScreenV3(
    initialTitle: String,
    initialDescription: String?,
    initialArtworkRef: String?,
    onBack: () -> Unit,
    onSave: (String, String?, String?) -> Unit,
    telegramManaged: Boolean,
    isModified: Boolean,
    onRestore: () -> Unit,
    creating: Boolean = false,
    isSaving: Boolean = false,
    saveError: String? = null,
) {
    val context = LocalContext.current
    var confirmRestore by remember { mutableStateOf(false) }
    if (confirmRestore) {
        AlertDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text("Restore Telegram metadata?") },
            text = { Text("Your custom name, description and cover will be reset. Songs continue syncing with Telegram.") },
            confirmButton = {
                TextButton(onClick = { confirmRestore = false; onRestore() }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { confirmRestore = false }) { Text("Cancel") } },
        )
    }
    var title by rememberSaveable(initialTitle) { mutableStateOf(initialTitle) }
    var description by rememberSaveable(initialDescription) { mutableStateOf(initialDescription.orEmpty()) }
    var artworkRef by rememberSaveable(initialArtworkRef) { mutableStateOf(initialArtworkRef) }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            artworkRef = uri.toString()
        }
    }

    PlaylistGlassBackdrop { hazeState ->
        Box(Modifier.fillMaxSize()) {
        GlassLazyColumn(
            modifier = Modifier.fillMaxSize().statusBarsPadding().imePadding().hazeSource(hazeState).testTag("playlist-edit-list"),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 100.dp, bottom = dockAwareBottomPadding(188.dp)),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item(key = "edit-artwork") {
                PlaylistGlassPanel(hazeState, Modifier.fillMaxWidth(), radius = 32.dp, accented = true) {
                    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        PlaylistArtworkV3(artworkRef, title.ifBlank { "Playlist" }, false, 184.dp)
                        Row(
                            modifier = Modifier.padding(top = 22.dp).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            PlaylistGlassAction(hazeState, "Choose image", Icons.Rounded.Image, { imagePicker.launch(arrayOf("image/*")) })
                            if (artworkRef != null) {
                                PlaylistGlassAction(hazeState, "Remove", Icons.Rounded.DeleteOutline, { artworkRef = null })
                            }
                        }
                    }
                }
            }
            item(key = "edit-metadata") {
                PlaylistGlassPanel(hazeState, Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        Text("Playlist details", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = title,
                            onValueChange = { title = it },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            label = { Text("Playlist name") },
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = description,
                            onValueChange = { description = it },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                            shape = RoundedCornerShape(18.dp),
                            label = { Text("Description") },
                            minLines = 4,
                        )
                    }
                }
            }
            if (telegramManaged) {
                item(key = "telegram-sync-state") {
                    PlaylistGlassPanel(hazeState, Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(if (isModified) "Modified" else "Synced", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Only changed fields are kept locally. Other Telegram metadata and tracks keep updating.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (isModified) {
                                TextButton(onClick = { confirmRestore = true }) { Text("Restore Telegram metadata") }
                            }
                        }
                    }
                }
            }
            if (saveError != null) {
                item(key = "edit-save-error") {
                    Text(saveError, color = MaterialTheme.colorScheme.error)
                }
            }
            item(key = "edit-save") {
                Button(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    shape = RoundedCornerShape(18.dp),
                    enabled = title.isNotBlank() && !isSaving,
                    onClick = { onSave(title.trim(), description.trim().takeIf(String::isNotEmpty), artworkRef) },
                ) {
                    Icon(Icons.Rounded.Save, null)
                    Spacer(Modifier.size(8.dp))
                    Text(if (isSaving) "Creating…" else if (creating) "Create playlist" else "Save changes")
                }
            }
        }
        MeowzixStickyHeader(
            title = if (creating) "New playlist" else "Edit playlist",
            subtitle = "",
            hazeState = hazeState,
            modifier = Modifier.align(Alignment.TopCenter),
            leadingActions = {
                MeowzixHeaderAction(
                    if (creating) "Cancel" else "Back to playlist",
                    Icons.Rounded.ArrowBack, onBack, enabled = !isSaving,
                )
            },
        ) {
            MeowzixHeaderAction(
                if (creating) "Create playlist" else "Save playlist", Icons.Rounded.Save,
                { onSave(title.trim(), description.trim().takeIf(String::isNotEmpty), artworkRef) },
                enabled = title.isNotBlank() && !isSaving,
            )
        }
        }
    }
}

@Composable
private fun PlaylistArtworkV3(
    artworkRef: String?,
    title: String,
    favorite: Boolean,
    size: Dp,
    newArrival: Boolean = false,
    reduceMotion: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val compact = size <= 40.dp
    val shape = RoundedCornerShape(if (compact) 9.dp else 24.dp)
    Box(
        modifier = Modifier.size(size)
            .shadow(if (compact) 0.dp else 14.dp, shape, ambientColor = colors.primary.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.16f))
            .clip(shape)
            .background(
                Brush.linearGradient(
                    if (favorite) {
                        listOf(colors.primary.copy(alpha = 0.22f).compositeOver(colors.surface), colors.primary.copy(alpha = 0.08f).compositeOver(colors.surface))
                    } else {
                        listOf(colors.primaryContainer, colors.secondaryContainer)
                    },
                ),
            )
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f), shape),
        contentAlignment = Alignment.Center,
    ) {
        if (favorite) {
            Icon(
                Icons.Rounded.Favorite,
                contentDescription = null,
                modifier = Modifier.size(size * 0.58f),
                tint = colors.primary,
            )
        } else if (artworkRef != null) {
            TrackArtwork(artworkRef = artworkRef, description = title, size = size)
        } else {
            Box(
                Modifier.fillMaxSize().background(
                    Brush.radialGradient(listOf(colors.primary.copy(alpha = 0.16f), Color.Transparent)),
                ),
            )
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = colors.surface.copy(alpha = 0.32f),
                modifier = Modifier.size(size * 0.52f),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.PlaylistPlay,
                        contentDescription = null,
                        modifier = Modifier.size(size * 0.28f),
                        tint = colors.primary,
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = newArrival,
            modifier = Modifier.align(Alignment.TopEnd).padding(7.dp),
            enter = if (reduceMotion) EnterTransition.None else fadeIn(tween(240)) + scaleIn(initialScale = 0.7f, animationSpec = tween(350)),
            exit = if (reduceMotion) ExitTransition.None else fadeOut(tween(420)) + scaleOut(targetScale = 0.75f, animationSpec = tween(420)),
        ) {
            Box(
                modifier = Modifier.size(29.dp).background(colors.tertiary, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.AutoAwesome, contentDescription = "New songs", modifier = Modifier.size(16.dp), tint = colors.onTertiary)
            }
        }
    }
}
