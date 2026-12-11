package dev.behradhz.meowzix.feature.library

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.ui.window.Popup
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import dev.behradhz.meowzix.ui.components.GlassLazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.QueueMusic
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import dev.behradhz.meowzix.R
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import dev.behradhz.meowzix.domain.library.PlaylistSummary
import dev.behradhz.meowzix.domain.telegram.TelegramTrackOrigin
import dev.behradhz.meowzix.ui.components.ChatAvatar
import dev.behradhz.meowzix.ui.components.WhyThisSongLink
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.behradhz.meowzix.feature.nowplaying.NowPlayingViewModel
import dev.behradhz.meowzix.feature.telegram.TelegramForwardSheet
import dev.behradhz.meowzix.feature.telegram.ForwardOptionPill
import java.util.UUID

/** Forward the selected row, not necessarily the track currently playing. */
internal data class TrackForwardSelection(val id: UUID, val title: String, val artist: String?)
internal val LocalTrackForwardAction =
    staticCompositionLocalOf<(TrackForwardSelection) -> Unit> { {} }

/** Source links are resolved only for the selected Library track's overflow menu. */
internal data class TrackChatLinkActions(
    val lookup: suspend (UUID) -> String?,
    val open: (String) -> Unit,
    val originLookup: suspend (UUID) -> TelegramTrackOrigin? = { null },
    val refreshOrigin: suspend (UUID) -> TelegramTrackOrigin? = { null },
    val lookupInChat: suspend (UUID, Long) -> String? = { _, _ -> null },
)
internal val LocalTrackChatLinkActions = staticCompositionLocalOf<TrackChatLinkActions?> { null }

internal enum class TrackActionsPage { ACTIONS, PLAYLISTS, REMOVE, CHATS }

