package app.phonedive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumePressTest {
    @Test fun holdAndReleaseExactlyOnceWithoutRepeats() {
        val press = VolumePress()
        assertFalse(press.press(10L, true))
        assertTrue(press.hold(10L))
        assertFalse(press.hold(10L))
        assertTrue(press.release())
        assertFalse(press.release())
        assertFalse(press.press(300L, true))
    }

    @Test fun lateTimerCannotStartCaptureAfterReleaseOrStop() {
        val press = VolumePress()
        press.press(1L, false)
        assertFalse(press.release())
        assertFalse(press.hold(1L))
        assertFalse(press.press(50L, false))
        assertFalse(press.hold(1L))
        press.reset()
        assertFalse(press.hold(50L))
    }

    @Test fun doubleTapStopsOnlyTheCurrentSession() {
        val press = VolumePress()
        assertFalse(press.press(100L, true))
        press.release()
        assertTrue(press.press(479L, true))
        assertFalse(press.hold(479L))
        assertFalse(press.press(520L, true))
        press.release()
        assertFalse(press.press(900L, true))
        press.release()
        press.reset()
        assertFalse(press.press(930L, true))
    }
}
