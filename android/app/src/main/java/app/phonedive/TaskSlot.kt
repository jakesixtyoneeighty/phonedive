package app.phonedive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A speech prefetch starts before the planner task. Stop must also cancel an in-flight read. */
internal suspend fun <T> Deferred<T>.awaitOwned(): T = try {
    await()
} finally {
    cancel()
}

/** Main-thread owner of one request. A cancelled task may finish AFTER its replacement. */
internal class TaskSlot(private val scope: CoroutineScope) {
    private var owner: Job? = null
    private var running = false

    val busy get() = running && owner?.isActive == true

    fun launch(block: suspend CoroutineScope.() -> Unit) {
        val previous = owner
        // Main.immediate can run (or replace) the task synchronously, even before launch returns.
        val next = scope.launch(start = CoroutineStart.LAZY, block = block)
        owner = next
        running = true
        previous?.cancel()
        next.start()
    }

    fun owns(job: Job) = owner === job

    fun finish(job: Job): Boolean {
        if (!owns(job)) return false
        running = false
        return true
    }

    fun cancel(reason: String) {
        val previous = owner
        owner = null
        running = false
        previous?.cancel(CancellationException(reason))
    }
}
