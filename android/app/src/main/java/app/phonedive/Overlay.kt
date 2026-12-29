package app.phonedive

import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

enum class AgentState(val labelRes: Int) {
    IDLE(R.string.overlay_mic_off),
    ARMING(R.string.mojo_arming),
    WAKE(R.string.overlay_armed),
    LISTENING(R.string.state_listening),
    FOLLOW_UP(R.string.state_follow_up),
    HEARING(R.string.state_listening),
    FINISHING(R.string.state_processing),
    THINKING(R.string.state_thinking),
    ACTING(R.string.state_acting),
    WAITING(R.string.mojo_wait_reply),
    RECORDING(R.string.state_recording),
    DONE(R.string.state_done),
}

/** Android can invalidate the accessibility window token while the service is disconnecting. */
internal inline fun overlayWindow(operation: String, block: () -> Unit): Boolean = try {
    block()
    true
} catch (error: RuntimeException) {
    L.w(AgentService.TAG, "Overlay $operation failed (${error.javaClass.simpleName})")
    false
}

/** Mirrors the tap dispatch in Agent.pillTapped for both the compact dock and the answer sheet. */
internal fun AgentService.micActionLabel() = when {
    memory.isRecording -> R.string.overlay_save
    overlay.state == AgentState.ARMING -> R.string.overlay_stop
    agent.busy || agent.waiting -> R.string.overlay_cancel_task
    prefs.micMode == "type" -> R.string.overlay_type_modes
    voice.listening || agent.liveClient?.micStreaming == true -> R.string.overlay_mute
    else -> R.string.overlay_talk
}

