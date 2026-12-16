package dev.behradhz.meowzix.feature.library

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.behradhz.meowzix.core.model.Track
import dev.behradhz.meowzix.domain.library.LibraryTrackAvailability
import dev.behradhz.meowzix.domain.library.PlaylistSummary
import dev.behradhz.meowzix.domain.playback.PlaybackMode
import dev.behradhz.meowzix.ui.theme.MeowzixTheme
import java.io.File
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaylistExperienceTest {
    @get:Rule val compose = createComposeRule()

    private val tracks = listOf(track("Zulu", "Artist B"), track("Alpha", "Artist A"), track("Beta", "Artist A"))
    private val playlist = PlaylistSummary(UUID.randomUUID(), "Night Drive", 3, "The soundtrack for the way home.", updatedAt = Instant.parse("2026-10-03T00:00:00Z"))

    private class Calls {
        val plays = mutableListOf<Pair<List<UUID>, PlaybackMode>>()
        val moves = mutableListOf<Pair<Int, Int>>()
        var saved: Triple<String, String?, String?>? = null
        var next = 0
        var queue = 0
        var downloads = 0
        var favorites = 0
        var removed: UUID? = null
        var deleted = 0
        var artist: UUID? = null
        var added: Pair<UUID, UUID>? = null
        var bulkLibraryIds: List<UUID> = emptyList()
        val addedToLibrary = mutableListOf<UUID>()
        val removedFromLibrary = mutableListOf<UUID>()
        val playedNextIds = mutableListOf<UUID>()
        val queuedIds = mutableListOf<UUID>()
        var profileRefreshCount = 0
    }

    private fun showDetail(
        calls: Calls = Calls(),
        songs: List<Track> = tracks,
        editable: Boolean = true,
        canEditMetadata: Boolean = editable,
        favorites: Boolean = false,
        dark: Boolean = true,
        artworkRef: String? = null,
        fontScale: Float = 1f,
        telegramPerson: Boolean = false,
        profileSongIds: Set<UUID> = emptySet(),
        chatSongIds: Set<UUID> = songs.map(Track::id).toSet() - profileSongIds,
        librarySongIds: Set<UUID> = emptySet(),
        newSongIds: Set<UUID> = emptySet(),
        onNewInteraction: (Track) -> Unit = {},
    ): Calls {
        val membership = mutableStateOf(librarySongIds)
        val unseenIds = mutableStateOf(newSongIds)
        val collapsedSections = mutableStateOf(emptySet<String>())
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MeowzixTheme(darkTheme = dark) {
                    PlaylistDetailScreenV3(
                        playlist = if (favorites) null else playlist.copy(
                            artworkRef = artworkRef, telegramManaged = telegramPerson,
                        ),
                        title = if (favorites) "Favorites" else playlist.title,
                        tracks = songs,
                        artworkRef = artworkRef,
                        editable = editable,
                        canEditMetadata = canEditMetadata,
                        isFavorites = favorites,
                        newTrackIds = unseenIds.value,
                        onTrackInteracted = { song ->
                            onNewInteraction(song)
                            unseenIds.value = unseenIds.value - song.id
                        },
                        currentTrackId = songs.firstOrNull()?.id,
                        availability = songs.associate { it.id to LibraryTrackAvailability.CLOUD },
                        downloads = emptyMap(),
                        playlists = listOf(playlist),
                        onBack = {},
                        onSaveMetadata = { title, description, artwork -> calls.saved = Triple(title, description, artwork) },
                        onPlay = { queue, mode -> calls.plays.add(queue.map(Track::id) to mode) },
                        onPlayTrack = { song, queue -> calls.plays.add(queue.map(Track::id) to PlaybackMode.ORDERED) },
                        onPlayNext = { calls.next++; calls.playedNextIds += it.id },
                        onAddToQueue = { calls.queue++; calls.queuedIds += it.id },
                        onPinOffline = { calls.downloads++ },
                        onFavorite = { calls.favorites++ },
                        libraryTrackIds = membership.value,
                        onAddToLibrary = { song ->
                            calls.addedToLibrary += song.id
                            membership.value = membership.value + song.id
                        },
                        onRemoveTrack = if (telegramPerson) ({
                            song: Track, offline: Boolean, fromLibrary: Boolean ->
                            if (fromLibrary && !offline) {
                                calls.removedFromLibrary += song.id
                                membership.value = membership.value - song.id
                            }
                        }) else null,
                        onAddToPlaylist = { song, id -> calls.added = song.id to id },
                        telegramPerson = telegramPerson,
                        profileTrackIds = profileSongIds,
                        messageTrackIds = chatSongIds,
                        onRefreshProfile = { calls.profileRefreshCount++ },
                        collapsedTelegramSections = collapsedSections.value,
                        onTelegramSectionExpandedChange = { section, expanded ->
                            val key = dev.behradhz.meowzix.domain.settings.telegramPlaylistSectionKey(
                                playlist.id, section,
                            )
                            collapsedSections.value = if (expanded) {
                                collapsedSections.value - key
                            } else {
                                collapsedSections.value + key
                            }
                        },
                        onBulkAddToLibrary = { calls.bulkLibraryIds = it.map(Track::id) },
                        onBulkRemoveFromLibrary = { selected ->
                            calls.removedFromLibrary.addAll(selected.map(Track::id))
                            membership.value = membership.value - selected.map(Track::id).toSet()
                        },
                        onGoToArtist = { calls.artist = it.id },
                        onMove = { from, to -> calls.moves.add(from to to) },
                        onRemove = { calls.removed = it.id },
                        onEnsureArtwork = {},
                        onDelete = { calls.deleted++ },
                    )
                }
            }
        }
        return calls
    }

    private fun scrollToText(text: String) {
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasText(text))
    }

    private fun firstTrackMenu() {
        val tag = "playlist-track:${tracks.first().id}"
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(tag))
        compose.onNode(hasContentDescription("Track actions") and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).performClick()
    }

    @Test fun newBadgeSurvivesTapUntilPlaybackAndOverflowButtonsStayAligned() {
        val newTrack = tracks[0]
        val seenTrack = tracks[1]
        val touched = mutableListOf<UUID>()
        showDetail(
            songs = listOf(newTrack, seenTrack),
            newSongIds = setOf(newTrack.id),
            onNewInteraction = { touched += it.id },
        )
        val newTag = "playlist-track:${newTrack.id}"
        val seenTag = "playlist-track:${seenTrack.id}"
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(newTag))
        val newMenu = compose.onNode(
            hasContentDescription("Track actions") and hasAnyAncestor(hasTestTag(newTag)),
            useUnmergedTree = true,
        ).getUnclippedBoundsInRoot()
        val dot = compose.onNode(
            hasContentDescription("New song") and hasAnyAncestor(hasTestTag(newTag)),
            useUnmergedTree = true,
        ).getUnclippedBoundsInRoot()
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(seenTag))
        val seenMenu = compose.onNode(
            hasContentDescription("Track actions") and hasAnyAncestor(hasTestTag(seenTag)),
            useUnmergedTree = true,
        ).getUnclippedBoundsInRoot()
        assertTrue("New dot should be right of the overflow icon", dot.left >= newMenu.right)
        assertEquals("Overflow buttons must share the same x-position", newMenu.left.value, seenMenu.left.value, 1f)

        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(newTag))
        compose.onNodeWithText(newTrack.title).performClick()
        compose.mainClock.advanceTimeBy(650)
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(touched.isEmpty()) }
        compose.onNodeWithContentDescription("New song").assertExists()
    }

    @Test fun downloadingNewSongDoesNotMarkItAsPlayed() {
        val song = tracks.first()
        val touched = mutableListOf<UUID>()
        val calls = showDetail(
            songs = listOf(song),
            newSongIds = setOf(song.id),
            onNewInteraction = { touched += it.id },
        )
        val tag = "playlist-track:${song.id}"
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(tag))
        compose.onNode(
            hasContentDescription("Download") and hasAnyAncestor(hasTestTag(tag)),
            useUnmergedTree = true,
        ).performClick()
        compose.runOnIdle {
            assertEquals(1, calls.downloads)
            assertTrue(touched.isEmpty())
        }
        compose.onNodeWithContentDescription("New song").assertExists()
    }

    @Test fun chatPlaylistDeepSwipeTogglesLibraryMembershipWithoutRemovingChatTrack() {
        val song = tracks.first()
        val calls = showDetail(
            editable = false,
            telegramPerson = true,
            chatSongIds = setOf(song.id),
            songs = listOf(song),
        )
        val tag = "playlist-track:${song.id}"
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performTouchInput { swipeRight() }
        compose.runOnIdle {
            assertEquals(listOf(song.id), calls.addedToLibrary)
            assertTrue(calls.removedFromLibrary.isEmpty())
            assertEquals(0, calls.next)
            assertEquals(0, calls.queue)
        }

        // Membership changed: the same deep swipe in the other direction now removes
        // only Library membership and leaves the Telegram chat track visible.
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performTouchInput { swipeLeft() }
        compose.runOnIdle {
            assertEquals(listOf(song.id), calls.removedFromLibrary)
            assertEquals(0, calls.next)
            assertEquals(0, calls.queue)
        }
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).assertExists()
    }

    @Test fun bulkRemoveFromLibrarySkipsSelectedSongsNotInLibrary() {
        val members = setOf(tracks.first().id, tracks.last().id)
        val calls = showDetail(
            editable = false,
            telegramPerson = true,
            librarySongIds = members,
        )
        compose.onNodeWithTag("playlist-header-select").performClick()
        compose.onNodeWithContentDescription("Select all").performClick()
        compose.onNodeWithContentDescription("More selection actions").performClick()
        compose.onNodeWithText("Remove selected from Library").performClick()
        compose.onNodeWithText("Remove 2 songs from Library?").assertIsDisplayed()
        compose.onNodeWithText("Remove 2").performClick()
        compose.runOnIdle { assertEquals(members, calls.removedFromLibrary.toSet()) }
    }

    @Test fun personPlaylistSeparatesProfileAndChatAndBulkAddsOnlySelectedSongs() {
        val calls = showDetail(
            editable = false,
            telegramPerson = true,
            profileSongIds = setOf(tracks.first().id),
            chatSongIds = tracks.map(Track::id).toSet(),
        )
        scrollToText("Profile music")
        compose.onNodeWithText("Profile music").assertIsDisplayed()
        scrollToText("Shared in chat")
        compose.onNodeWithText("Shared in chat").assertIsDisplayed()

        compose.onNodeWithTag("playlist-header-select").performClick()
        compose.onNodeWithTag("playlist-detail-list")
            .performScrollToNode(hasTestTag("playlist-select:${tracks.first().id}"))
        // A profile track can also appear in the chat section; both rows select one Track ID.
        compose.onAllNodesWithTag("playlist-select:${tracks.first().id}").onFirst().performClick()
        compose.onNodeWithText("Selected 1").assertIsDisplayed()
        compose.onNodeWithContentDescription("More selection actions").performClick()
        compose.onNodeWithText("Add selected to Library").performClick()
        compose.runOnIdle {
            assertEquals(listOf(tracks.first().id), calls.bulkLibraryIds)
            assertTrue(calls.plays.isEmpty())
        }
        // The bulk panel is gone: successful actions return to the normal playlist chrome.
        compose.onNodeWithTag("playlist-header-select").assertIsDisplayed()
    }

    @Test fun telegramProfileAndChatSectionsCollapseIndependently() {
        val profileSong = tracks[0]
        val chatSong = tracks[1]
        showDetail(
            editable = false,
            telegramPerson = true,
            songs = listOf(profileSong, chatSong),
            profileSongIds = setOf(profileSong.id),
            chatSongIds = setOf(chatSong.id),
        )

        compose.onNodeWithTag("playlist-detail-list")
            .performScrollToNode(hasTestTag("playlist-section:Profile music"))
        compose.onNodeWithContentDescription("Collapse Profile music").assertExists()
        compose.onNodeWithTag("playlist-section:Profile music").performClick()
        compose.onNodeWithContentDescription("Expand Profile music").assertExists()
        compose.onNodeWithTag("playlist-track:${profileSong.id}").assertDoesNotExist()

        compose.onNodeWithTag("playlist-detail-list")
            .performScrollToNode(hasTestTag("playlist-section:Shared in chat"))
        compose.onNodeWithContentDescription("Collapse Shared in chat").assertExists()
        compose.onNodeWithTag("playlist-section:Shared in chat").performClick()
        compose.onNodeWithContentDescription("Expand Shared in chat").assertExists()
        compose.onNodeWithTag("playlist-track:${chatSong.id}").assertDoesNotExist()

        compose.onNodeWithTag("playlist-detail-list")
            .performScrollToNode(hasTestTag("playlist-section:Profile music"))
        compose.onNodeWithTag("playlist-section:Profile music").performClick()
        compose.onNodeWithTag("playlist-detail-list")
            .performScrollToNode(hasTestTag("playlist-track:${profileSong.id}"))
        compose.onNodeWithTag("playlist-track:${profileSong.id}").assertExists()
    }

    @Test fun playlistActionsQueueAllTracksInCorrectOrder() {
        val calls = showDetail()
        scrollToText("Play")
        compose.onNodeWithTag("playlist-action:Play next").performClick()
        compose.onNodeWithTag("playlist-action:Add to queue").performClick()
        compose.runOnIdle {
            assertEquals(tracks.map(Track::id).reversed(), calls.playedNextIds)
            assertEquals(tracks.map(Track::id), calls.queuedIds)
        }
    }

    @Test fun personPlaylistHasAnIndependentProfileRefreshAction() {
        val calls = showDetail(
            editable = false,
            telegramPerson = true,
            profileSongIds = setOf(tracks.first().id),
        )
        compose.onNodeWithTag("playlist-detail-list")
            .performScrollToNode(hasTestTag("telegram-profile-refresh"))
        compose.onNodeWithTag("telegram-profile-refresh").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, calls.profileRefreshCount) }
    }

    @Test fun playbackModesRemainSeparateAndRespectDisplayedOrder() {
        val calls = showDetail()
        scrollToText("Play")
        compose.onNodeWithTag("playlist-play").performClick()
        listOf("Shuffle", "Smart Shuffle").forEach { label ->
            compose.onNodeWithTag("playlist-action:$label").performClick()
        }
        compose.runOnIdle {
            assertEquals(listOf(PlaybackMode.ORDERED, PlaybackMode.PURE_SHUFFLE, PlaybackMode.SMART_SHUFFLE), calls.plays.map { it.second })
            assertEquals(tracks.map(Track::id), calls.plays.first().first)
        }
        scrollToText("Sort · Custom")
        compose.onNodeWithText("Sort · Custom").performClick()
        compose.onNodeWithText("Name").performClick()
        scrollToText("Play")
        compose.onNodeWithText("Play").performClick()
        compose.runOnIdle { assertEquals(tracks.sortedBy(Track::title).map(Track::id), calls.plays.last().first) }
        scrollToText("Sort · Name")
        compose.onNodeWithContentDescription("Ascending order").performClick()
        scrollToText("Play")
        compose.onNodeWithText("Play").performClick()
        compose.runOnIdle { assertEquals(tracks.sortedByDescending(Track::title).map(Track::id), calls.plays.last().first) }
    }

    @Test fun groupingPreservesSongsAndCustomRestoresManualOrder() {
        showDetail()
        scrollToText("Group by · None")
        compose.onNodeWithText("Group by · None").performClick()
        compose.onNodeWithText("Artist", substring = false).performClick()
        scrollToText("Artist A")
        compose.onNodeWithText("Artist A", substring = false).assertIsDisplayed()
        scrollToText("Sort · Name")
        compose.onNodeWithText("Sort · Name").performClick()
        compose.onNodeWithText("Custom").performClick()
        compose.onNodeWithText("Group by · None").assertIsDisplayed()
    }

    @Test fun newPlaylistEditorWaitsForSaveAndCanBeCancelled() {
        var saved: Triple<String, String?, String?>? = null
        var cancelled = 0
        compose.setContent {
            MeowzixTheme {
                PlaylistEditScreenV3(
                    initialTitle = "Playlist 3",
                    initialDescription = null,
                    initialArtworkRef = null,
                    telegramManaged = false,
                    isModified = false,
                    onRestore = {},
                    creating = true,
                    onBack = { cancelled++ },
                    onSave = { title, description, artwork -> saved = Triple(title, description, artwork) },
                )
            }
        }
        compose.onNodeWithTag("playlist-edit-list").performScrollToNode(hasText("Playlist name"))
        compose.onNodeWithText("Playlist name").performTextReplacement("  Weekend mix  ")
        compose.onNodeWithText("Description").performTextReplacement("  Great tracks.  ")
        compose.runOnIdle { assertEquals(null, saved) }
        compose.onNodeWithContentDescription("Cancel").performClick()
        compose.runOnIdle {
            assertEquals(1, cancelled)
            assertEquals(null, saved)
        }
        compose.onNodeWithContentDescription("Create playlist").performClick()
        compose.runOnIdle {
            assertEquals(Triple("Weekend mix", "Great tracks.", null), saved)
        }
    }

    @Test fun editingValidatesNameAndSavesTrimmedMetadata() {
        val calls = showDetail()
        compose.onNodeWithContentDescription("Edit playlist").performClick()
        compose.onNodeWithTag("playlist-edit-list").performScrollToNode(hasText("Playlist name"))
        compose.onNodeWithText("Playlist name").performTextReplacement("   ")
        compose.onNodeWithContentDescription("Save playlist").assertIsNotEnabled()
        compose.onNodeWithText("Playlist name").performTextReplacement("  Evening favorites  ")
        compose.onNodeWithText("Description").performTextReplacement("  A calmer mix.  ")
        // Save is in the fixed header, not inside the scrollable edit list.
        compose.onNodeWithContentDescription("Save playlist").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(Triple("Evening favorites", "A calmer mix.", null), calls.saved) }
    }

    @Test fun removingCustomCoverIsIncludedInSavedMetadata() {
        val calls = showDetail(artworkRef = "content://test/playlist-cover")
        compose.onNodeWithContentDescription("Edit playlist").performClick()
        compose.onNodeWithText("Remove").performClick()
        compose.onNodeWithContentDescription("Save playlist").performClick()
        compose.runOnIdle { assertEquals(null, calls.saved?.third) }
    }

    @Test fun deletingPlaylistRequiresExplicitConfirmation() {
        val calls = showDetail()
        compose.onNodeWithContentDescription("Delete playlist").performClick()
        compose.onNodeWithText("Delete playlist?").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, calls.deleted) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(0, calls.deleted) }
        compose.onNodeWithContentDescription("Delete playlist").performClick()
        compose.onNodeWithText("Delete playlist", substring = false).performClick()
        compose.runOnIdle { assertEquals(1, calls.deleted) }
    }

    @Test fun managedPlaylistsKeepPlaybackAndTrackActionsWithoutMembershipEditing() {
        val calls = showDetail(editable = false, canEditMetadata = true)
        compose.onNodeWithContentDescription("Delete playlist").assertDoesNotExist()
        compose.onNodeWithContentDescription("Edit playlist").assertIsDisplayed()
        firstTrackMenu()
        compose.onNodeWithText("Remove from playlist").assertDoesNotExist()
        compose.onNodeWithContentDescription("Favorite").performClick()
        compose.runOnIdle { assertEquals(1, calls.favorites) }
    }

    @Test fun managedPlaylistMetadataCanBeEditedWithoutDeletingTheSource() {
        val calls = showDetail(editable = false, canEditMetadata = true)
        compose.onNodeWithContentDescription("Edit playlist").performClick()
        compose.onNodeWithTag("playlist-edit-list").performScrollToNode(hasText("Playlist name"))
        compose.onNodeWithText("Playlist name").performTextReplacement("Music archive")
        compose.onNodeWithContentDescription("Save playlist").performClick()
        compose.runOnIdle { assertEquals("Music archive", calls.saved?.first) }
        compose.onNodeWithContentDescription("Delete playlist").assertDoesNotExist()
    }

    @Test fun swipesDownloadRemovalAndAccessibleReorderStillWork() {
        val calls = showDetail()
        val tag = "playlist-track:${tracks.first().id}"
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performTouchInput { swipeRight() }
        compose.onNodeWithTag(tag).performTouchInput { swipeLeft() }
        compose.onNode(hasContentDescription("Download") and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).performClick()
        firstTrackMenu()
        compose.onNodeWithText("Move down in playlist").performClick()
        firstTrackMenu()
        compose.onNodeWithText("Remove from playlist").performClick()
        compose.runOnIdle {
            assertEquals(1, calls.next)
            assertEquals(1, calls.queue)
            assertEquals(1, calls.downloads)
            assertEquals(listOf(0 to 1), calls.moves)
            assertEquals(tracks.first().id, calls.removed)
        }
    }

    @Test fun dragHandleCommitsPlaylistReorder() {
        val calls = showDetail()
        val dragTag = "playlist-drag:${tracks.first().id}"
        compose.onNodeWithTag("playlist-detail-list").performScrollToNode(hasTestTag(dragTag))
        compose.onNodeWithTag(dragTag).performTouchInput {
            down(center)
            advanceEventTime(700)
            moveBy(Offset(0f, height * 2f), delayMillis = 100)
            up()
        }
        compose.runOnIdle { assertEquals(listOf(0 to 1), calls.moves) }
    }

    @Test fun collectionEntryPointsKeepFavoritesCreationAndQueueSaving() {
        var created = 0
        var imported = 0
        var savedQueue = 0
        var opened: UUID? = null
        var favoritesOpened = 0
        compose.setContent {
            MeowzixTheme(darkTheme = false) {
                PlaylistsSectionV3(
                    playlists = listOf(playlist, playlist.copy(id = UUID(0, 4), title = "Weekend", trackCount = 18)),
                    playlistArtwork = mapOf(playlist.id to null),
                    favoriteTracks = tracks,
                    onOpenFavorites = { favoritesOpened++ },
                    onOpenPlaylist = { opened = it },
                    onCreate = { created++ },
                    onSaveQueue = { savedQueue++ },
                    onImport = { imported++ },
                )
            }
        }
        capture("playlists-light")
        compose.onNodeWithContentDescription("Playlist actions").performClick()
        compose.onNodeWithText("Import playlist").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, imported); assertEquals(0, created) }
        compose.onNodeWithContentDescription("Playlist actions").performClick()
        compose.onNodeWithText("New playlist").performClick()
        compose.onNodeWithContentDescription("Save queue").performClick()
        compose.onNodeWithText("Save current queue?").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, savedQueue) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(0, savedQueue) }
        compose.onNodeWithContentDescription("Save queue").performClick()
        compose.onNodeWithText("Save as playlist").performClick()
        compose.runOnIdle { assertEquals(1, savedQueue) }
        compose.onNodeWithText("Favorites", substring = false).performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1, favoritesOpened) }
        compose.onNodeWithTag("playlist-grid").performScrollToNode(hasText(playlist.title))
        compose.onNodeWithText(playlist.title).performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(playlist.id, opened) }
        compose.runOnIdle { assertEquals(1, created); assertEquals(1, savedQueue) }
    }

    @Test fun collectionCardsAreCompactAndHeaderRemainsVisibleWhileScrolling() {
        val many = (1..24).map { index ->
            playlist.copy(id = UUID(0, index.toLong()), title = "Playlist $index", trackCount = index)
        }
        compose.setContent {
            MeowzixTheme {
                PlaylistsSectionV3(
                    playlists = many,
                    playlistArtwork = emptyMap(),
                    favoriteTracks = emptyList(),
                    onOpenFavorites = {},
                    onOpenPlaylist = {},
                )
            }
        }
        val height = compose.onNodeWithTag("playlist-card:Playlist 1").getUnclippedBoundsInRoot().let { it.bottom - it.top }
        val adjacent = compose.onNodeWithTag("playlist-card:Playlist 2").getUnclippedBoundsInRoot().let { it.bottom - it.top }
        compose.runOnIdle {
            assertEquals(height, adjacent)
            assertTrue("Card should not have a large unused bottom area", height <= 260.dp)
        }
        compose.onNodeWithTag("playlist-grid").performScrollToNode(hasText("Playlist 24"))
        compose.onNodeWithText("Your collections").assertIsDisplayed()
    }

    @Test fun emptyFavoritesDisableAllPlaybackModesInLargeText() {
        showDetail(songs = emptyList(), editable = false, favorites = true, dark = false, fontScale = 1.5f)
        compose.onNodeWithContentDescription("Delete playlist").assertDoesNotExist()
        scrollToText("Play")
        compose.onNodeWithTag("playlist-play").assertIsNotEnabled()
        listOf("Shuffle", "Smart Shuffle", "Play next", "Add to queue").forEach { label ->
            compose.onNodeWithTag("playlist-action:$label").assertIsNotEnabled()
        }
        scrollToText("Favorite a track and it will appear here.")
        compose.onNodeWithText("Favorite a track and it will appear here.").assertIsDisplayed()
        capture("favorites-empty-large-text")
    }

    @Test fun collapsedHeaderAppearsOnlyAfterHeroSummaryScrollsBehindIt() {
        // A short playlist fits the viewport and cannot scroll the hero behind the header.
        val songs = (1..24).map { track("Song $it", "Artist $it") }
        showDetail(telegramPerson = true, songs = songs)
        compose.onNodeWithTag("playlist-hero-artwork").assertIsDisplayed()
        compose.onNodeWithTag("playlist-hero-summary").assertIsDisplayed()
        compose.onNodeWithTag("playlist-collapsed-header").assertDoesNotExist()
        compose.onNodeWithText("Telegram · Synced").assertDoesNotExist()

        compose.onNodeWithTag("playlist-detail-list").performScrollToIndex(1)
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        compose.onNodeWithTag("playlist-collapsed-header").assertIsDisplayed()
        compose.onNodeWithTag("playlist-header-select").assertIsDisplayed()

        compose.onNodeWithTag("playlist-detail-list").performScrollToIndex(0)
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        compose.onNodeWithTag("playlist-collapsed-header").assertDoesNotExist()
    }

    @Test fun darkDetailAndEditorRenderWithAllControls() {
        showDetail()
        // The playlist title is shown in the hero until the compact header takes over.
        compose.onAllNodesWithText(playlist.title)[0].assertIsDisplayed()
        capture("playlist-detail-dark")
        compose.onNodeWithContentDescription("Edit playlist").performClick()
        compose.onNodeWithText("Choose image").assertIsDisplayed()
        capture("playlist-editor-dark")
    }

    private fun capture(name: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.getExternalFilesDir(null), "playlist-previews").apply { mkdirs() }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun track(title: String, artist: String) = Track(
        id = UUID.randomUUID(), title = title, normalizedTitle = title.lowercase(), artist = artist,
        normalizedArtist = artist.lowercase(), album = "Album", durationMs = 210_000,
        trackNumber = null, year = 2026, artworkRef = null, favorite = false, hidden = false,
        createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
    )
}
