package app.phonedive

/** One recognition request. Releasing the key ends capture even while final text is pending. */
internal class SpeechCapture(val pushToTalk: Boolean = false) {
    @Volatile var released = false
        private set
    val held get() = pushToTalk && !released

    /** The main thread must mark release before it interrupts a worker blocked in read(). */
    fun release(closeInput: () -> Unit) {
        if (!held) return
        released = true
        closeInput()
    }

    enum class Frame { AUDIO, NO_SPEECH, END_TURN, FAILED }

    /** A read spanning key-up may contain room audio. Preserve only the previously finished frames. */
    inline fun readFrame(size: Int, started: Boolean, read: () -> Int): Frame {
        val count = try {
            if (released) 0 else read()
        } catch (error: IllegalStateException) {
            if (!released) throw error
            0 // The recorder was stopped while reading.
        }
        return when {
            released -> if (started) Frame.END_TURN else Frame.NO_SPEECH
            count < size -> Frame.FAILED
            else -> Frame.AUDIO
        }
    }

    fun stopOnEmpty(continuous: Boolean, noSpeechMs: Long, waitedMs: Long) =
        pushToTalk || (!continuous && noSpeechMs > 0 && waitedMs > noSpeechMs)
}
