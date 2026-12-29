package app.phonedive

import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Core Accessibility Service owning the session:
 * - Android 13+ onCreateInputMethod() for reliable AccessibilityInputConnection typing
 * - Hardware Volume-Down Walkie-Talkie PTT & double-press Emergency Stop (onKeyEvent)
 * - Instant touch takeover (TYPE_TOUCH_INTERACTION_START)
 * - Teach-by-Showing live Accessibility recorder
 * - Auto-resume after vivo pauses Accessibility in Settings
 */
class AgentService : AccessibilityService(), Voice.Listener {
    lateinit var prefs: Prefs
    lateinit var memory: Memory
    lateinit var screen: Screen
    lateinit var executor: Executor
    lateinit var overlay: Overlay
    lateinit var voice: Voice
    lateinit var wake: WakeWord
    var wakeProblem: Int? = null
        private set
    val voiceProblem: Int? get() = voice.problem
    lateinit var agent: Agent
    lateinit var apps: Apps
    lateinit var projectionStream: MediaProjectionStream
    private val uncaught = CoroutineExceptionHandler { _, e -> L.w(TAG, "uncaught service coroutine error: ${e.message ?: e.javaClass.simpleName}") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + uncaught)

    @Volatile var lastEventAt = 0L
    @Volatile var windowSerial = 0
    @Volatile var contentSerial = 0
    @Volatile var ownTouchUntil = 0L
    @Volatile var micHealthy = true
    @Volatile var voiceSessionActive = false
    @Volatile var editorBinding: EditorBinding? = null
    @Volatile var pendingProjectionIntent: Intent? = null
    private var treeRefreshJob: kotlinx.coroutines.Job? = null
    private var screenOffRegistered = false
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (sessionOn) endSession("screen locked")
        }
    }
    internal var sessionId = 0L
        private set
    internal var retryDraft: String? = null
        private set
    var sessionOn = false
        private set
    private var sessionProvider: String? = null
    private var sessionMode: String? = null
    var allowHandsFree = false
        private set
    internal val microphoneGranted: Boolean
        get() = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    fun requestVoice() {
        if (sessionOn && microphoneGranted && SessionRules.voiceEnabled(prefs.micMode)) allowHandsFree = true
    }

    fun muteContinuous() {
        if (prefs.micMode == "live") allowHandsFree = false
    }

    /** Android's own message when it hides an app from a screen share, in the language of the phone. */
    private val hiddenFromShareText: String?
        get() = runCatching {
            val res = android.content.res.Resources.getSystem()
            res.getString(res.getIdentifier("screen_not_shared_sensitive_content", "string", "android"))
        }.getOrNull()

    /** The app below PhoneDive's own card and pill. */
    fun frontApp(): String? {
        val root = rootInActiveWindow?.packageName?.toString()
        if (root != null && root != packageName) return root
        return runCatching { windows }.getOrDefault(emptyList())
            .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .maxByOrNull { it.layer }?.root?.packageName?.toString() ?: root
    }

    fun isDeviceInteractiveAndUnlocked(): Boolean {
        val km = getSystemService(android.app.KeyguardManager::class.java)
        val pm = getSystemService(android.os.PowerManager::class.java)
        return km?.isKeyguardLocked != true && pm?.isInteractive != false
    }

    fun checkExecutionHealth(voiceRequired: Boolean = voiceSessionActive): ExecutionHealthVerdict {
        if (!isDeviceInteractiveAndUnlocked()) {
            return ExecutionHealthVerdict.Paused("screen is locked or off")
        }
        return ExecutionHealthGate.check(
            screenReady = instance != null && (rootInActiveWindow != null || projectionStream.isActive),
            inputReady = instance != null && sessionOn,
            voiceRequired = voiceRequired,
            micHealthy = micHealthy,
        )
    }

    private fun scheduleBackgroundTreeRefresh() {
        if (!sessionOn || !::screen.isInitialized) return
        treeRefreshJob?.cancel()
        treeRefreshJob = scope.launch(Dispatchers.Default) {
            delay(90)
            screen.refreshCacheInBackground()
        }
    }

    // Volume-Down Walkie-Talkie PTT & Double-Tap Emergency Stop state.
    private val volume = VolumePress()
    private var volumeHold: Job? = null

    override fun onServiceConnected() {
        L.init(filesDir)
        prefs = Prefs(this)
        memory = Memory(this)
        screen = Screen(this)
        executor = Executor(this)
        overlay = Overlay(this)
        apps = Apps(this)
        projectionStream = MediaProjectionStream(this)
        voice = Voice(this, prefs, this)
        wake = WakeWord(
            this,
            playbackActive = {
                val live = agent.liveClient
                voice.playbackActive || live?.playbackActive == true || live?.awaitingApproval == true
            },
            onArmed = {
                if (canArmWake() && VoiceService.microphoneReady) {
                    wakeProblem = null
                    overlay.state(AgentState.WAKE)
                    onStateChanged?.invoke()
                } else wake.stop()
            },
            onProblem = ::reportWakeProblem,
            onWake = ::onWakeWordDetected,
        )
        agent = Agent(this)
        instance = this
        onStateChanged?.invoke()
        if (BuildConfig.DEBUG) {
            ContextCompat.registerReceiver(this, debug, IntentFilter(DEBUG_ACTION), "android.permission.DUMP", null, ContextCompat.RECEIVER_EXPORTED)
        }
        TileService.requestListeningState(this, ComponentName(this, StartTile::class.java))
        L.i(TAG, "Hey Mojo service connected")
        // The setup sent the user to the Accessibility settings. Bring PhoneDive back for the next step.
        // The switch works, so a later visit to the setup needs only the last step of the guide.
        prefs.restrictedStage = 2
        val sentAt = prefs.accessSetupAt
        if (sentAt != 0L) {
            prefs.accessSetupAt = 0L
            if (System.currentTimeMillis() - sentAt < 10 * 60_000L) {
                runCatching {
                    startActivity(Intent(this, MainActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    ))
                }.onFailure { L.i(TAG, "return to setup failed: ${it.message}") }
            }
        }
        if (prefs.takeResume() && isDeviceInteractiveAndUnlocked()) {
            L.i(TAG, "auto-resuming session after system Settings pause")
            startSession(listenNow = false)
        }
    }

    /** Enables Android 13+ direct AccessibilityInputConnection & tracks EditorBinding for tree-less editors (Joyride pattern). */
    @RequiresApi(33)
    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            lastEventAt = SystemClock.uptimeMillis()
            val win = runCatching { windows.firstOrNull { it.isFocused && it.isActive } }.getOrNull()
            val pkg = attribute.packageName
            editorBinding = if (win != null && !pkg.isNullOrBlank()) {
                val cues = listOfNotNull(attribute.hintText, attribute.label, attribute.fieldName)
                    .map { it.toString().trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                EditorBinding(win.id, pkg, attribute.inputType, cues)
            } else {
                null
            }
            // Moving between two inputs in the same window retires cached screen trees immediately.
            contentSerial++
            if (::screen.isInitialized) screen.invalidateCache()
            if (sessionOn) agent.onScreenMutated()
        }

        override fun onFinishInput() {
            super.onFinishInput()
            editorBinding = null
            contentSerial++
            if (sessionOn) agent.onScreenMutated()
        }
    }

    private fun resetVolume() {
        volumeHold?.cancel()
        volumeHold = null
        volume.reset()
    }

    /** Long-press Volume Down to talk. A second short tap cancels work. */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!sessionOn || event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return super.onKeyEvent(event)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (!prefs.volumePtt) return super.onKeyEvent(event)
                if (event.repeatCount != 0) return volume.talking
                volumeHold?.cancel()
                val key = event.downTime
                val canStop = SessionRules.volumeCanStop(prefs.micMode, agent.busy, agent.waiting, agent.liveClient != null)
                if (volume.press(key, canStop)) {
                    if (prefs.micMode == "wake") endSession("volume stop")
                    else agent.stopTask(spoken = false)
                    return true
                }
                if (microphoneGranted && SessionRules.voiceEnabled(prefs.micMode)) {
                    val session = sessionId
                    volumeHold = scope.launch {
                        delay(VolumePress.HOLD_MS)
                        if (sessionOn && sessionId == session && prefs.volumePtt &&
                            SessionRules.voiceEnabled(prefs.micMode) && isDeviceInteractiveAndUnlocked() && volume.hold(key)) {
                            L.d(TAG, "Volume push-to-talk started")
                            agent.pttDown()
                        }
                    }
                }
            }
            KeyEvent.ACTION_UP -> {
                volumeHold?.cancel()
                volumeHold = null
                if (volume.release()) {
                    L.d(TAG, "Volume push-to-talk released")
                    agent.pttUp()
                }
            }
        }
        // Preserve normal volume handling for the initial down/up pair.
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) return
        lastEventAt = SystemClock.uptimeMillis()
        when (event.eventType) {
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> agent.userTouched()
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                val hidden = hiddenFromShareText
                if (sessionOn && hidden != null && event.className == "android.widget.Toast" && event.text.any { it?.toString() == hidden }) {
                    agent.onHiddenFromShare()
                }
                return
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                windowSerial++
                contentSerial++
                if (::screen.isInitialized) screen.invalidateCache()
                if (sessionOn) {
                    agent.onWindowChanged()
                    scheduleBackgroundTreeRefresh()
                }
                if (memory.isRecording && pkg.isNotEmpty()) {
                    val label = runCatching {
                        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
                    }.getOrDefault(pkg)
                    memory.recordAppSwitch(pkg, label)
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                contentSerial++
                if (sessionOn) {
                    agent.onScreenMutated()
                    scheduleBackgroundTreeRefresh()
                }
            }
            // Android 13 and later report a new input through onStartInput.
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> if (Build.VERSION.SDK_INT < 33) {
                contentSerial++
                if (::screen.isInitialized) screen.invalidateCache()
                if (sessionOn) agent.onScreenMutated()
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (memory.isRecording) {
                    val src = event.source
                    val label = (src?.text ?: src?.contentDescription ?: event.text.firstOrNull())?.toString()?.trim().orEmpty()
                    val vid = src?.viewIdResourceName.orEmpty()
                    val r = Rect().also { src?.getBoundsInScreen(it) }
                    val (w, h) = screen.size()
                    val gx = if (!r.isEmpty && w > 0) (r.centerX() * 1000 / w) else -1
                    val gy = if (!r.isEmpty && h > 0) (r.centerY() * 1000 / h) else -1
                    memory.recordTap(pkg, label, vid, gx, gy)
                }
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (memory.isRecording) {
                    val src = event.source
                    if (src != null && !src.isPassword) {
                        val txt = event.text.firstOrNull()?.toString().orEmpty()
                        val label = (src.hintText ?: src.contentDescription)?.toString().orEmpty()
                        memory.recordText(pkg, label, src.viewIdResourceName.orEmpty(), txt)
                    }
                }
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        onStateChanged?.invoke()
        if (BuildConfig.DEBUG) runCatching { unregisterReceiver(debug) }
        if (::agent.isInitialized) {
            val resumable = sessionOn && sessionProvider == prefs.provider && sessionMode == prefs.micMode &&
                !agent.busy && !agent.waiting && agent.liveClient?.awaitingApproval != true &&
                SessionRules.allowResume(prefs.micMode, allowHandsFree, agent.liveClient?.micStreaming ?: voice.listening, wake.active)
            if (resumable && isDeviceInteractiveAndUnlocked()) {
                prefs.rememberResume(System.currentTimeMillis() + RESUME_WINDOW_MS)
                Toast.makeText(
                    applicationContext,
                    Strings.of(applicationContext, prefs).getString(R.string.toast_paused_in_settings),
                    Toast.LENGTH_SHORT
                ).show()
            } else prefs.clearResume()
            endSession("service destroyed"); agent.shutdown(); voice.release(); wake.release()
        }
        scope.cancel()
        super.onDestroy()
    }

    /**
     * A new session opened [fromText] stays muted until explicit voice activation.
     * In Smart mode the mic starts off unless [listenNow] is true (assistant or widget).
     * When [projectionIntent] is provided, upgrades the foreground service with `mediaProjection` so
     * Skydive gets 30 FPS hardware WebRTC video and all other providers get ~5 ms GPU screenshots.
     */
    fun startSession(listenNow: Boolean = false, projectionIntent: Intent? = null, fromText: Boolean = false) {
        if (sessionOn && sessionProvider != prefs.provider) {
            endSession("provider changed")
            return
        }
        val needsMicrophone = listenNow && SessionRules.voiceEnabled(prefs.micMode) && !microphoneGranted
        if (needsMicrophone || !prefs.hasActiveCredentials || (prefs.provider == "skydive" && projectionIntent == null &&
            pendingProjectionIntent == null && !prefs.screenshotConsent)) {
            if (sessionOn) endSession("sharing permission needed")
            val intent = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(intent)
            return
        }
        if (projectionIntent != null) {
            pendingProjectionIntent = projectionIntent
        }
        val withProjection = pendingProjectionIntent != null || projectionStream.isActive
        if (!sessionOn) {
            sessionId++
            sessionProvider = prefs.provider
            sessionMode = prefs.micMode
            allowHandsFree = !fromText && microphoneGranted && SessionRules.voiceEnabled(prefs.micMode)
            sessionOn = true
            lastFault = null
            retryDraft = null
            wakeProblem = null
            voice.clearProblem()
            onStateChanged?.invoke()
            if (!overlay.show()) {
                endSession("overlay unavailable")
                return
            }
            if (!screenOffRegistered) {
                runCatching {
                    ContextCompat.registerReceiver(this, screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
                    screenOffRegistered = true
                }
            }
            startVoiceService(withProjection)
            agent.warm()
            apps.preload()
            TileService.requestListeningState(this, ComponentName(this, StartTile::class.java))
            L.i(TAG, "session started (provider=${prefs.provider}, micMode=${prefs.micMode}, projection=$withProjection)")
        } else if (projectionIntent != null || (microphoneGranted && !VoiceService.microphoneReady)) {
            startVoiceService(withProjection)
        }
        if (listenNow) requestVoice()
        // For non-Skydive providers, start the shared 30 FPS MediaProjection ImageReader stream if granted.
        if (prefs.provider != "skydive" && pendingProjectionIntent != null && !projectionStream.isActive) {
            val grant = pendingProjectionIntent
            pendingProjectionIntent = null
            if (grant != null) {
                val (w, h) = screen.size()
                val dpi = resources.displayMetrics.densityDpi
                val id = sessionId
                scope.launch {
                    val ready = VoiceService.awaitProjectionReady()
                    if (!sessionOn || sessionId != id || projectionStream.isActive) return@launch
                    val started = ready && projectionStream.start(grant, w, h, dpi) {
                        scope.launch {
                            if (sessionId == id && sessionOn) endSession("screen sharing stopped")
                        }
                    }
                    if (!started) endSession("screen sharing failed")
                }
            }
        }
        if ((prefs.provider == "skydive" && prefs.skydiveSignedIn) ||
            (prefs.provider == "gemini_live" && !prefs.geminiKey.isNullOrBlank()) ||
            (prefs.provider == "openai_realtime" && !prefs.openaiKey.isNullOrBlank())) {
            if (agent.startLiveIfSelected()) {
                if (listenNow) {
                    wake.stop()
                    if (prefs.micMode == "type") overlay.showCommandBar()
                    else agent.liveClient?.setMicActive(true)
                } else if (prefs.micMode == "wake") armWakeIfEnabled()
                return
            }
        }
        when {
            SessionRules.autoListen(prefs.micMode, allowHandsFree) -> {
                wake.stop()
                voice.start(oneShot = false)
                if (voice.listening) overlay.state(AgentState.LISTENING)
            }
            !SessionRules.voiceEnabled(prefs.micMode) -> {
                wake.stop()
                voice.stop()
                overlay.state(AgentState.IDLE)
                if (listenNow) overlay.showCommandBar()
            }
            listenNow -> {
                wake.stop()
                voice.start(oneShot = true)
                if (voice.listening) overlay.state(AgentState.LISTENING)
            }
            prefs.micMode == "wake" -> {
                voice.stop()
                armWakeIfEnabled()
            }
            else -> {
                wake.stop()
                voice.stop()
                overlay.state(AgentState.IDLE)
            }
        }
    }

    /** Call after the provider, the Live model, or the microphone mode changes. It restarts the listening setup. */
    fun applySettings() {
        if (!sessionOn) return
        // A task, projection grant or outstanding approval belongs to exactly one provider.
        if (SessionRules.mustEnd(sessionProvider, prefs.provider, agent.busy,
                agent.waiting || agent.liveClient?.awaitingApproval == true)) {
            endSession("settings changed")
            return
        }
        if (prefs.micMode != sessionMode) {
            sessionMode = prefs.micMode
            allowHandsFree = microphoneGranted && SessionRules.voiceEnabled(prefs.micMode)
        }
        resetVolume()
        wakeProblem = null
        voice.clearProblem()
        clearFault()
        if (prefs.provider == "skydive" && projectionStream.isActive) {
            projectionStream.stop()
        }
        agent.stopLive()
        voice.stop()
        wake.stop()
        agent.warm()
        startSession(listenNow = false)
        L.i(TAG, "settings applied (provider=${prefs.provider}, micMode=${prefs.micMode}, live model=${prefs.geminiLiveModel})")
    }

    private fun startVoiceService(withProjection: Boolean) {
        // A typed request with neither grant runs under the existing accessibility session.
        if (!SessionRules.mayStartMediaService(microphoneGranted, withProjection)) return
        val intent = Intent(this, VoiceService::class.java)
            .putExtra(VoiceService.EXTRA_WITH_PROJECTION, withProjection)
            .putExtra(VoiceService.EXTRA_SESSION, sessionId)
        try {
            // Stop can win before onStartCommand. A foreground-start promise would crash the app
            // if cancelled during that gap. The bound controls request a normal start and the
            // service promotes immediately for a still-active session, subject to Android's limits.
            startService(intent)
        } catch (e: RuntimeException) {
            L.w(TAG, "foreground service failed: ${e.javaClass.simpleName}")
            onMicrophoneUnavailable()
        }
    }

    private fun wakeIdle() = sessionOn && allowHandsFree && prefs.micMode == "wake" && !agent.busy && !agent.waiting &&
        !memory.isRecording && !voice.listening && agent.liveClient?.micStreaming != true &&
        agent.liveClient?.awaitingApproval != true

    private fun wakeBlocked() = wakeProblem != null || voiceProblem != null || lastFault != null
    private fun canArmWake() = wakeIdle() && !wakeBlocked() && isDeviceInteractiveAndUnlocked()

    /** The home view and foreground notification can draw before the queued overlay state arrives. */
    internal fun displayState(): AgentState {
        val state = overlay.state
        if (!sessionOn || state != AgentState.IDLE) return state
        return when {
            wake.active -> AgentState.WAKE
            voice.listening || agent.liveClient?.micStreaming == true -> AgentState.LISTENING
            canArmWake() -> AgentState.ARMING
            else -> state
        }
    }

    /** The foreground service calls again once Android confirms the microphone service type. */
    fun armWakeIfEnabled() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            scope.launch { armWakeIfEnabled() }
            return
        }
        if (wakeBlocked()) {
            wake.stop()
            if (wakeIdle()) overlay.state(AgentState.IDLE)
            return
        }
        if (!canArmWake()) return
        if (!microphoneGranted) {
            onMicrophoneUnavailable()
            return
        }
        // Cold model verification and starting the microphone FGS can take several frames.
        // Keep Stop available without reporting that the mic is off or already listening.
        if (!wake.active) overlay.state(AgentState.ARMING)
        if (!VoiceService.microphoneReady) return
        wake.start()
    }

    fun onMicrophoneUnavailable() {
        if (!sessionOn || !allowHandsFree || prefs.micMode != "wake") return
        wake.stop()
        // Record the error before stop() calls back into armWakeIfEnabled().
        reportWakeProblem(R.string.wake_mic_unavailable)
        if (!VoiceService.microphoneReady) {
            if (voice.listening) voice.stop()
            agent.liveClient?.takeIf { it.micStreaming }?.setMicActive(false)
        }
    }

    private fun reportWakeProblem(reason: Int) {
        if (!sessionOn || !allowHandsFree || prefs.micMode != "wake") return
        if (wakeIdle()) overlay.state(AgentState.IDLE)
        if (wakeProblem == reason) return
        wakeProblem = reason
        overlay.agentText(Strings.of(this, prefs).getString(reason), 7000)
        onStateChanged?.invoke()
    }

    private fun onWakeWordDetected(input: WakeInput) {
        if (!canArmWake() || !VoiceService.microphoneReady) {
            input.close()
            return
        }
        try {
            val live = agent.liveClient
            if (live != null) live.startAfterWake(input)
            else voice.start(oneShot = true, wakeInput = input)
        } catch (e: RuntimeException) {
            input.close()
            L.w(TAG, "Hey Mojo handoff failed: ${e.javaClass.simpleName}")
            onMicrophoneUnavailable()
        }
    }

    fun startRecordingMacro(name: String) {
        if (!sessionOn) startSession(listenNow = false)
        wake.stop()
        memory.startRecording(name)
        voice.stop()
        overlay.state(AgentState.RECORDING)
        overlay.detail(name.take(16))
        overlay.agentText(
            Strings.of(this, prefs).getString(R.string.macro_recording_fmt, name),
            3500
        )
    }

    fun endSession(reason: String = "unknown", notice: String? = null) {
        if (reason != "service destroyed") prefs.clearResume()
        if (!sessionOn) return
        sessionOn = false
        retryDraft = null
        sessionProvider = null
        sessionMode = null
        allowHandsFree = false
        resetVolume()
        wakeProblem = null
        voice.clearProblem()
        wake.stop()
        onStateChanged?.invoke()
        if (screenOffRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenOffRegistered = false
        }
        editorBinding = null
        pendingProjectionIntent = null
        projectionStream.stop()
        memory.stopRecording(save = false)
        agent.stopLive()
        agent.stopTask(spoken = false)
        voice.stop()
        val showPill = reason == "screen locked" || reason.contains("timed out", ignoreCase = true)
        if (notice != null) {
            overlay.showEndPill(notice, 7_000L)
        } else if (showPill) {
            overlay.showEndPill(reason)
        } else {
            overlay.hide()
        }
        VoiceService.sessionEnded()
        stopService(Intent(this, VoiceService::class.java))
        TileService.requestListeningState(this, ComponentName(this, StartTile::class.java))
        L.i(TAG, "session ended ($reason)")
    }

    suspend fun awaitIdle(quietMs: Long = 220, maxMs: Long = 1500) {
        val start = SystemClock.uptimeMillis()
        delay(60)
        while (SystemClock.uptimeMillis() - start < maxMs) {
            // Count the quiet time from the action, not from an old event: an old event made this
            // return after 60 ms, before the new screen showed.
            if (SystemClock.uptimeMillis() - maxOf(lastEventAt, start) >= quietMs) return
            delay(35)
        }
    }

    // Voice.Listener
    override fun onSpeechStart() = agent.onSpeechStart()
    override fun onSpeech(text: String, final: Boolean, nearField: Boolean, verified: Boolean) =
        agent.onSpeech(text, final, nearField, verified)
    override fun onLevel(rms: Float) { overlay.level(rms) }
    override fun onSpeechEnd() { if (overlay.state == AgentState.HEARING) overlay.state(AgentState.FINISHING) }
    override fun onListening(on: Boolean, followUp: Boolean) {
        if (on || voiceProblem != null) onStateChanged?.invoke()
        if (!sessionOn || agent.busy || agent.waiting || memory.isRecording) return
        if (on) {
            overlay.state(if (followUp) AgentState.FOLLOW_UP else AgentState.LISTENING)
        } else if (allowHandsFree && prefs.micMode == "wake") {
            armWakeIfEnabled()
        } else {
            overlay.state(AgentState.IDLE)
        }
    }
    override fun onVoiceProblem(message: String) { overlay.voiceNotice(message) }

    private val debug = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val relisten = intent.hasExtra("provider") || intent.hasExtra("mic_mode") || intent.hasExtra("live_model") || intent.hasExtra("openai_realtime_model") || intent.hasExtra("language_mode") || intent.hasExtra("app_language")
            intent.getStringExtra("app_language")?.let { prefs.appLanguage = it }
            intent.getStringExtra("provider")?.let { prefs.provider = it }
            intent.getStringExtra("mic_mode")?.let { prefs.micMode = it }
            intent.getStringExtra("language_mode")?.let { prefs.languageMode = it }
            intent.getStringExtra("live_model")?.let { prefs.geminiLiveModel = it }
            intent.getStringExtra("openai_realtime_model")?.let { prefs.openaiRealtimeModel = it }
            intent.getStringExtra("chatgpt_effort")?.let { prefs.setChatGptEffort(prefs.chatGptModel, it) }
            intent.getStringExtra("while_busy")?.let { prefs.whileBusy = it }
            intent.getStringExtra("live_mic")?.let { prefs.liveMicSource = it }
            intent.getStringExtra("tts_mode")?.let { prefs.ttsMode = it }
            intent.getStringExtra("model")?.let {
                when (prefs.provider) {
                    "deepseek" -> prefs.deepseekModel = it
                    "chatgpt" -> prefs.chatGptModel = it
                    "gemini_flash" -> prefs.geminiFlashModel = it
                    "gemini_live" -> prefs.geminiLiveModel = it
                    "openai_realtime" -> prefs.openaiRealtimeModel = it
                    else -> prefs.claudeModel = it
                }
            }
            intent.getStringExtra("bridge")?.let { prefs.bridgeUrl = it }
            intent.getStringExtra("deepseek_key")?.let { prefs.deepseekKey = it; L.i(TAG, "DeepSeek key saved") }
            intent.getStringExtra("gemini_key")?.let { prefs.geminiKey = it; L.i(TAG, "Gemini key saved") }
            intent.getStringExtra("openai_key")?.let { prefs.openaiKey = it; L.i(TAG, "OpenAI key saved") }
            intent.getStringExtra("languages")?.let { prefs.languages = it }
            intent.getStringExtra("stt")?.let { prefs.sttEngine = it }
            intent.getStringExtra("stt_model")?.let { prefs.sttModel = it }
            intent.getStringExtra("pause_ms")?.toIntOrNull()?.let { prefs.pauseMs = it }
            intent.getStringExtra("effort")?.let { prefs.claudeEffort = it }
            intent.getStringExtra("screenshots")?.let { prefs.screenshots = it }
            if (intent.hasExtra("speak")) prefs.speakReplies = intent.getBooleanExtra("speak", false)
            if (intent.hasExtra("yolo_mode")) prefs.yoloMode = intent.getBooleanExtra("yolo_mode", false)
            if (relisten || intent.hasExtra("yolo_mode")) applySettings()
            when (intent.getStringExtra("session")) {
                "start" -> startSession(listenNow = false)
                "listen" -> startSession(listenNow = true)
                "end" -> endSession("debug", intent.getStringExtra("notice"))
            }
            // Runs one device command, such as: key "backspace". It needs no AI account.
            intent.getStringExtra("cmd")?.let { line ->
                scope.launch {
                    val cmd = Grammar.parse(line)
                    val result = cmd?.let { executor.run(it, screen.tree(forceFresh = true)) }
                    L.i(TAG, "cmd [$line] -> ${result?.let { "${it.ok}: ${it.note}" } ?: "not a command"}")
                }
            }
            // Takes two pictures in a row, because old Android versions limit how often that works.
            if (intent.getBooleanExtra("shots", false)) scope.launch {
                repeat(2) {
                    val t0 = SystemClock.uptimeMillis()
                    val image = screen.captureClean()
                    L.i(TAG, "shot ${it + 1}: ${image?.length ?: 0} chars in ${SystemClock.uptimeMillis() - t0} ms")
                }
            }
            if (intent.getBooleanExtra("dump", false)) scope.launch {
                val t0 = SystemClock.uptimeMillis()
                val obs = screen.tree()
                L.i(TAG, "tree in ${SystemClock.uptimeMillis() - t0} ms, app ${obs.app} (${obs.pkg})\n${obs.describe()}")
            }
            intent.getStringExtra("partial")?.let { agent.onSpeech(it, false, true) }
            intent.getStringExtra("say")?.let { agent.onSpeech(it, true, true) }
            intent.getStringExtra("task")?.let { if (!sessionOn) startSession(fromText = true); agent.handle(it) }
            if (intent.getBooleanExtra("stop", false)) {
                if (prefs.micMode == "wake") endSession("debug stop") else agent.stopTask(spoken = false)
            }
            // Speech-to-text test without a voice. "stt_pcm" logs the text only. "stt_pcm_run" also runs the request.
            intent.getStringExtra("stt_pcm")?.let { path -> wake.stop(); voice.testPcm(java.io.File(path), dry = true) }
            intent.getStringExtra("stt_pcm_next")?.let { path -> voice.testPcmNext(java.io.File(path)) }
            intent.getStringExtra("stt_pcm_run")?.let { path ->
                if (!sessionOn) startSession(listenNow = false)
                wake.stop()
                voice.testPcm(java.io.File(path), dry = false)
            }
            intent.getStringExtra("wake_pcm")?.let { path ->
                val replay = intent.getStringExtra("wake_replay_id")?.takeIf { it.matches(Regex("[0-9a-f]{12}")) }
                scope.launch(Dispatchers.IO) {
                    val suffix = replay?.let { " replay=$it" }.orEmpty()
                    L.i(TAG, "WakeWord PCM test: ${wake.testPcmFile(path)}$suffix")
                }
            }
        }
    }

    companion object {
        const val TAG = "PhoneDive"
        const val DEBUG_ACTION = "app.phonedive.DEBUG"
        const val RESUME_WINDOW_MS = 15 * 60_000L
        @Volatile var instance: AgentService? = null
        @Volatile var onStateChanged: (() -> Unit)? = null
        @Volatile var lastFault: SessionFault? = null

        fun recordFault(provider: String, message: String, draft: String? = null) {
            val fault = SessionFault.classify(provider, message)
            lastFault = fault
            instance?.let { service ->
                service.scope.launch {
                    if (!service.sessionOn || lastFault !== fault) return@launch
                    service.retryDraft = draft?.takeIf { fault.fix == SessionFault.Fix.RETRY }
                    service.overlay.providerFault(fault)
                    if (service.prefs.micMode == "wake") {
                        service.wake.stop()
                        if (service.wakeIdle()) service.overlay.state(AgentState.IDLE)
                    }
                }
            }
            onStateChanged?.invoke()
        }

        fun clearFault() {
            if (lastFault != null) {
                instance?.retryDraft = null
                lastFault = null
                instance?.overlay?.clearFault()
                onStateChanged?.invoke()
            }
        }
    }
}
