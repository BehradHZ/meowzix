package dev.behradhz.meowzix.domain.telegram

import org.junit.Assert.*
import org.junit.Test

class OfficialCommunityTest {
    @Test fun requiresExactBotUserAndPrivateChatIdentity() {
        assertTrue(OfficialCommunity.matchesBot(9147657057L, 9147657057L, true))
        assertFalse(OfficialCommunity.matchesBot(9147657057L, 42L, true))
        assertFalse(OfficialCommunity.matchesBot(42L, 9147657057L, true))
        assertFalse(OfficialCommunity.matchesBot(9147657057L, 9147657057L, false))
        assertFalse(OfficialCommunity.matchesBot(9147657057L, null, true))
    }
    @Test fun requiresPinnedNegativeChannelIdAndChannelType() {
        assertTrue(OfficialCommunity.matchesChannel(-1006097118396L, -1006097118396L, true))
        assertFalse(OfficialCommunity.matchesChannel(-1006097118396L, -1001L, true))
        assertFalse(OfficialCommunity.matchesChannel(-1006097118396L, -1006097118396L, false))
        assertFalse(OfficialCommunity.matchesChannel(42L, 42L, true))
    }
}
