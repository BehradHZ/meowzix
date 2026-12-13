package dev.behradhz.meowzix.data.downloads

import dev.behradhz.meowzix.data.telegram.ActiveTelegramStreams
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskRemovalDownloadPolicyTest {
    @Test fun onlyMainTaskAndLauncherAliasesAreMainTasks() {
        assertTrue(MainDownloadTask.isMainComponent("dev.behradhz.meowzix.MainActivity"))
        assertTrue(MainDownloadTask.isMainComponent("dev.behradhz.meowzix.LauncherIconOceanDark"))
        assertFalse(MainDownloadTask.isMainComponent("dev.behradhz.meowzix.LockScreenPlayerActivity"))
        assertFalse(MainDownloadTask.isMainComponent("dev.behradhz.meowzix.feature.telegram.TelegramForwardActivity"))
        assertFalse(MainDownloadTask.isMainComponent(null))
    }

    @Test fun sharedTelegramFileRemainsProtectedUntilLastReaderCloses() {
        val first = Any()
        val second = Any()
        try {
            ActiveTelegramStreams.opened(first, 12345)
            ActiveTelegramStreams.opened(second, 12345)
            assertTrue(ActiveTelegramStreams.hasReader(12345))
            assertFalse(ActiveTelegramStreams.hasReader(12346))
            ActiveTelegramStreams.closed(first)
            assertTrue(ActiveTelegramStreams.hasReader(12345))
            ActiveTelegramStreams.closed(second)
            assertFalse(ActiveTelegramStreams.hasReader(12345))
        } finally {
            ActiveTelegramStreams.closed(first)
            ActiveTelegramStreams.closed(second)
        }
    }
}
