package app.phonedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSpokenApprovalTest {
    private val gate = LiveSpokenApproval()
    private val prompt = Any()

    private fun show(microphoneOn: Boolean = true) {
        gate.sentPcm(48_000) // 1 second before the prompt
        gate.prepare(prompt, microphoneOn)
        assertEquals(microphoneOn, gate.presented(prompt, 5000L))
        gate.sentPcm(48_000)
    }

    @Test fun onlyTheMatchingFinalItemCanAnswerOnce() {
        show()
        assertTrue(gate.openAiStart(prompt, 5900L, true, "new", 1300L))
        assertNull(gate.openAiCompleted(prompt, true, "old", "yes"))
        assertNull(gate.openAiCompleted(prompt, true, null, "yes"))
        assertEquals(true, gate.openAiCompleted(prompt, true, "new", "yes"))
        assertNull(gate.openAiCompleted(prompt, true, "new", "yes"))
        assertFalse(gate.openAiStart(prompt, 6000L, true, "new", 1300L))
    }

    @Test fun rejectedStartsCannotAuthorizeAnOldOrUnidentifiedRecording() {
        show()
        assertFalse(gate.openAiStart(prompt, 5100L, true, "too soon", 1400L))
        assertFalse(gate.openAiStart(prompt, 5800L, true, "late start", 900L))
        assertFalse(gate.openAiStart(prompt, 5800L, true, "in-flight read", 1099L))
        assertFalse(gate.openAiStart(prompt, 5800L, true, "future", 2100L))
        assertFalse(gate.openAiStart(prompt, 5800L, true, "blank offset", -1L))
        assertFalse(gate.openAiStart(prompt, 5800L, true, "", 1300L))
        assertFalse(gate.openAiStart(prompt, 5800L, true, null, 1300L))
        assertNull(gate.openAiCompleted(prompt, true, "late start", "yes"))
    }

    @Test fun aReplacementPromptNeverInheritsAnEarlierRecording() {
        show()
        assertTrue(gate.openAiStart(prompt, 5800L, true, "first", 1300L))
        val next = Any()
        gate.prepare(next, true)
        assertTrue(gate.presented(next, 6400L))
        gate.sentPcm(48_000)
        gate.dismiss(prompt)
        assertNull(gate.openAiCompleted(prompt, true, "first", "yes"))
        assertNull(gate.openAiCompleted(next, true, "first", "yes"))
        assertFalse(gate.openAiStart(next, 7300L, true, "first", 1300L))
        assertTrue(gate.openAiStart(next, 7300L, true, "second", 2400L))
        assertEquals(false, gate.openAiCompleted(next, true, "second", "no"))
    }

    @Test fun mutedAtThePromptOrMutedMidReplyRequiresButtons() {
        show(microphoneOn = false)
        assertFalse(gate.openAiStart(prompt, 5800L, true, "silent", 1300L))
        assertFalse(gate.geminiStart(prompt, 5800L, true))
        gate.prepare(prompt, true)
        assertTrue(gate.presented(prompt, 6000L))
        gate.sentPcm(48_000)
        assertTrue(gate.openAiStart(prompt, 6800L, true, "new", 2400L))
        gate.mute()
        assertNull(gate.openAiCompleted(prompt, true, "new", "yes"))
        assertFalse(gate.openAiStart(prompt, 7100L, true, "unmuted", 2700L))
    }

    @Test fun waitingForTheOverlayDoesNotOpenAWindowForSpeech() {
        gate.prepare(prompt, true)
        gate.sentPcm(48_000)
        assertFalse(gate.openAiStart(prompt, 8000L, true, "early", 600L))
        assertFalse(gate.geminiStart(prompt, 8000L, true))
        gate.mute()
        assertFalse(gate.presented(prompt, 9500L))
        assertFalse(gate.openAiStart(prompt, 11000L, true, "muted", 600L))
    }

    @Test fun playbackAndReconnectInvalidateLaterTranscripts() {
        show()
        assertFalse(gate.openAiStart(prompt, 5700L, false, "speaker", 1200L))
        assertTrue(gate.openAiStart(prompt, 5900L, true, "overlap", 1500L))
        gate.interrupt()
        assertNull(gate.openAiCompleted(prompt, true, "overlap", "yes"))
        gate.sentPcm(48_000)
        assertTrue(gate.openAiStart(prompt, 6900L, true, "suppressed", 2300L))
        assertNull(gate.openAiCompleted(prompt, false, "suppressed", "yes"))
        assertNull(gate.openAiCompleted(prompt, true, "suppressed", "yes"))
        assertTrue(gate.openAiStart(prompt, 7100L, true, "dropped", 2600L))
        gate.disconnect()
        assertNull(gate.openAiCompleted(prompt, true, "dropped", "yes"))
    }

    @Test fun anAmbiguousFinalCannotBeReplacedByAPositiveFragment() {
        show()
        assertTrue(gate.openAiStart(prompt, 5800L, true, "reply", 1400L))
        assertNull(gate.openAiCompleted(prompt, true, "reply", "yes but wait"))
        assertNull(gate.openAiCompleted(prompt, true, "reply", "yes"))
    }

    @Test fun geminiMayOnlyDeclineAfterAnEligibleStart() {
        show()
        assertFalse(gate.geminiDeclined(prompt, true, "no"))
        assertFalse(gate.geminiStart(prompt, 5100L, true))
        assertFalse(gate.geminiStart(prompt, 5700L, false))
        assertTrue(gate.geminiStart(prompt, 5800L, true))
        assertFalse(gate.geminiDeclined(prompt, true, "yes"))
        assertFalse(gate.geminiDeclined(prompt, true, "yes but wait"))
        assertFalse(gate.geminiDeclined(Any(), true, "no"))
        assertFalse(gate.geminiDeclined(prompt, false, "no"))
        assertTrue(gate.geminiDeclined(prompt, true, "yes no"))
        assertTrue(gate.geminiDeclined(prompt, true, "لا"))
        gate.mute()
        assertFalse(gate.geminiDeclined(prompt, true, "no"))
    }

    @Test fun pendingAudioClockExcludesCancelledInputAndText() {
        val queue = LivePendingMessages()
        queue.enqueue("cancelled", true, 4800)
        queue.mute()
        queue.enqueue("typed", false)
        queue.enqueue("first", true, 4800)
        queue.enqueue("next", true, 2400)
        val sizes = mutableListOf<Int>()
        queue.flushWithSizes(true) { _, bytes -> sizes += bytes }
        assertEquals(listOf(0, 4800, 2400), sizes)
    }
}
