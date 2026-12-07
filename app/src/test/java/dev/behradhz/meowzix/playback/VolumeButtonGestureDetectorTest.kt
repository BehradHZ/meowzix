package dev.behradhz.meowzix.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VolumeButtonGestureDetectorTest {
    private val window = 350L
    private fun detector() = VolumeButtonGestureDetector { window }

    @Test fun singleTapChangesVolumeOnlyAfterWindow() {
        val d = detector()
        assertEquals(emptyList<VolumeButtonGestureDetector.Action>(), d.down(true, 1, 1000, 0))
        assertEquals(emptyList<VolumeButtonGestureDetector.Action>(), d.up(true, 1, 1000, 1050))
        assertEquals(emptyList<VolumeButtonGestureDetector.Action>(), d.timeout(1349))
        assertEquals(listOf(VolumeButtonGestureDetector.Action.VOLUME_UP), d.timeout(1350))
        assertNull(d.deadlineMs)
    }

    @Test fun twoFastTapsSkipOnceWithoutVolume() {
        val d = detector()
        d.down(true, 1, 1000, 0)
        d.up(true, 1, 1000, 1050)
        assertEquals(emptyList<VolumeButtonGestureDetector.Action>(), d.down(true, 1, 1240, 0))
        assertNull(d.deadlineMs)
        assertEquals(
            listOf(VolumeButtonGestureDetector.Action.NEXT),
            d.up(true, 1, 1240, 1280),
        )
        assertEquals(emptyList<VolumeButtonGestureDetector.Action>(), d.timeout(1500))
    }

    @Test fun slowOrDifferentKeyTapsStayVolume() {
        val d = detector()
        d.down(false, 1, 1000, 0)
        d.up(false, 1, 1000, 1020)
        assertEquals(
            listOf(VolumeButtonGestureDetector.Action.VOLUME_DOWN),
            d.down(true, 1, 1140, 0),
        )
        d.up(true, 1, 1140, 1180)
        assertEquals(listOf(VolumeButtonGestureDetector.Action.VOLUME_UP), d.timeout(1490))
        d.down(false, 1, 2000, 0)
        d.up(false, 1, 2000, 2020)
        assertEquals(listOf(VolumeButtonGestureDetector.Action.VOLUME_DOWN), d.timeout(2350))
        d.down(false, 1, 2430, 0)
        d.up(false, 1, 2430, 2460)
        assertEquals(listOf(VolumeButtonGestureDetector.Action.VOLUME_DOWN), d.timeout(2780))
    }

    @Test fun longPressAndAutoRepeatsAdjustVolumeInsteadOfSkipping() {
        val d = detector()
        d.down(true, 1, 1000, 0)
        assertEquals(listOf(VolumeButtonGestureDetector.Action.VOLUME_UP), d.timeout(1350))
        assertEquals(listOf(VolumeButtonGestureDetector.Action.VOLUME_UP), d.down(true, 1, 1510, 1))
        assertEquals(listOf(VolumeButtonGestureDetector.Action.VOLUME_UP), d.down(true, 1, 1600, 2))
        d.up(true, 1, 1000, 1650)
        assertNull(d.deadlineMs)
    }

    @Test fun secondLongPressFallsBackToTwoVolumeSteps() {
        val d = detector()
        d.down(false, 1, 1000, 0)
        d.up(false, 1, 1000, 1030)
        d.down(false, 1, 1210, 0)
        assertEquals(
            listOf(VolumeButtonGestureDetector.Action.VOLUME_DOWN, VolumeButtonGestureDetector.Action.VOLUME_DOWN),
            d.up(false, 1, 1210, 1710),
        )
    }

    @Test fun resetDropsPendingActions() {
        val d = detector()
        d.down(true, 1, 1000, 0)
        d.reset()
        assertEquals(emptyList<VolumeButtonGestureDetector.Action>(), d.timeout(2000))
    }

    @Test fun calibrationMarginIsClamped() {
        assertEquals(200, VolumeButtonCalibration.calibratedWindowMs(75))
        assertEquals(325, VolumeButtonCalibration.calibratedWindowMs(245))
        assertEquals(600, VolumeButtonCalibration.calibratedWindowMs(520))
    }
}
