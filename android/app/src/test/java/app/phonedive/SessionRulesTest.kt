package app.phonedive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRulesTest {
    @Test fun delayedServiceStartCannotReviveStoppedOrReplacedSessions() {
        assertTrue(SessionRules.ownsMediaStart(active = true, sessionId = 7L, requestedId = 7L))
        assertFalse(SessionRules.ownsMediaStart(active = false, sessionId = 7L, requestedId = 7L))
        assertFalse(SessionRules.ownsMediaStart(active = true, sessionId = 8L, requestedId = 7L))
        assertFalse(SessionRules.ownsMediaStart(active = true, sessionId = 8L, requestedId = -1L))
    }

    @Test fun textWithoutMediaGrantsNeverRequestsForegroundPromotion() {
        assertFalse(SessionRules.mayStartMediaService(microphoneGranted = false, projection = false))
        assertTrue(SessionRules.mayStartMediaService(microphoneGranted = true, projection = false))
        assertTrue(SessionRules.mayStartMediaService(microphoneGranted = false, projection = true))
        assertTrue(SessionRules.mayStartMediaService(microphoneGranted = true, projection = true))
    }

    @Test fun typingDoesNotEnableAmbientOrFollowUpCapture() {
        for (mode in listOf("smart", "live", "type", "wake")) {
            assertFalse(SessionRules.autoListen(mode, handsFree = false))
            assertFalse(SessionRules.voiceReply(mode, handsFree = false, spoken = false, liveMic = null))
            assertFalse(SessionRules.voiceReply(mode, handsFree = true, spoken = true, liveMic = false))
        }
        assertTrue(SessionRules.autoListen("live", handsFree = true))
        assertTrue(SessionRules.voiceReply("wake", handsFree = true, spoken = true, liveMic = null))
        assertTrue(SessionRules.voiceReply("smart", handsFree = true, spoken = false, liveMic = true))
    }

    @Test fun volumeAndOneShotCaptureRespectTypeOnly() {
        for (mode in listOf("type", "unknown")) {
            assertFalse(SessionRules.voiceEnabled(mode))
            assertFalse(SessionRules.voiceReply(mode, handsFree = true, spoken = true, liveMic = true))
        }
        for (mode in listOf("live", "wake", "smart")) assertTrue(SessionRules.voiceEnabled(mode))
    }

    @Test fun volumeStopIncludesLiveToolsAndApprovalsEvenWhenThePlannerIsIdle() {
        for (mode in listOf("smart", "live", "type")) {
            assertTrue(SessionRules.volumeCanStop(mode, false, false, liveSession = true))
            assertFalse(SessionRules.volumeCanStop(mode, false, false, liveSession = false))
            assertTrue(SessionRules.volumeCanStop(mode, true, false, liveSession = false))
            assertTrue(SessionRules.volumeCanStop(mode, false, true, liveSession = false))
        }
        assertTrue(SessionRules.volumeCanStop("wake", false, false, liveSession = false))
    }

    @Test fun settingsRecoveryCannotTurnAMutedOrTypedSessionIntoAmbientCapture() {
        for (mode in listOf("smart", "live", "type", "wake")) {
            assertFalse(SessionRules.allowResume(mode, handsFree = false, micOn = true, wakeArmed = true))
        }
        assertFalse(SessionRules.allowResume("live", true, false, false))
        assertFalse(SessionRules.allowResume("wake", true, true, false))
        assertTrue(SessionRules.allowResume("wake", true, false, true))
        assertTrue(SessionRules.allowResume("live", true, true, false))
        assertTrue(SessionRules.allowResume("smart", true, false, false))
    }

    @Test fun nearbyAndPlaybackGuardsNeverBlockDeclines() {
        assertFalse(SessionRules.mayAnswer(true, true, false, "yes", verified = false))
        assertTrue(SessionRules.mayAnswer(true, true, false, "no", verified = false))
        assertFalse(SessionRules.mayAnswer(true, false, false, "yes", verified = true))
        assertFalse(SessionRules.mayAnswer(true, true, true, "yes", verified = true))
        assertTrue(SessionRules.mayAnswer(true, true, false, "yes", verified = true))
        assertTrue(SessionRules.mayAnswer(true, false, true, "لا", verified = true))
        assertTrue(SessionRules.mayAnswer(false, false, false, "Paris", verified = true))
    }

    @Test fun approvalsRequireTheWholeReply() {
        for (text in listOf("YES, please!", "yes send it", "Go ahead", "اه احذفها", "نعم، أرسلها")) {
            assertEquals(text, true, Words.strictSpokenConfirm(text))
        }
        for (text in listOf("yes, don't", "no", "yes, don’t send it", "yes, not now", "نعم، لا")) {
            assertEquals(text, false, Words.strictSpokenConfirm(text))
        }
        for (text in listOf("yes but wait", "send another message", "delete what", "اه بس لحظة")) {
            assertNull(text, Words.strictSpokenConfirm(text))
        }
    }

    @Test fun settingsNeverCarrySessionsAcrossProviderOrApprovalBoundaries() {
        assertTrue(SessionRules.mustEnd("claude", "deepseek", false, false))
        assertTrue(SessionRules.mustEnd("claude", "claude", true, false))
        assertTrue(SessionRules.mustEnd("claude", "claude", false, true))
        assertFalse(SessionRules.mustEnd("claude", "claude", false, false))
    }

    @Test fun stoppedOrReplacedJobsCannotFinishNewerRequests() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val tasks = TaskSlot(scope)
            lateinit var first: Job
            lateinit var second: Job
            var cancelledOwner = true
            tasks.launch {
                first = coroutineContext.job
                try {
                    awaitCancellation()
                } finally {
                    cancelledOwner = tasks.finish(first)
                }
            }
            tasks.launch {
                second = coroutineContext.job
                awaitCancellation()
            }
            assertFalse(cancelledOwner)
            assertFalse(tasks.finish(first))
            assertTrue(tasks.busy)
            tasks.cancel("stop")
            assertFalse(tasks.finish(second))
            assertFalse(tasks.busy)
            // An instant macro can synchronously hand off to another planner on the main dispatcher.
            tasks.launch {
                first = coroutineContext.job
                tasks.launch {
                    second = coroutineContext.job
                    awaitCancellation()
                }
            }
            assertTrue(tasks.owns(second))
            assertFalse(tasks.finish(first))
            assertTrue(tasks.busy)
            assertTrue(tasks.finish(second))
            assertFalse(tasks.busy)
        } finally {
            scope.cancel()
        }
    }
}
