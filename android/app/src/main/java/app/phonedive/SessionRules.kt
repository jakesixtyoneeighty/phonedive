package app.phonedive

/** A preferred microphone mode is separate from how the current session was opened. */
internal object SessionRules {
    fun voiceEnabled(mode: String) = mode == "smart" || mode == "live" || mode == "wake"

    // Android requires a valid type at promotion. Text and accessibility alone are not media grants.
    fun mayStartMediaService(microphoneGranted: Boolean, projection: Boolean) = microphoneGranted || projection

    fun ownsMediaStart(active: Boolean, sessionId: Long, requestedId: Long) =
        active && requestedId > 0 && requestedId == sessionId

    fun autoListen(mode: String, handsFree: Boolean) = handsFree && mode == "live"

    // Live providers own their work and approval state independently of the planner.
    fun volumeCanStop(mode: String, busy: Boolean, waiting: Boolean, liveSession: Boolean) =
        mode == "wake" || busy || waiting || liveSession

    fun voiceReply(mode: String, handsFree: Boolean, spoken: Boolean, liveMic: Boolean?) =
        voiceEnabled(mode) && (liveMic ?: (spoken || autoListen(mode, handsFree)))

    fun mayAnswer(confirmation: Boolean, nearField: Boolean, playing: Boolean, text: String, verified: Boolean): Boolean =
        !confirmation || Words.strictSpokenConfirm(text) == false || (verified && nearField && !playing)

    fun allowResume(mode: String, handsFree: Boolean, micOn: Boolean, wakeArmed: Boolean) =
        handsFree && when (mode) {
            "smart" -> true // Reconnects with the microphone off.
            "live" -> micOn
            "wake" -> wakeArmed
            else -> false
        }

    fun mustEnd(owner: String?, selected: String, busy: Boolean, waiting: Boolean) =
        owner != selected || busy || waiting
}
