package dev.behradhz.meowzix.domain.telegram

import org.junit.Assert.*
import org.junit.Test

class HomeAnnouncementBannerTest {
    @Test fun dismissingOnePostDoesNotHideNewPostsOrAnotherChannel() {
        val old = TelegramAnnouncement(1, "First", 1)
        val newest = TelegramAnnouncement(2, "Second", 2)
        val posts = listOf(old, newest)
        assertEquals(newest, nextOfficialBanner(posts, "channel", emptySet(), "1.0.2"))
        val dismissed = setOf(newest.dismissalKey("channel"))
        assertEquals(old, nextOfficialBanner(posts, "channel", dismissed, "1.0.2"))
        assertEquals(newest, nextOfficialBanner(posts, "other", dismissed, "1.0.2"))
        assertNull(nextOfficialBanner(posts, "channel", dismissed + old.dismissalKey("channel"), "1.0.2"))
        val next = TelegramAnnouncement(3, "New", 3)
        assertEquals(next, nextOfficialBanner(posts + next, "channel", dismissed, "1.0.2"))
    }

    @Test fun installedOrOlderReleaseIsNotShownAsNew() {
        val installed = TelegramAnnouncement(1, "Release", 2, AnnouncementKind.RELEASE, AnnouncementVersion(1, 0, 2))
        val news = TelegramAnnouncement(2, "News", 1)
        assertEquals(news, nextOfficialBanner(listOf(installed, news), "channel", emptySet(), "1.0.2"))
        assertEquals(installed, nextOfficialBanner(listOf(installed, news), "channel", emptySet(), "1.0.1"))
    }
}
