package app.phonedive

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalTargetTest {
    private val call = Cmd("call", text = "5550100", raw = "call 5550100")
    private fun observation(
        pkg: String = "example.phone",
        window: Int = 20,
        revision: Int = 2,
        keyboard: Boolean = false,
        sensitive: Boolean = false,
        width: Int = 1080,
    ) = Observation(pkg, "Phone", emptyList(), width, 2400, keyboard, revision, window,
        sensitiveSystemDialog = sensitive, takenAt = 10L)

    @Test fun approvalCannotFollowAnotherWindowOrAnUnresolvedReference() {
        val before = observation()
        assertTrue(before.matchesApproval(call, observation()))
        assertFalse(before.matchesApproval(call, observation(pkg = "example.other")))
        assertFalse(before.matchesApproval(call, observation(window = 21)))
        assertFalse(before.matchesApproval(call, observation(revision = 3)))
        assertFalse(before.matchesApproval(call, observation(keyboard = true)))
        assertFalse(before.matchesApproval(call, observation(sensitive = true)))
        assertFalse(before.matchesApproval(call, observation(width = 2400)))
        assertFalse(before.matchesApproval(Cmd("tap", ref = 1, raw = "tap #1"), observation()))
        assertFalse(observation(window = -1).matchesApproval(call, observation(window = -1)))
    }

    @Test fun skydiveShowsAnExplicitActionEvenWhenAProviderSummaryOmitsIt() {
        val body = JSONObject().put("title", "Ready?").put("prompt", "Review the details")
            .put("action", "Send message").put("target", "Messages").put("recipient", "أحمد")
        val approval = requireNotNull(SkydiveApproval.from(body))
        assertEquals("Send message\nReady? Review the details", approval.question)
        assertEquals("Messages · أحمد", approval.target)
        assertNull(SkydiveApproval.from(body.put("recipient", "X".repeat(4097))))
    }
}
