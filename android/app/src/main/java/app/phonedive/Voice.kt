package app.phonedive

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.File

/**
 * - SMART: Tap or hold Volume Down for one turn plus an optional follow-up window.
 * - WAKE: On-device detection hands the next samples to one command recognizer.
 * - LIVE: Continuous listening (with near-field RMS peak tracking so faint side chatter doesn't hijack tasks).
 * - TYPE: Mic stays off; pill opens inline text bar.
 *
 * Two speech-to-text engines:
 * - GEMINI ([GeminiTranscriber]): Arabic and English in one sentence. The app decides the end of speech
 *   ([Prefs.pauseMs] of silence). It needs a Gemini key and a network.
 * - ANDROID (`SpeechRecognizer`): the fallback when there is no key, no network, or the Gemini engine fails.
 */
class Voice(private val context: Context, private val prefs: Prefs, private val listener: Listener) :
    GeminiTranscriber.Callbacks {
    interface Listener {
        fun onSpeechStart()
        fun onSpeech(text: String, final: Boolean, nearField: Boolean, verified: Boolean = true)
        fun onLevel(rms: Float)
        fun onListening(on: Boolean, followUp: Boolean)
        fun onSpeechEnd() {}
        fun onVoiceProblem(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    val tts = TtsEngine(context, prefs)
    private var recognizer: SpeechRecognizer? = null
    private var onDevice = prefs.onDeviceSpeech
    @Volatile private var wanted = false
    @Volatile private var singleShot = false
    private var inFollowUp = false
    private var capture = SpeechCapture()
    private val pttHeld get() = capture.held
    private var peakRms = 0f
    private var pendingRestart: Runnable? = null
    private val stt = GeminiTranscriber(context, prefs, this)
    private var engine = ENGINE_NONE
    private var geminiBlockedUntil = 0L
    private var testPcm: File? = null
    private var testDry = false
    private var echoInput: NativeEchoInput? = null
    private var aecFailed = false
    private val attempts = RecognitionAttempts()
    private var chimeOnReady = false
    private var wakeCommand = false
    private var lastSpokenText = ""
    private var lastSpokenEndedAt = 0L

    val listening get() = wanted
    val isFollowUp get() = inFollowUp
    val playbackActive get() = tts.playbackActive
    var problem: Int? = null
        private set

    internal fun clearProblem() {
        problem = null
        attempts.reset()
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun cancelPendingRestart() {
        pendingRestart?.let { main.removeCallbacks(it) }
        pendingRestart = null
    }

    private val sleepTimer = Runnable {
        if (inFollowUp && !pttHeld) {
            L.i(TAG, "follow-up window expired -> mic sleeping")
            stop()
        }
    }

    // A service may never deliver a final callback after stopListening().
    private val pttTimeout = Runnable { if (capture.released) stop() }

    // A recognizer may accept EXTRA_AUDIO_SOURCE and never call back. Do not leave that pipe open.
    private val wakeTimeout = Runnable {
        if (wanted && singleShot && !pttHeld && engine == ENGINE_ANDROID) recognitionUnavailable()
    }

    /** Starts listening. In SMART/WAKE mode [oneShot]=true closes the mic automatically once the utterance completes. */
    fun start(
        oneShot: Boolean = prefs.micMode == "smart" || prefs.micMode == "wake",
        followUpMs: Long = 0L,
        wakeInput: WakeInput? = null,
    ) {
        onMain {
            if (wakeInput != null && (prefs.micMode != "wake" || playbackActive)) {
                wakeInput.close()
                listener.onListening(false, false)
                return@onMain
            }
            if (!SessionRules.voiceEnabled(prefs.micMode)) { stop(); return@onMain }
            // A follow-up or an earlier playback callback cannot take over a physical key hold.
            if (wanted && capture.pushToTalk) {
                wakeInput?.close()
                return@onMain
            }
            main.removeCallbacks(sleepTimer)
            main.removeCallbacks(wakeTimeout)
            cancelPendingRestart()
            clearProblem()
            chimeOnReady = false
            wakeCommand = wakeInput != null
            wanted = true
            singleShot = oneShot
            inFollowUp = followUpMs > 0L
            peakRms = 0f
            if (followUpMs > 0L) main.postDelayed(sleepTimer, followUpMs)
            begin(wakeInput)
        }
    }

    /** Push-to-talk pressed (Volume Down hold). */
    fun pttDown() {
        onMain {
            if (!SessionRules.voiceEnabled(prefs.micMode)) return@onMain
            // Retire a pending final before starting a new hold, including Android's old listener.
            main.removeCallbacks(pttTimeout)
            stt.stop()
            disposeRecognizer()
            capture = SpeechCapture(pushToTalk = true)
            wakeCommand = false
            chimeOnReady = false
            main.removeCallbacks(sleepTimer)
            main.removeCallbacks(wakeTimeout)
            cancelPendingRestart()
            tts.stop()
            clearProblem()
            wanted = true
            singleShot = true
            inFollowUp = false
            peakRms = 10f // Intentional PTT is always treated as near-field!
            begin()
        }
    }

    /** Push-to-talk released — signals end of utterance cleanly so final transcript arrives fast. */
    fun pttUp() {
        onMain {
            capture.release {
                val retryPending = pendingRestart != null
                cancelPendingRestart()
                main.postDelayed(pttTimeout, PTT_FINAL_MS)
                when {
                    retryPending || !wanted -> stop()
                    engine == ENGINE_GEMINI -> stt.endNow()
                    engine == ENGINE_ANDROID -> {
                        closeEchoInput()
                        val speech = recognizer
                        if (speech == null || runCatching { speech.stopListening() }.isFailure) stop()
                    }
                    else -> stop()
                }
            }
        }
    }

    fun stop() {
        // Clear flags synchronously so callers immediately see listening == false (no WakeWord re-arm race!).
        wanted = false
        singleShot = false
        onMain {
            main.removeCallbacks(sleepTimer)
            main.removeCallbacks(wakeTimeout)
            cancelPendingRestart()
            wanted = false
            singleShot = false
            inFollowUp = false
            main.removeCallbacks(pttTimeout)
            capture = SpeechCapture()
            wakeCommand = false
            chimeOnReady = false
            engine = ENGINE_NONE
            stt.stop()
            disposeRecognizer()
            listener.onListening(false, false)
        }
    }

    fun release() {
        wanted = false
        singleShot = false
        onMain {
            main.removeCallbacks(sleepTimer)
            main.removeCallbacks(wakeTimeout)
            cancelPendingRestart()
            main.removeCallbacks(pttTimeout)
            capture = SpeechCapture()
            wanted = false
            engine = ENGINE_NONE
            stt.release()
            disposeRecognizer()
            tts.release()
        }
    }

    private fun closeEchoInput() {
        runCatching { echoInput?.close() }
        echoInput = null
    }

    private fun disposeRecognizer() {
        val old = recognizer
        recognizer = null
        runCatching { old?.cancel() }
        runCatching { old?.destroy() }
        closeEchoInput()
    }

    private fun ensureEchoInput(wakeInput: WakeInput?): NativeEchoInput? {
        if (Build.VERSION.SDK_INT < 33 || aecFailed || (wakeInput == null && !prefs.nativeAecEnabled)) {
            wakeInput?.close()
            return null
        }
        if (wakeInput != null) closeEchoInput()
        echoInput?.let { return it }
        return runCatching {
            lateinit var source: NativeEchoInput
            val failed: (String) -> Unit = { reason ->
                L.w(TAG, "Speech pipe failed ($reason), falling back to standard microphone")
                onMain {
                    if (wanted && engine == ENGINE_ANDROID && echoInput === source) {
                        aecFailed = true
                        if (main.hasCallbacks(wakeTimeout)) chimeOnReady = true
                        closeEchoInput()
                        retryStartup()
                    }
                }
            }
            val level: (Float) -> Unit = { rms ->
                onMain {
                    if (wanted && engine == ENGINE_ANDROID && echoInput === source) listener.onLevel(rms)
                }
            }
            source = if (wakeInput == null) NativeEchoInput.open(failed, level)
            else NativeEchoInput.fromWake(wakeInput, failed, level)
            source
        }.onFailure {
            wakeInput?.close()
            L.i(TAG, "Standard microphone (speech pipe unavailable: ${it.javaClass.simpleName})")
        }.getOrNull().also { echoInput = it }
    }

    fun say(text: String, force: Boolean = false, then: (() -> Unit)? = null) {
        onMain {
            val wasListening = wanted
            lastSpokenText = text
            if (wasListening) { stt.stop(); disposeRecognizer() }
            tts.speak(text, force = force) {
                lastSpokenEndedAt = SystemClock.uptimeMillis()
                if (then != null) then.invoke()
                else if (wanted && !tts.speaking) begin()
            }
        }
    }

    /** Plays a short offline confirmation cue without closing Live's active microphone. */
    fun sayCue(text: String) {
        onMain {
            lastSpokenText = text
            lastSpokenEndedAt = SystemClock.uptimeMillis()
            tts.speakCue(text) {
                lastSpokenEndedAt = SystemClock.uptimeMillis()
            }
        }
    }

    fun quiet() { onMain { tts.stop() } }

    private fun create(): Boolean {
        val speech = when {
            onDevice && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context) ->
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            SpeechRecognizer.isRecognitionAvailable(context) -> SpeechRecognizer.createSpeechRecognizer(context)
            else -> return false
        }
        recognizer = speech
        speech.setRecognitionListener(recognitionFor(speech))
        return true
    }

    private fun intent(wakeInput: WakeInput? = null, attachAudio: Boolean = true) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        val mode = prefs.languageMode
        val iso = VoiceLanguages.iso639Code(mode)
        val primaryLang = if (mode == VoiceLanguages.AUTO_CODE) {
            prefs.language
        } else {
            prefs.languageList.firstOrNull { iso != null && it.startsWith(iso, ignoreCase = true) }
                ?: VoiceLanguages.bcp47Locale(mode, fallback = prefs.language)
        }
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, primaryLang)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        // Enable natural Arabic-English mixed speech detection in both Auto and Arabic modes
        // so code-switched commands ("افتح YouTube وابحث عن Lo-fi") preserve English app/tech terms cleanly (Action #2).
        if (mode == VoiceLanguages.AUTO_CODE || iso == "ar") {
            val langs = ArrayList<String>().apply {
                add(primaryLang)
                for (l in prefs.languageList) if (none { it.equals(l, ignoreCase = true) }) add(l)
                if (none { it.startsWith("en", ignoreCase = true) }) add("en-US")
            }
            putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", langs.drop(1).toTypedArray())
            if (Build.VERSION.SDK_INT >= 34 && langs.size > 1) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, langs)
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_QUICK_RESPONSE)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, langs)
            }
        }
        if (!attachAudio) return@apply
        ensureEchoInput(wakeInput)?.let { aec ->
            runCatching { aec.attach(this) }.onFailure {
                L.w(TAG, "Native AEC attach failed (${it.message}) -> standard microphone")
                aecFailed = true
                closeEchoInput()
            }
        }
        if (wakeInput != null && echoInput == null) chimeOnReady = true
    }

    private fun begin(wakeInput: WakeInput? = null) {
        if (!wanted || capture.released || tts.speaking) {
            wakeInput?.close()
            return
        }
        if (geminiUsable()) {
            engine = ENGINE_GEMINI
            disposeRecognizer()
            val pcm = testPcm
            testPcm = null
            // In a follow-up window the sleep timer closes the microphone, so the transcriber needs no limit.
            val noSpeechMs = if (singleShot && !pttHeld && !inFollowUp) NO_SPEECH_MS else 0L
            stt.start(continuous = !singleShot, hold = pttHeld, noSpeechMs = noSpeechMs,
                vocabulary = vocabulary(), testPcm = pcm, wakeInput = wakeInput)
        } else {
            engine = ENGINE_ANDROID
            stt.stop()
            if (wakeCommand) {
                // Gemini failure, language fallback or pipe rejection can require a new recorder.
                // Ask for a repeat and keep the same bounded one-shot lifetime across retries.
                if (wakeInput == null) chimeOnReady = true
                if (!main.hasCallbacks(wakeTimeout)) main.postDelayed(wakeTimeout, NO_SPEECH_MS)
            }
            try {
                if (recognizer == null && !create()) {
                    wakeInput?.close()
                    recognitionUnavailable()
                    return
                }
                recognizer!!.startListening(intent(wakeInput))
            } catch (_: SecurityException) {
                wakeInput?.close()
                recognitionDenied()
                return
            } catch (_: RuntimeException) {
                wakeInput?.close()
                if (wakeInput != null) chimeOnReady = true
                retryStartup()
                return
            }
        }
        listener.onListening(true, inFollowUp)
    }

    private fun recognitionDenied() {
        val granted = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        recognitionUnavailable(permissionHint(granted))
    }

    private fun recognitionUnavailable(reason: Int = R.string.voice_recognizer_unavailable) {
        // Publish before stop(): onListening(false) otherwise rearms the wake detector immediately.
        val message = Strings.of(context, prefs).getString(reason)
        problem = reason
        stop()
        listener.onVoiceProblem(message)
    }

    private fun retryStartup(reason: Int = R.string.voice_recognizer_unavailable) {
        if (attempts.retry()) restart(350, recreate = true)
        else recognitionUnavailable(reason)
    }

    private fun geminiUsable(): Boolean =
        prefs.sttEngine == "gemini" && !prefs.geminiKey.isNullOrBlank() &&
            SystemClock.elapsedRealtime() >= geminiBlockedUntil && online()

    private fun online(): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    /** App names and common product names help the transcriber write them in Latin letters. */
    private fun vocabulary(): List<String> =
        (BASE_VOCABULARY + ((context as? AgentService)?.apps?.labels().orEmpty())).distinct().take(300)

    /** The name of the engine that the next listen uses. For the settings screen. */
    val engineName get() = if (geminiUsable()) "gemini" else "android"

    /**
     * Test without a voice: read a 16 kHz mono PCM file as if it came from the microphone.
     * With [dry] the final text goes to the log only, and no task starts.
     */
    fun testPcm(file: File, dry: Boolean) {
        onMain {
            testPcm = file
            testDry = dry
            start(oneShot = true)
        }
    }

    /** Test: the next listen reads this file in place of the microphone. For a spoken answer to a question. */
    fun testPcmNext(file: File) { onMain { testPcm = file } }

    // ---- GeminiTranscriber.Callbacks (main thread) ----

    override fun sttSpeechStart() {
        if (engine != ENGINE_GEMINI || !wanted) return
        main.removeCallbacks(sleepTimer)
        inFollowUp = false
        listener.onSpeechStart()
    }

    override fun sttLevel(level: Float) {
        if (engine != ENGINE_GEMINI || !wanted) return
        if (level > peakRms) peakRms = level
        listener.onLevel(level)
    }

    override fun sttPartial(text: String) {
        if (engine != ENGINE_GEMINI || !wanted || testDry) return
        listener.onSpeech(text, false, pttHeld || singleShot || peakRms >= NEAR_FIELD_RMS)
    }

    override fun sttSpeechEnd() {
        if (engine == ENGINE_GEMINI && wanted) listener.onSpeechEnd()
    }

    override fun sttResumeListening() {
        if (engine == ENGINE_GEMINI && wanted) listener.onListening(true, inFollowUp)
    }

    override fun sttFinal(text: String, verified: Boolean) {
        if (engine != ENGINE_GEMINI || !wanted) return
        if (testDry) {
            testDry = false
            L.i(TAG, "stt test (dry): $text")
            stop()
            return
        }
        deliver(text, verified)
    }

    override fun sttNoSpeech() {
        if (engine != ENGINE_GEMINI || !wanted) return
        testDry = false
        stop()
    }

    override fun sttFailed(reason: String) {
        if (engine != ENGINE_GEMINI) return
        if (capture.released) {
            stop()
            return
        }
        L.w(TAG, "stt gemini failed ($reason) -> Android recognizer for ${GEMINI_BLOCK_MS / 1000} s")
        geminiBlockedUntil = SystemClock.elapsedRealtime() + GEMINI_BLOCK_MS
        testDry = false
        listener.onVoiceProblem(Strings.of(context, prefs).getString(R.string.voice_gemini_failed))
        if (wanted) begin()
    }

    private fun isSelfEcho(heard: String): Boolean {
        if (lastSpokenText.isBlank()) return false
        val sinceEnd = SystemClock.uptimeMillis() - lastSpokenEndedAt
        if (tts.speaking) return EchoFilter.isEcho(heard, lastSpokenText)
        if (sinceEnd in 0..2500L) return EchoFilter.isDelayedEcho(heard, lastSpokenText)
        return false
    }

    /** One final text from one of the two engines. */
    private fun deliver(t: String, verified: Boolean = true) {
        attempts.reset()
        if (t.isNotEmpty() && isSelfEcho(t)) {
            L.i(TAG, "ignored self-speech echo: $t")
            if (singleShot) stop()
            else if (wanted && engine == ENGINE_ANDROID) restart()
            return
        }
        val near = pttHeld || singleShot || peakRms >= NEAR_FIELD_RMS
        peakRms = 0f
        L.i(TAG, "final (near=$near, oneShot=$singleShot, stt=${if (engine == ENGINE_GEMINI) "gemini" else "android"}): $t")
        val wasOneShot = singleShot
        if (wasOneShot) {
            main.removeCallbacks(pttTimeout)
            capture = SpeechCapture()
            wakeCommand = false
            chimeOnReady = false
            main.removeCallbacks(wakeTimeout)
            wanted = false
            singleShot = false
            inFollowUp = false
            engine = ENGINE_NONE
            disposeRecognizer()
        }
        // Deliver speech FIRST so Agent starts a task before onListening(false) runs (prevents 200ms WakeWord bounce!).
        if (t.isNotEmpty()) listener.onSpeech(t, true, near, verified)
        if (wasOneShot) listener.onListening(false, false)
        // The Gemini engine continues by itself in continuous mode. The Android recognizer needs a restart.
        if (wanted && !singleShot && engine == ENGINE_ANDROID) restart()
    }

    private fun restart(delayMs: Long = 0, recreate: Boolean = false) {
        cancelPendingRestart()
        val r = Runnable {
            pendingRestart = null
            if (!wanted || tts.speaking || engine != ENGINE_ANDROID) return@Runnable
            if (recreate) disposeRecognizer()
            else runCatching { recognizer?.cancel() }
            begin()
        }
        pendingRestart = r
        main.postDelayed(r, delayMs)
    }

    private fun best(results: Bundle?): String =
        results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""

    private fun recognitionFor(owner: SpeechRecognizer) = object : RecognitionListener {
        // Some Android engines deliver callbacks from a cancelled recognizer after a new session starts.
        private val current get() = recognizer === owner && wanted && engine == ENGINE_ANDROID && !tts.speaking
        override fun onReadyForSpeech(params: Bundle?) {
            if (!current) return
            if (chimeOnReady) {
                chimeOnReady = false
                (context as? AgentService)?.wake?.chime()
                listener.onVoiceProblem(Strings.of(context, prefs).getString(R.string.wake_repeat))
            }
        }
        override fun onBeginningOfSpeech() {
            if (!current) return
            main.removeCallbacks(sleepTimer)
            if (main.hasCallbacks(wakeTimeout)) {
                main.removeCallbacks(wakeTimeout)
                main.postDelayed(wakeTimeout, 60_000L)
            }
            inFollowUp = false
            listener.onSpeechStart()
        }
        override fun onRmsChanged(rmsdB: Float) {
            if (!current) return
            if (rmsdB > peakRms) peakRms = rmsdB
            if (echoInput == null) listener.onLevel(rmsdB)
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { if (current) listener.onSpeechEnd() }
        override fun onPartialResults(partial: Bundle?) {
            if (!current) return
            val t = best(partial)
            if (t.isNotEmpty()) listener.onSpeech(t, false, pttHeld || singleShot || peakRms >= NEAR_FIELD_RMS)
        }
        override fun onResults(results: Bundle?) {
            if (!current) return
            deliver(best(results))
        }
        override fun onError(error: Int) {
            if (!current) return
            if (capture.released) {
                stop()
                return
            }
            L.d(TAG, "recognizer error $error (onDevice=$onDevice, oneShot=$singleShot)")
            // Android permits recognition services to ignore the pipe. Retry startup with their own mic.
            val aec = echoInput
            if (aec != null && !aec.streamStarted && (error == SpeechRecognizer.ERROR_AUDIO || error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)) {
                L.w(TAG, "Speech pipe failed at startup ($error), switching to standard microphone")
                if (main.hasCallbacks(wakeTimeout)) chimeOnReady = true
                aecFailed = true
                closeEchoInput()
                restart(150, recreate = true)
                return
            }
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    attempts.reset()
                    if (singleShot && !pttHeld) stop()
                    else if (wanted) restart()
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> recognitionDenied()
                SpeechRecognizer.ERROR_AUDIO -> retryStartup(R.string.voice_mic_unavailable)
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> {
                    if (onDevice) {
                        if (Build.VERSION.SDK_INT >= 33) runCatching { recognizer?.triggerModelDownload(intent(attachAudio = false)) }
                        onDevice = false
                        if (wanted) restart(100, recreate = true)
                    } else retryStartup()
                }
                else -> retryStartup()
            }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    companion object {
        const val TAG = "PhoneDive"
        // Android can deny the recognition service's own grant even when this app has mic access.
        internal fun permissionHint(appGranted: Boolean) =
            if (appGranted) R.string.voice_recognizer_unavailable else R.string.voice_mic_missing

        private const val NEAR_FIELD_RMS = 4.2f
        private const val ENGINE_NONE = 0
        private const val ENGINE_GEMINI = 1
        private const val ENGINE_ANDROID = 2
        /** One-shot listening stops when no speech starts in this time. */
        private const val NO_SPEECH_MS = 15_000L
        // Gemini waits up to four seconds for a final. Also bound Android engine shutdown.
        private const val PTT_FINAL_MS = 5_000L
        /** After a Gemini failure the Android recognizer does the work for this time. */
        private const val GEMINI_BLOCK_MS = 60_000L
        private val BASE_VOCABULARY = listOf(
            "Hey Mojo", "Mojo", "ChatGPT", "Gemini", "DeepSeek", "Claude", "WhatsApp", "YouTube", "Play Store", "Google Play",
            "Gmail", "Instagram", "TikTok", "Telegram", "Google Maps", "Chrome", "Spotify", "Netflix", "Snapchat",
            "Facebook", "LinkedIn", "Wi-Fi", "Bluetooth",
        )
    }
}