/** Compact popup anchored to the calling track's overflow button in Library and Queue. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrackActionsMenu(
    expanded: Boolean,
    title: String,
    artist: String?,
    favorite: Boolean,
    isQueue: Boolean,
    playlists: List<PlaylistSummary>,
    onDismiss: () -> Unit,
    onPrimary: () -> Unit,
    onAddToQueue: () -> Unit,
    onFavorite: () -> Unit,
    onForward: () -> Unit,
    onGoToArtist: () -> Unit,
    onAddToPlaylist: (UUID) -> Unit,
    onContinueVibe: () -> Unit,
    onEditMetadata: () -> Unit,
    onManageDuplicates: () -> Unit,
    onWhy: () -> Unit,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
    onRemoveFromPlaylist: (() -> Unit)? = null,
    onAddToLibrary: (() -> Unit)? = null,
    onRemoveOfflineCopy: (() -> Unit)? = null,
    onViewInChat: (() -> Unit)? = null,
    viewInChatOrigin: TelegramTrackOrigin? = null,
    isLocalSource: Boolean = false,
    onRemoveFromLocations: ((offline: Boolean, library: Boolean) -> Unit)? = null,
    canRemoveOffline: Boolean = false,
    canRemoveFromLibrary: Boolean = true,
    onViewInChatSelection: ((Long) -> Unit)? = null,
) {
    var page by remember(title, artist, isQueue) { mutableStateOf(TrackActionsPage.ACTIONS) }
    val chatOptions = viewInChatOrigin?.chatOptions.orEmpty()
    val canPickChats = chatOptions.size > 1 && onViewInChatSelection != null
    var removeOffline by remember(title, artist, isQueue) { mutableStateOf(false) }
    var removeLibrary by remember(title, artist, isQueue) { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        if (!expanded) {
            page = TrackActionsPage.ACTIONS
            removeOffline = false
            removeLibrary = false
        }
    }
    val accent = MaterialTheme.colorScheme.primary
    val glass = MaterialTheme.colorScheme.surface
    val menuShape = RoundedCornerShape(18.dp)
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.width(280.dp),
        offset = DpOffset(x = (-8).dp, y = 0.dp),
        // The gradient Box below is the only visible menu surface. Remove the
        // default DropdownMenu container/shadow that frames it as a second rectangle.
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Box(
            Modifier.fillMaxWidth()
                .clip(menuShape)
                .background(
                    Brush.verticalGradient(
                        listOf(
                            glass.copy(alpha = 0.92f),
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.97f),
                            glass.copy(alpha = 0.995f),
                        ),
                    ),
                )
                .border(1.dp, Color.White.copy(alpha = 0.12f), menuShape)
                .testTag("glass-track-actions-menu"),
        ) {
        AnimatedContent(
            targetState = page,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "track-action-page",
        ) { activePage ->
            if (activePage == TrackActionsPage.CHATS) {
                ChatSourcePicker(chatOptions, { page = TrackActionsPage.ACTIONS }) { chatId ->
                    onDismiss(); onViewInChatSelection?.invoke(chatId)
                }
            } else if (activePage == TrackActionsPage.PLAYLISTS) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { page = TrackActionsPage.ACTIONS }) {
                            Icon(Icons.Rounded.ArrowBack, contentDescription = "Back to track actions")
                        }
                        Text("Add to playlist", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    }
                    Text(title, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 44.dp, bottom = 8.dp))
                    val editablePlaylists = playlists.filter { !it.localManaged && !it.telegramManaged }
                    if (editablePlaylists.isEmpty()) {
                        Text("No playlists yet", modifier = Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        GlassLazyColumn(
                            // DropdownMenu queries intrinsic width and height. LazyColumn uses
                            // SubcomposeLayout, so both dimensions must be explicit here.
                            // Menu width is 280.dp, with 10.dp padding on each side.
                            modifier = Modifier.width(260.dp)
                                .height((editablePlaylists.size * 68).coerceAtMost(250).dp)
                                .testTag("track-playlist-picker"),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            items(editablePlaylists, key = { it.id }) { playlist ->
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .background(accent.copy(alpha = 0.075f), RoundedCornerShape(16.dp))
                                        .clickable { onDismiss(); onAddToPlaylist(playlist.id) }
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(Icons.Rounded.PlaylistPlay, contentDescription = null, tint = accent)
                                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                        Text(playlist.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${playlist.trackCount} tracks",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Icon(Icons.Rounded.ChevronRight, contentDescription = null)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            } else if (activePage == TrackActionsPage.REMOVE) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp)
                        .testTag("track-removal-panel"),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { page = TrackActionsPage.ACTIONS }) {
                            Icon(Icons.Rounded.ArrowBack, contentDescription = "Back to track actions")
                        }
                        Text("Remove song", style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold)
                    }
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Remove from", modifier = Modifier.padding(start = 10.dp),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ForwardOptionPill(
                            title = "Offline",
                            selected = removeOffline,
                            onSelectedChange = { removeOffline = it },
                            modifier = Modifier.weight(1f),
                            enabled = canRemoveOffline,
                            tag = "track-removal-offline",
                        )
                        ForwardOptionPill(
                            title = "Library",
                            selected = removeLibrary,
                            onSelectedChange = { removeLibrary = it },
                            modifier = Modifier.weight(1f),
                            enabled = canRemoveFromLibrary,
                            tag = "track-removal-library",
                        )
                    }
                    Text(
                        "Offline removes Meowzix-saved audio only. Library hides the song. " +
                            "Your device's original files and Telegram messages stay untouched.",
                        modifier = Modifier.padding(horizontal = 10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!canRemoveOffline) {
                        Text("No Meowzix offline copy to remove.",
                            modifier = Modifier.padding(horizontal = 10.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { page = TrackActionsPage.ACTIONS }) {
                            Text("Back")
                        }
                        Button(
                            enabled = removeOffline || removeLibrary,
                            onClick = {
                                val offline = removeOffline
                                val library = removeLibrary
                                onDismiss()
                                onRemoveFromLocations?.invoke(offline, library)
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                            modifier = Modifier.testTag("track-removal-confirm"),
                        ) {
                            Text("Remove selected")
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)
                        .testTag(if (isQueue) "queue-track-actions" else "library-track-actions"),
                ) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(artist ?: "Unknown artist", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        ActionIcon(
                            if (isQueue) Icons.Rounded.DeleteOutline else Icons.Rounded.PlaylistPlay,
                            if (isQueue) "Remove from queue" else "Play next",
                            danger = isQueue,
                        ) { onDismiss(); onPrimary() }
                        ActionIcon(Icons.Rounded.QueueMusic, "Add to queue") { onDismiss(); onAddToQueue() }
                        ActionIcon(
                            if (favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            if (favorite) "Unlike" else "Like",
                            highlighted = favorite,
                            semanticLabel = if (favorite) "Unfavorite" else "Favorite",
                            actionTag = "favorite",
                        ) { onDismiss(); onFavorite() }
                        ActionIcon(ImageVector.vectorResource(R.drawable.ic_telegram_plane), "Forward") { onDismiss(); onForward() }
                        if (!isQueue) {
                            if (onRemoveFromLocations != null && (canRemoveOffline || canRemoveFromLibrary)) {
                                ActionIcon(Icons.Rounded.DeleteOutline, "Remove", danger = true) {
                                    removeOffline = false
                                    removeLibrary = false
                                    page = TrackActionsPage.REMOVE
                                }
                            } else {
                                onRemoveOfflineCopy?.let { remove ->
                                    ActionIcon(Icons.Rounded.DeleteOutline, "Remove", danger = true) {
                                        onDismiss()
                                        remove()
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Column(
                        Modifier.fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.White.copy(alpha = 0.085f), Color.White.copy(alpha = 0.035f)),
                                ),
                                RoundedCornerShape(13.dp),
                            )
                            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(13.dp))
                            .padding(horizontal = 8.dp),
                    ) {
                    ActionLine(Icons.Rounded.Person, "Go to artist", enabled = !artist.isNullOrBlank()) {
                        onDismiss(); onGoToArtist()
                    }
                    if (isLocalSource) {
                        ActionLine(
                            Icons.Rounded.OpenInNew, "Local",
                            enabled = false,
                            actionTag = "track-action-row-view-in-chat",
                        ) {}
                    } else {
                        onViewInChat?.let { open ->
                            ActionLine(
                                Icons.Rounded.OpenInNew,
                                if (canPickChats) "View in Chats" else if (viewInChatOrigin?.isProfileMusic == true) "View Profile" else "View in Chat",
                                chatOrigin = viewInChatOrigin, showChatAvatar = true,
                                trailing = canPickChats,
                                actionTag = "track-action-row-view-in-chat",
                            ) {
                                if (canPickChats) page = TrackActionsPage.CHATS else { onDismiss(); open() }
                            }
                        }
                    }
                    onAddToLibrary?.let { add ->
                        ActionLine(Icons.Rounded.LibraryMusic, "Add to library") {
                            onDismiss(); add()
                        }
                    }
                    ActionLine(Icons.Rounded.PlaylistAdd, "Add to playlist", trailing = true) {
                        page = TrackActionsPage.PLAYLISTS
                    }
                    ActionLine(Icons.Rounded.Edit, "Edit metadata") {
                        onDismiss(); onEditMetadata()
                    }
                    ActionLine(Icons.Rounded.ContentCopy, "Manage duplicates") {
                        onDismiss(); onManageDuplicates()
                    }
                    if (isQueue) {
                        if (onRemoveFromLocations != null && (canRemoveOffline || canRemoveFromLibrary)) {
                            ActionLine(Icons.Rounded.DeleteOutline, "Remove song", trailing = true) {
                                removeOffline = false
                                removeLibrary = false
                                page = TrackActionsPage.REMOVE
                            }
                        } else {
                            onRemoveOfflineCopy?.let { remove ->
                                ActionLine(Icons.Rounded.DeleteOutline, "Remove offline download") {
                                    onDismiss(); remove()
                                }
                            }
                        }
                    }
                    }
                    // Playlist-specific actions appear before the final recommendation action.
                    onMoveUp?.let { action ->
                        ActionLine(Icons.Rounded.PlaylistPlay, "Move up in playlist") { onDismiss(); action() }
                    }
                    onMoveDown?.let { action ->
                        ActionLine(Icons.Rounded.PlaylistPlay, "Move down in playlist") { onDismiss(); action() }
                    }
                    onRemoveFromPlaylist?.let { action ->
                        ActionLine(Icons.Rounded.DeleteOutline, "Remove from playlist") { onDismiss(); action() }
                    }
                    Spacer(Modifier.height(4.dp))
                    ActionLine(Icons.Rounded.AutoAwesome, "Continue the vibe") {
                        onDismiss(); onContinueVibe()
                    }
                    WhyThisSongLink(tag = "track-action-row-why-this-song") {
                        onDismiss(); onWhy()
                    }
                }
            }
        }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ActionIcon(
    icon: ImageVector,
    label: String,
    highlighted: Boolean = false,
    danger: Boolean = false,
    semanticLabel: String = label,
    actionTag: String = label.lowercase().replace(' ', '-'),
    onClick: () -> Unit,
) {
    val color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    var showLabel by remember(label) { mutableStateOf(false) }
    LaunchedEffect(showLabel) {
        if (showLabel) {
            delay(1_700)
            showLabel = false
        }
    }
    Box(
        modifier = Modifier.size(44.dp)
            .combinedClickable(
                onClick = onClick,
                onLongClick = { showLabel = true },
                onClickLabel = semanticLabel,
                onLongClickLabel = "Show $label",
            )
            .testTag("track-action-$actionTag"),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().height(44.dp),
            shape = CircleShape,
            color = color.copy(alpha = if (highlighted) 0.22f else 0.11f),
            border = androidx.compose.foundation.BorderStroke(
                1.dp,
                if (highlighted) color.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.17f),
            ),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = semanticLabel, tint = color, modifier = Modifier.size(20.dp))
            }
        }
        if (showLabel) {
            Popup(
                alignment = Alignment.TopCenter,
                offset = IntOffset(0, -90),
                onDismissRequest = { showLabel = false },
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp, Color.White.copy(alpha = 0.18f)
                    ),
                    shadowElevation = 6.dp,
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionLine(
    icon: ImageVector,
    title: String,
    enabled: Boolean = true,
    trailing: Boolean = false,
    chatOrigin: TelegramTrackOrigin? = null,
    showChatAvatar: Boolean = false,
    actionTag: String = "track-action-row-" + title.lowercase().replace(' ', '-'),
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .height(44.dp)
            .padding(horizontal = 8.dp)
            .testTag(actionTag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showChatAvatar) {
            val origins = chatOrigin?.chatOptions.orEmpty()
            if (origins.size > 1) ChatAvatarDeck(origins, 24.dp) else ChatAvatar(
                artworkRef = chatOrigin?.profilePhotoRef,
                description = chatOrigin?.title ?: "Telegram chat",
                size = 24.dp,
                shape = RoundedCornerShape(7.dp),
            )
        } else {
            Icon(icon, contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.4f),
                modifier = Modifier.size(18.dp))
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(
                title, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f),
                fontWeight = FontWeight.Medium,
            )
            if (showChatAvatar && (chatOrigin?.availableChatCount ?: 0) > 1) {
                Text(
                    "Available in ${chatOrigin!!.availableChatCount} Telegram chats",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (trailing) Icon(Icons.Rounded.ChevronRight, contentDescription = null)
    }
}

/** Centralized overlay hosted by each screen, not once per LazyColumn item. */
@Composable
internal fun TrackForwardOverlay(
    selection: TrackForwardSelection?,
    viewModel: NowPlayingViewModel,
    onDismiss: () -> Unit,
) {
    val state by viewModel.forwardState.collectAsStateWithLifecycle()
    if (selection != null && state.isOpen) {
        TelegramForwardSheet(
            trackId = selection.id,
            title = selection.title,
            artist = selection.artist,
            trackIds = state.trackIds,
            initialTimestamp = state.initialTimestamp,
            query = state.query,
            chats = state.chats,
            folders = state.folders,
            foldersLoading = state.foldersLoading,
            foldersError = state.foldersError,
            onReloadFolders = viewModel::reloadForwardFolders,
            folderRefreshGeneration = state.folderRefreshGeneration,
            successfulForwardCount = state.successfulForwardCount,
            isSearching = state.isSearching,
            isSending = state.isSending,
            errorMessage = state.errorMessage,
            defaults = state.defaults,
            onQueryChange = viewModel::searchForwardChats,
            onForward = viewModel::forwardCurrentTrack,
            onDismiss = {
                viewModel.dismissForwardPicker()
                onDismiss()
            },
        )
    }
}
