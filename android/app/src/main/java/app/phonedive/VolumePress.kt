package app.phonedive

/** Track one physical press even on devices that never deliver repeated ACTION_DOWN events. */
internal class VolumePress {
    private var downAt: Long? = null
    private var lastTap: Long? = null
    var talking = false
        private set

    /** A second short tap is reserved for emergency cancellation during a task or wake session. */
    fun press(at: Long, canStop: Boolean): Boolean {
        val previous = lastTap
        downAt = at
        talking = false
        if (canStop && previous != null && at - previous in 1L until 380L) {
            reset()
            return true
        }
        lastTap = at
        return false
    }

    fun hold(at: Long): Boolean {
        if (downAt != at || talking) return false
        talking = true
        lastTap = null
        return true
    }

    fun release(): Boolean {
        downAt = null
        return talking.also { talking = false }
    }

    fun reset() {
        release()
        lastTap = null
    }

    companion object {
        const val HOLD_MS = 220L
    }
}
