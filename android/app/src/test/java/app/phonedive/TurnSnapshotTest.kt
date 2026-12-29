package app.phonedive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnSnapshotTest {
    private fun observation() = Observation(
        "example.app", "Example", emptyList(), 1080, 2400, false, 7, 22,
        sensitiveSystemDialog = true, takenAt = 123L, screenRevision = 5, contentSerial = 18,
    )

    @Test fun promptKeepsTheOriginalTurnWhenTheUserSteersWhileItIsBeingFormatted() {
        val task = Task("test", "Read the label").apply {
            approved = true
            added += "Use the top row"
            notes += "A saved note"
            extraContext = "Context"
            stuck = 2
            repeat(26) { log += "step $it" }
        }
        val screen = observation()
        val before = Prompt.turn(task, screen, 2, "App note", "Previous reply")
        val snap = task.promptSnapshot()
        task.text = "Cancel"
        task.notes.clear()
        task.log.clear()
        task.added += "Wait"
        task.extraContext = null
        task.stuck = 0
        assertEquals(before, Prompt.turn(snap, screen, 2, "App note", "Previous reply"))
        assertFalse(snap.approved)
        assertEquals(20, snap.log.size)
    }

    @Test fun cacheAndParallelReadsCannotShareScreenshotConsentOrAnnotationState() {
        val cached = observation()
        val first = cached.forTurn()
        first.image = "first attachment"
        first.somAnnotated = true
        val second = first.forTurn()
        assertNull(cached.image)
        assertNull(second.image)
        assertFalse(second.somAnnotated)
        assertEquals(cached.windowId, second.windowId)
        assertEquals(cached.contentSerial, second.contentSerial)
        assertEquals(cached.windowSerial, second.windowSerial)
        assertEquals(cached.screenRevision, second.screenRevision)
        assertEquals(cached.sensitiveSystemDialog, second.sensitiveSystemDialog)
        assertEquals(cached.takenAt, second.takenAt)
    }

    @Test fun pixelOnlyUpdatesOrDifferentEncodesInvalidateTheScreenshot() {
        val key = CaptureKey(5, 7, 18, true, 960, 78)
        assertTrue(key.current(7, 18))
        assertFalse(key.current(8, 18))
        assertFalse(key.current(7, 19))
        assertNotEquals(key, key.copy(contentSerial = 19))
        assertNotEquals(key, key.copy(annotated = false))
        assertNotEquals(key, key.copy(maxDim = 768))
        assertNotEquals(key, key.copy(quality = 75))
    }

    @Test fun cancellingTheWaiterAlsoStopsSpeechPrefetchBeforeCapture() = runBlocking {
        val read = async(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) { read.awaitOwned() }
        waiter.cancelAndJoin()
        assertTrue(read.isCancelled)
        assertEquals("ready", CompletableDeferred("ready").awaitOwned())
    }
}
