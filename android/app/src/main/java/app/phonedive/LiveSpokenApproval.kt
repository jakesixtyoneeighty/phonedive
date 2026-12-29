package app.phonedive

/**
 * One opt-in speech reply per prompt. Button responses are owned separately by the overlay.
 * Events arrive on the socket thread while the main thread may cancel, mute or replace a prompt.
 */
internal class LiveSpokenApproval {
    private var owner: Any? = null
    private var readyAt = 0L
    private var geminiStarted = false
    private var itemId: String? = null
    private var sentBytes = 0L
    private var afterAudioMs = 0L

    @Synchronized
    fun prepare(prompt: Any, microphoneOn: Boolean) {
        owner = prompt.takeIf { microphoneOn }
        readyAt = Long.MAX_VALUE
        interrupt()
    }

    /** Called after the overlay has attempted to attach. A mute before then is final. */
    @Synchronized
    fun presented(prompt: Any, now: Long): Boolean {
        if (owner !== prompt) return false
        readyAt = now + 500L
        interrupt()
        return true
    }

    @Synchronized
    fun dismiss(prompt: Any) {
        if (owner === prompt) mute()
    }

    @Synchronized
    fun mute() {
        owner = null
        interrupt()
    }

    @Synchronized
    fun disconnect() {
        sentBytes = 0L
        mute()
    }

    /** Count PCM that reached this socket, including any audio buffered during setup. */
    @Synchronized
    fun sentPcm(bytes: Int) {
        sentBytes += bytes
    }

    @Synchronized
    fun interrupt() {
        itemId = null
        geminiStarted = false
        // 24 kHz mono PCM16, rounded up. Exclude the 100 ms read that may already be in flight.
        afterAudioMs = (sentBytes + 47L) / 48L + 100L
    }

    /** A delayed speech_started must not retroactively authorize audio from before the prompt. */
    @Synchronized
    fun openAiStart(prompt: Any, now: Long, allowed: Boolean, id: String?, startMs: Long): Boolean {
        if (owner !== prompt) return false
        itemId = null
        if (!allowed || now < readyAt || id.isNullOrBlank() ||
            startMs <= afterAudioMs || startMs >= sentBytes / 48L) return false
        afterAudioMs = startMs
        itemId = id
        return true
    }

    /** Only a matching completed item is final. Never reuse an ambiguous or suppressed answer. */
    @Synchronized
    fun openAiCompleted(prompt: Any, allowed: Boolean, id: String?, transcript: String): Boolean? {
        if (owner !== prompt || itemId == null || itemId != id) return null
        itemId = null
        return if (allowed) Words.strictSpokenConfirm(transcript) else null
    }

    @Synchronized
    fun geminiStart(prompt: Any, now: Long, allowed: Boolean): Boolean {
        if (owner !== prompt) return false
        geminiStarted = allowed && now >= readyAt
        return geminiStarted
    }

    /** Gemini's unordered inputTranscription fragments have no final flag or utterance ID.
     * A clear negative may stop the action. Only a button can approve it. */
    @Synchronized
    fun geminiDeclined(prompt: Any, allowed: Boolean, text: String): Boolean =
        owner === prompt && allowed && geminiStarted && Words.strictSpokenConfirm(text) == false
}
