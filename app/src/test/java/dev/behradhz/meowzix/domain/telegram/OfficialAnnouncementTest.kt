package dev.behradhz.meowzix.domain.telegram

import org.junit.Assert.*
import org.junit.Test

class OfficialAnnouncementTest {
    @Test fun taggedAndLegacyNewsRemainPlainText() {
        val news = OfficialAnnouncement.parse(4, "#news\nNew feature\nhttps://example.org", 100)!!
        assertEquals(AnnouncementKind.NEWS, news.kind)
        assertEquals("New feature\nhttps://example.org", news.text)
        assertFalse(news.isNewerThan("1.0.2"))
        assertEquals("Hello", OfficialAnnouncement.parse(5, "Hello", 100)?.text)
    }

    @Test fun releaseVersionComparesNumericallyAndOnlyNewerOffersUpdate() {
        val update = OfficialAnnouncement.parse(9, "#release #v1_10_0\nChangelog", 100)!!
        assertEquals(AnnouncementKind.RELEASE, update.kind)
        assertEquals("1.10.0", update.version.toString())
        assertTrue(update.isNewerThan("1.9.9"))
        assertFalse(update.isNewerThan("1.10.0"))
        assertFalse(update.isNewerThan("2.0.0"))
        assertFalse(update.isNewerThan("invalid"))
        assertEquals(AnnouncementVersion(0, 8, 0), AnnouncementVersion.parse("v0.8"))
    }

    @Test fun malformedAndUnsupportedHeadersNeverProduceUpdateActions() {
        for (post in listOf("#release\nbody", "#release #v01_2_3\nbody",
            "#release #v1_2_3 #promo\nbody", "#release #v1_2_3",
            "#poll\nquestion", "#promo\nad", "#research\nsurvey")) {
            assertNull(post, OfficialAnnouncement.parse(1, post, 100))
        }
        assertFalse(OfficialAnnouncement.parse(1, "News\n#release #v99_0_0", 100)!!.isNewerThan("1.0.2"))
    }

    @Test fun updateDestinationIsFixedAndBodyIsBounded() {
        val update = OfficialAnnouncement.parse(1, "#release #v2_0_0\nhttps://evil.example/app.apk\n" + "x".repeat(2500), 100)!!
        assertEquals(2000, update.text.length)
        assertEquals("https://github.com/BehradHZ/meowzix/releases", OfficialAnnouncement.RELEASES_URL)
        assertTrue(update.isNewerThan("1.0.2"))
        assertEquals("https://github.com/BehradHZ/meowzix/releases/tag/v2.0.0", update.updateReleaseUrl("1.0.2"))
        assertNull(update.updateReleaseUrl("2.0.0"))
        assertNull(update.updateReleaseUrl("3.0.0"))
        assertNull(update.updateReleaseUrl("invalid"))
        assertNull(OfficialAnnouncement.parse(1, "#news\nhttps://evil.example", 100)?.updateReleaseUrl("1.0.2"))
    }

    @Test fun releaseLinkPreservesTwoComponentTags() {
        val release = OfficialAnnouncement.parse(1, "#release #v0_8\nChangelog", 100)!!
        assertEquals("https://github.com/BehradHZ/meowzix/releases/tag/v0.8", release.updateReleaseUrl("0.7"))
        val patch = OfficialAnnouncement.parse(2, "#release #v0_8_0\nChangelog", 100)!!
        assertEquals("https://github.com/BehradHZ/meowzix/releases/tag/v0.8.0", patch.updateReleaseUrl("0.7"))
    }
}
