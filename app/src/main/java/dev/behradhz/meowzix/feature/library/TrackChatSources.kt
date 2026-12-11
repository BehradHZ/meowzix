package dev.behradhz.meowzix.feature.library

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.behradhz.meowzix.domain.telegram.TelegramTrackOrigin
import dev.behradhz.meowzix.ui.components.ChatAvatar
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun TelegramTrackOrigin.needsChatAvatarRefresh() =
    chatOptions.ifEmpty { listOf(this) }.take(3).any { it.profilePhotoRef == null }

internal fun openTelegramLink(context: Context, link: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE)
    runCatching { context.startActivity(Intent(intent).setPackage("org.telegram.messenger")) }
        .recoverCatching { context.startActivity(intent) }
        .onFailure { Toast.makeText(context, "Unable to open Telegram", Toast.LENGTH_SHORT).show() }
}

internal suspend fun TrackChatLinkActions.openChat(context: Context, trackId: UUID, chatId: Long? = null) {
    val link = try { if (chatId == null) lookup(trackId) else lookupInChat(trackId, chatId) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    if (link != null) open(link)
    else Toast.makeText(context, "Telegram message unavailable", Toast.LENGTH_SHORT).show()
}

@Composable
internal fun ChatAvatarDeck(origins: List<TelegramTrackOrigin>, size: Dp) {
    val cards = origins.take(3)
    if (cards.isEmpty()) return
    val shape = RoundedCornerShape(7.dp)
    Box(
        Modifier.width(size + ((cards.size - 1) * 11 + 6).dp).height(size + 6.dp)
            .testTag("chat-avatar-deck"),
        contentAlignment = Alignment.CenterStart,
    ) {
        cards.forEachIndexed { index, origin ->
            val tilt = when {
                cards.size == 1 -> 0f
                index == 0 -> -13f
                index == cards.lastIndex -> 13f
                else -> 0f
            }
            ChatAvatar(origin.profilePhotoRef, origin.title, size,
                modifier = Modifier.offset(x = (index * 11 + 3).dp).graphicsLayer { rotationZ = tilt }
                    .border(1.dp, MaterialTheme.colorScheme.surface, shape)
                    .testTag("chat-avatar-card-$index"),
                shape = shape,
            )
        }
    }
}

/** Shared page inside the existing popup; no three-chat limit here. */
@Composable
internal fun ChatSourcePicker(origins: List<TelegramTrackOrigin>, onBack: () -> Unit, onSelect: (Long) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(10.dp).testTag("chat-source-picker")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Rounded.ArrowBack, contentDescription = "Back to track actions") }
            Text("View in Chats", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        }
        origins.forEach { origin ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable { onSelect(origin.chatId) }
                    .padding(horizontal = 8.dp, vertical = 6.dp).testTag("chat-source-${origin.chatId}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ChatAvatar(origin.profilePhotoRef, origin.title, 36.dp, shape = RoundedCornerShape(9.dp))
                Column(Modifier.weight(1f)) {
                    Text(origin.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (origin.isProfileMusic) Text("Profile music", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Rounded.OpenInNew, contentDescription = "Open chat", modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
internal fun HomeTrackChatMenu(trackId: UUID, actions: TrackChatLinkActions) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember(trackId) { mutableStateOf(false) }
    var showChats by remember(trackId) { mutableStateOf(false) }
    var origin by remember(trackId) { mutableStateOf<TelegramTrackOrigin?>(null) }
    var loaded by remember(trackId) { mutableStateOf(false) }
    LaunchedEffect(expanded, trackId) {
        if (expanded) {
            origin = null
            loaded = false
            origin = try { actions.originLookup(trackId) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            loaded = true
            if (origin?.needsChatAvatarRefresh() == true) {
                val refreshed = try { actions.refreshOrigin(trackId) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                if (refreshed != null) origin = refreshed
            }
        } else showChats = false
    }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "Track actions") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
            modifier = Modifier.width(280.dp), containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)) {
            val current = origin
            val chats = current?.chatOptions.orEmpty()
            AnimatedContent(targetState = showChats, transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "home-track-chat-page") { picker ->
                if (picker) {
                    ChatSourcePicker(chats, { showChats = false }) { chatId ->
                        expanded = false
                        scope.launch { actions.openChat(context, trackId, chatId) }
                    }
                } else {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(when {
                                    !loaded -> "Loading chats…"
                                    current == null -> "Local"
                                    chats.size > 1 -> "View in Chats"
                                    current.isProfileMusic -> "View Profile"
                                    else -> "View in Chat"
                                })
                                if (chats.size > 1) Text("Available in ${chats.size} chats", style = MaterialTheme.typography.labelSmall)
                            }
                        },
                        leadingIcon = {
                            if (chats.size > 1) ChatAvatarDeck(chats, 24.dp)
                            else if (current != null) ChatAvatar(current.profilePhotoRef, current.title, 28.dp)
                            else Icon(Icons.Rounded.OpenInNew, contentDescription = null)
                        },
                        enabled = loaded && current != null,
                        onClick = {
                            if (chats.size > 1) showChats = true
                            else { expanded = false; scope.launch { actions.openChat(context, trackId) } }
                        },
                    )
                }
            }
        }
    }
}
