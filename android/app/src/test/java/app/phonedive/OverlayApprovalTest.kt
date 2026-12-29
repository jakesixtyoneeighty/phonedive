package app.phonedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayApprovalTest {
    @Test
    fun staleClicksAndTimeoutsCannotAffectAnIdenticalReplacement() {
        data class Request(val text: String)
        val first = Request("Delete draft?")
        val next = first.copy()
        val approval = OverlayApproval()
        val answers = mutableListOf<Boolean>()
        approval.show(first) { error("Old approval fired") }
        approval.show(next) { answers += it }
        assertFalse(approval.dismiss(first))
        approval.answer(first, true)
        approval.answer(next, false)
        approval.answer(next, true)
        assertEquals(listOf(false), answers)
    }

    @Test
    fun timeoutOrSessionStopNeverApproves() {
        val approval = OverlayApproval()
        val owner = Any()
        for (timeout in listOf(true, false)) {
            approval.show(owner) { error("Silence cannot answer a prompt") }
            assertTrue(approval.dismiss(if (timeout) owner else null))
            approval.answer(owner, true)
            assertFalse(approval.dismiss(owner))
        }
    }

    @Test
    fun decisionIsConsumedBeforeCallingBack() {
        val approval = OverlayApproval()
        val owner = Any()
        val answers = mutableListOf<Boolean>()
        approval.show(owner) {
            answers += it
            approval.answer(owner, false)
        }
        approval.answer(owner, true)
        assertEquals(listOf(true), answers)
    }
}