/** Session controls and annotations use AccessibilityService windows, without the draw-over-apps permission. */
class Overlay(private val svc: AgentService) {
    private val wm = svc.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val density = svc.resources.displayMetrics.density
    private fun dp(value: Int) = svc.dip(value)
    private val touchSize = dp(MojoSize.TARGET)
    private val ui get() = Strings.of(svc, svc.prefs)
    private val canvas = OverlayCanvas(svc)
    private val bubble = TextView(svc).apply {
        typeface = MojoType.body
        textSize = MojoType.BODY
        maxLines = 4
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(16), dp(12), dp(16), dp(12))
        gravity = Gravity.CENTER
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val layer = FrameLayout(svc).apply {
        addView(canvas)
        addView(bubble, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(82)
            marginStart = dp(18)
            marginEnd = dp(18)
        })
    }
    private var bubbleFault: SessionFault? = null
    private var bubbleVoiceProblem: Int? = null
    private val clearBubble = Runnable {
        bubbleFault = null
        bubbleVoiceProblem = null
        bubble.visibility = View.GONE
        bubble.text = null
    }
    private var dock: Dock? = null
    private var dockParams: LayoutParams? = null
    private var homeVisible = false
    private var captureDepth = 0
    private var endNotice: View? = null
    private val panels = OverlayPanels(svc) {
        updateVisibility()
        onDisplayChanged?.invoke()
    }

    var onDisplayChanged: (() -> Unit)? = null
    /** Distance from the display bottom to the top of the approval, including system insets. */
    val approvalHeightPx: Int get() = panels.approvalHeightPx
    var state = AgentState.IDLE
        private set
    var displayDetail: String? = null
        private set
    var displayLevel = 0f
        private set

    fun show(): Boolean {
        if (dock != null) return true
        dismissEndNotice()
        val full = LayoutParams(
            -1, -1, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
                LayoutParams.FLAG_KEEP_SCREEN_ON or LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
            title = ui.getString(R.string.overlay_control)
        }
        val controls = Dock()
        val params = LayoutParams(
            -2, -2, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(10)
            y = (svc.screen.size().second * 0.62f).toInt()
            title = ui.getString(R.string.overlay_title_fmt, ui.getString(R.string.overlay_control))
        }
        dock = controls
        dockParams = params
        layer.setOnApplyWindowInsetsListener { _, insets ->
            panels.onDisplayInsets(insets)
            insets
        }
        controls.refresh()
        updateVisibility()
        val attached = overlayWindow("attach") {
            wm.addView(layer, full)
            wm.addView(controls, params)
        }
        if (attached) return true
        hide()
        val labels = ui
        val error = labels.getString(R.string.overlay_unavailable, labels.getString(R.string.service_name))
        Toast.makeText(svc, error, Toast.LENGTH_LONG).show()
        return false
    }

    fun hide() {
        // This handler is private to the overlay. Drop queued UI changes from the ending session.
        main.removeCallbacksAndMessages(null)
        dock?.let {
            if (it.parent != null) overlayWindow("detach controls") { wm.removeView(it) }
            if (layer.parent != null) overlayWindow("detach annotations") { wm.removeView(layer) }
        }
        dock = null
        dockParams = null
        panels.dismiss()
        panels.onDisplayInsets(null)
        clearBubble.run()
        canvas.reset()
        state = AgentState.IDLE
        displayDetail = null
        displayLevel = 0f
        onDisplayChanged?.invoke()
    }

    /** The activity and expanded panels each provide their own visible Stop. */
    fun setHomeVisible(visible: Boolean, headerBottom: Int = 0) {
        homeVisible = visible
        // The activity already owns the recovery action. Keep other captions below its Stop button.
        if (visible && (bubbleFault != null || bubbleVoiceProblem != null)) clearBubble.run()
        val top = maxOf(dp(82), headerBottom + dp(8))
        val params = bubble.layoutParams as FrameLayout.LayoutParams
        if (params.topMargin != top) {
            params.topMargin = top
            bubble.layoutParams = params
        }
        updateVisibility()
    }

    private fun updateVisibility() {
        layer.visibility = if (captureDepth > 0) View.INVISIBLE else View.VISIBLE
        dock?.visibility = if (homeVisible || panels.isOpen || captureDepth > 0) View.INVISIBLE else View.VISIBLE
    }

    fun showEndPill(message: String, durationMs: Long = 5_000L) = main.post {
        if (svc.sessionOn) return@post
        hide()
        dismissEndNotice()
        if (!svc.isDeviceInteractiveAndUnlocked()) return@post
        val notice = TextView(svc).apply {
            text = message
            textSize = 15f
            setTextColor(MojoPalette.PAPER)
            background = mojoShape(density, MojoPalette.SHEET, stroke = MojoPalette.LINE)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val params = LayoutParams(
            -2, -2, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(16)
            title = ui.getString(R.string.overlay_title_fmt, ui.getString(R.string.overlay_end))
        }
        if (overlayWindow("show notice") { wm.addView(notice, params) }) {
            endNotice = notice
            notice.postDelayed({ if (endNotice === notice) dismissEndNotice() }, durationMs)
        }
    }

    private fun dismissEndNotice() {
        endNotice?.let { overlayWindow("hide notice") { wm.removeViewImmediate(it) } }
        endNotice = null
    }

    fun showAnswer(text: String, anchorBounds: Rect? = null, onFollowUp: (String) -> Unit) =
        main.post { panels.answer(text, anchorBounds, onFollowUp) }

    fun hideAnswer() = main.post { panels.hideAnswer() }
    suspend fun closeAnswer(): Boolean = withContext(Dispatchers.Main) { panels.hideAnswer() }
    fun toggleCommandBar() = main.post { if (!panels.hideCommand()) panels.command() }
    fun showCommandBar() = main.post { panels.command() }
    fun hideCommandBar() = main.post { panels.hideCommand() }

    /** No timer can approve. The requesting agent owns the deadline and rejects an unanswered prompt. */
    fun showConfirm(
        question: String,
        yes: String,
        no: String,
        target: String? = null,
        owner: Any,
        decide: (Boolean) -> Unit,
    ) = main.post { panels.confirm(question, yes, no, target, owner, decide) }

    fun hideConfirm(owner: Any? = null) = main.post { panels.hideConfirm(owner) }

    /** API 30–33 and split-screen fallback. Always restore controls if the screenshot is cancelled. */
    suspend fun <T> hiddenWhile(block: suspend () -> T): T = withContext(Dispatchers.Main.immediate) {
        if (dock == null) return@withContext block()
        captureDepth++
        updateVisibility()
        try {
            delay(34)
            block()
        } finally {
            captureDepth--
            updateVisibility()
        }
    }

    /** Shift controls out of the way before injecting a gesture. Keep Stop available elsewhere. */
    suspend fun passThrough(on: Boolean, x: Float = -1f, y: Float = -1f) {
        if (!on) return
        val moved = withContext(Dispatchers.Main.immediate) {
            val view = dock ?: return@withContext false
            val p = dockParams ?: return@withContext false
            if (!view.isShown) return@withContext false
            val at = IntArray(2).also(view::getLocationOnScreen)
            val margin = dp(16)
            if (x < at[0] - margin || x > at[0] + view.width + margin ||
                y < at[1] - margin || y > at[1] + view.height + margin) return@withContext false
            val shift = view.height + dp(56)
            moveTo(if (p.y + shift + view.height < svc.screen.size().second - dp(80)) p.y + shift else p.y - shift)
            true
        }
        if (moved) delay(34)
    }

    private fun moveTo(y: Int) {
        val view = dock ?: return
        val p = dockParams ?: return
        p.y = y.coerceIn(0, (svc.screen.size().second - view.height - dp(80)).coerceAtLeast(0))
        overlayWindow("move controls") { wm.updateViewLayout(view, p) }
    }

    fun state(s: AgentState) = main.post {
        if (dock == null) return@post
        if (bubbleVoiceProblem != null && bubbleVoiceProblem != svc.voiceProblem) clearBubble.run()
        if (state != s) {
            state = s
            displayDetail = null
            displayLevel = 0f
            VoiceService.updateStatus(s)
            onDisplayChanged?.invoke()
        }
        dock?.refresh()
        panels.refreshAnswer()
    }

    fun detail(text: String?) = main.post {
        if (dock == null || displayDetail == text) return@post
        displayDetail = text
        dock?.refresh()
        onDisplayChanged?.invoke()
    }

    fun level(rms: Float) = main.post {
        if (dock == null || !rms.isFinite()) return@post
        displayLevel = rms.coerceIn(0f, 10f)
        dock?.renderMic()
        onDisplayChanged?.invoke()
    }

    fun cursorTo(x: Float, y: Float, press: Boolean = false) = main.post { canvas.flyTo(x, y, press) }
    fun ripple(x: Float, y: Float) = main.post { canvas.ripple(x, y) }
    fun mark(x: Float, y: Float, label: String?) = main.post { canvas.mark(x, y, label) }
    fun box(rect: Rect, label: String?) = main.post { canvas.box(rect, label) }
    fun arrow(x1: Float, y1: Float, x2: Float, y2: Float, label: String?) = main.post { canvas.arrow(x1, y1, x2, y2, label) }
    fun inkStroke(colorName: String, widthDp: Float, pts: FloatArray) = main.post { canvas.ink(colorName, widthDp, pts) }
    fun clearMarks() = main.post { canvas.clearMarks() }
    fun userText(text: String) = message(text, 3600, true)
    fun agentText(text: String, holdMs: Long = 5500) = message(text, holdMs, false)
    fun voiceNotice(text: String) = message(text, 7000, false, voiceProblem = svc.voiceProblem)

    fun providerFault(fault: SessionFault) {
        val (title, steps) = fault.messageIds
        val labels = ui
        message(labels.getString(title, fault.provider) + "\n" + labels.getString(steps), 8000, false, fault)
    }

    fun clearFault() = main.post {
        if (bubbleFault != null && bubbleFault !== AgentService.lastFault) clearBubble.run()
    }

    private fun message(
        body: String, duration: Long, fromUser: Boolean,
        fault: SessionFault? = null, voiceProblem: Int? = null,
    ) = main.post {
        if (dock == null) return@post
        if (fault != null && fault !== AgentService.lastFault) return@post
        if (voiceProblem != null && voiceProblem != svc.voiceProblem) return@post
        if ((fault != null || voiceProblem != null) && homeVisible) {
            clearBubble.run()
            return@post
        }
        bubbleFault = fault
        bubbleVoiceProblem = voiceProblem
        bubble.text = body
        bubble.setTextColor(MojoPalette.PAPER)
        bubble.background = mojoShape(density, MojoPalette.SHEET, stroke = if (fromUser) MojoPalette.SIGNAL else MojoPalette.LINE)
        bubble.visibility = View.VISIBLE
        main.removeCallbacks(clearBubble)
        main.postDelayed(clearBubble, duration)
    }

    /** The mic and its label form one draggable button. The keyboard and Stop are independent targets. */
    @SuppressLint("ClickableViewAccessibility")
    private inner class Dock : LinearLayout(svc) {
        private val mic = MojoMicView(svc).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val status = TextView(svc).apply {
            typeface = MojoType.strong
            textSize = MojoType.DETAIL
            setTextColor(MojoPalette.PAPER)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val action = object : LinearLayout(svc) {
            override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        }
        private val modes = panels.icon(R.drawable.ic_keyboard, R.string.overlay_type_modes) { toggleCommandBar() }
        private val stop = panels.stopButton()
        private var downX = 0f
        private var downY = 0f
        private var startY = 0
        private var dragged = false
        private var swiped = false
        private var held = false
        private var ignoreTouch = false
        private val endOnHold = Runnable {
            held = true
            action.performLongClick()
        }

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = mojoShape(density, MojoPalette.SHEET, 16f, MojoPalette.LINE)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            action.orientation = HORIZONTAL
            action.gravity = Gravity.CENTER_VERTICAL
            action.isFocusable = true
            action.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            action.addView(mic, LinearLayout.LayoutParams(touchSize, touchSize))
            action.addView(status)
            action.setOnClickListener { svc.agent.pillTapped() }
            action.setOnLongClickListener { svc.endSession("control long press"); true }
            action.setOnTouchListener { _, e -> handleTouch(e) }
            // The two controls keep their full targets. Only the description may shrink.
            addView(action, LinearLayout.LayoutParams(-2, -2, 1f))
            addView(modes, LinearLayout.LayoutParams(touchSize, touchSize))
            addView(stop)
        }

        fun renderMic() = mic.render(this@Overlay.state, displayLevel)

        fun refresh() {
            val labels = ui
            layoutDirection = labels.resources.configuration.layoutDirection
            val current = this@Overlay.state
            val typing = svc.prefs.micMode == "type"
            val typeIdle = typing && current == AgentState.IDLE
            val label = labels.getString(if (typeIdle) R.string.overlay_chip_type else current.labelRes)
            val detail = displayDetail?.takeIf { it.isNotBlank() }
            stop.text = labels.getString(R.string.btn_stop_session)
            stop.contentDescription = labels.getString(R.string.overlay_stop)
            val stopWidth = maxOf(touchSize, kotlin.math.ceil(stop.paint.measureText(stop.text.toString())).toInt() +
                stop.paddingLeft + stop.paddingRight + dp(4))
            if (stop.layoutParams.width != stopWidth) {
                stop.layoutParams = stop.layoutParams.apply { width = stopWidth }
            }
            status.maxWidth = (svc.screen.size().first - dp(136) - stopWidth).coerceIn(dp(48), dp(156))
            status.text = detail ?: label
            action.stateDescription = if (detail == null) label else "$label · $detail"
            action.contentDescription = labels.getString(svc.micActionLabel())
            modes.contentDescription = labels.getString(R.string.overlay_type_modes)
            modes.setImageResource(if (typeIdle) R.drawable.ic_expand else R.drawable.ic_keyboard)
            mic.typeOnly = typing
            renderMic()
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                svc.agent.userTouched()
                return false
            }
            return super.dispatchTouchEvent(ev)
        }

        private fun handleTouch(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                ignoreTouch = SystemClock.uptimeMillis() < svc.ownTouchUntil
            }
            if (ignoreTouch) return true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startY = dockParams?.y ?: 0
                    dragged = false
                    swiped = false
                    held = false
                    postDelayed(endOnHold, 950)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = downX - e.rawX
                    val dy = e.rawY - downY
                    val swipeDistance = if (layoutDirection == LAYOUT_DIRECTION_RTL) abs(dx) else dx
                    if (!dragged && swipeDistance > dp(34) && swipeDistance > abs(dy) * 1.4f) {
                        swiped = true
                        removeCallbacks(endOnHold)
                    } else if (!swiped && abs(dy) > dp(10)) {
                        dragged = true
                        removeCallbacks(endOnHold)
                        moveTo((startY + dy).toInt())
                    }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(endOnHold)
                    when {
                        swiped -> toggleCommandBar()
                        !dragged && !held -> action.performClick()
                    }
                }
                MotionEvent.ACTION_CANCEL -> removeCallbacks(endOnHold)
            }
            return true
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(endOnHold)
            super.onDetachedFromWindow()
        }
    }
}
