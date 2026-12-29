package app.phonedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionFaultTest {
    @Test
    fun providerFailuresOnlySupplyLocalizedRecoveryMessages() {
        val fault = SessionFault.classify("Claude", "Failed to connect to /127.0.0.1:1")
        assertEquals(R.string.fault_pd64_title to R.string.fault_pd64_steps, fault.messageIds)
        val limit = SessionFault.classify("DeepSeek", "429 too many requests")
        assertEquals(R.string.fault_pd65_title to R.string.fault_pd65_steps, limit.messageIds)
    }

    @Test
    fun onlyUnchangedUnexecutedComposerInputCanReturnForReview() {
        val task = Task("test", "Soundcheck")
        assertEquals("Soundcheck", task.retryDraft("Soundcheck"))
        assertNull(task.retryDraft(null))
        assertNull(task.retryDraft("Older draft"))
        task.attempted.add(1 to "tap")
        assertNull(task.retryDraft("Soundcheck"))
        task.attempted.clear()
        task.log.add("opened Notes")
        assertNull(task.retryDraft("Soundcheck"))
        task.log.clear()
        task.approved = true
        assertNull(task.retryDraft("Soundcheck"))
    }

    @Test
    fun classifiesSessionErrorsIntoCodedActionableFaults() {
        val usage = SessionFault.classify(
            "ChatGPT",
            "The ChatGPT user has reached their Subscription Sharing usage limit.",
        )
        assertEquals("PD-65", usage.label)
        assertEquals(SessionFault.Fix.SWITCH_ASSISTANT, usage.fix)
        assertEquals("ChatGPT", usage.provider)

        val account = SessionFault.classify("Skydive", "HTTP 403 account declined")
        assertEquals("PD-60", account.label)
        assertEquals(SessionFault.Fix.SWITCH_ASSISTANT, account.fix)

        val share = SessionFault.classify("Skydive", "screen sharing failed")
        assertEquals("PD-61", share.label)
        assertEquals(SessionFault.Fix.RETRY, share.fix)

        val mic = SessionFault.classify("Gemini Live", "Microphone permission denied")
        assertEquals("PD-62", mic.label)
        assertEquals(SessionFault.Fix.TYPE_ONLY, mic.fix)

        val controls = SessionFault.classify("ChatGPT", "Accessibility controls lost")
        assertEquals("PD-63", controls.label)
        assertEquals(SessionFault.Fix.CHECK_CONTROLS, controls.fix)

        val net = SessionFault.classify("OpenRouter", "HTTP 503 upstream timeout")
        assertEquals("PD-64", net.label)
        assertEquals(SessionFault.Fix.RETRY, net.fix)
    }

    @Test
    fun openRouterPresetsAndStatsTrackMatchingAndTally() {
        assertEquals(OpenRouterPreset.FASTEST, OpenRouterPreset.matching(OpenRouterPreset.FASTEST.modelId))
        assertEquals(OpenRouterPreset.BALANCED, OpenRouterPreset.matching(OpenRouterPreset.BALANCED.modelId))
        assertEquals(OpenRouterPreset.CAREFUL, OpenRouterPreset.matching(OpenRouterPreset.CAREFUL.modelId))
        assertNull(OpenRouterPreset.matching("custom/my-model"))

        OpenRouterStats.reset()
        OpenRouterStats.recordStep(1200L)
        OpenRouterStats.recordStep(1800L)
        OpenRouterStats.addCost(0.0025)
        assertEquals(2, OpenRouterStats.requests)
        assertEquals(1.5, OpenRouterStats.avgStepSeconds!!, 0.01)
        assertEquals(0.0025, OpenRouterStats.totalUsd, 0.00001)
        OpenRouterStats.reset()
    }
}
