package app.phonedive

import app.phonedive.SpeechCapture.Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechCaptureTest {
    @Test fun deniedRecognitionOnlySendsUsersToAppSettingsForAMissingAppGrant() {
        assertEquals(R.string.voice_mic_missing, Voice.permissionHint(appGranted = false))
        assertEquals(R.string.voice_recognizer_unavailable, Voice.permissionHint(appGranted = true))
    }

    @Test fun releaseBeforeStartupCannotStartAudioOrRetry() {
        val request = SpeechCapture(pushToTalk = true)
        assertTrue(request.held)
        request.release { assertTrue(request.released) }
        assertFalse(request.held)
        assertEquals(Frame.NO_SPEECH, request.readFrame(512, false) { error("read after release") })
        request.release { error("closed twice") }
        assertTrue(request.released)
        assertTrue(SpeechCapture(pushToTalk = true).held)
    }

    @Test fun releaseInterruptsReadWithoutForwardingTheLastPartialFrame() {
        val request = SpeechCapture(pushToTalk = true)
        assertEquals(Frame.AUDIO, request.readFrame(512, false) { 512 })
        var closed = false
        val received = request.readFrame(512, true) {
            request.release { closed = true }
            512
        }
        assertTrue(closed)
        assertEquals(Frame.END_TURN, received)
    }

    @Test fun keyUpDuringAnAndroidReadIsAnEndpointInsteadOfAnEngineFailure() {
        val request = SpeechCapture(pushToTalk = true)
        assertEquals(Frame.NO_SPEECH, request.readFrame(512, false) {
            request.release {}
            throw IllegalStateException("recorder closed")
        })
    }

    @Test(expected = IllegalStateException::class)
    fun genuineReadErrorsStillPropagateWhileHeld() {
        val request = SpeechCapture(pushToTalk = true)
        assertEquals(Frame.FAILED, request.readFrame(512, false) { -1 })
        request.readFrame(512, true) { throw IllegalStateException("microphone failed") }
    }

    @Test fun silentHoldCannotResumeAmbientSpeechAfterAnEmptyFinal() {
        val request = SpeechCapture(pushToTalk = true)
        request.release {}
        assertTrue(request.stopOnEmpty(continuous = false, noSpeechMs = 0, waitedMs = 300))
    }

    @Test fun ordinaryOneShotsAndContinuousSessionsKeepTheirSilencePolicy() {
        val request = SpeechCapture()
        request.release { error("not push-to-talk") }
        assertFalse(request.released)
        assertEquals(Frame.AUDIO, request.readFrame(512, false) { 512 })
        assertFalse(request.stopOnEmpty(false, 15_000, 300))
        assertTrue(request.stopOnEmpty(false, 15_000, 15_001))
        assertFalse(request.stopOnEmpty(false, 0, 15_001))
        assertFalse(request.stopOnEmpty(true, 15_000, 15_001))
    }
}
